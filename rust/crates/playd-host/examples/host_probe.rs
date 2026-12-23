//! The host commands `rust/golden/host/run.py` runs (WP16 R5a); its recordings were first written by the Kotlin
//! `HostProbe.kt` (removed after R8), which had the same commands. Only fake values, in temp directories.
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::refresh::Console;
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::zone::{Instant, Zone};
use playd_db::Db;
use playd_host::catalogue::Catalogue;
use playd_host::collect::{self, RemoteSource};
use playd_host::http_client::Cancel;
use playd_host::scheduler::{self, Scheduler};
use playd_host::secrets::{self, FileSecrets};
use playd_host::{Host, SecretStore, journal, server_host, sources};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

#[path = "host_probe/r5b_sources.rs"]
mod r5b_sources;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args[0].as_str() {
        "secrets-write" => {
            let s = store(&args[1], &args[2]);
            for line in stdin().lines().filter(|l| !l.is_empty()) {
                let (k, v) = line.split_once('\t').unwrap();
                s.try_put(k, v).unwrap();
            }
        }
        "secrets-read" => {
            let s = store(&args[1], &args[2]);
            let o: serde_json::Map<String, Value> = s
                .keys()
                .into_iter()
                .map(|k| {
                    let v = s.get(&k).map_or(Value::Null, |v| sha(&v).into());
                    (k, v)
                })
                .collect();
            println!("{}", Value::Object(o));
        }
        "scheduler" => println!("{}", run_scheduler(serde_json::from_str(&stdin()).unwrap())),
        "collect" => run_collect(Path::new(&args[1]), Path::new(&args[2])),
        "sources" => r5b_sources::run(Path::new(&args[1]), Path::new(&args[2])),
        "phase" => r5c::run_phase(Path::new(&args[1]), Path::new(&args[2])),
        p => panic!("unknown probe {p}"),
    }
}

fn stdin() -> String {
    let mut s = String::new();
    std::io::stdin().read_to_string(&mut s).unwrap();
    s
}

fn store(dir: &str, key: &str) -> FileSecrets {
    FileSecrets::new(
        dir,
        secrets::load_key(Path::new(key), false, server_host::random).unwrap(),
    )
}

fn sha(v: &str) -> String {
    secrets::hex(&Sha256::digest(v.as_bytes()))
}

fn instant(v: &Value) -> Option<Instant> {
    v.as_str().map(|s| Instant::parse(s).unwrap())
}

fn run_scheduler(input: Value) -> Value {
    let first: Vec<i64> = input["first"]
        .as_array()
        .unwrap()
        .iter()
        .map(|c| scheduler::first_delay(instant(&c[0]), instant(&c[1]).unwrap()))
        .collect();
    let dir = std::env::temp_dir().join(format!("probe-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let mut refresh = vec![];
    for t in input["refresh"].as_array().unwrap() {
        let now = instant(&t["now"]).unwrap();
        let s = Scheduler::new(dir.join("collect.json"), |_, _, _| {}, move || now);
        s.set_last_early_start(instant(&t["last_early"]));
        let out: Vec<Value> = t["consoles"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| {
                let at = s.book_refresh(Console::parse(c.as_str().unwrap()).unwrap()).unwrap();
                json!([at.second * 1000 + i64::from(at.nano) / 1_000_000, s.early_forces_psn()])
            })
            .collect();
        s.stop();
        refresh.push(out);
    }
    let _ = std::fs::remove_dir_all(&dir);
    json!({"first": first, "refresh": refresh})
}

struct Script {
    fixtures: PathBuf,
    requests: Arc<Mutex<Vec<Value>>>,
}

impl Http for Script {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        let mut r = self.requests.lock().unwrap();
        r.push(json!({"method": req.method, "url": req.url, "headers": req.headers.iter().map(|h| &h.0).collect::<Vec<_>>()}));
        let read = |n: &str| std::fs::read_to_string(self.fixtures.join(n)).unwrap();
        let ok = |n: &str, cookies: Vec<String>| HttpResult::Ok {
            status: 200,
            body: read(n),
            headers: BTreeMap::new(),
            set_cookies: cookies,
        };
        match r.len() {
            1 => ok(
                "token.json",
                vec!["remid=FIXTURE-REM2; Max-Age=100".into(), "other=x".into()],
            ),
            2 => ok("library.json", vec![]),
            3 => ok("recent.json", vec![]),
            _ => HttpResult::Failure {
                status: 404,
                body: String::new(),
                headers: BTreeMap::new(),
            },
        }
    }
}

struct Probe {
    db: Db,
    dir: PathBuf,
    now: Instant,
    secrets: Mutex<BTreeMap<String, String>>,
}

impl SecretStore for Probe {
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

impl Host for Probe {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        self.now
    }
    /// Kotlin's `LocalZone.current` before anything sets it.
    fn zone(&self) -> Zone {
        Zone::parse(Some("Europe/London")).unwrap()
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
    fn book_soon(&self, _why: &str) {}
    fn book_refresh(&self, _console: Console) -> Option<Instant> {
        Some(self.now)
    }
    fn http(&self) -> Box<dyn Http + '_> {
        unreachable!("the collect run makes its own clients")
    }
    fn set_zone(&self, _zone: Zone) {}
    fn new_id(&self) -> String {
        unreachable!()
    }
    fn catalogue(&self) -> &dyn Catalogue {
        &server_host::Unavailable
    }
    fn debug(&self) -> bool {
        true
    }
    fn files_dir(&self) -> Option<&Path> {
        Some(&self.dir)
    }
}

fn run_collect(dir: &Path, fixtures: &Path) {
    let now = Instant::parse("2026-12-15T10:00:00Z").unwrap();
    let start: BTreeMap<String, String> =
        serde_json::from_str(&std::fs::read_to_string(dir.join("secrets.json")).unwrap()).unwrap();
    let log = Arc::new(Mutex::new(Vec::<String>::new()));
    let sink = log.clone();
    journal::set_sink(move |m| sink.lock().unwrap().push(m.into()));
    std::fs::write(dir.join(sources::FAKE_FLAG), "").unwrap();
    let probe = Arc::new(Probe {
        db: Db::open(dir.join("play.db")).unwrap(),
        dir: dir.to_path_buf(),
        now,
        secrets: Mutex::new(start),
    });
    let host: Arc<dyn Host> = probe.clone();
    let requests = Arc::new(Mutex::new(vec![]));
    let make = {
        let requests = requests.clone();
        let fixtures = fixtures.to_path_buf();
        move |_c: Cancel| -> Box<dyn Http + Send> {
            Box::new(Script {
                fixtures: fixtures.clone(),
                requests: requests.clone(),
            })
        }
    };
    let booked = Mutex::new(vec![]);
    let enabled: Vec<Box<dyn RemoteSource>> = sources::enabled(&*host);
    collect::run_with(
        &host,
        false,
        &|n, what| booked.lock().unwrap().push(json!([n, what])),
        &|| false,
        &make,
        enabled,
    );
    // A JSON value (EA's cookie jar) by its sorted `key=value` lines, as the Kotlin probe.
    let canonical = |v: &str| match serde_json::from_str::<serde_json::Map<String, Value>>(v) {
        Ok(o) => o
            .iter()
            .map(|(k, v)| format!("{k}={}", v.as_str().map_or(v.to_string(), str::to_owned)))
            .collect::<Vec<_>>()
            .join("\n"),
        Err(_) => v.to_string(),
    };
    let after: BTreeMap<String, String> = probe
        .secrets
        .lock()
        .unwrap()
        .iter()
        .map(|(k, v)| (k.clone(), sha(&canonical(v))))
        .collect();
    let out = json!({
        "secrets": after,
        "requests": *requests.lock().unwrap(),
        "log": *log.lock().unwrap(),
        "booked": *booked.lock().unwrap(),
    });
    std::fs::write(dir.join("after.json"), out.to_string()).unwrap();
}

// ---- WP16 R5c: the collect phases and the catalogue ----

mod r5c {
    //! `phase <dir> <fixtures>`: one phase (`ach`, `sgdb`, `igdb`) or catalogue call (`ask`, `art`, `saved`,
    //! `saved-art`) over `<dir>/play.db` with the case in `<dir>/case.json`: a fixed clock, a fake elapsed clock that
    //! sleeps move on, fake secrets, scripted answers (fixture files or inline bodies) and the PSN and Xbox hand-overs
    //! parsed from fixtures. Writes `<dir>/after.json`: the result, log, requests (secret values masked), sleeps and
    //! the secrets' hashes.
    use super::sha;
    use playd_core::ach::sink::{PsnHandoff, XboxHandoff};
    use playd_core::art::ArtRole;
    use playd_core::http::{Http, HttpRequest, HttpResult};
    use playd_core::refresh::Console;
    use playd_core::report::{html::SetupShown, server_panel::ServerStatus, want_to_play::WantToPlay};
    use playd_core::sources::{psn, xbox};
    use playd_core::zone::{Instant, Zone};
    use playd_db::Db;
    use playd_host::catalogue::Catalogue;
    use playd_host::collect::Phase;
    use playd_host::live_catalogue::LiveCatalogue;
    use playd_host::{Host, SecretStore, ServiceError, journal, phases};
    use serde_json::{Value, json};
    use std::collections::BTreeMap;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicI64, Ordering};
    use std::sync::{Arc, Mutex};

    struct Shared {
        clock: AtomicI64,
        sleeps: Mutex<Vec<i64>>,
        requests: Mutex<Vec<Value>>,
        masks: Vec<(String, String)>,
        next: std::sync::atomic::AtomicUsize,
    }

    impl Shared {
        fn mask(&self, s: &str) -> String {
            let mut out = s.to_string();
            for (name, v) in &self.masks {
                if !v.is_empty() {
                    out = out.replace(v.as_str(), &format!("<{name}>"));
                }
            }
            out
        }
    }

    struct Script {
        fixtures: PathBuf,
        answers: Vec<Value>,
        shared: Arc<Shared>,
    }

    impl Http for Script {
        fn request(&mut self, req: &HttpRequest) -> HttpResult {
            let sh = &self.shared;
            let mut r = sh.requests.lock().unwrap();
            let body = req.body.as_ref().map(|b| sh.mask(&String::from_utf8_lossy(b)));
            r.push(json!({
                "method": req.method,
                "url": sh.mask(&req.url),
                "headers": req.headers.iter().map(|(k, v)| json!([k, sh.mask(v)])).collect::<Vec<_>>(),
                "body": body,
                "spacing": req.min_spacing_ms,
                "redirects": req.follow_redirects,
                "timeout": req.timeout_ms,
            }));
            // An answer with `match` serves every request whose address holds it; the others are used in turn.
            let routed = self
                .answers
                .iter()
                .find(|a| a["match"].as_str().is_some_and(|m| req.url.contains(m)));
            let a = routed.or_else(|| {
                let n = sh.next.fetch_add(1, Ordering::SeqCst);
                self.answers.iter().filter(|a| a["match"].is_null()).nth(n)
            });
            let Some(a) = a else {
                return HttpResult::Failure {
                    status: 404,
                    body: String::new(),
                    headers: BTreeMap::new(),
                };
            };
            sh.clock.fetch_add(a["ms"].as_i64().unwrap_or(0), Ordering::SeqCst);
            answer(a, &self.fixtures)
        }
    }

    fn answer(a: &Value, fixtures: &Path) -> HttpResult {
        let body = match a["file"].as_str() {
            Some(f) => std::fs::read_to_string(fixtures.join(f)).unwrap(),
            None => a["body"].as_str().unwrap_or("").to_string(),
        };
        let headers: BTreeMap<String, String> = a["headers"]
            .as_object()
            .map(|o| {
                o.iter()
                    .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
                    .collect()
            })
            .unwrap_or_default();
        let status = a["status"].as_i64().unwrap_or(200) as i32;
        match a["kind"].as_str().unwrap_or("") {
            "429" => HttpResult::RateLimited {
                retry_after_seconds: a["retry"].as_i64(),
            },
            "net" => HttpResult::NetworkError {
                what: a["what"].as_str().unwrap().to_string(),
            },
            _ if (200..300).contains(&status) => HttpResult::Ok {
                status,
                body,
                headers,
                set_cookies: vec![],
            },
            _ => HttpResult::Failure { status, body, headers },
        }
    }

    struct PhaseHost {
        db: Db,
        now: Instant,
        secrets: Mutex<BTreeMap<String, String>>,
        shared: Arc<Shared>,
        catalogue: LiveCatalogue,
    }

    impl SecretStore for PhaseHost {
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

    impl Host for PhaseHost {
        fn db(&self) -> &Db {
            &self.db
        }
        fn now(&self) -> Instant {
            self.now
        }
        fn zone(&self) -> Zone {
            Zone::parse(Some("Europe/London")).unwrap()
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
        fn book_soon(&self, _why: &str) {}
        fn book_refresh(&self, _console: Console) -> Option<Instant> {
            Some(self.now)
        }
        fn http(&self) -> Box<dyn Http + '_> {
            unreachable!()
        }
        fn set_zone(&self, _zone: Zone) {}
        fn new_id(&self) -> String {
            unreachable!()
        }
        fn catalogue(&self) -> &dyn Catalogue {
            &self.catalogue
        }
        fn elapsed_ms(&self) -> i64 {
            self.shared.clock.load(Ordering::SeqCst)
        }
        fn sleep_ms(&self, ms: u64) {
            self.shared.sleeps.lock().unwrap().push(ms as i64);
            self.shared.clock.fetch_add(ms as i64, Ordering::SeqCst);
        }
    }

    fn error(e: ServiceError) -> Value {
        match e {
            ServiceError::Invalid(m) => json!({"error": m}),
            ServiceError::Failed => json!({"error": "<failed>"}),
        }
    }

    /// `ReplayCover.get` on a fake connection: what was asked, the response head, body length and the wire's hash.
    fn cover(args: &Value) -> Value {
        use playd_host::replay_cover::{self, CoverOpener, CoverReply};
        use sha2::{Digest, Sha256};
        struct Fake(Value, Mutex<Vec<String>>);
        impl CoverOpener for Fake {
            fn open(&self, url: &str) -> std::io::Result<CoverReply> {
                self.1.lock().unwrap().push(url.to_string());
                let a = &self.0;
                if a["fail"].as_bool() == Some(true) {
                    return Err(std::io::Error::other("refused"));
                }
                let size = a["size"].as_u64().unwrap() as usize;
                Ok(CoverReply {
                    status: a["status"].as_u64().unwrap() as u16,
                    content_length: a["length"].as_u64(),
                    content_type: a["type"].as_str().map(str::to_string),
                    body: Box::new(std::io::Cursor::new(
                        (0..size).map(|i| (i % 251) as u8).collect::<Vec<u8>>(),
                    )),
                })
            }
        }
        let f = Fake(args.clone(), Mutex::new(vec![]));
        let wire = replay_cover::get(args["src"].as_str(), &f).map(|r| {
            let mut out = Vec::new();
            r.write_to(&mut out).unwrap();
            out
        });
        let head = wire.as_ref().map(|w| {
            let n = w.windows(4).position(|x| x == b"\r\n\r\n").unwrap();
            String::from_utf8_lossy(&w[..n]).to_string()
        });
        json!({
            "asked": *f.1.lock().unwrap(),
            "head": head,
            "bytes": wire.as_ref().map(|w| w.len() - head.as_ref().unwrap().len() - 4),
            "sha": wire.as_ref().map(|w| playd_host::secrets::hex(&Sha256::digest(w))),
        })
    }

    pub fn run_phase(dir: &Path, fixtures: &Path) {
        let case: Value = serde_json::from_str(&std::fs::read_to_string(dir.join("case.json")).unwrap()).unwrap();
        let now = Instant::parse(case["now"].as_str().unwrap()).unwrap();
        let secrets: BTreeMap<String, String> = serde_json::from_value(case["secrets"].clone()).unwrap();
        let mut masks: Vec<(String, String)> = secrets.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
        for (k, v) in case["masks"].as_object().into_iter().flatten() {
            masks.push((k.clone(), v.as_str().unwrap().to_string()));
        }
        masks.sort_by_key(|(_, v)| std::cmp::Reverse(v.len()));
        let shared = Arc::new(Shared {
            clock: AtomicI64::new(0),
            sleeps: Mutex::new(vec![]),
            requests: Mutex::new(vec![]),
            masks,
            next: std::sync::atomic::AtomicUsize::new(0),
        });
        let answers = case["answers"].as_array().cloned().unwrap_or_default();
        let script = || Script {
            fixtures: fixtures.to_path_buf(),
            answers: answers.clone(),
            shared: shared.clone(),
        };
        let log = Arc::new(Mutex::new(Vec::<String>::new()));
        let sink = log.clone();
        journal::set_sink(move |m| sink.lock().unwrap().push(m.into()));
        let host = Arc::new(PhaseHost {
            db: Db::open(dir.join("play.db")).unwrap(),
            now,
            secrets: Mutex::new(secrets),
            shared: shared.clone(),
            catalogue: LiveCatalogue::with_http(Box::new(script()), Box::new(script())),
        });
        for sql in case["seed"].as_array().into_iter().flatten() {
            host.db
                .write(|t| -> playd_db::Result<()> { Ok(t.execute_batch(sql.as_str().unwrap())?) })
                .unwrap();
        }
        let weak: std::sync::Weak<dyn Host> = Arc::downgrade(&host) as std::sync::Weak<dyn Host>;
        host.catalogue.attach(weak);
        let dyn_host: Arc<dyn Host> = host.clone();
        let read = |v: &Value| match v["body"].as_str() {
            Some(b) => b.to_string(),
            None => std::fs::read_to_string(fixtures.join(v["titles"].as_str().unwrap())).unwrap(),
        };
        let psn = case["psn"].as_object().map(|p| PsnHandoff {
            access: p["access"].as_str().unwrap().to_string(),
            titles: psn::parse_page(&read(&case["psn"])).unwrap().titles,
            now,
        });
        let xbox = case["xbox"].as_object().map(|x| XboxHandoff {
            titles: xbox::parse_titles(&read(&case["xbox"])).unwrap(),
            xuid: x["xuid"].as_str().unwrap().to_string(),
            remaining: x["remaining"].as_i64().map(|r| r as i32),
            now,
        });
        let args = &case["args"];
        let mut http = script();
        let mut phase = Phase {
            host: &dyn_host,
            http: &mut http,
            rx_so_far: case["rx"].as_i64().unwrap_or(0),
            wall_left_ms: case["wall"].as_i64().unwrap_or(60_000),
            now,
        };
        let result = match case["phase"].as_str().unwrap() {
            "ach" => match phases::achievements(&mut phase, psn, xbox) {
                Ok(n) => json!(n),
                Err(e) => json!({"error": e}),
            },
            "sgdb" => match phases::sgdb(&mut phase) {
                Ok(()) => Value::Null,
                Err(e) => json!({"error": e}),
            },
            "igdb" => match phases::igdb(&mut phase) {
                Ok(n) => json!(n),
                Err(e) => json!({"error": e}),
            },
            "ask" => match host
                .catalogue
                .igdb_ask(args["endpoint"].as_str().unwrap(), args["query"].as_str().unwrap())
            {
                // `catalogue::ask`: no answer is "unavailable", as `IgdbPhase.ask` throws.
                Ok(Some(t)) => json!({"body": t}),
                Ok(None) => json!({"error": "IGDB is unavailable. Try again later."}),
                Err(e) => error(e),
            },
            "configured" => json!(host.catalogue.igdb_configured()),
            "saved" => {
                let ids: Vec<i64> = serde_json::from_value(args["ids"].clone()).unwrap();
                host.catalogue.saved_details(&ids);
                Value::Null
            }
            "saved-one" => {
                host.catalogue.saved_detail(args["id"].as_i64().unwrap());
                Value::Null
            }
            "saved-art" => {
                let mut e = WantToPlay::new(args["title"].as_str().unwrap());
                e.igdb_id = args["igdb"].as_i64();
                e.year = args["year"].as_i64().map(|y| y as i32);
                host.catalogue.saved_art(&e, args["steam"].as_str());
                Value::Null
            }
            "art" => {
                let role = ArtRole::parse(args["role"].as_str().unwrap()).unwrap();
                match host.catalogue.art_options(args["id"].as_i64().unwrap(), role) {
                    Ok(v) => json!({"images": v.iter().map(|c| Value::Object(c.payload())).collect::<Vec<_>>()}),
                    Err(e) => error(e),
                }
            }
            "cover" => cover(args),
            p => panic!("unknown phase {p}"),
        };
        let after: BTreeMap<String, String> = host
            .secrets
            .lock()
            .unwrap()
            .iter()
            .map(|(k, v)| (k.clone(), sha(v)))
            .collect();
        let out = json!({
            "result": result,
            "log": *log.lock().unwrap(),
            "requests": *shared.requests.lock().unwrap(),
            "sleeps": *shared.sleeps.lock().unwrap(),
            "elapsed": shared.clock.load(Ordering::SeqCst),
            "secrets": after,
        });
        std::fs::write(dir.join("after.json"), out.to_string()).unwrap();
    }
}
