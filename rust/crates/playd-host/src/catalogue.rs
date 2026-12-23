//! The report's lists and catalogue (WP16 R4d): `POST /v1/continue`, `/v1/want`, `/v1/want/move`, `/v1/want/search`,
//! `/v1/search`, `/v1/discover`, `/v1/played/bulk`, `/v1/merge-options`, `/v1/art-options` and the legacy `/v1/thumbnails`, with
//! `DiscoverStore`'s logic. IGDB and SteamGridDB are reached only through [`Catalogue`]: R5 supplies `IgdbPhase` and
//! `SgdbPhase` (lock, keys, pause and the network) behind it.
use crate::{Host, Response, ServiceError};
use playd_core::{
    art::{ArtRole, image_choice::ImageChoice, sgdb::sgdb_id},
    igdb::{
        IgdbCandidate, api,
        bulk_played::{self, LineMatch},
        discover::{self, Discovery},
        meta, parse,
    },
    json::{JsonObject, OrgJson},
    kt::{take_utf16, to_long_or_null},
    model::InvalidObservation,
    receiver::{Head, MAX_ACTION},
    report::{
        bulk_played_view,
        continue_playing::ContinueChoice,
        discover_view, html,
        played_choice::{self, PlayedChoice},
        played_platforms,
        report_data::KeyRef,
        want_to_play::{self, Move},
    },
    zone::Zone,
};
use playd_db::{
    art,
    lists::{self, StoreError},
    report_queries,
};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    io::Read,
    sync::{Mutex, PoisonError},
};

/// IGDB and SteamGridDB as the report's requests use them. Each call is one request the person asked for.
pub trait Catalogue: Send + Sync {
    /// `IgdbPhase.ask`: `Err(Invalid)` when IGDB is busy, not set up or paused; `Ok(None)` when the request failed.
    fn igdb_ask(&self, endpoint: &str, query: &str) -> Result<Option<String>, ServiceError>;
    /// `IgdbPhase.configured`: the client ID and secret are set.
    fn igdb_configured(&self) -> bool;
    /// `IgdbPhase.savedDetails`: fetch and cache the details of saved ids with no `igdb_meta` row. Best effort.
    fn saved_details(&self, ids: &[i64]);
    /// `SgdbPhase.artOptions`: SteamGridDB game `id`'s images for `role`, without storing a pick.
    fn art_options(&self, id: i64, role: ArtRole) -> Result<Vec<ImageChoice>, ServiceError>;
    /// `IgdbPhase.savedDetail`: a saved game's page fetches its missing details before reading them. Best effort.
    fn saved_detail(&self, _id: i64) {}
    /// `SgdbPhase.savedArt`: a saved game's page fetches its missing SteamGridDB art before reading it. Best effort.
    fn saved_art(&self, _entry: &playd_core::report::want_to_play::WantToPlay, _steam_url: Option<&str>) {}
}

pub const PATHS: [&str; 10] = [
    "/v1/continue",
    "/v1/want",
    "/v1/want/move",
    "/v1/want/search",
    "/v1/search",
    "/v1/discover",
    "/v1/played/bulk",
    "/v1/merge-options",
    "/v1/art-options",
    "/v1/thumbnails",
];

const STORAGE_FAILED: &str = "storage failed";

fn bad(m: &str) -> Response {
    Response::error(400, m)
}

fn failed<E>(_: E) -> Response {
    Response::error(500, STORAGE_FAILED)
}

impl From<InvalidObservation> for Response {
    fn from(e: InvalidObservation) -> Response {
        bad(&e.0)
    }
}

fn store_error(e: StoreError) -> Response {
    match e {
        StoreError::Invalid(e) => bad(&e.0),
        StoreError::Db(_) | StoreError::Failed(_) => Response::error(500, STORAGE_FAILED),
    }
}

/// `reportAction`: the shared browser action checks and body, then the action's JSON or its 400 or 500.
pub fn route(head: &Head, input: &mut impl Read, host: &dyn Host, path: &str) -> Result<Response, Response> {
    head.authorize_action(&host.receiver_token())?;
    let bytes = crate::receiver::body(head, input, MAX_ACTION)?;
    let body = String::from_utf8_lossy(&bytes);
    let stored = || Response::json(200, json!({"stored":1}));
    match path {
        "/v1/continue" => {
            let choice = ContinueChoice::parse_body(&body)?;
            write(host, |tx, id| lists::store_continue(tx, &choice, host.now(), id))?;
            Ok(stored())
        }
        "/v1/want" => {
            let choice = want_to_play::parse_body(&body)?;
            write(host, |tx, id| lists::store_want(tx, &choice, host.now(), id))?;
            Ok(stored())
        }
        "/v1/want/move" => {
            let mv = Move::parse_body(&body)?;
            write(host, |tx, id| lists::move_want(tx, &mv, host.now(), id))?;
            Ok(stored())
        }
        "/v1/want/search" => {
            let hits = igdb_search(host, &want_to_play::search_term(&body)?, false, parse::search)?;
            Ok(Response::json(200, json!({"html":html::want_results(&hits)})))
        }
        "/v1/search" => {
            let hits = igdb_search(host, &want_to_play::search_term(&body)?, true, discover::search_results)?;
            Ok(Response::json(200, json!({"html":search(host, &hits)?})))
        }
        "/v1/discover" => Ok(Response::json(200, json!({"html":report(host, &body)?}))),
        "/v1/played/bulk" => Ok(Response::json(200, bulk(host, &body)?)),
        "/v1/merge-options" => {
            let current = body_object(&body)
                .map(|o| o.opt_string_or("key", ""))
                .and_then(|k| k.split_once('|').map(|(s, id)| KeyRef::new(s, id)))
                .ok_or_else(|| bad("Invalid game"))?;
            let (games, played) = read(host, |c| report_queries::merge_candidates(c, &current))?;
            Ok(Response::json(
                200,
                json!({"html":html::merge_options(&games, &played)}),
            ))
        }
        _ => art_options(host, &body, path == "/v1/thumbnails"),
    }
}

/// One write transaction with the host's decision ids.
fn write<T>(
    host: &dyn Host,
    f: impl FnOnce(&playd_db::Tx, &mut dyn FnMut() -> String) -> Result<T, StoreError>,
) -> Result<T, Response> {
    let mut id = || host.new_id();
    host.db().write(|tx| f(tx, &mut id)).map_err(store_error)
}

fn read<T>(
    host: &dyn Host,
    f: impl FnOnce(&playd_db::rusqlite::Connection) -> playd_db::Result<T>,
) -> Result<T, Response> {
    host.db().read(f).map_err(failed)
}

/// `IgdbPhase.ask` and its answer: not parsed is "unavailable".
fn ask<T>(host: &dyn Host, endpoint: &str, query: &str, parse: impl FnOnce(&str) -> Option<T>) -> Result<T, Response> {
    host.catalogue()
        .igdb_ask(endpoint, query)
        .map_err(Response::from)?
        .as_deref()
        .and_then(parse)
        .ok_or_else(|| bad("IGDB is unavailable. Try again later."))
}

/// `IgdbPhase.search` and `toolbarSearch`: `IgdbRun.search`'s query, at most ten results.
fn igdb_search<T>(
    host: &dyn Host,
    title: &str,
    details: bool,
    parse: fn(&str) -> Option<Vec<T>>,
) -> Result<Vec<T>, Response> {
    let mut hits = ask(host, "games", &api::search(title, true, details), parse)?;
    hits.truncate(10);
    Ok(hits)
}

fn body_object(body: &str) -> Option<JsonObject> {
    serde_json::from_str::<JsonObject>(body).ok()
}

/// `opt(k).toString()`: `"null"` when absent or null.
fn opt_text(o: &JsonObject, k: &str) -> String {
    o.opt_string_or(k, "null")
}

/// Kotlin `toIntOrNull`.
fn to_int_or_null(s: &str) -> Option<i32> {
    to_long_or_null(s).and_then(|v| i32::try_from(v).ok())
}

// ---- DiscoverStore ----

/// `DiscoverStore`'s `@Synchronized` lock and the titles the dialog may mark or dismiss outside the feeds: only ones
/// IGDB returned, newest last, at most 60.
static RECENT: Mutex<Vec<Discovery>> = Mutex::new(Vec::new());

/// The games "Add played games" showed (newest last, at most 2,000). A save names only these.
static OFFERED: Mutex<Vec<IgdbCandidate>> = Mutex::new(Vec::new());

/// `DiscoverStore.search`.
fn search(host: &dyn Host, hits: &[Discovery]) -> Result<String, Response> {
    if hits.is_empty() {
        return Ok(String::new());
    }
    let mut recent = RECENT.lock().unwrap_or_else(PoisonError::into_inner);
    for hit in hits {
        recent.retain(|g| g.id != hit.id);
        recent.push(hit.clone());
    }
    let over = recent.len().saturating_sub(60);
    recent.drain(..over);
    read(host, |c| {
        let ids: Vec<i64> = hits.iter().map(|h| h.id).collect();
        let mut library = report_queries::library_keys(c, &ids, 0)?;
        for (_, entry) in report_queries::played_games(c)? {
            library.entry(entry.igdb_id).or_insert_with(|| entry.page_key());
        }
        for entry in report_queries::wanted_games(c)? {
            if let Some(id) = entry.igdb_id {
                library.entry(id).or_insert_with(|| entry.page_key());
            }
        }
        let names: HashSet<String> = hits
            .iter()
            .filter(|h| !library.contains_key(&h.id))
            .map(|h| want_to_play::key(&h.info.name))
            .collect();
        let mut unmatched: HashMap<String, Vec<KeyRef>> = HashMap::new();
        for (name, key) in lists::unmatched_games(c, &names)? {
            unmatched.entry(name).or_default().push(key);
        }
        Ok(discover_view::search(hits, &library, &unmatched))
    })
}

fn offer<'a>(games: impl IntoIterator<Item = &'a IgdbCandidate>) {
    let mut offered = OFFERED.lock().unwrap_or_else(PoisonError::into_inner);
    for g in games {
        offered.retain(|o| o.id != g.id);
        offered.push(g.clone());
        if offered.len() > 2000 {
            offered.remove(0);
        }
    }
}

fn owned(host: &dyn Host, ids: &[i64]) -> Result<HashMap<i64, String>, Response> {
    read(host, |c| {
        let mut distinct = Vec::new();
        for id in ids {
            if !distinct.contains(id) {
                distinct.push(*id);
            }
        }
        let mut out = HashMap::new();
        for id in report_queries::library_keys(c, &distinct, 0)?.into_keys() {
            out.insert(id, "In library".to_string());
        }
        for (id, _) in report_queries::played_games(c)? {
            if ids.contains(&id) {
                out.insert(id, "Played".to_string());
            }
        }
        Ok(out)
    })
}

/// `DiscoverStore.bulk`: `browse` a platform's page, `match` pasted lines from `start`, or `save` the ticked games.
fn bulk(host: &dyn Host, body: &str) -> Result<Value, Response> {
    let request = body_object(body).ok_or_else(|| bad("Invalid request"))?;
    if request.has("browse") {
        let platform = request.opt_int_or("browse", -1);
        let offset = request.opt_int_or("offset", 0);
        let filter = request.opt_string("filter");
        let query = bulk_played::browse_query(platform, offset, take_utf16(&filter, 100))?;
        let games = ask(host, "games", &query, bulk_played::browse_results)?;
        offer(&games);
        let ids: Vec<i64> = games.iter().map(|g| g.id).collect();
        let html = bulk_played_view::browse(&games, platform, &owned(host, &ids)?);
        let more = games.len() >= bulk_played::PAGE as usize && offset + bulk_played::PAGE <= bulk_played::MAX_OFFSET;
        return Ok(json!({"html":html,"more":more}));
    }
    if request.has("match") {
        let default = to_int_or_null(&request.opt_string("platform"));
        if let Some(p) = default
            && (!played_platforms::ids().contains(&p) || p <= 0)
        {
            return Err(bad("Unknown platform"));
        }
        let text = request.opt_string("match");
        let lines = bulk_played::parse_lines(take_utf16(&text, 40_000), default)?;
        if lines.is_empty() {
            return Err(bad("Paste at least one game"));
        }
        let start = request.opt_int_or("start", 0);
        let start = usize::try_from(start)
            .ok()
            .filter(|s| *s < lines.len())
            .ok_or_else(|| bad("Invalid line"))?;
        let chunk = &lines[start..lines.len().min(start + bulk_played::CHUNK)];
        let query = bulk_played::match_query(chunk)?;
        let results: Vec<LineMatch> = ask(host, "multiquery", &query, |b| bulk_played::match_results(b, chunk))?;
        offer(results.iter().flat_map(|r| &r.candidates));
        let ids: Vec<i64> = results.iter().flat_map(|r| r.candidates.iter().map(|c| c.id)).collect();
        let html = bulk_played_view::matches(&results, start, &owned(host, &ids)?);
        let next = start + chunk.len();
        let next = if next < lines.len() { json!(next) } else { Value::Null };
        return Ok(json!({"html":html,"total":lines.len(),"next":next}));
    }
    if request.has("save") {
        let saves = bulk_played::saves(&request)?;
        let choices = {
            let offered = OFFERED.lock().unwrap_or_else(PoisonError::into_inner);
            saves
                .iter()
                .map(|save| {
                    let game = offered
                        .iter()
                        .find(|g| g.id == save.id)
                        .ok_or_else(|| bad("A game is no longer available. Search again."))?;
                    Ok(PlayedChoice {
                        igdb_id: save.id,
                        title: take_utf16(&game.name, want_to_play::MAX_TITLE).to_string(),
                        played: true,
                        cover_id: game.cover_id.clone().filter(|c| meta::is_image_id(c)),
                        platforms: save.platforms.clone(),
                    })
                })
                .collect::<Result<Vec<_>, Response>>()?
        };
        let completed: HashSet<i64> = saves.iter().filter(|s| s.completed).map(|s| s.id).collect();
        let stored = write(host, |tx, id| {
            lists::store_played_many(tx, &choices, &completed, host.now(), id)
        })?;
        // The page reloads after this answer: fetch the details the Library sorts and filters by now.
        let ids: Vec<i64> = choices.iter().map(|c| c.igdb_id).collect();
        host.catalogue().saved_details(&ids);
        return Ok(json!({"stored":stored}));
    }
    Err(bad("Invalid request"))
}

/// `DiscoverStore.report`: an edit of a played game's platforms, a played, unplayed, dismissed or restored title, then
/// the shelves (`""` after an edit or a mark that opens the game page).
fn report(host: &dyn Host, body: &str) -> Result<String, Response> {
    let recent = RECENT.lock().unwrap_or_else(PoisonError::into_inner);
    let request = body_object(body).ok_or_else(|| bad("Invalid Discover request"))?;
    let now = host.now();
    if request.has("editPlayed") {
        let id = to_long_or_null(&opt_text(&request, "editPlayed")).ok_or_else(|| bad("Invalid game id"))?;
        let played = read(host, report_queries::played_games)?;
        let entry = played
            .into_iter()
            .find(|(i, _)| *i == id)
            .map(|e| e.1)
            .ok_or_else(|| bad("Game is no longer marked as played"))?;
        let selected = played_choice::platforms(&request)?;
        let same = entry.platforms.iter().collect::<HashSet<_>>() == selected.iter().collect::<HashSet<_>>();
        if !same {
            let edited = PlayedChoice {
                platforms: selected,
                ..entry
            };
            write(host, |tx, id| lists::store_played(tx, &edited, now, id))?;
        }
        return Ok(String::new());
    }
    let (mut hidden, cache, platforms, mut played) = read(host, |c| {
        Ok((
            art::get_state(c, HIDDEN)?.unwrap_or_default(),
            art::get_state(c, CACHE)?.unwrap_or_default(),
            lists::platforms(c)?,
            report_queries::played_games(c)?,
        ))
    })?;
    let games = discover::games(&cache, &platforms);
    let find = |id: Option<i64>| {
        games
            .iter()
            .find(|g| Some(g.id) == id)
            .or_else(|| recent.iter().find(|g| Some(g.id) == id))
            .cloned()
    };
    if request.has("played") || request.has("unplay") {
        let mark = request.has("played");
        let id = to_long_or_null(&opt_text(&request, if mark { "played" } else { "unplay" }))
            .ok_or_else(|| bad("Invalid game id"))?;
        let known = played.iter().any(|(i, _)| *i == id);
        if mark && !known {
            let game = find(Some(id)).ok_or_else(|| bad("Game no longer available"))?;
            let selected = if request.has("platforms") {
                played_choice::platforms(&request)?
            } else {
                Vec::new()
            };
            let choice = PlayedChoice {
                igdb_id: id,
                title: game.info.name.clone(),
                played: true,
                cover_id: game.cover.clone(),
                platforms: selected,
            };
            write(host, |tx, new_id| lists::store_played(tx, &choice, now, new_id))?;
            played.push((id, choice));
        } else if !mark && let Some(i) = played.iter().position(|(p, _)| *p == id) {
            let (_, entry) = played.remove(i);
            let unmarked = PlayedChoice { played: false, ..entry };
            write(host, |tx, new_id| lists::store_played(tx, &unmarked, now, new_id))?;
        }
        if mark && request.opt_boolean("open") {
            return Ok(String::new());
        }
    } else if request.has("dismiss") {
        let id = to_long_or_null(&opt_text(&request, "dismiss"));
        let game = find(id).ok_or_else(|| bad("Game no longer available"))?;
        hidden.insert(game.id.to_string(), Value::String(game.info.name.clone()));
        write(host, |tx, _| Ok(art::put_state(tx, HIDDEN, &hidden)?))?;
    } else if request.has("restore") {
        hidden.remove(&request.opt_string("restore"));
        write(host, |tx, _| Ok(art::put_state(tx, HIDDEN, &hidden)?))?;
    }
    let (available, tastes) = host
        .db()
        .read(|c| {
            let (mut ids, mut names) = lists::matched_ids_and_names(c)?;
            for g in report_queries::hidden_games(c)? {
                names.insert(want_to_play::key(&g.name));
            }
            for w in report_queries::wanted_games(c)? {
                if let Some(id) = w.igdb_id {
                    ids.insert(id);
                }
                names.insert(want_to_play::key(&w.title));
            }
            let available: Vec<Discovery> = games
                .iter()
                .filter(|g| {
                    !ids.contains(&g.id)
                        && !names.contains(&want_to_play::key(&g.info.name))
                        && !hidden.contains_key(&g.id.to_string())
                })
                .cloned()
                .collect();
            Ok((available, lists::tastes(c)?))
        })
        .map_err(store_error)?;
    let titles: Vec<(i64, String)> = played.iter().map(|(id, c)| (*id, c.title.clone())).collect();
    let configured = host.catalogue().igdb_configured();
    let today = now.date(&Zone::utc());
    drop(recent);
    Ok(discover_view::render(
        &cache, &available, &tastes, &hidden, today, configured, &titles,
    ))
}

const CACHE: &str = "discover";
const HIDDEN: &str = "discover_hidden";

/// `/v1/art-options` (`{"sgdbId","role"}`) and the legacy `/v1/thumbnails` (the id as the body, landscape addresses only).
fn art_options(host: &dyn Host, body: &str, legacy: bool) -> Result<Response, Response> {
    let request = if legacy {
        None
    } else {
        Some(body_object(body).ok_or_else(|| bad("Invalid artwork request"))?)
    };
    let id_text = request
        .as_ref()
        .map_or_else(|| body.to_string(), |r| r.opt_string("sgdbId"));
    let id = sgdb_id::parse(&id_text).ok_or_else(|| bad("Invalid SteamGridDB id"))?;
    let role = match &request {
        None => ArtRole::Landscape,
        Some(r) => ArtRole::parse(&r.opt_string("role")).ok_or_else(|| bad("Invalid artwork role"))?,
    };
    let options = host.catalogue().art_options(id, role).map_err(Response::from)?;
    let images: Vec<Value> = if legacy {
        options
            .iter()
            .filter_map(|c| c.ref_.as_ref().map(|r| Value::String(r.src.clone())))
            .collect()
    } else {
        options.iter().map(|c| Value::Object(c.payload())).collect()
    };
    Ok(Response::json(200, json!({"images":images})))
}
