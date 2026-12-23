//! The SHIELD library (WP16 R8) on the Mac, with a fake [`Shell`] in place of the Kotlin one.
//!
//! The upgrade test opens a database written by the Kotlin code (R1's `kotlin-v19.db`, made by the Kotlin server
//! through `Db.create`, the same SQL Android's `SQLiteOpenHelper.onCreate` runs) with the `android_metadata` table
//! Android's SQLite adds to every database it opens, in both journal modes Android leaves a file in. The installed app's
//! `databases/play.db` is that file.
use playd_android::shell::Shell;
use playd_android::status::Job;
use playd_android::{App, Config};
use playd_db::rusqlite::Connection;
use playd_db::rusqlite::types::ValueRef;
use playd_host::Host;
use serde_json::Value;
use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};

/// The journal sink is process-wide, so the tests run one at a time.
static SERIAL: Mutex<()> = Mutex::new(());

fn serial() -> MutexGuard<'static, ()> {
    SERIAL.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Default)]
struct FakeShell {
    secrets: Mutex<BTreeMap<String, String>>,
    calls: Mutex<Vec<String>>,
    log: Mutex<Vec<String>>,
}

impl FakeShell {
    fn with(secrets: &[(&str, &str)]) -> Arc<FakeShell> {
        let s = FakeShell::default();
        for (k, v) in secrets {
            s.secrets.lock().unwrap().insert(k.to_string(), v.to_string());
        }
        Arc::new(s)
    }
    fn calls(&self) -> Vec<String> {
        self.calls.lock().unwrap().clone()
    }
    fn logged(&self) -> Vec<String> {
        self.log.lock().unwrap().clone()
    }
    fn call(&self, c: String) {
        self.calls.lock().unwrap().push(c)
    }
}

impl Shell for FakeShell {
    fn secret_get(&self, key: &str) -> Option<String> {
        self.secrets.lock().unwrap().get(key).cloned()
    }
    fn secret_put(&self, key: &str, value: &str) -> Result<(), String> {
        if key == "fail.me" {
            return Err("IllegalStateException".into());
        }
        self.secrets.lock().unwrap().insert(key.into(), value.into());
        Ok(())
    }
    fn secret_remove(&self, key: &str) {
        self.secrets.lock().unwrap().remove(key);
    }
    fn secret_has(&self, key: &str) -> bool {
        self.secrets.lock().unwrap().contains_key(key)
    }
    fn book_soon(&self, why: &str) {
        self.call(format!("soon {why}"))
    }
    fn book_refresh(&self, console: &str, delay_ms: i64, _at_ms: i64, ps5: bool) -> bool {
        self.call(format!("refresh {console} {delay_ms} {ps5}"));
        true
    }
    fn catch_up(&self, waiting: i32, what: Option<&str>, running_job: i32) {
        self.call(format!("catch-up {waiting} {what:?} {running_job}"))
    }
    fn log(&self, msg: &str) {
        self.log.lock().unwrap().push(msg.to_string())
    }
    fn traffic(&self, sent: bool) -> i64 {
        if sent { 1_000 } else { 2_000 }
    }
    fn reencode_icon(&self, png: &[u8]) -> Option<Vec<u8>> {
        self.call(format!("icon {}", png.len()));
        None
    }
}

fn temp(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("playd-android-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(d.join("files")).unwrap();
    std::fs::create_dir_all(d.join("databases")).unwrap();
    d
}

fn corpus_db() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../golden/schema/kotlin-v19.db")
}

/// `databases/play.db` as the Kotlin app leaves it: the Kotlin schema and rows, plus Android's `android_metadata`, in
/// `journal` mode (`wal` with Android 9+'s compatibility WAL, `delete` or `truncate` otherwise).
fn shield_db(dir: &Path, journal: &str) -> PathBuf {
    let path = dir.join("databases/play.db");
    std::fs::copy(corpus_db(), &path).unwrap();
    let c = Connection::open(&path).unwrap();
    c.execute_batch("CREATE TABLE android_metadata (locale TEXT); INSERT INTO android_metadata VALUES ('en_GB');")
        .unwrap();
    let mode: String = c
        .query_row(&format!("PRAGMA journal_mode={journal}"), [], |r| r.get(0))
        .unwrap();
    assert_eq!(mode, journal);
    path
}

fn config(dir: &Path, db: PathBuf) -> Config {
    Config {
        files_dir: dir.join("files"),
        db_path: db,
        debug: false,
        build_steam_id: "76561190000000001".into(),
    }
}

fn rows(c: &Connection, sql: &str) -> Vec<String> {
    let mut st = c.prepare(sql).unwrap();
    let n = st.column_count();
    st.query_map([], |r| {
        Ok((0..n)
            .map(|i| match r.get_ref(i).unwrap() {
                ValueRef::Text(t) => String::from_utf8_lossy(t).into_owned(),
                v => format!("{v:?}"),
            })
            .collect::<Vec<_>>()
            .join("|"))
    })
    .unwrap()
    .map(Result::unwrap)
    .collect()
}

const TABLES: [&str; 6] = [
    "SELECT * FROM observations ORDER BY id",
    "SELECT * FROM games ORDER BY id",
    "SELECT * FROM game_aliases ORDER BY 1, 2",
    "SELECT * FROM play_days ORDER BY 1, 2, 3",
    "SELECT * FROM sessions ORDER BY 1, 2, 3",
    "SELECT * FROM sqlite_master WHERE name <> 'android_metadata' ORDER BY type, name",
];

#[test]
fn an_installed_apps_database_upgrades_in_place() {
    let _s = serial();
    let before = Connection::open(corpus_db()).unwrap();
    let expected: Vec<Vec<String>> = TABLES.iter().map(|q| rows(&before, q)).collect();
    drop(before);
    for journal in ["wal", "delete", "truncate"] {
        let dir = temp(&format!("upgrade-{journal}"));
        let db = shield_db(&dir, journal);
        let app = Arc::new(App::new(config(&dir, db.clone()), FakeShell::with(&[])));
        let host = app.host().expect("the Kotlin database opens");
        assert_eq!(host.db().user_version().unwrap(), 19, "{journal}");
        // The start-up derive finds nothing changed since the Kotlin derive (same signature) and leaves the tables alone.
        app.derive_now();
        let c = Connection::open(&db).unwrap();
        for (q, want) in TABLES.iter().zip(&expected) {
            assert_eq!(&rows(&c, q), want, "{journal}: {q}");
        }
        assert_eq!(rows(&c, "SELECT locale FROM android_metadata"), vec!["en_GB"]);
        let mode: String = c.query_row("PRAGMA journal_mode", [], |r| r.get(0)).unwrap();
        assert_eq!(
            mode, "wal",
            "the library keeps the file in WAL, as Android's compatibility mode does"
        );
        // And it is the app's database from here on: a new observation is stored and derived.
        let status: Value = serde_json::from_str(&app.status(Job::default())).unwrap();
        assert_eq!(status["observations"], 3);
        host.db()
            .write(|tx| {
                tx.execute(
                    "INSERT INTO observations (source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key) \
                     VALUES ('mac', 'session', '2026-12-20T10:00:00Z', 'hades', 'Hades', 'mac', \
                     '{\"start\":\"2026-12-20T09:00:00Z\",\"end\":\"2026-12-20T10:00:00Z\"}', 'r8-upgrade')",
                    [],
                )?;
                Ok::<_, playd_db::Error>(())
            })
            .unwrap();
        app.derive_now();
        assert_eq!(
            rows(&c, "SELECT count(*) FROM sessions WHERE game_id = 1"),
            vec!["Integer(2)"],
            "{journal}"
        );
        drop(c);
        drop(app);
        // Android's SQLite (the Kotlin app, if it is ever installed again) still reads it.
        let again = Connection::open(&db).unwrap();
        let v: u32 = again.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(v, 19);
    }
}

#[test]
fn a_new_install_gets_the_schema() {
    let _s = serial();
    let dir = temp("fresh");
    let app = Arc::new(App::new(
        config(&dir, dir.join("databases/play.db")),
        FakeShell::with(&[]),
    ));
    let host = app.host().unwrap();
    assert_eq!(host.db().user_version().unwrap(), 19);
    let status: Value = serde_json::from_str(&app.status(Job::default())).unwrap();
    assert_eq!(status["status"]["updated"], "No data collected yet");
    assert_eq!(status["status"]["state"], "waiting");
    assert_eq!(status["observations"], 0);
    assert_eq!(status["job"], Value::Null);
}

fn http(port: u16, req: &str) -> String {
    let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
    s.write_all(req.as_bytes()).unwrap();
    let mut out = String::new();
    s.read_to_string(&mut out).unwrap();
    out
}

#[test]
fn the_receiver_serves_the_shields_routes() {
    let _s = serial();
    let dir = temp("receiver");
    let token = "0".repeat(64);
    let shell = FakeShell::with(&[("receiver.token", &token), ("phone.token", &"1".repeat(64))]);
    let app = Arc::new(App::new(config(&dir, shield_db(&dir, "wal")), shell.clone()));
    assert!(app.start_receiver(0));
    assert!(app.start_receiver(0), "a second start keeps the listener");
    let port = app.receiver_port().unwrap();

    assert!(http(port, "GET /v1/health HTTP/1.1\r\nHost: x\r\n\r\n").ends_with("{\"ok\":true}"));
    // The report link signs the browser in with the token from the Keystore store.
    let r = http(port, &format!("GET /?t={token} HTTP/1.1\r\nHost: x\r\n\r\n"));
    assert!(r.starts_with("HTTP/1.1 303"), "{r}");
    // The home server's routes are not on the SHIELD.
    let r = http(
        port,
        "POST /v1/sign-in HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\n{}",
    );
    assert!(r.starts_with("HTTP/1.1 404"), "{r}");
    // The TV's nudge books job 5 through JobScheduler: three minutes on, PSN forced for a PS5.
    let body = "{\"console\":\"ps5\"}";
    let r = http(
        port,
        &format!(
            "POST /v1/refresh HTTP/1.1\r\nHost: x\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        ),
    );
    assert!(r.starts_with("HTTP/1.1 200"), "{r}");
    assert!(
        shell.calls().contains(&"refresh ps5 180000 true".to_string()),
        "{:?}",
        shell.calls()
    );
    // An early run started a minute ago: the next nudge waits for the ten-minute cooldown.
    let host = app.host().unwrap();
    host.early_run_started(playd_android::host::from_millis(
        playd_android::host::millis(host.now()) - 60_000,
    ));
    let body = "{\"console\":\"xbox\"}";
    http(
        port,
        &format!(
            "POST /v1/refresh HTTP/1.1\r\nHost: x\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        ),
    );
    let last = shell.calls().last().unwrap().clone();
    let delay: i64 = last.split(' ').nth(2).unwrap().parse().unwrap();
    assert!((539_000..=540_000).contains(&delay), "{last}");
    assert!(shell.logged().contains(&format!("receiver listening on {port}")));

    app.stop_receiver();
    std::thread::sleep(std::time::Duration::from_millis(200));
    assert!(
        std::net::TcpListener::bind(("0.0.0.0", port)).is_ok(),
        "the port is free again after stop"
    );
}

#[test]
fn the_shield_host_differs_from_the_server_where_android_does() {
    let _s = serial();
    let dir = temp("host");
    let shell = FakeShell::with(&[]);
    let app = Arc::new(App::new(config(&dir, shield_db(&dir, "wal")), shell.clone()));
    let host = app.host().unwrap();
    assert!(!host.sign_in_by_code());
    assert!(host.server_status().is_none());
    assert_eq!(host.zone().id(), "Europe/London");
    assert_eq!((host.rx_bytes(), host.tx_bytes()), (2_000, 1_000));
    // The build's Steam id is the fallback until Settings saves one.
    let shown = host.setup_shown();
    assert_eq!(
        shown.get("steam.id").cloned().flatten().as_deref(),
        Some("76561190000000001")
    );
    host.secrets().put("steam.id", "76561190000000002");
    assert_eq!(playd_host::sources::steam_id(&*host), "76561190000000002");
    // Icons go to Android's codec; names outside the store's rule never reach Kotlin.
    assert_eq!(host.reencode_icon(&[1, 2, 3]), None);
    assert!(shell.calls().contains(&"icon 3".to_string()));
    assert_eq!(host.secrets().get("../x"), None);
    host.secrets().put("fail.me", "v");
    assert!(
        shell
            .logged()
            .contains(&"secret fail.me not stored: IllegalStateException".to_string())
    );
    host.book_soon("a test");
    assert!(shell.calls().contains(&"soon a test".to_string()));
}

#[test]
fn the_inbox_goes_into_the_keystore_store_and_is_deleted() {
    let _s = serial();
    let dir = temp("inbox");
    let inbox = dir.join("files/inbox");
    std::fs::create_dir_all(&inbox).unwrap();
    std::fs::write(inbox.join("steam.apikey"), "FIXTURE-KEY\n").unwrap();
    std::fs::write(inbox.join("Bad Name"), "x").unwrap();
    std::fs::write(inbox.join("empty.key"), "").unwrap();
    std::fs::write(inbox.join(".in-progress"), "x").unwrap();
    std::fs::write(inbox.join("fail.me"), "x").unwrap();
    let shell = FakeShell::with(&[]);
    let app = App::new(config(&dir, dir.join("databases/play.db")), shell.clone());
    assert_eq!(app.ingest_inbox(), 1);
    assert_eq!(shell.secret_get("steam.apikey").as_deref(), Some("FIXTURE-KEY"));
    let left: Vec<String> = std::fs::read_dir(&inbox)
        .unwrap()
        .map(|e| e.unwrap().file_name().into_string().unwrap())
        .collect();
    assert_eq!(left, vec![".in-progress"]);
    let log = shell.logged();
    for line in [
        "inbox: discarded a file with an invalid name",
        "inbox: empty.key is empty, too big or not UTF-8; deleted",
        "inbox: stored steam.apikey",
        "inbox: could not store fail.me (IllegalStateException); plaintext deleted anyway",
    ] {
        assert!(log.contains(&line.to_string()), "{line}: {log:?}");
    }
    assert!(log.iter().all(|l| !l.contains("FIXTURE-KEY")), "no value is logged");
}

#[test]
fn a_collect_run_without_keys_records_its_runs_and_asks_nothing_outside() {
    let _s = serial();
    let dir = temp("collect");
    let shell = FakeShell::with(&[]);
    let db = shield_db(&dir, "wal");
    let app = App::new(
        Config {
            build_steam_id: String::new(),
            ..config(&dir, db.clone())
        },
        shell.clone(),
    );
    app.collect(false, 1, false);
    let c = Connection::open(&db).unwrap();
    let runs = rows(
        &c,
        "SELECT source, ok, error, rx_bytes, tx_bytes FROM runs WHERE source <> 'derive' ORDER BY rowid",
    );
    assert_eq!(
        runs[..4],
        [
            "steam|Integer(0)|steam.apikey not set|Integer(0)|Integer(0)",
            "psn|Integer(0)|PSN needs a new NPSSO|Integer(0)|Integer(0)",
            "nintendo|Integer(0)|nintendo.session not set|Integer(0)|Integer(0)",
            "xbox|Integer(0)|xbox.openxbl not set|Integer(0)|Integer(0)",
        ],
        "{runs:?}"
    );
    // An early run (job 5) starts the cooldown the next nudge counts from.
    app.collect(true, 5, true);
    app.stop_collect();
}

#[test]
fn the_status_screen_and_its_qr_codes() {
    let _s = serial();
    let dir = temp("status");
    let token = "a".repeat(64);
    let shell = FakeShell::with(&[("receiver.token", &token), ("phone.token", &"b".repeat(64))]);
    let app = Arc::new(App::new(config(&dir, shield_db(&dir, "wal")), shell.clone()));
    let job = Job {
        last_start_ms: 1_766_400_000_000, // 2025-12-22T10:40:00Z
        interval_ms: 3_600_000,
        flex_ms: 900_000,
    };
    let s: Value = serde_json::from_str(&app.status(job)).unwrap();
    assert_eq!(s["observations"], 3);
    assert_eq!(s["job"]["next_from"], "11:25");
    assert_eq!(s["job"]["next_to"], "11:40");
    assert!(
        s["job"]["last"].as_str().unwrap().starts_with("Mon 22 Dec 10:40 ("),
        "{}",
        s["job"]
    );
    assert_eq!(s["status"]["per_day"].as_array().unwrap().len(), 7);

    let q: Value = serde_json::from_str(&app.qr("report", Some("192.168.1.40"))).unwrap();
    assert_eq!(q["host"], "192.168.1.40");
    let rows = q["rows"].as_array().unwrap();
    assert!(rows.len() >= 21 && rows.iter().all(|r| r.as_str().unwrap().len() == rows.len()));
    let q: Value = serde_json::from_str(&app.qr("tailscale", None)).unwrap();
    assert_eq!(q["error"], "tailscale");
    shell.secret_put("tailscale.host", "tv.tail1234.ts.net").unwrap();
    let q: Value = serde_json::from_str(&app.qr("tailscale", None)).unwrap();
    assert_eq!(q["host"], "tv.tail1234.ts.net");
    let q: Value = serde_json::from_str(&app.qr("pair", Some("8.8.8.8"))).unwrap();
    assert_eq!(q["error"], "qr", "pairing needs a private address");
    assert!(serde_json::from_str::<Value>(&app.qr("pair", Some("10.0.0.5"))).unwrap()["rows"].is_array());
    shell.secret_remove("receiver.token");
    let q: Value = serde_json::from_str(&app.qr("report", Some("192.168.1.40"))).unwrap();
    assert_eq!(q["error"], "token");
    assert!(shell.logged().iter().all(|l| !l.contains(&token)));

    // The 3DS's pairing code (WP17): text, not a QR code, and the token made with the first one.
    let q: Value = serde_json::from_str(&app.qr("3ds", Some("8.8.8.8"))).unwrap();
    assert_eq!(q["error"], "address");
    assert!(shell.secret_get("3ds.token").is_none());
    let q: Value = serde_json::from_str(&app.qr("3ds", Some("10.0.0.5"))).unwrap();
    assert_eq!(q["address"], "10.0.0.5:8473");
    assert_eq!(q["minutes"], 10);
    let code = q["code"].as_str().unwrap().to_string();
    assert_eq!(code.len(), 9);
    let three_ds = shell.secret_get("3ds.token").unwrap();
    assert_eq!(three_ds.len(), 64);
    let logged = shell.logged();
    assert!(logged.iter().any(|l| l.contains("3DS pairing code made")), "{logged:?}");
    assert!(logged.iter().all(|l| !l.contains(&code) && !l.contains(&three_ds)));
}
