//! The Rust half of `rust/golden/host/run.py` (WP16 R5a); `android/server/src/test/.../HostProbe.kt` is the Kotlin
//! half, with the same commands. Only fake values, in temp directories.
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
