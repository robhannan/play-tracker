//! WP16 R5c: `IgdbTest`'s run cases over `igdb::client` (the token flow and the fetch loop): the token request and
//! its storage, the stored token's margin, one renewal on a 401, the stop rules, the batches, Discover's share of the
//! budget and the caps.
use playd_core::art::ArtStatus;
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::igdb::api;
use playd_core::igdb::client::{self, DiscoverAsk};
use playd_core::igdb::run::{
    IgdbCreds, IgdbGameIn, IgdbLimits, IgdbMatchRow, IgdbPlan, IgdbWrite, KEYS_REJECTED, planner,
};
use playd_core::model::GameKey;
use playd_core::sources::Secrets;
use playd_core::zone::Instant;
use serde_json::{Value, json};
use std::cell::Cell;
use std::collections::{BTreeMap, HashMap};
use std::rc::Rc;

fn now() -> Instant {
    Instant::parse("2026-12-16T12:00:00Z").unwrap()
}

fn res(n: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources/igdb")
        .join(n);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

#[derive(Default)]
struct MemSecrets(HashMap<String, String>);

impl Secrets for MemSecrets {
    fn get(&self, key: &str) -> Option<String> {
        self.0.get(key).cloned()
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.insert(key.into(), value.into());
    }
}

fn token_secrets() -> MemSecrets {
    stored("t", 9 * 86_400)
}

fn stored(token: &str, ends_in: i64) -> MemSecrets {
    MemSecrets(HashMap::from([
        ("igdb.token".to_string(), token.to_string()),
        ("igdb.token.expires".to_string(), (now().second + ends_in).to_string()),
    ]))
}

const SECRET: &str = "s3cr3t-value-xyz";

fn creds() -> IgdbCreds {
    IgdbCreds::new("client-abc".into(), SECRET.into())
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

type Api = Box<dyn FnMut(&str, &str, &HttpRequest) -> HttpResult>;

/// Answers by endpoint; every request is kept. `clock` moves by `tick` per request, for the time cap.
struct Net {
    token: Box<dyn FnMut(&HttpRequest) -> HttpResult>,
    api: Api,
    reqs: Vec<HttpRequest>,
    clock: Rc<Cell<i64>>,
    tick: i64,
}

impl Http for Net {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.reqs.push(req.clone());
        self.clock.set(self.clock.get() + self.tick);
        if req.url == api::TOKEN_URL {
            return (self.token)(req);
        }
        let ep = req
            .url
            .strip_prefix(&format!("{}/", api::BASE))
            .unwrap_or(&req.url)
            .to_string();
        let body = String::from_utf8_lossy(req.body.as_deref().unwrap_or_default()).to_string();
        (self.api)(&ep, &body, req)
    }
}

impl Net {
    fn new(
        token: impl FnMut(&HttpRequest) -> HttpResult + 'static,
        api: impl FnMut(&str, &str, &HttpRequest) -> HttpResult + 'static,
    ) -> Net {
        Net {
            token: Box::new(token),
            api: Box::new(api),
            reqs: vec![],
            clock: Rc::new(Cell::new(0)),
            tick: 0,
        }
    }
    fn api(&self, endpoint: &str) -> Vec<&HttpRequest> {
        self.reqs.iter().filter(|r| r.url == api::endpoint(endpoint)).collect()
    }
    fn bodies(&self, endpoint: &str) -> Vec<String> {
        self.api(endpoint)
            .iter()
            .map(|r| String::from_utf8_lossy(r.body.as_deref().unwrap()).to_string())
            .collect()
    }
}

fn header<'a>(r: &'a HttpRequest, name: &str) -> Option<&'a str> {
    r.headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
}

/// The fixture rows whose `field` is among the ids the query asked for (`where id = (1,2)`), as the real API answers.
fn only(text: &str, body: &str, field: &str, fill: bool) -> String {
    let inside = body
        .split_once("where ")
        .map(|(_, r)| r)
        .and_then(|r| r.split_once('('))
        .map(|(_, r)| r.split(')').next().unwrap_or(""))
        .unwrap_or("");
    let ids: Vec<i64> = inside.split(',').filter_map(|s| s.trim().parse().ok()).collect();
    let all: Vec<Value> = serde_json::from_str(text).unwrap();
    let mut out: Vec<Value> = all
        .iter()
        .filter(|o| ids.contains(&o[field].as_i64().unwrap_or(0)))
        .cloned()
        .collect();
    if fill {
        for id in &ids {
            if !all.iter().any(|o| o[field].as_i64() == Some(*id)) {
                out.push(json!({"id": id, "name": format!("Game {id}")}));
            }
        }
    }
    Value::Array(out).to_string()
}

/// The default routes: the real shapes of the trimmed fixtures.
fn net_with(search: impl Fn(&str) -> String + 'static, fill: bool) -> Net {
    Net::new(
        |_| ok(&res("token.json")),
        move |ep, body, _| match ep {
            "external_games" if body.contains("external_game_source = 1 ") => ok(&res("ext_steam.json")),
            "external_games" if body.contains("external_game_source = 36") => ok(&res("ext_psn.json")),
            "external_games" => ok(&res("ext_x360.json")),
            "games" if body.starts_with("search ") => ok(&search(body)),
            "games" if body.starts_with("fields name; where slug") => ok(&res("slug.json")),
            "games" => ok(&only(&res("games.json"), body, "id", fill)),
            "game_time_to_beats" => ok(&only(&res("ttb.json"), body, "game_id", false)),
            _ => fail(404, ""),
        },
    )
}

fn net() -> Net {
    net_with(|_| "[]".into(), false)
}

fn game(id: &str, name: &str, steam: Option<&str>, last: Option<&str>, m: Option<IgdbMatchRow>) -> IgdbGameIn {
    IgdbGameIn {
        key: GameKey::new("steam", id),
        name: name.into(),
        steam_app_id: steam.map(str::to_string),
        psn_concept_id: None,
        xbox_title_id: None,
        platforms: vec![],
        last_played: last.map(str::to_string),
        match_: m,
        meta_fetched_at: None,
        year: None,
    }
}

fn matched(id: i64) -> IgdbMatchRow {
    IgdbMatchRow {
        status: ArtStatus::Ok,
        igdb_id: Some(id),
        name: Some("N".into()),
        tries: 0,
        next_try: None,
        how: Some("exact".into()),
    }
}

fn plan(games: &[IgdbGameIn]) -> IgdbPlan {
    planner::plan(games, now(), &[], &[])
}

fn steam_plan() -> IgdbPlan {
    plan(&[game("a", "Portal 2", Some("620"), Some("2026-12-15"), None)])
}

fn limits() -> IgdbLimits {
    IgdbLimits::new(30, 300_000, 20_000, Box::new(|| 0))
}

fn run(
    http: &mut Net,
    secrets: &mut MemSecrets,
    p: &IgdbPlan,
    l: &mut IgdbLimits,
) -> playd_core::igdb::run::IgdbOutcome {
    client::run_plain(http, secrets, &creds(), p, now(), l)
}

type MatchView = (ArtStatus, Option<i64>, String, Option<String>, Option<String>);

fn match_writes(w: &[IgdbWrite]) -> HashMap<String, MatchView> {
    w.iter()
        .filter_map(|w| match w {
            IgdbWrite::Match {
                key,
                status,
                igdb_id,
                how,
                next_try,
                name,
                ..
            } => Some((
                key.source_game_id.clone(),
                (*status, *igdb_id, how.clone(), next_try.clone(), name.clone()),
            )),
            _ => None,
        })
        .collect()
}

#[test]
fn opening_a_saved_game_fetches_only_its_metadata_and_time_to_beat() {
    let mut http = net();
    let p = planner::plan(&[], now(), &[(72, None)], &[]);
    let out = run(
        &mut http,
        &mut token_secrets(),
        &p,
        &mut IgdbLimits::new(4, 300_000, 8_000, Box::new(|| 0)),
    );
    assert_eq!(out.writes.len(), 1);
    let IgdbWrite::Meta { igdb_id, json, .. } = &out.writes[0] else {
        panic!()
    };
    assert_eq!(*igdb_id, 72);
    let info = playd_core::igdb::meta::parse(Some(json)).unwrap();
    assert!(info.summary.as_deref().is_some_and(|s| !s.trim().is_empty()));
    assert!(info.ttb.is_some());
    assert_eq!(http.bodies("games"), [api::games(&[72])]);
    assert_eq!(http.bodies("game_time_to_beats"), [api::time_to_beat(&[72])]);
}

#[test]
fn without_a_stored_token_one_is_requested_and_kept_with_its_expiry() {
    let mut secrets = MemSecrets::default();
    let mut http = net();
    let out = run(&mut http, &mut secrets, &steam_plan(), &mut limits());
    let t = &http.reqs[0];
    assert_eq!((t.url.as_str(), t.method.as_str()), (api::TOKEN_URL, "POST"));
    let body = String::from_utf8_lossy(t.body.as_deref().unwrap()).to_string();
    assert!(
        body.contains("client_id=client-abc")
            && body.contains(&format!("client_secret={SECRET}"))
            && body.contains("grant_type=client_credentials")
    );
    assert!(!t.url.contains(SECRET) && t.headers.iter().all(|(_, v)| !v.contains(SECRET)));
    assert_eq!(secrets.get("igdb.token").as_deref(), Some("test-token-not-real"));
    assert_eq!(
        secrets.get("igdb.token.expires"),
        Some((now().second + 5_432_435).to_string())
    );
    for r in http.api("external_games").into_iter().chain(http.api("games")) {
        assert_eq!(header(r, "Authorization"), Some("Bearer test-token-not-real"));
        assert_eq!(header(r, "Client-ID"), Some("client-abc"));
        assert_eq!((r.method.as_str(), r.min_spacing_ms), ("POST", 300));
        let b = String::from_utf8_lossy(r.body.as_deref().unwrap()).to_string();
        assert!(!r.url.contains("test-token") && !b.contains("test-token") && !b.contains(SECRET));
    }
    assert_eq!(out.error, None);
    let printable = format!("{:?} {:?} {:?}", out.notes, out.error, creds());
    assert!(!printable.contains(SECRET) && !printable.contains("test-token"));
}

#[test]
fn a_stored_token_is_used_until_a_day_before_it_ends() {
    let mut secrets = stored("stored-token", 3 * 86_400);
    let mut http = net();
    run(&mut http, &mut secrets, &steam_plan(), &mut limits());
    assert!(http.reqs.iter().all(|r| r.url != api::TOKEN_URL), "no token request");
    assert_eq!(header(&http.reqs[0], "Authorization"), Some("Bearer stored-token"));
    // ends in 12 hours: renewed before the first query
    let mut soon = stored("stored-token", 12 * 3600);
    let mut http2 = net();
    run(&mut http2, &mut soon, &steam_plan(), &mut limits());
    assert_eq!(http2.reqs[0].url, api::TOKEN_URL);
    assert_eq!(
        header(&http2.reqs[1], "Authorization"),
        Some("Bearer test-token-not-real")
    );
}

#[test]
fn a_401_renews_the_token_once_and_retries() {
    let mut secrets = stored("stale", 30 * 86_400);
    let first = Rc::new(Cell::new(true));
    let f = first.clone();
    let mut http = Net::new(
        |_| ok(&res("token.json")),
        move |ep, _, req| {
            if header(req, "Authorization") == Some("Bearer stale") {
                f.set(false);
                fail(401, r#"{"message":"Authorization Failure"}"#)
            } else if ep == "external_games" {
                ok(&res("ext_steam.json"))
            } else if ep == "game_time_to_beats" {
                ok(&res("ttb.json"))
            } else {
                ok(&res("games.json"))
            }
        },
    );
    let out = run(&mut http, &mut secrets, &steam_plan(), &mut limits());
    assert!(!first.get());
    assert_eq!(out.error, None);
    assert_eq!(secrets.get("igdb.token").as_deref(), Some("test-token-not-real"));
    assert_eq!(http.reqs.iter().filter(|r| r.url == api::TOKEN_URL).count(), 1);
    assert!(match_writes(&out.writes).values().any(|m| m.0 == ArtStatus::Ok));
}

#[test]
fn a_second_401_or_a_refused_token_request_stops_with_a_12_hour_break() {
    let mut always = Net::new(|_| ok(&res("token.json")), |_, _, _| fail(401, "{}"));
    let a = run(&mut always, &mut MemSecrets::default(), &steam_plan(), &mut limits());
    assert_eq!(a.error.as_deref(), Some(KEYS_REJECTED));
    assert_eq!(a.block_until.as_deref(), Some("2026-12-17T00:00:00Z"));
    assert!(a.writes.is_empty());
    assert_eq!(always.reqs.iter().filter(|r| r.url == api::TOKEN_URL).count(), 1);
    for status in [400, 403] {
        let mut refused = net();
        refused.token =
            Box::new(move |_| fail(status, &format!(r#"{{"status":{status},"message":"invalid client"}}"#)));
        let r = run(&mut refused, &mut MemSecrets::default(), &steam_plan(), &mut limits());
        assert_eq!(r.error.as_deref(), Some(KEYS_REJECTED));
        assert_eq!(r.block_until.as_deref(), Some("2026-12-17T00:00:00Z"));
        assert_eq!(refused.reqs.len(), 1, "no query was sent");
        assert!(!format!("{:?}{:?}", r.error, r.notes).contains(SECRET));
    }
}

#[test]
fn a_rate_limit_and_repeated_server_errors_stop_the_run() {
    let mut limited = Net::new(
        |_| ok(""),
        |_, _, _| HttpResult::RateLimited {
            retry_after_seconds: Some(3600),
        },
    );
    let a = run(&mut limited, &mut token_secrets(), &steam_plan(), &mut limits());
    assert_eq!(a.block_until.as_deref(), Some("2026-12-16T13:00:00Z"));
    assert!(a.error.unwrap().contains("429"));
    assert_eq!(limited.reqs.len(), 1);
    let mut no_header = Net::new(
        |_| ok(""),
        |_, _, _| HttpResult::RateLimited {
            retry_after_seconds: None,
        },
    );
    let b = run(&mut no_header, &mut token_secrets(), &steam_plan(), &mut limits());
    assert_eq!(b.block_until.as_deref(), Some("2026-12-16T12:15:00Z"));
    let mut down = Net::new(|_| ok(""), |_, _, _| fail(503, ""));
    let two = plan(&[
        game("a", "a", Some("1"), None, None),
        game("b", "b", Some("2"), None, None),
    ]);
    let c = run(&mut down, &mut token_secrets(), &two, &mut limits());
    assert!(c.error.unwrap().contains("server error"));
    assert_eq!(c.block_until, None);
    assert!(c.writes.is_empty());
    let mut offline = Net::new(
        |_| ok(""),
        |_, _, _| HttpResult::NetworkError {
            what: "UnknownHostException".into(),
        },
    );
    let d = run(&mut offline, &mut token_secrets(), &steam_plan(), &mut limits());
    assert!(d.error.unwrap().contains("network"));
    assert!(d.writes.is_empty());
}

#[test]
fn steam_app_ids_are_resolved_in_one_batch_query() {
    let mut http = net();
    let p = plan(&[
        game("620", "Portal 2", Some("620"), Some("2026-12-15"), None),
        game(
            "72850",
            "The Elder Scrolls V: Skyrim",
            Some("72850"),
            Some("2026-12-14"),
            None,
        ),
        game(
            "2828500",
            "Jackbox Megapicker",
            Some("2828500"),
            Some("2026-12-13"),
            None,
        ),
    ]);
    let out = run(&mut http, &mut token_secrets(), &p, &mut limits());
    assert_eq!(
        http.bodies("external_games"),
        [r#"fields uid,game.name; where external_game_source = 1 & uid = ("620","72850","2828500"); limit 500;"#]
    );
    let m = match_writes(&out.writes);
    assert_eq!(
        (m["620"].1, m["620"].2.as_str(), m["620"].0),
        (Some(72), "steam", ArtStatus::Ok)
    );
    assert_eq!(m["72850"].1, Some(472));
    assert_eq!(
        http.bodies("games")
            .iter()
            .filter(|b| b.starts_with("search \"Jackbox Megapicker\""))
            .count(),
        1
    );
    assert_eq!(
        (m["2828500"].0, m["2828500"].3.as_deref()),
        (ArtStatus::None, Some("2027-01-15T12:00:00Z"))
    );
    assert!(
        http.bodies("games")
            .iter()
            .any(|b| b.ends_with("where id = (72,472); limit 2;"))
    );
    let metas: HashMap<i64, &String> = out
        .writes
        .iter()
        .filter_map(|w| match w {
            IgdbWrite::Meta { igdb_id, json, .. } => Some((*igdb_id, json)),
            _ => None,
        })
        .collect();
    assert_eq!(metas.len(), 2);
    assert_eq!(metas[&472], "{}");
}

#[test]
fn details_come_in_batches_of_twenty_five_with_one_time_to_beat_request_each() {
    let due: Vec<IgdbGameIn> = (1..=60)
        .map(|i| {
            game(
                &format!("d{i}"),
                &format!("G{i}"),
                None,
                Some(&format!("2026-11-{:02}", 1 + i % 28)),
                Some(matched(1000 + i)),
            )
        })
        .collect();
    let mut http = net_with(|_| "[]".into(), true);
    let out = run(
        &mut http,
        &mut token_secrets(),
        &plan(&due),
        &mut IgdbLimits::new(4, 300_000, 20_000, Box::new(|| 0)),
    );
    assert_eq!(http.reqs.len(), 4);
    let sizes: Vec<usize> = http
        .bodies("games")
        .iter()
        .map(|b| {
            b.split_once("where id = (")
                .unwrap()
                .1
                .split(')')
                .next()
                .unwrap()
                .split(',')
                .count()
        })
        .collect();
    assert_eq!(sizes, [25, 25]);
    assert_eq!(http.api("game_time_to_beats").len(), 2);
    let ids: std::collections::HashSet<i64> = out
        .writes
        .iter()
        .filter_map(|w| match w {
            IgdbWrite::Meta { igdb_id, .. } => Some(*igdb_id),
            _ => None,
        })
        .collect();
    assert_eq!(ids.len(), 50);
    assert!(out.notes.contains(&"budget reached".to_string()));
    let mut http3 = net_with(|_| "[]".into(), true);
    run(
        &mut http3,
        &mut token_secrets(),
        &plan(&due),
        &mut IgdbLimits::new(3, 300_000, 20_000, Box::new(|| 0)),
    );
    assert_eq!(http3.reqs.len(), 2, "a batch needs room for both of its requests");
}

#[test]
fn discover_shares_the_library_budget_and_rate_limit_even_on_an_empty_plan() {
    let mut net = Net::new(
        |_| panic!("stored token"),
        |_, _, _| HttpResult::RateLimited {
            retry_after_seconds: Some(1200),
        },
    );
    let go = |net: &mut Net, l: IgdbLimits| {
        let mut l = l;
        let mut step = |ask: &mut DiscoverAsk| -> Result<(), String> {
            ask.ask("popularity_primitives", "fields game_id;");
            Ok(())
        };
        client::run(
            net,
            &mut token_secrets(),
            &creds(),
            &plan(&[]),
            now(),
            &mut l,
            25,
            Some(&mut step),
        )
    };
    let z = || Box::new(|| 0i64) as Box<dyn Fn() -> i64>;
    assert_eq!(go(&mut net, IgdbLimits::new(30, 80_000, 20_000, z())).requests, 0);
    assert_eq!(go(&mut net, IgdbLimits::new(30, 300_000, 0, z())).requests, 0);
    assert_eq!(go(&mut net, IgdbLimits::new(2, 300_000, 20_000, z())).requests, 0);
    assert_eq!(
        go(&mut net, IgdbLimits::new(30, 300_000, 20_000, z()))
            .block_until
            .as_deref(),
        Some("2026-12-16T12:20:00Z")
    );
    assert_eq!(net.reqs.len(), 1);
}

#[test]
fn the_run_stops_at_its_request_byte_and_time_caps() {
    let searchers: Vec<IgdbGameIn> = (1..=50)
        .map(|i| {
            game(
                &format!("q{i}"),
                &format!("Quest {i}"),
                None,
                Some(&format!("2026-12-{:02}", 1 + i % 28)),
                None,
            )
        })
        .collect();
    let p = plan(&searchers);
    let mut a = net();
    let oa = run(
        &mut a,
        &mut token_secrets(),
        &p,
        &mut IgdbLimits::new(30, 300_000, 20_000, Box::new(|| 0)),
    );
    assert_eq!(a.reqs.len(), 30);
    assert!(oa.requests == 30 && oa.notes.contains(&"budget reached".to_string()));
    let mut b = net_with(|_| format!("[{}]", " ".repeat(40_000)), false);
    let ob = run(
        &mut b,
        &mut token_secrets(),
        &p,
        &mut IgdbLimits::new(30, 100_000, 20_000, Box::new(|| 0)),
    );
    assert!(
        (3..=4).contains(&b.reqs.len()),
        "stops once the byte cap is passed: {}",
        b.reqs.len()
    );
    assert!(ob.bytes >= 100_000);
    let mut t = net();
    t.tick = 4_000;
    let clock = t.clock.clone();
    let ot = run(
        &mut t,
        &mut token_secrets(),
        &p,
        &mut IgdbLimits::new(30, 300_000, 10_000, Box::new(move || clock.get())),
    );
    assert_eq!(t.reqs.len(), 3, "time cap of 10 s at 4 s a request");
    assert_eq!(ot.requests, 3);
    assert_eq!(IgdbLimits::bytes_for(0, 950_000, 300_000), 300_000);
    assert_eq!(IgdbLimits::bytes_for(800_000, 950_000, 300_000), 150_000);
    assert_eq!(IgdbLimits::bytes_for(2_000_000, 950_000, 300_000), 0);
    assert_eq!(IgdbLimits::bytes_for(-5, 950_000, 300_000), 300_000);
}

#[test]
fn searches_and_details_share_the_run_so_neither_starves() {
    let matched_games: Vec<IgdbGameIn> = (1..=80)
        .map(|i| {
            game(
                &format!("m{i}"),
                &format!("M{i}"),
                None,
                Some(&format!("2026-11-{:02}", 1 + i % 28)),
                Some(matched(2000 + i)),
            )
        })
        .collect();
    let unmatched: Vec<IgdbGameIn> = (1..=40)
        .map(|i| {
            game(
                &format!("u{i}"),
                &format!("U{i}"),
                None,
                Some(&format!("2026-12-{:02}", 1 + i % 28)),
                None,
            )
        })
        .collect();
    let all: Vec<IgdbGameIn> = matched_games.into_iter().chain(unmatched).collect();
    let mut http = net_with(|_| "[]".into(), true);
    let out = run(&mut http, &mut token_secrets(), &plan(&all), &mut limits());
    assert_eq!(http.reqs.len(), 30);
    let games = http.bodies("games");
    assert_eq!(games.iter().filter(|b| b.starts_with("fields name,summary")).count(), 3);
    assert_eq!(games.iter().filter(|b| b.starts_with("search ")).count(), 24);
    assert!(out.writes.iter().any(|w| matches!(w, IgdbWrite::Meta { .. })));
    assert!(out.writes.iter().any(|w| matches!(w, IgdbWrite::Match { .. })));
}

#[test]
fn the_report_ask_uses_the_stored_token_and_reports_a_pause() {
    let mut http = net();
    let mut secrets = token_secrets();
    let r = client::ask(
        &mut http,
        &mut secrets,
        &creds(),
        now(),
        "games",
        &api::search("Portal 2", true, false),
        Box::new(|| 0),
        |s| Some(s.to_string()),
    );
    assert_eq!(r.games.as_deref(), Some("[]"));
    assert_eq!(r.block_until, None);
    let mut limited = Net::new(
        |_| ok(""),
        |_, _, _| HttpResult::RateLimited {
            retry_after_seconds: Some(90),
        },
    );
    let r = client::ask(
        &mut limited,
        &mut token_secrets(),
        &creds(),
        now(),
        "games",
        "x",
        Box::new(|| 0),
        |s| Some(s.to_string()),
    );
    assert_eq!(
        (r.games, r.block_until.as_deref()),
        (None, Some("2026-12-16T12:15:00Z"))
    );
}
