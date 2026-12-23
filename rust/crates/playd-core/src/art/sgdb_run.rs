//! `SgdbRun.run` (WP16 R5c): SteamGridDB's request loop over [`Http`], on R2d's planner, parsing, matching and picks.
use super::image_choice::ImageChoice;
use super::sgdb::{
    Confidence, SgdbGameIn, SgdbLimits, SgdbOutcome, SgdbTask, SgdbWrite, api, matching, parse, pick, planner, run,
};
use super::{ArtRole, ArtStatus};
use crate::http::{Http, HttpRequest, HttpResult};
use crate::json::utf16_len;
use crate::model::GameKey;
use crate::zone::Instant;
use std::collections::HashMap;

/// `KeyRef.catalogueTitle`: some launcher labels are abbreviated; the catalogue title is used for artwork and metadata
/// searches only.
pub fn catalogue_title(key: &GameKey, label: &str) -> String {
    if key.source == "android" && key.source_game_id == "jp.pokemon.pokemontcgp" {
        "Pokémon Trading Card Game Pocket".into()
    } else {
        label.into()
    }
}

/// `now.plus(seconds).toString()`.
pub(crate) fn after(now: Instant, seconds: i64) -> String {
    Instant {
        second: now.second + seconds,
        nano: now.nano,
    }
    .to_string()
}

enum Reply {
    Body(String),
    NotFound,
    Server(i32),
    Bad,
    Rejected,
    Limited(Option<i64>),
    Net(String),
}

struct Stop {
    error: String,
    block_until: Option<String>,
}

/// `SgdbRun.run`: works through `plan` within `limits`. A 401 or 403 ends the run with a 12 h break; a 429 with at least
/// 15 minutes (or Retry-After); two server errors in a row end it; a network error ends it without a break. A failed
/// item is recorded with a backoff, a "none" with a 30 day wait. `on_options` sees each image list (the art picker).
pub fn sgdb_run(
    http: &mut dyn Http,
    key: &str,
    plan: &[SgdbTask],
    now: Instant,
    limits: &mut SgdbLimits,
    mut on_options: Option<&mut dyn FnMut(Vec<ImageChoice>)>,
) -> SgdbOutcome {
    let mut writes = Vec::new();
    let mut notes = Vec::new();
    let mut ids: HashMap<GameKey, Option<i64>> = HashMap::new();
    let mut server_errors = 0;
    let at = now.iso();
    let mut call = |limits: &mut SgdbLimits, server_errors: &mut i32, url: String| -> Reply {
        let res = http.request(&HttpRequest {
            headers: vec![
                ("Authorization".into(), format!("Bearer {key}")),
                ("Accept".into(), "application/json".into()),
            ],
            min_spacing_ms: run::GAP_MS,
            timeout_ms: Some(8_000),
            ..HttpRequest::get(url)
        });
        match res {
            HttpResult::Ok { body, .. } => {
                limits.spent(utf16_len(&body) as i64);
                *server_errors = 0;
                Reply::Body(body)
            }
            HttpResult::RateLimited { retry_after_seconds } => {
                limits.spent(0);
                Reply::Limited(retry_after_seconds)
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                Reply::Net(what)
            }
            HttpResult::Failure { status, body, .. } => {
                limits.spent(utf16_len(&body) as i64);
                match status {
                    401 | 403 => Reply::Rejected,
                    404 => Reply::NotFound,
                    s if s >= 500 => Reply::Server(s),
                    _ => Reply::Bad,
                }
            }
        }
    };
    let stop_for = |r: &Reply, server_errors: &mut i32| -> Option<Stop> {
        match r {
            Reply::Rejected => Some(Stop {
                error: run::KEY_REJECTED.into(),
                block_until: Some(after(now, run::KEY_BLOCK)),
            }),
            Reply::Limited(s) => Some(Stop {
                error: "steamgriddb rate limited (429)".into(),
                block_until: Some(after(now, run::LIMIT_BLOCK_MIN.max(s.unwrap_or(0)))),
            }),
            Reply::Net(what) => Some(Stop {
                error: format!("steamgriddb network error ({what})"),
                block_until: None,
            }),
            Reply::Server(status) => {
                *server_errors += 1;
                (*server_errors >= 2).then(|| Stop {
                    error: format!("steamgriddb server error (HTTP {status})"),
                    block_until: None,
                })
            }
            _ => None,
        }
    };
    let failed_match = |writes: &mut Vec<SgdbWrite>, ids: &mut HashMap<GameKey, Option<i64>>, g: &SgdbGameIn| {
        let tries = g.match_.as_ref().map_or(0, |m| m.tries) + 1;
        writes.push(SgdbWrite::Match {
            key: g.key.clone(),
            status: ArtStatus::Failed,
            sgdb_id: None,
            name: None,
            how: "failed".into(),
            tries,
            next_try: Some(after(now, planner::backoff(tries))),
            at: at.clone(),
        });
        ids.insert(g.key.clone(), None);
    };
    let mut body = || -> Result<(), Stop> {
        for t in plan {
            if !limits.allows() {
                notes.push("budget reached".to_string());
                break;
            }
            let g = t.game();
            match t {
                SgdbTask::Resolve(_) => {
                    let mut done = false;
                    if let Some(app) = &g.steam_app_id {
                        let r = call(limits, &mut server_errors, api::steam_game(app));
                        if let Some(s) = stop_for(&r, &mut server_errors) {
                            return Err(s);
                        }
                        match &r {
                            Reply::Body(text) => {
                                match parse::game(text) {
                                    Some(game) => {
                                        ids.insert(g.key.clone(), Some(game.id));
                                        writes.push(SgdbWrite::Match {
                                            key: g.key.clone(),
                                            status: ArtStatus::Ok,
                                            sgdb_id: Some(game.id),
                                            name: Some(game.name),
                                            how: "steam".into(),
                                            tries: 0,
                                            next_try: None,
                                            at: at.clone(),
                                        });
                                    }
                                    None => failed_match(&mut writes, &mut ids, g),
                                }
                                done = true;
                            }
                            Reply::NotFound => {}
                            _ => {
                                failed_match(&mut writes, &mut ids, g);
                                done = true;
                            }
                        }
                    }
                    if !done {
                        if !limits.allows() {
                            notes.push("budget reached".to_string());
                            break;
                        }
                        let title = catalogue_title(&g.key, &g.name);
                        let r = call(limits, &mut server_errors, api::search(&title));
                        if let Some(s) = stop_for(&r, &mut server_errors) {
                            return Err(s);
                        }
                        let list = match &r {
                            Reply::Body(text) => parse::search(text),
                            _ => None,
                        };
                        match list {
                            None => failed_match(&mut writes, &mut ids, g),
                            Some(list) => {
                                let m = matching::choose(&title, g.release_year, &list);
                                let how = m.confidence.name().to_lowercase();
                                match (m.confidence, m.game) {
                                    (Confidence::Exact | Confidence::Near, Some(game)) => {
                                        ids.insert(g.key.clone(), Some(game.id));
                                        writes.push(SgdbWrite::Match {
                                            key: g.key.clone(),
                                            status: ArtStatus::Ok,
                                            sgdb_id: Some(game.id),
                                            name: Some(game.name),
                                            how,
                                            tries: 0,
                                            next_try: None,
                                            at: at.clone(),
                                        });
                                    }
                                    _ => {
                                        writes.push(SgdbWrite::Match {
                                            key: g.key.clone(),
                                            status: ArtStatus::None,
                                            sgdb_id: None,
                                            name: None,
                                            how,
                                            tries: 0,
                                            next_try: Some(after(now, planner::NONE_RETRY)),
                                            at: at.clone(),
                                        });
                                        ids.insert(g.key.clone(), None);
                                    }
                                }
                            }
                        }
                    }
                }
                SgdbTask::Fetch { role, backfill, .. } => {
                    let role: ArtRole = *role;
                    let id = match ids.get(&g.key) {
                        Some(v) => *v,
                        None => g
                            .match_
                            .as_ref()
                            .filter(|m| m.status == ArtStatus::Ok)
                            .and_then(|m| m.sgdb_id),
                    };
                    let Some(id) = id else { continue };
                    let r = call(limits, &mut server_errors, api::images(role, id));
                    if let Some(s) = stop_for(&r, &mut server_errors) {
                        return Err(s);
                    }
                    let tries = g.roles.get(&role).map_or(0, |r| r.tries) + 1;
                    let list = match &r {
                        Reply::Body(text) => parse::images(text),
                        _ => None,
                    };
                    if let (Some(l), Some(f)) = (&list, on_options.as_mut()) {
                        f(pick::options(id, role, l));
                    }
                    if *backfill {
                        if !matches!(r, Reply::Body(_) | Reply::NotFound) {
                            continue;
                        }
                        let same = list.as_ref().and_then(|l| {
                            g.roles
                                .get(&role)
                                .and_then(|x| x.url.as_deref())
                                .and_then(|u| pick::same_poster(l, u))
                        });
                        let fresh = if same.is_none() {
                            list.as_ref().and_then(|l| pick::pick(role, l))
                        } else {
                            None
                        };
                        writes.push(match (same, fresh) {
                            (Some(s), _) => SgdbWrite::Full {
                                key: g.key.clone(),
                                role,
                                full: s.full.unwrap_or_default(),
                                at: at.clone(),
                            },
                            (None, Some(f)) => SgdbWrite::Art {
                                key: g.key.clone(),
                                role,
                                status: ArtStatus::Ok,
                                stored: Some(f),
                                tries: 0,
                                next_try: None,
                                at: at.clone(),
                            },
                            (None, None) => SgdbWrite::Full {
                                key: g.key.clone(),
                                role,
                                full: String::new(),
                                at: at.clone(),
                            },
                        });
                        continue;
                    }
                    let by_user = g.match_.as_ref().is_some_and(|m| m.by_user());
                    let w = match (&r, list) {
                        (Reply::NotFound, _) if by_user => {
                            let m = g.match_.as_ref().expect("by_user has a match");
                            ids.insert(g.key.clone(), None);
                            SgdbWrite::Match {
                                key: g.key.clone(),
                                status: ArtStatus::Failed,
                                sgdb_id: Some(id),
                                name: m.name.clone(),
                                how: "user".into(),
                                tries: m.tries + 1,
                                next_try: None,
                                at: at.clone(),
                            }
                        }
                        (Reply::NotFound, _) => none_art(g, role, now, &at),
                        (_, None) => SgdbWrite::Art {
                            key: g.key.clone(),
                            role,
                            status: ArtStatus::Failed,
                            stored: None,
                            tries,
                            next_try: Some(after(now, planner::backoff(tries))),
                            at: at.clone(),
                        },
                        (_, Some(list)) => match pick::pick(role, &list) {
                            Some(s) => SgdbWrite::Art {
                                key: g.key.clone(),
                                role,
                                status: ArtStatus::Ok,
                                stored: Some(s),
                                tries: 0,
                                next_try: None,
                                at: at.clone(),
                            },
                            None => none_art(g, role, now, &at),
                        },
                    };
                    writes.push(w);
                }
            }
        }
        Ok(())
    };
    let (error, block_until) = match body() {
        Ok(()) => (None, None),
        Err(s) => (Some(s.error), s.block_until),
    };
    SgdbOutcome {
        writes,
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
        block_until,
        notes,
    }
}

fn none_art(g: &SgdbGameIn, role: ArtRole, now: Instant, at: &str) -> SgdbWrite {
    SgdbWrite::Art {
        key: g.key.clone(),
        role,
        status: ArtStatus::None,
        stored: None,
        tries: 0,
        next_try: Some(after(now, planner::NONE_RETRY)),
        at: at.into(),
    }
}
