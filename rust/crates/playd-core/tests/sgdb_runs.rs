//! WP16 R5c: `SgdbTest`'s run cases over `art::sgdb_run` (the fetch loop): resolving, the five images, name search,
//! the stop rules (rejected key, 429 with Retry-After, two server errors, network), the request cap and backfill.
use playd_core::art::sgdb::planner;
use playd_core::art::sgdb::{Scope, SgdbGameIn, SgdbLimits, SgdbMatchRow, SgdbRoleRow, SgdbWrite};
use playd_core::art::sgdb_run::sgdb_run;
use playd_core::art::{ArtRole, ArtStatus};
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::model::GameKey;
use playd_core::zone::Instant;
use std::collections::{BTreeMap, HashMap};

fn now() -> Instant {
    Instant::parse("2026-12-15T21:00:00Z").unwrap()
}

fn res(n: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources/sgdb")
        .join(n);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn ok(body: &str) -> HttpResult {
    HttpResult::Ok {
        status: 200,
        body: body.into(),
        headers: BTreeMap::new(),
        set_cookies: vec![],
    }
}

fn fail(status: i32, body: &str) -> HttpResult {
    HttpResult::Failure {
        status,
        body: body.into(),
        headers: BTreeMap::new(),
    }
}

fn not_found() -> HttpResult {
    fail(404, r#"{"success":false,"errors":["Game not found"]}"#)
}

struct Fake {
    reply: Box<dyn FnMut(&str) -> HttpResult>,
    urls: Vec<String>,
    headers: Vec<Vec<(String, String)>>,
    spacing: Vec<i64>,
}

fn fake(reply: impl FnMut(&str) -> HttpResult + 'static) -> Fake {
    Fake {
        reply: Box::new(reply),
        urls: vec![],
        headers: vec![],
        spacing: vec![],
    }
}

impl Http for Fake {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.urls.push(req.url.clone());
        self.headers.push(req.headers.clone());
        self.spacing.push(req.min_spacing_ms);
        (self.reply)(&req.url)
    }
}

fn answers(url: &str) -> HttpResult {
    let pairs = [
        ("/games/steam/620", "game-portal2.json"),
        ("/search/autocomplete/Astro%20Bot", "search-astro.json"),
        ("autocomplete/", "search-none.json"),
        ("/grids/game/17830", "grids-portal2.json"),
        ("/heroes/game/17830", "heroes-portal2.json"),
        ("/logos/game/17830", "logos-portal2.json"),
        ("/icons/game/17830", "icons-portal2.json"),
        ("/icons/game/5454475", "icons-astro.json"),
        ("/grids/game/5454475", "grids-astro.json"),
        ("/heroes/game/5454475", "heroes-astro.json"),
        ("/logos/game/5454475", "logos-astro.json"),
    ];
    if url.contains("dimensions=920x430,460x215") {
        return ok(
            r#"{"success":true,"data":[{"url":"https://cdn2.steamgriddb.com/grid/wide.jpg","width":920,"height":430}]}"#,
        );
    }
    match pairs.iter().find(|(m, _)| url.contains(m)) {
        Some((_, f)) => ok(&res(f)),
        None => not_found(),
    }
}

fn named(id: &str, name: &str, last: Option<&str>, src: &str, steam: Option<&str>) -> SgdbGameIn {
    SgdbGameIn {
        key: GameKey::new(src, id),
        name: name.into(),
        steam_app_id: steam.map(str::to_string),
        last_played: last.map(str::to_string),
        match_: None,
        roles: HashMap::new(),
        scope: Scope::Tracked,
        release_year: None,
    }
}

fn psn(id: &str, name: &str) -> SgdbGameIn {
    named(id, name, Some("2026-12-14"), "psn", None)
}

fn limits() -> SgdbLimits {
    limits_req(40)
}

fn limits_req(n: i32) -> SgdbLimits {
    SgdbLimits::new(n, 200_000, 20_000, Box::new(|| 0))
}

fn path(u: &str) -> String {
    let after = u.split_once("/api/v2").unwrap().1;
    after.split('?').next().unwrap().to_string()
}

fn matches(w: &[SgdbWrite]) -> Vec<&SgdbWrite> {
    w.iter().filter(|w| matches!(w, SgdbWrite::Match { .. })).collect()
}

#[test]
fn a_steam_game_is_resolved_by_app_id_then_its_five_images_are_stored() {
    let mut http = fake(answers);
    let plan = planner::plan(
        &[named("620", "Portal 2", Some("2026-12-14"), "steam", Some("620"))],
        now(),
        200,
    );
    let out = sgdb_run(&mut http, "KEY", &plan, now(), &mut limits(), None);
    assert_eq!(
        http.urls.iter().map(|u| path(u)).collect::<Vec<_>>(),
        [
            "/games/steam/620",
            "/grids/game/17830",
            "/logos/game/17830",
            "/heroes/game/17830",
            "/icons/game/17830",
            "/grids/game/17830"
        ]
    );
    assert!(
        http.headers
            .iter()
            .all(|h| h.contains(&("Authorization".to_string(), "Bearer KEY".to_string())))
    );
    assert!(http.urls.iter().all(|u| !u.contains("KEY")));
    assert!(
        http.spacing.iter().all(|s| *s >= 250),
        "requests are spaced (the Http layer sleeps)"
    );
    let m = matches(&out.writes);
    assert_eq!(
        *m[0],
        SgdbWrite::Match {
            key: GameKey::new("steam", "620"),
            status: ArtStatus::Ok,
            sgdb_id: Some(17830),
            name: Some("Portal 2".into()),
            how: "steam".into(),
            tries: 0,
            next_try: None,
            at: "2026-12-15T21:00:00Z".into(),
        }
    );
    let mut roles: Vec<ArtRole> = out
        .writes
        .iter()
        .filter_map(|w| match w {
            SgdbWrite::Art {
                role,
                status: ArtStatus::Ok,
                stored: Some(s),
                ..
            } if s.url.starts_with("https://cdn2.steamgriddb.com/") => Some(*role),
            _ => None,
        })
        .collect();
    roles.sort_by_key(|r| r.wire());
    assert_eq!(roles.len(), 5);
    assert_eq!((out.images(), out.matched()), (5, 1));
    assert_eq!((out.error.as_deref(), out.block_until.as_deref()), (None, None));
    assert!(out.bytes > 0 && out.requests == 6);
}

#[test]
fn other_games_are_searched_by_name_and_only_confident_matches_are_kept() {
    let mut http = fake(answers);
    let plan = planner::plan(
        &[
            psn("P1", "Astro Bot"),
            named("P2", "Zzzqx Nonexistent Game", Some("2026-12-13"), "psn", None),
            named("S9", "Gone", Some("2026-12-12"), "steam", Some("9999")),
        ],
        now(),
        200,
    );
    let out = sgdb_run(&mut http, "KEY", &plan, now(), &mut limits(), None);
    let by: HashMap<String, &SgdbWrite> = matches(&out.writes)
        .into_iter()
        .map(|w| (w.key().source_game_id.clone(), w))
        .collect();
    let SgdbWrite::Match {
        status, sgdb_id, how, ..
    } = by["P1"]
    else {
        unreachable!()
    };
    assert_eq!(
        (*status, *sgdb_id, how.as_str()),
        (ArtStatus::Ok, Some(5454475), "exact")
    );
    let SgdbWrite::Match {
        status,
        next_try,
        sgdb_id,
        ..
    } = by["P2"]
    else {
        unreachable!()
    };
    assert_eq!(
        (*status, next_try.as_deref(), *sgdb_id),
        (ArtStatus::None, Some("2027-01-14T21:00:00Z"), None)
    );
    let gone: Vec<String> = http
        .urls
        .iter()
        .filter(|u| u.contains("9999") || u.contains("Gone"))
        .map(|u| u.split_once("/api/v2").unwrap().1.to_string())
        .collect();
    assert_eq!(gone, ["/games/steam/9999", "/search/autocomplete/Gone"]);
    assert!(
        matches!(
            by["S9"],
            SgdbWrite::Match {
                status: ArtStatus::None,
                ..
            }
        ),
        "{:?}",
        by["S9"]
    );
    assert!(
        http.urls
            .iter()
            .all(|u| !u.contains("/grids/game/") || u.contains("5454475"))
    );
}

#[test]
fn an_image_role_with_nothing_is_recorded_as_none_for_a_month() {
    let mut http = fake(|u| {
        if u.contains("/logos/") {
            ok(r#"{"success":true,"page":0,"total":0,"limit":8,"data":[]}"#)
        } else {
            answers(u)
        }
    });
    let plan = planner::plan(&[psn("P1", "Astro Bot")], now(), 200);
    let out = sgdb_run(&mut http, "KEY", &plan, now(), &mut limits(), None);
    let logo = out
        .writes
        .iter()
        .find(|w| {
            matches!(
                w,
                SgdbWrite::Art {
                    role: ArtRole::Logo,
                    ..
                }
            )
        })
        .unwrap();
    let SgdbWrite::Art {
        status,
        stored,
        next_try,
        ..
    } = logo
    else {
        unreachable!()
    };
    assert_eq!(*status, ArtStatus::None);
    assert!(stored.is_none());
    assert_eq!(next_try.as_deref(), Some("2027-01-14T21:00:00Z"));
}

fn five() -> Vec<SgdbGameIn> {
    (1..=5).map(|i| psn(&format!("P{i}"), &format!("Game {i}"))).collect()
}

#[test]
fn a_rejected_key_stops_the_run_and_asks_for_a_long_break() {
    let mut http = fake(|_| fail(401, r#"{"success":false,"errors":["Unauthorized"]}"#));
    let out = sgdb_run(
        &mut http,
        "BADKEY",
        &planner::plan(&five(), now(), 200),
        now(),
        &mut limits(),
        None,
    );
    assert_eq!(http.urls.len(), 1);
    assert_eq!(out.error.as_deref(), Some("steamgriddb key rejected"));
    assert_eq!(out.block_until.as_deref(), Some("2026-12-16T09:00:00Z"));
    assert!(out.writes.is_empty());
    let mut forbidden = fake(|_| fail(403, ""));
    let plan = planner::plan(&[psn("P1", "G")], now(), 200);
    let o = sgdb_run(&mut forbidden, "K", &plan, now(), &mut limits(), None);
    assert_eq!(o.error.as_deref(), Some("steamgriddb key rejected"));
}

#[test]
fn rate_limits_and_server_errors_back_off() {
    let mut limited = fake(|_| HttpResult::RateLimited {
        retry_after_seconds: Some(1200),
    });
    let o1 = sgdb_run(
        &mut limited,
        "K",
        &planner::plan(&five(), now(), 200),
        now(),
        &mut limits(),
        None,
    );
    assert_eq!(limited.urls.len(), 1);
    assert_eq!(o1.error.as_deref(), Some("steamgriddb rate limited (429)"));
    assert_eq!(o1.block_until.as_deref(), Some("2026-12-15T21:20:00Z"));
    let one = planner::plan(&[psn("P1", "G")], now(), 200);
    let mut short = fake(|_| HttpResult::RateLimited {
        retry_after_seconds: None,
    });
    let o = sgdb_run(&mut short, "K", &one, now(), &mut limits(), None);
    assert_eq!(
        o.block_until.as_deref(),
        Some("2026-12-15T21:15:00Z"),
        "short Retry-After still waits 15 minutes"
    );
    // 5xx: the first is recorded for that game with a backoff, the second in a row ends the run.
    let mut broken = fake(|_| fail(503, ""));
    let o2 = sgdb_run(
        &mut broken,
        "K",
        &planner::plan(&five(), now(), 200),
        now(),
        &mut limits(),
        None,
    );
    assert_eq!(broken.urls.len(), 2);
    assert_eq!(o2.error.as_deref(), Some("steamgriddb server error (HTTP 503)"));
    assert_eq!(o2.block_until, None);
    let m = matches(&o2.writes);
    assert_eq!(m.len(), 1);
    let SgdbWrite::Match {
        status,
        tries,
        next_try,
        ..
    } = m[0]
    else {
        unreachable!()
    };
    assert_eq!(
        (*status, *tries, next_try.as_deref()),
        (ArtStatus::Failed, 1, Some("2026-12-15T23:00:00Z"))
    );
    // A network error ends the run and records nothing.
    let mut net = fake(|_| HttpResult::NetworkError {
        what: "SocketTimeoutException".into(),
    });
    let o = sgdb_run(&mut net, "K", &one, now(), &mut limits(), None);
    assert_eq!(
        o.error.as_deref(),
        Some("steamgriddb network error (SocketTimeoutException)")
    );
    assert!(o.writes.is_empty());
    // A bad body is a failure of that item with a backoff, not a stop.
    let mut junk = fake(|_| ok("<html>"));
    let o3 = sgdb_run(&mut junk, "K", &one, now(), &mut limits(), None);
    assert_eq!(o3.error, None);
    assert!(matches!(
        matches(&o3.writes)[0],
        SgdbWrite::Match {
            status: ArtStatus::Failed,
            ..
        }
    ));
}

#[test]
fn the_run_stops_at_its_request_cap() {
    let mut http = fake(answers);
    let games: Vec<SgdbGameIn> = (1..=30)
        .map(|i| {
            named(
                &format!("P{i}"),
                &format!("Zzz {i}"),
                Some(&format!("2026-12-{:02}", 1 + i % 14)),
                "psn",
                None,
            )
        })
        .collect();
    let out = sgdb_run(
        &mut http,
        "K",
        &planner::plan(&games, now(), 200),
        now(),
        &mut limits_req(7),
        None,
    );
    assert_eq!(http.urls.len(), 7);
    assert!(out.notes.contains(&"budget reached".to_string()));
}

#[test]
fn the_key_never_reaches_the_errors() {
    let mut http = fake(|_| fail(401, "Bearer SECRETKEY"));
    let plan = planner::plan(&[psn("P1", "G")], now(), 200);
    let out = sgdb_run(&mut http, "SECRETKEY", &plan, now(), &mut limits(), None);
    assert!(!out.error.unwrap().contains("SECRETKEY") && out.notes.iter().all(|n| !n.contains("SECRETKEY")));
}

const OLD_THUMB: &str = "https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg";

fn stale(thumb: &str) -> HashMap<ArtRole, SgdbRoleRow> {
    let okr = || SgdbRoleRow::new(ArtStatus::Ok);
    HashMap::from([
        (
            ArtRole::Poster,
            SgdbRoleRow {
                status: ArtStatus::Ok,
                url: Some(thumb.into()),
                needs_full: true,
                ..SgdbRoleRow::new(ArtStatus::Ok)
            },
        ),
        (ArtRole::Logo, okr()),
        (ArtRole::Backdrop, okr()),
        (ArtRole::Icon, okr()),
        (ArtRole::Landscape, okr()),
    ])
}

fn backfill(thumb: &str, reply: impl FnMut(&str) -> HttpResult + 'static) -> Vec<SgdbWrite> {
    let g = SgdbGameIn {
        match_: Some(SgdbMatchRow {
            status: ArtStatus::Ok,
            sgdb_id: Some(17830),
            name: None,
            tries: 0,
            next_try: None,
            how: None,
        }),
        roles: stale(thumb),
        ..named("620", "Portal 2", Some("2026-12-14"), "steam", Some("620"))
    };
    let plan = planner::plan(&[g], now(), 200);
    assert_eq!(plan.len(), 1);
    sgdb_run(&mut fake(reply), "KEY", &plan, now(), &mut limits(), None).writes
}

#[test]
fn a_backfill_keeps_the_picture_and_only_adds_its_full_address() {
    assert_eq!(
        backfill(OLD_THUMB, answers),
        [SgdbWrite::Full {
            key: GameKey::new("steam", "620"),
            role: ArtRole::Poster,
            full: "https://cdn2.steamgriddb.com/grid/7668636048c4fbe8df8ffb388679e933.png".into(),
            at: "2026-12-15T21:00:00Z".into(),
        }]
    );
    let fresh = backfill("https://cdn2.steamgriddb.com/thumb/gone.jpg", answers);
    let SgdbWrite::Art {
        status,
        stored: Some(s),
        ..
    } = &fresh[0]
    else {
        panic!("{fresh:?}")
    };
    assert_eq!(*status, ArtStatus::Ok);
    assert_eq!(s.url, OLD_THUMB);
    assert!(
        s.full
            .as_deref()
            .unwrap()
            .starts_with("https://cdn2.steamgriddb.com/grid/")
    );
}

#[test]
fn a_backfill_never_drops_the_poster_in_use() {
    let settled = SgdbWrite::Full {
        key: GameKey::new("steam", "620"),
        role: ArtRole::Poster,
        full: String::new(),
        at: "2026-12-15T21:00:00Z".into(),
    };
    assert_eq!(
        backfill(OLD_THUMB, |_| not_found()),
        std::slice::from_ref(&settled),
        "a 404 settles it"
    );
    assert_eq!(
        backfill(OLD_THUMB, |_| ok(r#"{"success":true,"data":[]}"#)),
        [settled],
        "nothing suitable left: the poster stays"
    );
    assert!(
        backfill(OLD_THUMB, |_| fail(503, "")).is_empty(),
        "a server error writes nothing"
    );
}

#[test]
fn the_art_picker_sees_the_image_list_of_one_request() {
    let g = SgdbGameIn {
        match_: Some(SgdbMatchRow {
            status: ArtStatus::Ok,
            sgdb_id: Some(17830),
            name: None,
            tries: 0,
            next_try: None,
            how: None,
        }),
        ..named("620", "Portal 2", Some("2026-12-14"), "steam", Some("620"))
    };
    let task = playd_core::art::sgdb::SgdbTask::Fetch {
        game: g,
        role: ArtRole::Poster,
        backfill: false,
    };
    let mut seen = vec![];
    let mut on = |v: Vec<playd_core::art::image_choice::ImageChoice>| seen = v;
    let mut http = fake(answers);
    sgdb_run(&mut http, "K", &[task], now(), &mut limits_req(1), Some(&mut on));
    assert_eq!(http.urls.len(), 1);
    assert_eq!(seen.len(), 5);
    assert!(seen.iter().all(|c| c.game_id == 17830 && c.role == ArtRole::Poster));
}
