//! Test-only host for golden/api. No external network services or production configuration.
use playd_core::{
    model::Observation,
    report::{html::SetupShown, server_panel::ServerStatus},
    zone::{Instant, Zone},
};
use playd_db::Db;
use playd_golden::{Value, read_json};
use playd_host::{Host, Ingest, Response, ServiceError, receiver};
use std::{net::TcpListener, sync::Arc};

struct Fixture {
    db: Db,
    ctx: Value,
    home: bool,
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
    fn ingest(&self, rows: Vec<Observation>) -> Result<Ingest, ServiceError> {
        if rows.iter().any(|r| r.dedupe_key.as_deref() == Some("fixture-failure")) {
            return Err(ServiceError::Failed);
        }
        Ok(Ingest {
            stored: rows.len(),
            duplicates: 0,
        })
    }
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
    let host = Fixture {
        home: mode != "shield",
        db: Db::open(path).unwrap(),
        ctx,
    };
    let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
    println!("{}", listener.local_addr().unwrap().port());
    receiver::serve(listener, Arc::new(host)).unwrap()
}
