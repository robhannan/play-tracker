//! WP16 R5b: the Steam, PSN, Nintendo and Xbox sources with a scripted client and a fake clock. Ports `SteamParseTest`'s
//! two source tests and `XboxParseTest`'s three (Kotlin names in snake case), plus the spacing, cancellation and run
//! rules the differential in `rust/golden/host/run.py` exercises on both sides.
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::json::OrgJson;
use playd_core::refresh::Console;
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::zone::{Instant, Zone};
use playd_db::Db;
use playd_golden::read_fixture;
use playd_host::collect::{self, CollectError, RemoteSource, SourceContext};
use playd_host::http_client::Cancel;
use playd_host::sources::{NintendoSource, Pace, PsnSource, SteamSource, XboxSource, xbox};
use playd_host::{Catalogue, Host, SecretStore, server_host};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

type Collected = Result<playd_core::sources::Diff, CollectError>;

struct Fake {
    db: Db,
    now: Mutex<Instant>,
    secrets: Mutex<BTreeMap<String, String>>,
}

impl SecretStore for Fake {
    fn get(&self, key: &str) -> Option<String> {
        self.secrets.lock().unwrap().get(key).cloned()
    }
    fn put(&self, key: &str, value: &str) {
        self.secrets.lock().unwrap().insert(key.into(), value.into());
    }
    fn remove(&self, key: &str) {
        self.secrets.lock().unwrap().remove(key);
    }
}

impl Host for Fake {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        *self.now.lock().unwrap()
    }
    fn zone(&self) -> Zone {
        Zone::london()
    }
    fn receiver_token(&self) -> String {
        String::new()
    }
    fn phone_token(&self) -> String {
        String::new()
    }
    fn sign_in_by_code(&self) -> bool {
        true
    }
    fn expected_sources(&self) -> Vec<String> {
        vec![]
    }
    fn setup_shown(&self) -> SetupShown {
        SetupShown::new()
    }
    fn server_status(&self) -> Option<ServerStatus> {
        None
    }
    fn request_derive(&self) {}
    fn secrets(&self) -> &dyn SecretStore {
        self
    }
    fn book_soon(&self, _: &str) {}
    fn book_refresh(&self, _: Console) -> Option<Instant> {
        None
    }
    fn http(&self) -> Box<dyn Http + '_> {
        unreachable!("the sources get their client from the context")
    }
    fn set_zone(&self, _: Zone) {}
    fn new_id(&self) -> String {
        unreachable!()
    }
    fn catalogue(&self) -> &dyn Catalogue {
        &server_host::Unavailable
    }
}

fn t0() -> Instant {
    Instant::parse("2026-12-15T10:00:00Z").unwrap()
}

fn host(name: &str, secrets: &[(&str, &str)]) -> Arc<Fake> {
    static N: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let n = N.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    let dir = std::env::temp_dir().join(format!("playd-r5b-{name}-{}-{n}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    Arc::new(Fake {
        db: Db::open(dir.join("play.db")).unwrap(),
        now: Mutex::new(t0()),
        secrets: Mutex::new(secrets.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()),
    })
}

/// The answers in turn (a 404 past the end), and every request seen.
#[derive(Clone, Default)]
struct Script {
    answers: Arc<Mutex<Vec<HttpResult>>>,
    seen: Arc<Mutex<Vec<HttpRequest>>>,
    /// Milliseconds each answer takes on the fake clock.
    clock: Arc<Mutex<i64>>,
    latency: i64,
}

impl Script {
    fn new(answers: Vec<HttpResult>) -> Script {
        Script {
            answers: Arc::new(Mutex::new(answers.into_iter().rev().collect())),
            latency: 250,
            ..Default::default()
        }
    }
    fn urls(&self) -> Vec<String> {
        self.seen.lock().unwrap().iter().map(|r| r.url.clone()).collect()
    }
}

impl Http for Script {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.seen.lock().unwrap().push(req.clone());
        *self.clock.lock().unwrap() += self.latency;
        self.answers
            .lock()
            .unwrap()
            .pop()
            .unwrap_or_else(|| HttpResult::failure(404, ""))
    }
}

/// A pace on the script's clock that records the sleeps asked for.
fn pace(s: &Script, sleeps: &Arc<Mutex<Vec<i64>>>) -> Pace {
    let (c1, c2, sl) = (s.clock.clone(), s.clock.clone(), sleeps.clone());
    Pace {
        now_ms: Arc::new(move || *c1.lock().unwrap()),
        sleep: Arc::new(move |ms, _: &Cancel| {
            sl.lock().unwrap().push(ms);
            *c2.lock().unwrap() += ms;
            true
        }),
    }
}

fn ctx(h: &Arc<Fake>, s: &Script) -> SourceContext {
    let clock_host = h.clone();
    SourceContext::new(
        Box::new(s.clone()),
        h.clone(),
        Arc::new(move || clock_host.now()),
        Cancel::default(),
    )
}

fn ok(body: impl Into<String>) -> HttpResult {
    HttpResult::ok(body)
}

fn fixture(rel: &str) -> String {
    read_fixture(rel)
}

fn msg(r: Collected) -> String {
    match r {
        Ok(_) => "no error".into(),
        Err(CollectError::Source(m)) => m,
        Err(CollectError::Unexpected(c)) => format!("unexpected {c}"),
    }
}

mod steam_parse_test {
    use super::*;

    #[test]
    fn source_fetches_owned_first_then_recent_until_a_day_has_passed() {
        let h = host("steam-days", &[("steam.apikey", "KEY")]);
        let s = Script::new(vec![
            ok(fixture("steam/owned.json")),
            ok(fixture("steam/recent.json")),
            ok(fixture("steam/owned.json")),
        ]);
        let mut c = ctx(&h, &s);
        let mut src = SteamSource {
            steam_id: "7656".into(),
        };
        let (o1, s1) = src.collect(&mut c, None).unwrap();
        let urls = s.urls();
        assert_eq!(o1.len(), 6);
        assert!(urls[0].contains("GetOwnedGames") && urls[0].contains("include_played_free_games=1"));
        *h.now.lock().unwrap() = Instant::parse("2026-12-15T11:00:00Z").unwrap();
        let (o2, s2) = src.collect(&mut c, Some(s1.clone())).unwrap();
        assert!(s.urls()[1].contains("GetRecentlyPlayedGames"));
        assert_eq!(o2.len(), 2);
        assert_eq!(s1.opt_string_or("owned_at", ""), s2.opt_string_or("owned_at", ""));
        let day = Instant::parse("2026-12-16T10:00:00Z").unwrap();
        *h.now.lock().unwrap() = day;
        let (_, s3) = src.collect(&mut c, Some(s2)).unwrap();
        assert!(s.urls()[2].contains("GetOwnedGames"));
        assert_eq!(s3.opt_string_or("owned_at", ""), day.iso());
        // One request each, never spaced (the official API), with the key URL-encoded in the query only.
        assert!(
            s.seen
                .lock()
                .unwrap()
                .iter()
                .all(|r| r.headers.is_empty() && r.min_spacing_ms == 0)
        );
    }

    #[test]
    fn source_errors_are_safe_and_write_nothing() {
        let run = |key: Option<&str>, id: &str, r: HttpResult| {
            let secrets: Vec<(&str, &str)> = key.map(|k| ("steam.apikey", k)).into_iter().collect();
            let h = host("steam-errors", &secrets);
            let s = Script::new(vec![r]);
            msg(SteamSource { steam_id: id.into() }.collect(&mut ctx(&h, &s), None))
        };
        assert_eq!(
            run(None, "7656", ok(fixture("steam/owned.json"))),
            "steam.apikey not set"
        );
        assert!(run(Some("K"), "", ok(fixture("steam/owned.json"))).starts_with("steam id not set"));
        assert_eq!(
            run(Some("SECRETKEY"), "7656", HttpResult::failure(403, "SECRETKEY")),
            "steam HTTP 403 (key rejected?)"
        );
        assert_eq!(
            run(
                Some("K"),
                "7656",
                HttpResult::NetworkError {
                    what: "UnknownHostException".into()
                }
            ),
            "steam network error (UnknownHostException)"
        );
        assert!(run(Some("K"), "7656", ok(r#"{"response":{}}"#)).contains("no games"));
        // Rust only: the parser's JSONException is the run's class name, as Kotlin's catch-all records it.
        assert_eq!(
            run(Some("K"), "7656", ok(r#"{"response":{"games":[{"appid":"x"}]}}"#)),
            "unexpected JSONException"
        );
    }
}

mod xbox_parse_test {
    use super::*;

    fn xok(body: String, remaining: i32) -> HttpResult {
        HttpResult::Ok {
            status: 200,
            body,
            headers: [("x-ratelimit-remaining".to_string(), remaining.to_string())].into(),
            set_cookies: vec![],
        }
    }

    fn res(n: &str) -> String {
        fixture(&format!("xbox/{n}"))
    }

    fn run(s: &Script, key: Option<&str>) -> (Collected, Vec<i64>) {
        let secrets: Vec<(&str, &str)> = key.map(|k| (xbox::KEY, k)).into_iter().collect();
        let h = host("xbox", &secrets);
        let sleeps = Arc::new(Mutex::new(vec![]));
        let r = XboxSource::new(pace(s, &sleeps)).collect(&mut ctx(&h, s), None);
        let sleeps = sleeps.lock().unwrap().clone();
        (r, sleeps)
    }

    #[test]
    fn source_fetches_history_then_stats_and_sends_key_header() {
        let s = Script::new(vec![
            xok(res("titlehistory.json"), 100),
            xok(res("stats.json"), 100),
            xok(res("stats-none.json"), 100),
            xok(res("stats.json"), 100),
            xok(res("stats.json"), 100),
        ]);
        let (r, sleeps) = run(&s, Some("K"));
        let (obs, st) = r.unwrap();
        let urls = s.urls();
        assert_eq!(urls.len(), 5);
        assert!(urls[0].ends_with("/player/titleHistory"));
        assert!(urls[1].ends_with("/achievements/stats/1000000001"));
        let seen = s.seen.lock().unwrap();
        assert!(seen.iter().all(|r| r.header("X-Authorization") == Some("K")));
        assert_eq!(obs.len(), 4);
        assert_eq!(st.opt_object("t").unwrap().len(), 4);
        // Rust only: the timeouts, and the 1.1 s gap asked for before each stats call (counted from the previous answer, as
        // Kotlin stamps `lastRequestAt` after the response).
        assert_eq!(seen[0].timeout_ms, Some(xbox::HISTORY_TIMEOUT_MS));
        assert!(
            seen[1..]
                .iter()
                .all(|r| r.timeout_ms == Some(xbox::TIMEOUT_MS) && r.min_spacing_ms == 0)
        );
        assert_eq!(sleeps, vec![1100; 4]);
    }

    #[test]
    fn source_stops_on_low_rate_budget_and_429_and_keeps_what_it_has() {
        let low = Script::new(vec![xok(res("titlehistory.json"), 15)]);
        let (r, _) = run(&low, Some("K"));
        let (o1, s1) = r.unwrap();
        assert_eq!(low.urls().len(), 1);
        assert!(o1.is_empty());
        assert_eq!(s1.opt_object("t").unwrap().len(), 0);
        let limited = Script::new(vec![
            xok(res("titlehistory.json"), 100),
            xok(res("stats.json"), 100),
            HttpResult::RateLimited {
                retry_after_seconds: Some(1800),
            },
        ]);
        let (r, _) = run(&limited, Some("K"));
        let (o2, s2) = r.unwrap();
        assert_eq!(limited.urls().len(), 3);
        assert_eq!(o2.len(), 1);
        assert_eq!(s2.opt_object("t").unwrap().len(), 1);
    }

    #[test]
    fn source_errors_are_safe() {
        let m = |answers: Vec<HttpResult>, key: Option<&str>| msg(run(&Script::new(answers), key).0);
        assert_eq!(m(vec![ok("{}")], None), "xbox.openxbl not set");
        assert_eq!(
            m(vec![HttpResult::failure(401, "SECRETKEY")], Some("SECRETKEY")),
            xbox::REJECTED
        );
        assert_eq!(
            m(
                vec![HttpResult::RateLimited {
                    retry_after_seconds: Some(5)
                }],
                Some("K")
            ),
            "xbox rate limited (429)"
        );
        assert_eq!(
            m(vec![ok(r#"{"x":1}"#)], Some("K")),
            "xbox title history response not understood"
        );
    }

    /// Rust only: slow answers stop the stats calls once 12 s of the fake clock have passed.
    #[test]
    fn source_stops_at_the_time_budget() {
        let mut s = Script::new(vec![
            xok(res("titlehistory.json"), 100),
            xok(res("stats.json"), 100),
            xok(res("stats.json"), 100),
            xok(res("stats.json"), 100),
        ]);
        s.latency = 5_000;
        let (r, sleeps) = run(&s, Some("K"));
        let (obs, _) = r.unwrap();
        // History answered at 5 s; stats at 6.1 to 11.1 s and 12.2 to 17.2 s; then 17.2 s is past the 12 s budget.
        assert_eq!(s.urls().len(), 3);
        assert_eq!(obs.len(), 2);
        assert_eq!(sleeps, vec![1100, 1100]);
    }
}

/// Rust only: PSN's and Nintendo's 1.1 s gaps, and a cancelled sleep sends nothing more.
mod spacing {
    use super::*;

    fn psn_tokens() -> String {
        r#"{"access_token":"FIXTURE-ACCESS","refresh_token":"FIXTURE-REFRESH-2","expires_in":3600,"refresh_token_expires_in":60}"#.into()
    }

    #[test]
    fn psn_spaces_its_requests_and_rotates_the_refresh_token() {
        let h = host("psn-gap", &[("psn.refresh", "FIXTURE-REFRESH-1")]);
        let s = Script::new(vec![ok(psn_tokens()), ok(fixture("psn/titles.json"))]);
        let sleeps = Arc::new(Mutex::new(vec![]));
        let mut c = ctx(&h, &s);
        let (obs, st) = PsnSource::new(pace(&s, &sleeps)).collect(&mut c, None).unwrap();
        assert_eq!(*sleeps.lock().unwrap(), vec![1100]);
        assert_eq!(obs.len(), 3);
        assert_eq!(st.opt_string_or("refresh_exp", ""), "2026-12-15T10:01:00Z");
        assert_eq!(h.get("psn.refresh").as_deref(), Some("FIXTURE-REFRESH-2"));
        let handoff = c.ach.psn.take().unwrap();
        assert_eq!((handoff.titles.len(), handoff.now), (6, t0()));
        let seen = s.seen.lock().unwrap();
        assert_eq!(seen[0].method, "POST");
        assert!(seen.iter().all(|r| r.min_spacing_ms == 0));
    }

    #[test]
    fn nintendo_spaces_its_requests() {
        let h = host("nintendo-gap", &[("nintendo.session", "FIXTURE-SESSION")]);
        let devices = r#"{"ownedDevices":[{"device":{"id":"D1","platformGeneration":"P01"}}]}"#;
        let s = Script::new(vec![
            ok(r#"{"id_token":"T"}"#),
            ok(devices),
            ok(fixture("nintendo/daily.json")),
        ]);
        let sleeps = Arc::new(Mutex::new(vec![]));
        let (obs, _) = NintendoSource::new(pace(&s, &sleeps))
            .collect(&mut ctx(&h, &s), None)
            .unwrap();
        assert_eq!(*sleeps.lock().unwrap(), vec![1100, 1100]);
        assert_eq!(obs.len(), 2);
        let seen = s.seen.lock().unwrap();
        assert_eq!(seen[1].header("X-Moon-TimeZone"), Some("Europe/London"));
        assert_eq!(
            seen[2].url,
            "https://app.lp1.znma.srv.nintendo.net/v2/actions/playSummary/fetchDailySummaries?deviceId=D1"
        );
    }

    #[test]
    fn a_cancelled_sleep_sends_nothing_more() {
        let h = host("psn-cancel", &[("psn.refresh", "FIXTURE-REFRESH-1")]);
        let s = Script::new(vec![ok(psn_tokens()), ok(fixture("psn/titles.json"))]);
        let cancel = Cancel::default();
        let mut c = SourceContext::new(Box::new(s.clone()), h.clone(), Arc::new(t0), cancel.clone());
        cancel.cancel();
        // The real pace: its sleep wakes at once on the flag.
        let started = std::time::Instant::now();
        let r = PsnSource::new(Pace::real()).collect(&mut c, None);
        assert_eq!(r.unwrap_err(), CollectError::Unexpected("InterruptedException".into()));
        assert_eq!(s.urls().len(), 1);
        assert!(started.elapsed().as_millis() < 1000);
    }
}

/// Through the collect run with a fake client factory: the state, the `runs` row and the hand-overs.
mod run {
    use super::*;

    #[test]
    fn a_run_commits_each_source_and_records_its_error() {
        let h = host(
            "run",
            &[
                ("xbox.openxbl", "K"),
                ("steam.apikey", "K"),
                ("steam.id", "76561197960287930"),
            ],
        );
        let s = Script::new(vec![
            HttpResult::failure(403, ""),
            HttpResult::Ok {
                status: 200,
                body: fixture("xbox/titlehistory.json"),
                headers: [("x-ratelimit-remaining".to_string(), "10".to_string())].into(),
                set_cookies: vec![],
            },
        ]);
        let host: Arc<dyn Host> = h.clone();
        let make = {
            let s = s.clone();
            move |_c: Cancel| -> Box<dyn Http + Send> { Box::new(s.clone()) }
        };
        let sleeps = Arc::new(Mutex::new(vec![]));
        let sources = playd_host::sources::enabled_with(&*host, pace(&s, &sleeps));
        collect::run_with(&host, false, &|_, _| {}, &|| false, &make, sources);
        let runs: Vec<(String, i64, Option<String>)> =
            h.db.read(|c| {
                let mut st = c.prepare("SELECT source, ok, error FROM runs WHERE source != 'derive' ORDER BY rowid")?;
                let rows = st.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?;
                Ok::<_, playd_db::Error>(rows.collect::<Result<Vec<_>, _>>()?)
            })
            .unwrap();
        assert_eq!(
            runs,
            vec![
                ("steam".into(), 0, Some("steam HTTP 403 (key rejected?)".into())),
                ("psn".into(), 0, Some("PSN needs a new NPSSO".into())),
                ("nintendo".into(), 0, Some("nintendo.session not set".into())),
                ("xbox".into(), 1, None),
            ]
        );
        let state = h.db.read(|c| playd_db::art::get_state(c, "xbox")).unwrap().unwrap();
        assert_eq!(state.opt_object("editions").unwrap().len(), 4);
    }
}
