//! ReportWeb's read hooks. Look up saved keys in the active list before using their cached metadata.
use crate::{Host, Response};
use playd_core::{
    receiver::*,
    report::{
        ach_view, art_view::apply_choices, game_key, game_page, html, played_choice, replay, replay_page, share_card,
        want_to_play,
    },
};
use playd_db::{Result, report_queries as queries, story::DbStoryStore};

pub fn get(head: &Head, host: &dyn Host) -> Result<Response> {
    let path = head.path();
    let game = path.starts_with(game_key::PREFIX);
    let cover = path.strip_prefix(replay_page::COVER);
    if !game && cover.is_none() && path != "/" && path != replay_page::PATH {
        return Ok(Response::error(404, "not found"));
    }
    let token = host.receiver_token();
    if path == "/" && matches_token(&token, head.query("t").as_deref()) {
        return Ok(Response::new(303, "text/plain", "")
            .header("Location", "/")
            .header(
                "Set-Cookie",
                format!(
                    "{COOKIE}={}; Path=/; HttpOnly; SameSite=Lax; Max-Age={MAX_AGE}",
                    session_value(&token)
                ),
            )
            .page_headers());
    }
    if !head.session(&token) {
        return Ok(Response::page(
            401,
            if host.sign_in_by_code() {
                html::sign_in()
            } else {
                html::unauthorized()
            },
        ));
    }
    let now = host.now();
    let zone = host.zone();
    let db = host.db();
    if path == "/" {
        let sources = host.expected_sources();
        let names: Vec<_> = sources.iter().map(String::as_str).collect();
        let data = db.read(|c| queries::load(c, now, &zone, &names))?;
        return Ok(Response::page(
            200,
            html::render(
                &data,
                &csrf_value(&token),
                &zone,
                Some(&host.setup_shown()),
                host.server_status().as_ref(),
            ),
        ));
    }
    if game {
        // The share card's art (share_card.rs): the page's own poster or backdrop, streamed like the Replay card's covers.
        let card_art = path
            .rsplit_once(share_card::ART)
            .filter(|(_, kind)| [share_card::POSTER, share_card::BACKDROP].contains(kind));
        let base = card_art
            .map(|(page, _)| page)
            .or_else(|| path.strip_suffix(game_key::ACHIEVEMENTS));
        let achievements = base.is_some() && card_art.is_none();
        let missing = || Response::page(404, html::not_found());
        let Some(key) = game_key::parse_path(base.unwrap_or(path)) else {
            return Ok(missing());
        };
        if base.is_none() {
            fetch_saved(host, &key)?;
        }
        let detail = db.read(|c| {
            if achievements {
                return queries::load_game(c, now, &key);
            }
            let saved = |entry: &want_to_play::WantToPlay| -> Result<_> {
                let metadata = entry.igdb_id.map(|id| queries::saved_igdb_detail(c, id)).transpose()?;
                let steam = metadata
                    .as_ref()
                    .and_then(|d| d.info.as_ref())
                    .and_then(|i| i.steam_url.as_deref());
                let (_, art) = queries::saved_art(c, entry, steam)?;
                Ok((metadata, apply_choices(&queries::image_choices(c)?, art)))
            };
            match key.source.as_str() {
                want_to_play::PAGE_SOURCE => {
                    let Some(entry) = queries::wanted_games(c)?.into_iter().find(|e| e.page_key() == key) else {
                        return Ok(None);
                    };
                    let (metadata, art) = saved(&entry)?;
                    Ok(Some(entry.detail(now, metadata, art)))
                }
                played_choice::PAGE_SOURCE => {
                    let Some((_, entry)) = queries::played_games(c)?.into_iter().find(|(_, e)| e.page_key() == key)
                    else {
                        return Ok(None);
                    };
                    let (metadata, art) = saved(&entry.artwork_entry())?;
                    let prefs = queries::load_prefs(c, std::slice::from_ref(&key))?;
                    let completion = DbStoryStore::new(c)
                        .played_completions()?
                        .into_iter()
                        .find(|(k, _)| k == &key)
                        .map(|(_, r)| r);
                    let mut detail = entry.detail(now, metadata, prefs, completion, art);
                    detail.wanted =
                        want_to_play::match_(&queries::wanted_games(c)?, &entry.title, Some(entry.igdb_id)).cloned();
                    Ok(Some(detail))
                }
                _ => queries::load_game(c, now, &key),
            }
        })?;
        let Some(detail) = detail else { return Ok(missing()) };
        if let Some((_, kind)) = card_art {
            let art = detail.art.as_ref();
            let image = if kind == share_card::POSTER {
                art.and_then(|a| a.tile()).map(|t| t.large.as_deref().unwrap_or(&t.src))
            } else {
                art.and_then(|a| a.backdrop.as_ref()).map(|b| b.src.as_str())
            };
            return Ok(image
                .and_then(|src| host.replay_cover(src))
                .unwrap_or_else(|| Response::json(404, serde_json::json!({}))));
        }
        return Ok(Response::page(
            200,
            if achievements {
                ach_view::page(&detail, &zone)
            } else {
                game_page::render(&detail, &csrf_value(&token), &zone)
            },
        ));
    }
    if let Some(raw) = cover {
        let missing = || Response::json(404, serde_json::json!({}));
        let Some(id) = raw.parse::<i32>().ok().filter(|i| *i > 0) else {
            return Ok(missing());
        };
        let art = db
            .read(|c| queries::load_art(c, Some(id), &queries::image_choices(c)?))?
            .remove(&id);
        return Ok(art
            .and_then(|a| a.poster.or(a.backdrop))
            .and_then(|a| host.replay_cover(&a.src))
            .unwrap_or_else(missing));
    }
    let year = replay_page::year_param(&head.target, now, &zone).unwrap_or_else(|| replay::default_year(now, &zone));
    let input = db.read(|c| queries::load_replay(c, now, year, &zone))?;
    Ok(Response::page(
        200,
        replay_page::render(&replay::compute(&input, &zone), &input, &zone),
    ))
}

/// Opening a saved game's page is a request (`gamePage`'s `metadataFor` and `artFor`): its missing IGDB details and
/// SteamGridDB art are fetched first (a few requests at most), then the page reads what is stored.
fn fetch_saved(host: &dyn Host, key: &playd_core::report::report_data::KeyRef) -> Result<()> {
    let db = host.db();
    let entry = db.read(|c| -> Result<_> {
        Ok(match key.source.as_str() {
            want_to_play::PAGE_SOURCE => queries::wanted_games(c)?.into_iter().find(|e| e.page_key() == *key),
            played_choice::PAGE_SOURCE => queries::played_games(c)?
                .into_iter()
                .find(|(_, e)| e.page_key() == *key)
                .map(|(_, e)| e.artwork_entry()),
            _ => None,
        })
    })?;
    let Some(entry) = entry else { return Ok(()) };
    let steam = match entry.igdb_id {
        Some(id) => {
            host.catalogue().saved_detail(id);
            db.read(|c| queries::saved_igdb_detail(c, id))?
                .info
                .and_then(|i| i.steam_url)
        }
        None => None,
    };
    host.catalogue().saved_art(&entry, steam.as_deref());
    Ok(())
}
