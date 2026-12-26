//! WP17 S1: the 3DS uploader's token and pairing code through the receiver, over a real socket. The code is made in
//! Settings (`POST /v1/server`, `pair-3ds`), exchanged at `POST /v1/pair-3ds`, and the token then sends only 3DS play
//! days; every other route treats it as a wrong token. No real ids or tokens: the titles and keys are made up.
use playd_core::http::Http;
use playd_core::refresh::Console;
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::zone::{Instant, Zone};
use playd_db::Db;
use playd_host::{Catalogue, Host, SecretStore, receiver, server_host};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Mutex};

const RECEIVER: &str = "1111111111111111111111111111111111111111111111111111111111111111";
const PHONE: &str = "2222222222222222222222222222222222222222222222222222222222222222";

struct Fake {
    db: Db,
    now: Mutex<Instant>,
    secrets: Mutex<BTreeMap<String, String>>,
    random: Mutex<u8>,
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
        RECEIVER.into()
    }
    fn phone_token(&self) -> String {
        PHONE.into()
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
        Some(ServerStatus {
            urls: vec!["http://192.168.1.20:8473".into()],
            last_run: None,
            next_run: None,
            observations: 0,
            db_bytes: 0,
            log: vec![],
            zone: Zone::london(),
            zone_from_settings: false,
            default_zone: Zone::london(),
        })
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
        unreachable!("no outbound requests here")
    }
    fn random(&self, buf: &mut [u8]) {
        let mut n = self.random.lock().unwrap();
        for b in buf {
            *b = *n;
            *n = n.wrapping_add(13);
        }
    }
    fn set_zone(&self, _: Zone) {}
    fn new_id(&self) -> String {
        unreachable!()
    }
    fn catalogue(&self) -> &dyn Catalogue {
        &server_host::Unavailable
    }
}

struct Server {
    host: Arc<Fake>,
    port: u16,
}

fn server(name: &str) -> Server {
    static N: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let n = N.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    let dir = std::env::temp_dir().join(format!("playd-3ds-{name}-{}-{n}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let host = Arc::new(Fake {
        db: Db::open(dir.join("play.db")).unwrap(),
        now: Mutex::new(Instant::parse("2026-12-23T10:00:00Z").unwrap()),
        secrets: Mutex::new(BTreeMap::new()),
        random: Mutex::new(0),
    });
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let h: Arc<dyn Host> = host.clone();
    std::thread::spawn(move || receiver::serve(listener, h));
    Server { host, port }
}

impl Server {
    /// One request; the status and the body as JSON (or as a string when it is not JSON).
    fn send(&self, method: &str, path: &str, headers: &[(&str, &str)], body: &str) -> (u16, Value) {
        let mut s = TcpStream::connect(("127.0.0.1", self.port)).unwrap();
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nContent-Length: {}\r\nConnection: close\r\n",
            self.port,
            body.len()
        );
        for (k, v) in headers {
            req += &format!("{k}: {v}\r\n");
        }
        req += "\r\n";
        req += body;
        s.write_all(req.as_bytes()).unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        let status = out[9..12].parse().unwrap();
        let body = out.split_once("\r\n\r\n").map_or("", |(_, b)| b);
        (
            status,
            serde_json::from_str(body).unwrap_or_else(|_| Value::String(body.into())),
        )
    }
    fn bearer(&self, method: &str, path: &str, token: &str, body: &str) -> (u16, Value) {
        self.send(method, path, &[("Authorization", &format!("Bearer {token}"))], body)
    }
    /// Settings' "Pair a 3DS" (the receiver token stands in for the report's cookie).
    fn new_code(&self) -> Value {
        let (status, answer) = self.bearer(
            "POST",
            "/v1/server",
            RECEIVER,
            r#"{"action":"pair-3ds","origin":"http://192.168.1.20:8473"}"#,
        );
        assert_eq!(status, 200, "{answer}");
        answer
    }
    fn pair(&self, code: &str) -> (u16, Value) {
        self.send("POST", "/v1/pair-3ds", &[], &json!({ "code": code }).to_string())
    }
    fn wait(&self, seconds: i64) {
        self.host.now.lock().unwrap().second += seconds;
    }
    fn runs(&self, source: &str) -> i64 {
        self.host
            .db
            .query("SELECT COUNT(*) FROM runs WHERE source = ?", &[source])
            .unwrap()[0]
            .long(0)
    }
}

fn day(tid: &str, date: &str) -> Value {
    json!({
        "source": "import:3ds",
        "kind": "daily",
        "observed_at": format!("{date}T00:00:00Z"),
        "source_game_id": format!("3ds:{tid}"),
        "title": "Made-up Title",
        "platform": "nintendo3ds",
        "payload": {"date": date, "minutes": 30, "launches": 1},
        "dedupe_key": format!("import:3ds:{tid}:{date}"),
    })
}

#[test]
fn a_code_from_settings_pairs_the_3ds_once() {
    let s = server("pair");
    let answer = s.new_code();
    assert_eq!(answer["address"], "192.168.1.20:8473");
    assert_eq!(answer["minutes"], 10);
    let code = answer["code"].as_str().unwrap().to_string();
    let token = s.host.get("3ds.token").expect("made with the first code");
    assert_eq!(token.len(), 64);

    // Lower case and without the dash, as typed on the 3DS.
    let (status, body) = s.pair(&code.replace('-', "").to_lowercase());
    assert_eq!((status, body), (200, json!({ "token": token })));
    assert_eq!(s.pair(&code), (401, json!({"error":"unauthorized"})), "one use");

    // A second code pairs the same token: the token changes only by pushing a new one.
    let code = s.new_code()["code"].as_str().unwrap().to_string();
    assert_eq!(s.pair(&code).1["token"], token);
}

#[test]
fn wrong_expired_and_replaced_codes_get_a_bare_401() {
    let s = server("refused");
    let first = s.new_code()["code"].as_str().unwrap().to_string();
    let second = s.new_code()["code"].as_str().unwrap().to_string();
    assert_ne!(first, second);
    assert_eq!(s.pair(&first), (401, json!({"error":"unauthorized"})), "replaced");
    s.wait(10 * 60);
    assert_eq!(s.pair(&second), (401, json!({"error":"unauthorized"})), "expired");
    assert_eq!(s.send("POST", "/v1/pair-3ds", &[], "nope").0, 400);
    assert_eq!(s.send("POST", "/v1/pair-3ds", &[], &"x".repeat(2000)).0, 413);
}

#[test]
fn five_wrong_tries_void_a_code_and_ten_a_minute_are_the_most() {
    let s = server("limits");
    let code = s.new_code()["code"].as_str().unwrap().to_string();
    let wrong = if code.starts_with('A') {
        "BBBB-BBBB"
    } else {
        "AAAA-AAAA"
    };
    for _ in 0..5 {
        assert_eq!(s.pair(wrong).0, 401);
    }
    assert_eq!(s.pair(&code).0, 401, "void after five wrong tries");

    let code = s.new_code()["code"].as_str().unwrap().to_string();
    for _ in 0..4 {
        assert_eq!(s.pair(wrong).0, 401);
    }
    let code2 = s.new_code()["code"].as_str().unwrap().to_string();
    assert_ne!(code, code2);
    assert_eq!(s.pair(wrong).0, 401);
    // Ten tries in this minute: the right code waits for the next one.
    assert_eq!(s.pair(&code2), (429, json!({"error":"too many tries"})));
    s.wait(61);
    assert_eq!(s.pair(&code2).0, 200);
}

#[test]
fn the_3ds_token_sends_only_3ds_play_days() {
    let s = server("scope");
    let code = s.new_code()["code"].as_str().unwrap().to_string();
    let token = s.pair(&code).1["token"].as_str().unwrap().to_string();

    let batch = json!([
        day("0004000000aaaa00", "2026-12-20"),
        day("0004000000aaaa00", "2026-12-21")
    ])
    .to_string();
    let (status, body) = s.bearer("POST", "/v1/observations", &token, &batch);
    assert_eq!((status, body), (200, json!({"stored":2,"duplicates":0})));
    assert_eq!(s.runs("import:3ds"), 1, "the 3DS's last send");
    let (status, body) = s.bearer("POST", "/v1/observations", &token, &batch);
    assert_eq!((status, body), (200, json!({"stored":0,"duplicates":2})));
    assert_eq!(s.runs("import:3ds"), 2);

    // Anything else in the batch: 403, and nothing stored.
    let mut other_platform = day("0004000000bbbb00", "2026-12-21");
    other_platform["platform"] = "switch".into();
    let mut total = day("0004000000bbbb00", "2026-12-21");
    total["kind"] = "total".into();
    total["payload"] = json!({"minutes": 30});
    let mut other_source = day("0004000000bbbb00", "2026-12-21");
    other_source["source"] = "import:switch-play-activity".into();
    other_source["dedupe_key"] = "import:switch-play-activity:x".into();
    for bad in [other_platform, total, other_source] {
        let mixed = json!([day("0004000000cccc00", "2026-12-22"), bad]).to_string();
        let (status, body) = s.bearer("POST", "/v1/observations", &token, &mixed);
        assert_eq!(status, 403, "{body}");
        assert_eq!(body, json!({"error":"the 3DS token may only send 3DS play days"}));
    }
    let stored = s.host.db.query("SELECT COUNT(*) FROM observations", &[]).unwrap()[0].long(0);
    assert_eq!(stored, 2);
    assert_eq!(s.runs("import:3ds"), 2);

    // The receiver token's batches of the same rows leave no 3DS send.
    let batch = json!([day("0004000000dddd00", "2026-12-20")]).to_string();
    assert_eq!(s.bearer("POST", "/v1/observations", RECEIVER, &batch).0, 200);
    assert_eq!(s.runs("import:3ds"), 2);
    // The phone token cannot send them.
    assert_eq!(s.bearer("POST", "/v1/observations", PHONE, &batch).0, 403);

    // Every other route: a wrong token.
    for (method, path, body) in [
        ("POST", "/v1/restore", "[]"),
        ("GET", "/v1/export", ""),
        ("GET", "/v1/plays", ""),
        ("POST", "/v1/gpg", "{}"),
        ("POST", "/v1/report-session", ""),
        ("POST", "/v1/ea-session", "{}"),
        ("POST", "/v1/resolve", "{}"),
        ("POST", "/v1/setup", "{}"),
        ("POST", "/v1/server", r#"{"action":"pair-3ds"}"#),
        ("POST", "/v1/goals", "{}"),
        ("POST", "/v1/android-icon/com.example.game", ""),
    ] {
        let (status, answer) = s.bearer(method, path, &token, body);
        assert_eq!(status, 401, "{method} {path}: {answer}");
    }
    let (status, _) = s.send("GET", &format!("/?t={token}"), &[], "");
    assert_eq!(status, 401, "the report link");
}

/// The 3DS (like any client) sends the whole body, then reads the answer. A refused token is answered before the body is
/// read; the receiver then reads the rest, so closing doesn't reset the connection and lose the 401 (WP17 S3b: the
/// app's "pair again" depends on it).
#[test]
fn a_refused_large_body_still_gets_its_answer() {
    let s = server("refused-body");
    let batch = json!(
        (0..200)
            .map(|i| day("0004000000eeee00", &format!("2025-{:02}-{:02}", 1 + i % 12, 1 + i % 28)))
            .collect::<Vec<_>>()
    )
    .to_string();
    assert!(batch.len() > 50_000);
    for _ in 0..20 {
        let (status, _) = s.bearer("POST", "/v1/observations", "wrong", &batch);
        assert_eq!(status, 401);
        let (status, _) = s.bearer("POST", "/v1/gpg", PHONE, &batch);
        assert_eq!(status, 401);
    }
}
