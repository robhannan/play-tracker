//! Test-only host for golden/api. No external network services or production configuration.
use playd_core::{
    ach::story_results,
    derive,
    report::{html::SetupShown, server_panel::ServerStatus},
    zone,
    zone::{Instant, Zone},
};
use playd_db::{Db, derive as tables, receiver::record_run, story::DbStoryStore};
use playd_golden::{Value, read_json};
use playd_host::{Host, Response, ServiceError, receiver};
use std::sync::atomic::{AtomicBool, Ordering};
use std::{net::TcpListener, sync::Arc};

struct Fixture {
    db: Db,
    ctx: Value,
    home: bool,
    queued: AtomicBool,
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
        Zone::region(&text(&self.ctx["zone"])).unwrap()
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
            observations: s["observations"].as_i64().unwrap(),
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
    fn search(&self, title: &str) -> Result<String, ServiceError> {
        Ok(format!("fixture result for {title}"))
    }
    fn request_derive(&self) {
        self.queued.store(true, Ordering::Release);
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
    let host = Arc::new(Fixture {
        queued: AtomicBool::new(false),
        home: mode != "shield",
        db: Db::open(path).unwrap(),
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
