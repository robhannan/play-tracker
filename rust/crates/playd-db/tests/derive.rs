//! Derive through a real database (WP16 R2a): the golden observations go into a fresh file, derive reads them back
//! (`read_derive_input`), and the tables `replace_derived` writes match the Kotlin server's (`rust/golden/derive/`). Also
//! `SessionRowsTest.aRebuildReplacesDerivedRowsAndKeepsWp8Rows` and the signature round trip.

use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};

use playd_core::derive::{self, session_sql};
use playd_core::json::org_json_string;
use playd_core::model::Observation;
use playd_core::zone::Zone;
use playd_db::derive::{derived_signature, read_derive_input, replace_derived, signature};
use playd_db::rusqlite::{Connection, params, types::ValueRef};
use playd_db::{Db, Error};
use playd_golden::{Row, TableRules, Value, assert_table, read_jsonl};

/// A directory of its own under the system's temporary directory, removed when dropped.
struct Scratch(PathBuf);

impl Scratch {
    fn new(name: &str) -> Scratch {
        static N: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "playd-db-derive-{}-{}-{name}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Scratch(dir)
    }

    fn open(&self) -> Db {
        Db::open(self.0.join("play.db")).unwrap()
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn text(r: &Row, k: &str) -> Option<String> {
    r.get(k).and_then(Value::as_str).map(str::to_string)
}

/// One observation row as the receiver stores it (ids 1, 2, … in file order).
fn insert(conn: &Connection, r: &Row) {
    conn.execute(
        "INSERT INTO observations(source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
        params![
            text(r, "source"),
            text(r, "kind"),
            text(r, "observed_at"),
            text(r, "source_game_id"),
            text(r, "title"),
            text(r, "platform"),
            org_json_string(&r["payload"]),
            text(r, "dedupe_key"),
        ],
    )
    .unwrap();
}

/// Every row of `table`, columns by name, as the corpus has them.
fn select(conn: &Connection, table: &str) -> Vec<Row> {
    let mut st = conn.prepare(&format!("SELECT * FROM {table}")).unwrap();
    let names: Vec<String> = st.column_names().map(|s| s.to_string()).collect();
    let mut rows = st.query([]).unwrap();
    let mut out = Vec::new();
    while let Some(r) = rows.next().unwrap() {
        let mut row = Row::new();
        for (i, name) in names.iter().enumerate() {
            let v = match r.get_ref(i).unwrap() {
                ValueRef::Null => Value::Null,
                ValueRef::Integer(n) => n.into(),
                ValueRef::Real(x) => x.into(),
                ValueRef::Text(t) => String::from_utf8_lossy(t).into_owned().into(),
                ValueRef::Blob(_) => panic!("{table}.{name}: a blob"),
            };
            row.insert(name.clone(), v);
        }
        out.push(row);
    }
    out
}

fn key(table: &str) -> &'static [&'static str] {
    match table {
        "games" => &["id"],
        "game_aliases" => &["source", "source_game_id"],
        "play_days" => &["game_id", "platform", "date"],
        "lifetime_totals" => &["game_id", "platform"],
        _ => &["id"],
    }
}

/// The derive pass the server runs: read, derive in the home zone, replace, all through the database.
fn rebuild(db: &Db) -> derive::DeriveResult {
    db.write(|tx| -> Result<_, Error> {
        let obs = read_derive_input(tx)?;
        let r = derive::run(&obs, &mut |_| {}, &Zone::london());
        let sig = signature(tx)?;
        replace_derived(tx, &r, &sig)?;
        Ok(r)
    })
    .unwrap()
}

fn check(set: &str) {
    let scratch = Scratch::new(set);
    let db = scratch.open();
    db.write(|tx| -> Result<(), Error> {
        for r in read_jsonl(&format!("derive/{set}/observations.jsonl")) {
            insert(tx, &r);
        }
        Ok(())
    })
    .unwrap();
    rebuild(&db);
    rebuild(&db); // a second rebuild replaces, it doesn't add
    db.write(|tx| -> Result<(), Error> {
        for table in ["games", "game_aliases", "play_days", "lifetime_totals", "sessions"] {
            let rows = select(tx, table);
            assert_table(
                &format!("derive/{set}/{table}.jsonl"),
                &rows,
                &TableRules {
                    key: key(table),
                    ..Default::default()
                },
            );
        }
        assert_eq!(derived_signature(tx)?, Some(signature(tx)?));
        Ok(())
    })
    .unwrap();
}

#[test]
fn synthetic_through_the_database_matches_the_kotlin_tables() {
    check("synthetic");
}

#[test]
fn handmade_through_the_database_matches_the_kotlin_tables() {
    check("handmade");
}

/// `PhoneFixtures.PHONE_BATCH`.
const PHONE_BATCH: &str = r#"[{"source":"android","kind":"session","observed_at":"2026-12-15T20:06:00Z","source_game_id":"com.example.puzzle","title":"Puzzle \"Quest\"","platform":"android","payload":{"start":"2026-12-15T20:00:00Z","end":"2026-12-15T20:06:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000001"},{"source":"android","kind":"session","observed_at":"2026-12-15T21:30:00Z","source_game_id":"com.example.racer","title":"Racer","platform":"android","payload":{"start":"2026-12-15T21:00:00Z","end":"2026-12-15T21:30:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000002"}]"#;

/// Source (also the platform), id, title, observed at, start, end.
type Session = (
    &'static str,
    &'static str,
    &'static str,
    &'static str,
    &'static str,
    Option<&'static str>,
);

/// `SessionRowsTest.mixed`: Mac and phone sessions, an open-then-closed pair, an away split, a backwards one and one still open.
const MIXED: [Session; 7] = [
    (
        "mac",
        "com.x",
        "Mac Game",
        "2026-12-15T19:00:00Z",
        "2026-12-15T18:00:00Z",
        Some("2026-12-15T18:30:00Z"),
    ),
    (
        "mac",
        "com.x",
        "Mac Game",
        "2026-12-15T23:00:00Z",
        "2026-12-15T22:50:00Z",
        Some("2026-12-15T22:40:00Z"),
    ),
    (
        "android",
        "com.example.puzzle",
        "Puzzle",
        "2026-12-15T20:01:00Z",
        "2026-12-15T20:00:00Z",
        None,
    ),
    (
        "android",
        "com.example.puzzle",
        "Puzzle",
        "2026-12-15T20:06:00Z",
        "2026-12-15T20:00:00Z",
        Some("2026-12-15T20:06:00Z"),
    ),
    (
        "android",
        "com.example.racer",
        "Racer",
        "2026-12-15T21:20:00Z",
        "2026-12-15T21:00:00Z",
        Some("2026-12-15T21:20:00Z"),
    ),
    (
        "android",
        "com.example.racer",
        "Racer",
        "2026-12-15T21:40:00Z",
        "2026-12-15T21:25:00Z",
        Some("2026-12-15T21:40:00Z"),
    ),
    (
        "android",
        "com.example.idle",
        "Idle",
        "2026-12-16T09:01:00Z",
        "2026-12-16T09:00:00Z",
        None,
    ),
];

fn strings(conn: &Connection, sql: &str) -> Vec<String> {
    let mut st = conn.prepare(sql).unwrap();
    st.query_map([], |r| r.get::<_, String>(0))
        .unwrap()
        .map(Result::unwrap)
        .collect()
}

#[test]
fn a_rebuild_replaces_derived_rows_and_keeps_wp8_rows() {
    let scratch = Scratch::new("sessions");
    let db = scratch.open();
    db.write(|tx| -> Result<(), Error> {
        // WP8's rows (not from observations) and a stale derived row from an earlier rebuild
        tx.execute_batch(
            "INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (NULL,'ps5','2026-12-14T18:00:00Z','2026-12-14T19:00:00Z','unknown_game');
             INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (7,'ps5','2026-12-14T20:00:00Z','2026-12-14T21:00:00Z','inferred');
             INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (9,'mac','2026-12-01T10:00:00Z','2026-12-01T11:00:00Z','exact');",
        )?;
        let phone = Observation::parse_array(PHONE_BATCH, true).unwrap();
        let mut rows: Vec<Row> = phone.iter().map(|o| o.to_json()).collect();
        for (src, id, title, at, start, end) in MIXED {
            let mut payload = serde_json::json!({ "start": start });
            if let Some(end) = end {
                payload["end"] = end.into();
            }
            let o = serde_json::json!({
                "source": src, "kind": "session", "observed_at": at, "source_game_id": id, "title": title,
                "platform": src, "payload": payload,
            });
            rows.push(o.as_object().unwrap().clone());
        }
        for r in &rows {
            insert(tx, r);
        }
        Ok(())
    })
    .unwrap();

    let r = rebuild(&db);
    assert_eq!(rebuild(&db), r); // a second rebuild gives the same table, not doubles

    db.write(|tx| -> Result<(), Error> {
        let rows = strings(
            tx,
            "SELECT ifnull(game_id,'')||'|'||platform||'|'||start||'|'||ifnull(end,'')||'|'||basis FROM sessions ORDER BY basis, start, platform",
        );
        let mut exact = r.sessions.clone();
        exact.sort_by(|a, b| (&a.start, &a.platform).cmp(&(&b.start, &b.platform)));
        let mut expected: Vec<String> =
            exact.iter().map(|s| format!("{}|{}|{}|{}|exact", s.game_id, s.platform, s.start, s.end)).collect();
        assert_eq!(expected.len(), 4);
        expected.push("7|ps5|2026-12-14T20:00:00Z|2026-12-14T21:00:00Z|inferred".into());
        expected.push("|ps5|2026-12-14T18:00:00Z|2026-12-14T19:00:00Z|unknown_game".into());
        assert_eq!(rows, expected);
        assert!(rows.iter().all(|r| !r.starts_with("9|"))); // the stale derived row went

        // The report's session list (ReportQueries.loadSessions) now has the phone's sessions, with their games.
        let report = strings(
            tx,
            &format!(
                "SELECT ifnull(game_id,'')||'|'||platform||'|'||start||'|'||ifnull(end,'')||'|'||basis FROM ({}) ORDER BY start",
                session_sql::REPORT_SELECT.replace('?', &session_sql::quote("2026-12-01"))
            ),
        );
        let racer = r.aliases.iter().find(|a| a.source == "android" && a.source_game_id == "com.example.racer").unwrap().game_id;
        assert!(report.contains(&format!("{racer}|android|2026-12-15T21:00:00Z|2026-12-15T21:30:00Z|exact")), "{report:?}");
        assert!(report.iter().all(|r| !r.ends_with("|unknown_game")));
        Ok(())
    })
    .unwrap();
}

#[test]
fn the_signature_counts_derive_inputs_and_is_kept_with_the_tables() {
    let scratch = Scratch::new("sig");
    let db = scratch.open();
    db.write(|tx| -> Result<(), Error> {
        assert_eq!(signature(tx)?, "v3:0:0");
        assert_eq!(derived_signature(tx)?, None);
        tx.execute_batch(
            "INSERT INTO observations(source, kind, observed_at, payload) VALUES('x','goal','2026-12-01T00:00:00Z','{}');
             INSERT INTO observations(source, kind, observed_at, source_game_id, payload) VALUES('steam','total','2026-12-01T00:00:00Z','1','{\"minutes\":5}');
             INSERT INTO source_state(source, state) VALUES('derive', 'not json');",
        )?;
        assert_eq!(signature(tx)?, "v3:1:2");
        assert_eq!(derived_signature(tx)?, None);
        tx.execute("UPDATE source_state SET state = '{}' WHERE source = 'derive'", [])?;
        assert_eq!(derived_signature(tx)?, Some(String::new()));
        Ok(())
    })
    .unwrap();
    rebuild(&db);
    db.write(|tx| -> Result<(), Error> {
        assert_eq!(derived_signature(tx)?, Some("v3:1:2".into()));
        assert_eq!(
            strings(tx, "SELECT state FROM source_state WHERE source = 'derive'"),
            ["{\"sig\":\"v3:1:2\"}"]
        );
        Ok(())
    })
    .unwrap();
}
