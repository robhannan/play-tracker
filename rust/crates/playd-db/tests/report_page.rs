//! The main report page (WP16 R3a): the handmade golden database read with `ReportQueries.load` at the corpus clock and
//! zone, rendered as the Kotlin `Golden.kt` renders it, must match `pages/report.html` (the SHIELD's receiver) and
//! `pages/report-server.html` (the home server, with Settings' "This server") byte for byte after the README's
//! normalising (the CSRF meta).

mod common;

use std::collections::BTreeMap;

use common::build;
use playd_core::ach::story_results;
use playd_core::report::html::{self, SetupShown};
use playd_core::report::server_panel::ServerStatus;
use playd_core::zone::{Instant, Zone};
use playd_db::Error;
use playd_db::report_queries;
use playd_db::story::DbStoryStore;
use playd_golden::{Value, assert_html, read_json};

fn text(v: &Value) -> String {
    v.as_str().expect("a string").to_string()
}

fn instant(v: &Value) -> Instant {
    Instant::parse(v.as_str().expect("a time")).expect("an instant")
}

#[test]
fn the_report_pages_match_the_kotlin_output() {
    let ctx = read_json("pages/context.json");
    let (_scratch, db) = build("handmade");
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))
        .unwrap();
    let zone = Zone::region(ctx["zone"].as_str().unwrap()).unwrap();
    let now = instant(&ctx["now"]);
    let expected: Vec<String> = ctx["expected_sources"].as_array().unwrap().iter().map(text).collect();
    let expected: Vec<&str> = expected.iter().map(String::as_str).collect();
    let data = db
        .read(|c| -> Result<_, Error> { report_queries::load(c, now, &zone, &expected) })
        .unwrap();
    let setup: SetupShown = ctx["setup"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(k, v)| (k.clone(), v.as_str().map(str::to_string)))
        .collect::<BTreeMap<_, _>>();
    let s = &ctx["server_status"];
    let server = ServerStatus {
        urls: s["urls"].as_array().unwrap().iter().map(text).collect(),
        last_run: Some(instant(&s["last_run"])),
        next_run: Some(instant(&s["next_run"])),
        observations: s["observations"].as_i64().unwrap(),
        db_bytes: s["db_bytes"].as_i64().unwrap(),
        log: s["log"].as_array().unwrap().iter().map(text).collect(),
        zone: Zone::region(s["zone"].as_str().unwrap()).unwrap(),
        zone_from_settings: s["zone_from_settings"].as_bool().unwrap(),
        default_zone: Zone::region(s["default_zone"].as_str().unwrap()).unwrap(),
    };
    let csrf = text(&ctx["csrf"]);
    assert_html(
        "pages/report.html",
        &html::render(&data, &csrf, &zone, Some(&setup), None),
    );
    assert_html(
        "pages/report-server.html",
        &html::render(&data, &csrf, &zone, Some(&setup), Some(&server)),
    );
}
