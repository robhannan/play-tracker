//! `sources <dir> <case.json>` (WP16 R5b): the Rust half of `HostProbe.kt`'s `sourcesCase`. Collect runs of Steam, PSN,
//! Nintendo and Xbox over `<dir>/play.db`, each with its scripted answers, on a fake millisecond clock that the answers
//! advance and the sources' spacing sleeps on. Only fake values.
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::json::{JsonObject, Value as JValue, org_json_string};
use playd_core::refresh::Console;
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::sources::Diff;
use playd_core::zone::{Instant, Zone};
use playd_db::Db;
use playd_host::catalogue::Catalogue;
use playd_host::collect::{self, CollectError, RemoteSource, SourceContext};
use playd_host::http_client::Cancel;
use playd_host::sources::{self, NintendoSource, Pace, PsnSource, SteamSource, XboxSource};
use playd_host::{Host, SecretStore, journal, server_host};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

/// The fake clock: requests take their answer's `ms` (default 250), the sources' sleeps what they ask for.
#[derive(Default)]
struct Clock {
    ms: i64,
    sleeps: Vec<i64>,
}

fn answer(a: &Value) -> HttpResult {
    let map = |k: &str| -> BTreeMap<String, String> {
        a[k].as_object()
            .map(|o| {
                o.iter()
                    .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
                    .collect()
            })
            .unwrap_or_default()
    };
    let body = a["body"].as_str().unwrap_or("").to_string();
    if let Some(n) = a.get("network") {
        return HttpResult::NetworkError {
            what: n.as_str().unwrap().into(),
        };
    }
    if let Some(r) = a.get("rate_limited") {
        return HttpResult::RateLimited {
            retry_after_seconds: r.as_i64(),
        };
    }
    let status = a["status"].as_i64().unwrap_or(200) as i32;
    if (200..=299).contains(&status) {
        HttpResult::Ok {
            status,
            body,
            headers: map("headers"),
            set_cookies: a["cookies"]
                .as_array()
                .map(|c| c.iter().map(|v| v.as_str().unwrap().to_string()).collect())
                .unwrap_or_default(),
        }
    } else {
        HttpResult::Failure {
            status,
            body,
            headers: map("headers"),
        }
    }
}

struct Scripted {
    clock: Arc<Mutex<Clock>>,
    requests: Arc<Mutex<Vec<Value>>>,
    answers: Arc<Mutex<(Vec<Value>, usize)>>,
}

impl Http for Scripted {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        let mut clock = self.clock.lock().unwrap();
        self.requests.lock().unwrap().push(json!({
            "t": clock.ms,
            "method": req.method,
            "url": req.url,
            "headers": req.headers.iter().map(|(k, v)| json!([k, v])).collect::<Vec<_>>(),
            "body": req.body.as_ref().map(|b| String::from_utf8_lossy(b).into_owned()),
            "min_spacing_ms": req.min_spacing_ms,
            "follow_redirects": req.follow_redirects,
            "timeout_ms": req.timeout_ms,
        }));
        let mut answers = self.answers.lock().unwrap();
        let i = answers.1;
        answers.1 += 1;
        let Some(a) = answers.0.get(i).cloned() else {
            return HttpResult::failure(404, "");
        };
        clock.ms += a["ms"].as_i64().unwrap_or(250);
        answer(&a)
    }
}

fn sha(v: &str) -> String {
    use sha2::{Digest, Sha256};
    playd_host::secrets::hex(&Sha256::digest(v.as_bytes()))
}

/// A source that records its ach rows (drained: their commit is R5c's) and its hand-over, as the Kotlin probe's `Watch`.
struct Watch {
    inner: Box<dyn RemoteSource>,
    out: Arc<Mutex<Vec<Value>>>,
}

impl RemoteSource for Watch {
    fn name(&self) -> &'static str {
        self.inner.name()
    }
    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let r = self.inner.collect(ctx, state);
        let name = self.name();
        let rows: Vec<Value> = ctx
            .ach
            .drain_rows()
            .into_iter()
            .map(|r| {
                json!({
                    "source": r.source, "game": r.source_game_id, "earned": r.earned, "total": r.total,
                    "points_earned": r.points_earned, "points_total": r.points_total, "last_unlock": r.last_unlock,
                    "detail": r.detail.map(|d| org_json_string(&JValue::Object(d))),
                    "fetched_at": r.fetched_at, "status": r.status,
                })
            })
            .collect();
        let mut o = json!({"source": name, "rows": rows});
        if name == "psn"
            && let Some(h) = &ctx.ach.psn
        {
            o["psn"] = json!({"access": sha(&h.access), "titles": h.titles.iter().map(|t| &t.title_id).collect::<Vec<_>>(), "now": h.now.iso()});
        }
        if name == "xbox"
            && let Some(h) = &ctx.ach.xbox
        {
            o["xbox"] = json!({"titles": h.titles.iter().map(|t| &t.id).collect::<Vec<_>>(), "xuid": sha(&h.xuid), "remaining": h.remaining, "now": h.now.iso()});
        }
        self.out.lock().unwrap().push(o);
        r
    }
}

struct SrcProbe {
    db: Db,
    dir: PathBuf,
    now: Mutex<Instant>,
    secrets: Mutex<BTreeMap<String, String>>,
}

impl SecretStore for SrcProbe {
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

impl Host for SrcProbe {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        *self.now.lock().unwrap()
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
        Some(self.now())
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
        false
    }
    fn files_dir(&self) -> Option<&Path> {
        Some(&self.dir)
    }
}

pub fn run(dir: &Path, case: &Path) {
    let case: Value = serde_json::from_str(&std::fs::read_to_string(case).unwrap()).unwrap();
    let secrets: BTreeMap<String, String> = case["secrets"]
        .as_object()
        .map(|o| {
            o.iter()
                .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
                .collect()
        })
        .unwrap_or_default();
    let log = Arc::new(Mutex::new(Vec::<String>::new()));
    let stop = Arc::new(AtomicBool::new(false));
    {
        let (log, stop) = (log.clone(), stop.clone());
        let xbox_done = |m: &str| {
            m.strip_prefix("xbox: ").is_some_and(|r| {
                r.starts_with("failed (")
                    || r.strip_prefix("ok, ").is_some_and(|r| {
                        let n = r.split(' ').next().unwrap_or("");
                        !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()) && r[n.len()..].starts_with(" new")
                    })
            })
        };
        let main = std::thread::current().id();
        journal::set_sink(move |m| {
            log.lock().unwrap().push(m.into());
            if std::thread::current().id() == main && xbox_done(m) {
                stop.store(true, Ordering::SeqCst);
            }
        });
    }
    let probe = Arc::new(SrcProbe {
        db: Db::open(dir.join("play.db")).unwrap(),
        dir: dir.to_path_buf(),
        now: Mutex::new(Instant::parse("2026-12-15T10:00:00Z").unwrap()),
        secrets: Mutex::new(secrets),
    });
    if let Some(seed) = case["seed"].as_object() {
        for (k, v) in seed {
            let JValue::Object(state) = serde_json::from_value::<JValue>(v.clone()).unwrap() else {
                panic!("seed {k} is not an object")
            };
            probe.db.write(|t| playd_db::art::put_state(t, k, &state)).unwrap();
        }
    }
    let host: Arc<dyn Host> = probe.clone();
    let clock = Arc::new(Mutex::new(Clock {
        ms: 5_000_000,
        sleeps: vec![],
    }));
    let requests = Arc::new(Mutex::new(vec![]));
    let answers = Arc::new(Mutex::new((vec![], 0)));
    let pace = {
        let (c1, c2) = (clock.clone(), clock.clone());
        Pace {
            now_ms: Arc::new(move || c1.lock().unwrap().ms),
            sleep: Arc::new(move |ms, _cancel: &Cancel| {
                let mut c = c2.lock().unwrap();
                c.sleeps.push(ms);
                c.ms += ms;
                true
            }),
        }
    };
    let make = {
        let (clock, requests, answers) = (clock.clone(), requests.clone(), answers.clone());
        move |_c: Cancel| -> Box<dyn Http + Send> {
            Box::new(Scripted {
                clock: clock.clone(),
                requests: requests.clone(),
                answers: answers.clone(),
            })
        }
    };
    let booked = Mutex::new(vec![]);
    let watched = Arc::new(Mutex::new(vec![]));
    for (i, run) in case["runs"].as_array().unwrap().iter().enumerate() {
        *probe.now.lock().unwrap() = Instant::parse(run["now"].as_str().unwrap()).unwrap();
        *answers.lock().unwrap() = (run["answers"].as_array().unwrap().clone(), 0);
        let list: Vec<Box<dyn RemoteSource>> = vec![
            Box::new(SteamSource {
                steam_id: sources::steam_id(&*host),
            }),
            Box::new(PsnSource::new(pace.clone())),
            Box::new(NintendoSource::new(pace.clone())),
            Box::new(XboxSource::new(pace.clone())),
        ];
        let list = list
            .into_iter()
            .map(|inner| -> Box<dyn RemoteSource> {
                Box::new(Watch {
                    inner,
                    out: watched.clone(),
                })
            })
            .collect();
        let stopped = || stop.load(Ordering::SeqCst);
        collect::run_with(
            &host,
            run["refresh_psn"].as_bool().unwrap_or(false),
            &|n, what| booked.lock().unwrap().push(json!([n, what])),
            &stopped,
            &make,
            list,
        );
        stop.store(false, Ordering::SeqCst);
        requests.lock().unwrap().push(json!({"end_of_run": i}));
    }
    let after: BTreeMap<String, String> = probe
        .secrets
        .lock()
        .unwrap()
        .iter()
        .map(|(k, v)| (k.clone(), sha(v)))
        .collect();
    let out = json!({
        "secrets": after,
        "requests": *requests.lock().unwrap(),
        "sleeps": clock.lock().unwrap().sleeps,
        "log": *log.lock().unwrap(),
        "booked": *booked.lock().unwrap(),
        "watched": *watched.lock().unwrap(),
    });
    std::fs::write(dir.join("after.json"), out.to_string()).unwrap();
}
