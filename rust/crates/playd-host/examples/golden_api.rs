//! Test-only host for golden/api (`rust/golden/api/run.py`): serves the seed database the runner copies to `<dir>/rust.db`.
//! No external network services or production configuration.
use playd_core::{
    ach::story_results,
    art::{ArtRole, image_choice::ImageChoice, sgdb},
    derive,
    http::{Http, HttpRequest, HttpResult, url_decode},
    igdb::{meta, run::IgdbWrite},
    json::org_json_string,
    refresh::{self, Console},
    report::{html::SetupShown, server_panel::ServerStatus},
    zone,
    zone::{Instant, Zone},
};
use playd_db::{Db, art, derive as tables, receiver::record_run, story::DbStoryStore};
use playd_golden::{Value, read_json};
use playd_host::{Catalogue, Host, Response, SecretStore, ServiceError, receiver};
use serde_json::json;
use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::{net::TcpListener, sync::Arc};

struct Fixture {
    db: Db,
    ctx: Value,
    home: bool,
    queued: AtomicBool,
    zone: Mutex<Zone>,
    fakes: Fakes,
    ids: AtomicU64,
    catalogue: Value,
}

/// GoldenApi.kt's GoldenFakes: the secret store, scheduler, outbound client and random bytes of the setup routes (R4e).
/// Every change rewrites the file the runner compares with the Kotlin host's.
struct Fakes {
    file: PathBuf,
    now: Instant,
    state: Mutex<FakeState>,
}

#[derive(Default)]
struct FakeState {
    secrets: BTreeMap<String, String>,
    booked: Vec<Value>,
    http: Vec<Value>,
    next: u8,
    early_booked: bool,
    early_forces_psn: bool,
}

impl Fakes {
    fn new(file: PathBuf, now: Instant) -> Self {
        // The pairing code needs a token of the real shape; the routes still check the placeholder phone token.
        let zeros = "0".repeat(64);
        let secrets = [
            ("phone.token", zeros.as_str()),
            ("psn.refresh", "fixture-psn-refresh"),
            ("igdb.token", "fixture-igdb-token"),
            ("igdb.token.expires", "0"),
        ];
        let state = FakeState {
            secrets: secrets.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect(),
            ..Default::default()
        };
        let fakes = Self {
            file,
            now,
            state: Mutex::new(state),
        };
        fakes.change(|_| {});
        fakes
    }
    fn change<T>(&self, f: impl FnOnce(&mut FakeState) -> T) -> T {
        let mut state = self.state.lock().unwrap();
        let out = f(&mut state);
        let dump = json!({"secrets": state.secrets, "booked": state.booked, "http": state.http});
        std::fs::write(&self.file, dump.to_string()).unwrap();
        out
    }
}

impl SecretStore for Fakes {
    fn get(&self, key: &str) -> Option<String> {
        self.state.lock().unwrap().secrets.get(key).cloned()
    }
    fn put(&self, key: &str, value: &str) {
        self.change(|s| s.secrets.insert(key.into(), value.into()));
    }
    fn remove(&self, key: &str) {
        self.change(|s| s.secrets.remove(key));
    }
}

/// Answers by the fixture value it is sent, as GoldenFakes.http does.
struct FakeHttp<'a>(&'a Fakes);
impl Http for FakeHttp<'_> {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        let headers: serde_json::Map<String, Value> = req
            .headers
            .iter()
            .map(|(k, v)| (k.clone(), v.as_str().into()))
            .collect();
        let body = req.body.as_ref().map(|b| String::from_utf8_lossy(b).into_owned());
        self.0.change(|s| {
            s.http.push(json!({"url": req.url, "method": req.method, "headers": headers, "body": body,
                "min_spacing_ms": req.min_spacing_ms, "follow_redirects": req.follow_redirects, "timeout_ms": req.timeout_ms}))
        });
        if req.url.ends_with("/api/session_token") {
            let form: BTreeMap<String, String> = body
                .unwrap_or_default()
                .split('&')
                .map(|p| {
                    let (k, v) = p.split_once('=').unwrap_or((p, p));
                    (url_decode(k).unwrap(), url_decode(v).unwrap())
                })
                .collect();
            return match form.get("session_token_code").map(String::as_str) {
                Some("fixture-code-ok") => HttpResult::ok(r#"{"session_token":"fixture-nintendo-session-0000000001"}"#),
                Some("fixture-code-empty") => HttpResult::ok("{}"),
                Some("fixture-code-down") => HttpResult::NetworkError {
                    what: "UnknownHostException".into(),
                },
                Some("fixture-code-busy") => HttpResult::RateLimited {
                    retry_after_seconds: None,
                },
                _ => HttpResult::failure(400, "{}"),
            };
        }
        let cookie = req.header("Cookie").unwrap_or_default();
        if cookie.contains("fixture-ok") {
            HttpResult::Ok {
                status: 200,
                body: r#"{"access_token":"fixture-access"}"#.into(),
                headers: BTreeMap::new(),
                set_cookies: vec![
                    "remid=fixture-rotated; Path=/; Secure".into(),
                    "_nx_mpcid=fixture-mpcid; Max-Age=3600".into(),
                ],
            }
        } else if cookie.contains("fixture-blank") {
            HttpResult::ok(r#"{"access_token":" "}"#)
        } else if cookie.contains("fixture-refused") {
            HttpResult::failure(401, "")
        } else if cookie.contains("fixture-down") {
            HttpResult::NetworkError {
                what: "SocketTimeoutException".into(),
            }
        } else if cookie.contains("fixture-busy") {
            HttpResult::RateLimited {
                retry_after_seconds: None,
            }
        } else {
            HttpResult::failure(503, "")
        }
    }
}

fn text(v: &Value) -> String {
    v.as_str().unwrap().to_owned()
}
fn instant(v: &Value) -> Instant {
    Instant::parse(&text(v)).unwrap()
}

impl Host for Fixture {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        instant(&self.ctx["now"])
    }
    fn zone(&self) -> Zone {
        self.zone.lock().unwrap().clone()
    }
    fn receiver_token(&self) -> String {
        text(&self.ctx["receiver_token"])
    }
    fn phone_token(&self) -> String {
        "golden-phone-placeholder".into()
    }
    fn sign_in_by_code(&self) -> bool {
        self.home
    }
    fn expected_sources(&self) -> Vec<String> {
        self.ctx["expected_sources"]
            .as_array()
            .unwrap()
            .iter()
            .map(text)
            .collect()
    }
    fn setup_shown(&self) -> SetupShown {
        self.ctx["setup"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(k, v)| (k.clone(), v.as_str().map(str::to_owned)))
            .collect()
    }
    fn server_status(&self) -> Option<ServerStatus> {
        if !self.home {
            return None;
        }
        let s = &self.ctx["server_status"];
        Some(ServerStatus {
            urls: s["urls"].as_array().unwrap().iter().map(text).collect(),
            last_run: Some(instant(&s["last_run"])),
            next_run: Some(instant(&s["next_run"])),
            // Golden.status reads the count live, so it follows the write cases.
            observations: self.db.query("SELECT COUNT(*) FROM observations", &[]).unwrap()[0].long(0),
            db_bytes: s["db_bytes"].as_i64().unwrap(),
            log: s["log"].as_array().unwrap().iter().map(text).collect(),
            zone: self.zone(),
            zone_from_settings: s["zone_from_settings"].as_bool().unwrap(),
            default_zone: Zone::region(&text(&s["default_zone"])).unwrap(),
        })
    }
    fn replay_cover(&self, url: &str) -> Option<Response> {
        url.ends_with("/480/library_600x900.jpg").then(|| {
            Response::stream("image/jpeg", |out| out.write_all(&[0, 255, 42]))
                .header("X-Content-Type-Options", "nosniff")
        })
    }
    fn request_derive(&self) {
        self.queued.store(true, Ordering::Release);
    }
    fn secrets(&self) -> &dyn SecretStore {
        &self.fakes
    }
    fn book_soon(&self, why: &str) {
        self.fakes.change(|s| s.booked.push(json!({"soon": why})));
    }
    /// The server Scheduler's booking rule with no early run ever started: a booked run is never run here.
    fn book_refresh(&self, console: Console) -> Option<Instant> {
        let at = refresh::run_at(self.fakes.now, None);
        self.fakes.change(|s| {
            let force = console == Console::Ps5 || (s.early_booked && s.early_forces_psn);
            s.early_booked = true;
            s.early_forces_psn = force;
            s.booked
                .push(json!({"refresh": console.wire(), "run_at": at.iso(), "force_psn": force}));
        });
        Some(at)
    }
    fn http(&self) -> Box<dyn Http + '_> {
        Box::new(FakeHttp(&self.fakes))
    }
    /// 0, 1, 2, … as bytes, shared by every caller in order.
    fn random(&self, buf: &mut [u8]) {
        let mut state = self.fakes.state.lock().unwrap();
        for b in buf {
            *b = state.next;
            state.next = state.next.wrapping_add(1);
        }
    }
    fn set_zone(&self, zone: Zone) {
        *self.zone.lock().unwrap() = zone;
    }
    // Numbered per process, as in GoldenApi.kt.
    fn new_id(&self) -> String {
        format!("fixture-{}", self.ids.fetch_add(1, Ordering::AcqRel) + 1)
    }
    fn elapsed_ms(&self) -> i64 {
        0
    }
    fn catalogue(&self) -> &dyn Catalogue {
        self
    }
}

/// Java's `String.hashCode`.
fn java_hash(s: &str) -> i32 {
    s.encode_utf16()
        .fold(0i32, |h, u| h.wrapping_mul(31).wrapping_add(i32::from(u)))
}

/// The names of a multiquery's parts (`query games "a0" {...}`), in order.
fn query_names(query: &str) -> Vec<&str> {
    let mut out = vec![];
    for (i, _) in query.match_indices("query games \"") {
        let rest = &query[i + 13..];
        let n = rest
            .bytes()
            .take_while(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
            .count();
        if n > 0 && rest[n..].starts_with('"') {
            out.push(&rest[..n]);
        }
    }
    out
}

/// The same fixture services as GoldenApi.kt: invented answers, no network.
impl Catalogue for Fixture {
    fn igdb_ask(&self, endpoint: &str, query: &str) -> Result<Option<String>, ServiceError> {
        if query.contains("\"busy\"") {
            return Err(ServiceError::Invalid("IGDB is busy. Try again shortly.".into()));
        }
        let mut hits = vec![json!({"id":990001,"name":format!("Query {}", java_hash(query)),
            "cover":{"image_id":"co990001"},"platforms":[6,48,130,167],"game_type":0})];
        hits.extend(self.catalogue["games"].as_array().unwrap().iter().cloned());
        let hits = Value::Array(hits);
        Ok(if query.contains("\"offline\"") {
            None
        } else if query.contains("\"garbled\"") {
            Some("{".into())
        } else if query.contains("\"nothing\"") {
            Some("[]".into())
        } else if endpoint == "games" {
            Some(hits.to_string())
        } else if endpoint == "multiquery" {
            let parts: Vec<Value> = query_names(query)
                .into_iter()
                .map(|n| json!({"name":n,"result":hits}))
                .collect();
            Some(Value::Array(parts).to_string())
        } else {
            None
        })
    }
    fn igdb_configured(&self) -> bool {
        true
    }
    fn saved_details(&self, ids: &[i64]) {
        let missing = self.db.read(|c| art::igdb_meta_missing(c, ids)).unwrap();
        let games = self.catalogue["games"].as_array().unwrap();
        let at = self.now().iso();
        let writes: Vec<IgdbWrite> = missing
            .iter()
            .map(|id| match games.iter().find(|g| g["id"].as_i64() == Some(*id)) {
                None => IgdbWrite::Meta {
                    igdb_id: *id,
                    json: "{}".into(),
                    genres: None,
                    released: None,
                    at: at.clone(),
                    cover_id: None,
                },
                Some(g) => {
                    let g = g.as_object().unwrap();
                    let t = meta::trim(g, None);
                    IgdbWrite::Meta {
                        igdb_id: *id,
                        json: org_json_string(&Value::Object(t.clone())),
                        genres: meta::genres_column(&t),
                        released: meta::released_column(&t),
                        at: at.clone(),
                        cover_id: meta::cover_id(g),
                    }
                }
            })
            .collect();
        self.db.write(|tx| art::commit_igdb(tx, &writes)).unwrap();
    }
    fn art_options(&self, id: i64, role: ArtRole) -> Result<Vec<ImageChoice>, ServiceError> {
        let game = self
            .db
            .read(|c| art::artwork_game(c, id))
            .unwrap()
            .ok_or_else(|| ServiceError::Invalid("Reload the game to check its artwork match.".into()))?;
        let images = sgdb::parse::images(&self.catalogue["sgdb"].to_string()).unwrap();
        Ok(sgdb::pick::options(
            game.match_.unwrap().sgdb_id.unwrap(),
            role,
            &images,
        ))
    }
}

fn drain(host: &Fixture) -> playd_db::Result<bool> {
    if !host.queued.swap(false, Ordering::AcqRel) {
        return Ok(false);
    }
    let db = &host.db;
    let sig = zone::signature(&db.read(tables::signature)?, &host.zone());
    if db.read(tables::derived_signature)?.as_ref() != Some(&sig) {
        let rows = db.read(tables::read_derive_input)?;
        let result = derive::run(&rows, &mut |_| {}, &host.zone());
        db.write(|tx| tables::replace_derived(tx, &result, &sig))?;
        let at = host.now().iso();
        db.write(|tx| record_run(tx, "derive", &at, &at, None, Some(result.play_days.len()), Some(0)))?;
    }
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))?;
    Ok(true)
}
fn main() {
    let dir = std::path::PathBuf::from(std::env::args_os().nth(2).unwrap());
    let path = dir.join("rust.db");
    assert_eq!(
        std::fs::read(&path).unwrap(),
        std::fs::read(dir.join("handmade.db")).unwrap()
    );
    let mut ctx = read_json("pages/context.json");
    let mode = std::env::args().nth(1).unwrap();
    if mode == "unprovisioned" {
        ctx["receiver_token"] = Value::String(String::new());
    }
    let now = instant(&ctx["now"]);
    let host = Arc::new(Fixture {
        queued: AtomicBool::new(false),
        ids: AtomicU64::new(0),
        catalogue: read_json("api/catalogue.json"),
        home: mode != "shield",
        db: Db::open(path).unwrap(),
        zone: Mutex::new(Zone::region(&text(&ctx["zone"])).unwrap()),
        fakes: Fakes::new(dir.join("rust.fakes.json"), now),
        ctx,
    });
    let control = host.clone();
    std::thread::spawn(move || {
        for line in std::io::stdin().lines() {
            assert_eq!(line.unwrap(), "drain");
            println!("{}", if drain(&control).unwrap() { "derived" } else { "idle" });
        }
    });
    let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
    println!("{}", listener.local_addr().unwrap().port());
    receiver::serve(listener, host).unwrap()
}
