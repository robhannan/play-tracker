//! R1's acceptance (PLAN.md WP16): a fresh Rust database has the expected `sqlite_master` and `user_version`
//! (`rust/golden/schema/v<VERSION>.sql`), and Rust opens a database the Kotlin server made and reads it back
//! (`rust/golden/schema/kotlin-v19.db`). The Kotlin server wrote `v19.sql` and `kotlin-v19.db` (R1's `make.sh`, removed
//! with it after R8); they stay as the reference for databases it made. A schema change adds a migration and
//! `PLAYD_BLESS=1 cargo test -p playd-db --test database` writes the new version's `v<VERSION>.sql`.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, mpsc};

use playd_db::rusqlite::{Connection, params};
use playd_db::{Db, Error, VERSION};

fn golden(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../golden/schema")
        .join(name)
}

/// A directory of its own under the system's temporary directory, removed when dropped.
struct Scratch(PathBuf);

impl Scratch {
    fn new(name: &str) -> Scratch {
        static N: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "playd-db-{}-{}-{name}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Scratch(dir)
    }

    fn db(&self) -> PathBuf {
        self.0.join("play.db")
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// `sqlite_master` and `user_version` as R1's make.sh rendered them into v19.sql (the same SELECT).
fn render(conn: &Connection) -> String {
    let version: u32 = conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
    let mut st = conn
        .prepare(
            "SELECT '-- ' || type || ' ' || name || ' on ' || tbl_name || CASE WHEN sql IS NULL THEN '' ELSE char(10) || sql || ';' END \
             FROM sqlite_master ORDER BY type, name",
        )
        .unwrap();
    let rows: Vec<String> = st.query_map([], |r| r.get(0)).unwrap().map(Result::unwrap).collect();
    format!("PRAGMA user_version = {version};\n{}\n", rows.join("\n"))
}

/// `v<VERSION>.sql` without its header comment (empty when there is no such file yet).
fn golden_schema() -> String {
    let text = std::fs::read_to_string(golden(&format!("v{VERSION}.sql"))).unwrap_or_default();
    text.find("PRAGMA user_version")
        .map_or_else(String::new, |at| text[at..].to_string())
}

/// Every run of whitespace as one space, so only a change in content shows.
fn normalised(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

#[test]
fn a_fresh_database_has_the_kotlin_schema() {
    let dir = Scratch::new("fresh");
    let db = Db::open(dir.db()).unwrap();
    assert_eq!(db.user_version().unwrap(), VERSION);
    drop(db);

    let conn = Connection::open(dir.db()).unwrap();
    let ours = render(&conn);
    let theirs = golden_schema();
    if ours != theirs && playd_golden::blessing() {
        let header = format!(
            "-- The schema at user_version {VERSION}: sqlite_master of a fresh Rust database. Written by\n\
             -- `PLAYD_BLESS=1 cargo test -p playd-db --test database`; do not edit by hand.\n\n"
        );
        std::fs::write(golden(&format!("v{VERSION}.sql")), header + &ours).unwrap();
        return;
    }
    assert_eq!(normalised(&ours), normalised(&theirs));
    // Stricter than the acceptance asks: the stored CREATE text is byte for byte the golden file's.
    assert_eq!(ours, theirs);
    let mode: String = conn.query_row("PRAGMA journal_mode", [], |r| r.get(0)).unwrap();
    assert_eq!(mode, "wal");
}

#[test]
fn opening_again_changes_nothing() {
    let dir = Scratch::new("reopen");
    drop(Db::open(dir.db()).unwrap());
    let before = render(&Connection::open(dir.db()).unwrap());
    let db = Db::open(dir.db()).unwrap();
    assert_eq!(db.user_version().unwrap(), VERSION);
    drop(db);
    assert_eq!(render(&Connection::open(dir.db()).unwrap()), before);
}

/// A copy of the Kotlin server's database, opened by Rust.
fn kotlin_db(dir: &Scratch) -> Db {
    std::fs::copy(golden("kotlin-v19.db"), dir.db()).unwrap();
    Db::open(dir.db()).unwrap()
}

#[test]
fn rust_opens_the_kotlin_servers_database_and_reads_it_back() {
    let dir = Scratch::new("kotlin");
    let db = kotlin_db(&dir);
    assert_eq!(db.user_version().unwrap(), VERSION);
    assert_eq!(db.read(|c| Ok::<_, Error>(render(c))).unwrap(), golden_schema());

    let games: Vec<(i64, String)> = db
        .query("SELECT id, name FROM games ORDER BY id", &[])
        .unwrap()
        .iter()
        .map(|r| (r.long(0), r.string(1).unwrap()))
        .collect();
    assert_eq!(
        games,
        [
            (1, "Hades".to_string()),
            (2, "Native Game – Ünïcode 'quoted'".to_string()),
            (3, "Example Switch Game".to_string())
        ]
    );

    let days: Vec<String> = db
        .query(
            "SELECT game_id, platform, date, minutes, minutes_known, basis FROM play_days ORDER BY game_id, date",
            &[],
        )
        .unwrap()
        .iter()
        .map(|r| (0..r.len()).map(|i| r.string(i).unwrap()).collect::<Vec<_>>().join("|"))
        .collect();
    assert_eq!(
        days,
        ["1|mac|2026-12-15|6|1|sessions", "2|mac|2026-12-16|30|1|sessions"]
    );

    let sessions: Vec<String> = db
        .query(
            "SELECT id, game_id, platform, start, end, basis FROM sessions ORDER BY id",
            &[],
        )
        .unwrap()
        .iter()
        .map(|r| (0..r.len()).map(|i| r.string(i).unwrap()).collect::<Vec<_>>().join("|"))
        .collect();
    assert_eq!(
        sessions,
        [
            "1|1|mac|2026-12-15T20:00:00Z|2026-12-15T20:06:00Z|exact",
            "2|2|mac|2026-12-16T21:00:00Z|2026-12-16T21:30:00Z|exact"
        ]
    );

    let lifetime = db
        .query(
            "SELECT game_id, platform, minutes, first_played, as_of, at_least FROM lifetime_totals",
            &[],
        )
        .unwrap();
    assert_eq!(lifetime.len(), 1);
    let l = &lifetime[0];
    assert_eq!(
        (l.long(0), l.string(1).unwrap(), l.long(2)),
        (3, "switch".to_string(), 125)
    );
    assert!(l.is_null(3));
    assert_eq!(
        (l.string(4).unwrap(), l.long(5)),
        ("2026-12-17T10:00:00Z".to_string(), 0)
    );

    let aliases = db
        .query(
            "SELECT source, source_game_id, game_id, how FROM game_aliases ORDER BY source, source_game_id",
            &[],
        )
        .unwrap();
    assert_eq!(aliases.len(), 3);
    assert_eq!(aliases[0].string(0).as_deref(), Some("import:r1-fixture"));

    // Arguments bind as text: "mac" matches, and "2" finds the integer key through the column's affinity.
    let obs = db
        .query(
            "SELECT title, payload FROM observations WHERE source = ? AND id = ?",
            &["mac", "2"],
        )
        .unwrap();
    assert_eq!(obs.len(), 1);
    assert_eq!(obs[0].string(0).as_deref(), Some("Native Game – Ünïcode 'quoted'"));
    // The JVM's org.json wrote the payload in HashMap order: compare its fields, not its text (WP16 "Comparison rules").
    let payload = obs[0].string(1).unwrap();
    assert!(
        payload.starts_with('{') && payload.ends_with('}') && payload.len() == 61,
        "{payload}"
    );
    assert!(
        payload.contains(r#""start":"2026-12-16T21:00:00Z""#) && payload.contains(r#""end":"2026-12-16T21:30:00Z""#),
        "{payload}"
    );

    let state = db
        .query("SELECT state FROM source_state WHERE source = 'derive'", &[])
        .unwrap();
    assert_eq!(state[0].string(0).as_deref(), Some(r#"{"sig":"v2:3:3|tz=UTC"}"#));
}

#[test]
fn rust_writes_to_the_kotlin_servers_database() {
    let dir = Scratch::new("kotlin-write");
    let db = kotlin_db(&dir);
    db.write(|tx| {
        tx.execute(
            "INSERT OR IGNORE INTO observations(source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key) \
             VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
            params!["mac", "session", "2026-12-18T10:00:00Z", "com.example.hades", "Hades", "mac", "{}", "mac:r1-rust-0001"],
        )?;
        Ok::<_, Error>(())
    })
    .unwrap();
    drop(db);
    let db = Db::open(dir.db()).unwrap();
    assert_eq!(
        db.query("SELECT COUNT(*) FROM observations", &[]).unwrap()[0].long(0),
        4
    );
}

fn at_version(dir: &Scratch, version: u32) {
    let conn = Connection::open(dir.db()).unwrap();
    conn.execute_batch(&format!("CREATE TABLE t (x); PRAGMA user_version = {version};"))
        .unwrap();
}

#[test]
fn an_older_database_is_refused_and_left_alone() {
    let dir = Scratch::new("older");
    at_version(&dir, 18);
    let err = Db::open(dir.db()).err().expect("version 18 is refused");
    assert!(matches!(err, Error::TooOld { found: 18 }), "{err:?}");
    assert!(err.to_string().contains("start the Kotlin image once to upgrade"));
    let conn = Connection::open(dir.db()).unwrap();
    assert_eq!(
        conn.query_row("PRAGMA user_version", [], |r| r.get::<_, u32>(0))
            .unwrap(),
        18
    );
}

#[test]
fn a_newer_database_is_refused() {
    let dir = Scratch::new("newer");
    at_version(&dir, VERSION + 1);
    let err = Db::open(dir.db()).err().expect("a newer version is refused");
    assert!(
        matches!(err, Error::TooNew { found } if found == VERSION + 1),
        "{err:?}"
    );
}

fn count(db: &Db) -> i64 {
    db.query("SELECT COUNT(*) FROM games", &[]).unwrap()[0].long(0)
}

fn insert(tx: &playd_db::Tx, id: i64) -> Result<(), Error> {
    tx.execute("INSERT INTO games(id, name) VALUES(?, 'g')", [id])?;
    Ok(())
}

#[test]
fn nested_transactions_commit_together() {
    let dir = Scratch::new("nested-ok");
    let db = Db::open(dir.db()).unwrap();
    db.write(|tx| {
        insert(tx, 1)?;
        tx.nested(|tx| insert(tx, 2))?;
        // Inside the transaction, its own changes show.
        assert_eq!(tx.query("SELECT COUNT(*) FROM games", &[])?[0].long(0), 2);
        Ok::<_, Error>(())
    })
    .unwrap();
    assert_eq!(count(&db), 2);
}

#[test]
fn a_failed_inner_level_rolls_everything_back() {
    let dir = Scratch::new("nested-fail");
    let db = Db::open(dir.db()).unwrap();
    let out = db.write(|tx| {
        insert(tx, 1)?;
        // The outer level carries on after the inner one fails, as an Android caller may.
        let _ = tx.nested(|tx| {
            insert(tx, 2)?;
            Err::<(), _>(Error::Schema("inner failed".into()))
        });
        insert(tx, 3)
    });
    assert!(matches!(out, Err(Error::RolledBack)), "{out:?}");
    assert_eq!(count(&db), 0);
}

#[test]
fn a_failed_transaction_rolls_back() {
    let dir = Scratch::new("fail");
    let db = Db::open(dir.db()).unwrap();
    let out = db.write(|tx| {
        insert(tx, 1)?;
        insert(tx, 1) // primary key clash
    });
    assert!(matches!(out, Err(Error::Sqlite(_))), "{out:?}");
    assert_eq!(count(&db), 0);
    db.write(|tx| insert(tx, 1)).unwrap();
    assert_eq!(count(&db), 1);
}

#[test]
fn a_panic_in_a_transaction_rolls_back_and_the_database_stays_usable() {
    let dir = Scratch::new("panic");
    let db = Db::open(dir.db()).unwrap();
    let caught = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        db.write(|tx| {
            insert(tx, 1)?;
            panic!("boom");
            #[allow(unreachable_code)]
            Ok::<_, Error>(())
        })
    }));
    assert!(caught.is_err());
    assert_eq!(count(&db), 0);
    db.write(|tx| insert(tx, 1)).unwrap();
    assert_eq!(count(&db), 1);
}

#[test]
fn readers_see_the_last_commit_while_a_transaction_is_open() {
    let dir = Scratch::new("wal");
    let db = Arc::new(Db::open(dir.db()).unwrap());
    db.write(|tx| insert(tx, 1)).unwrap();
    let (inside, go_on) = (mpsc::channel(), mpsc::channel::<()>());
    let writer = {
        let db = Arc::clone(&db);
        std::thread::spawn(move || {
            db.write(|tx| {
                insert(tx, 2)?;
                inside.0.send(()).unwrap();
                go_on.1.recv().unwrap();
                Ok::<_, Error>(())
            })
            .unwrap();
        })
    };
    inside.1.recv().unwrap();
    // The writer holds an open transaction with a second row: a reader neither waits nor sees it.
    assert_eq!(count(&db), 1);
    go_on.0.send(()).unwrap();
    writer.join().unwrap();
    assert_eq!(count(&db), 2);
}

#[test]
#[should_panic(expected = "use Tx::nested")]
fn a_write_inside_a_write_on_one_thread_is_a_bug() {
    let dir = Scratch::new("reentrant");
    let db = Db::open(dir.db()).unwrap();
    let _ = db.write(|_| db.write(|tx| insert(tx, 1)));
}

#[test]
fn text_arguments_convert_by_affinity() {
    let dir = Scratch::new("binding");
    let db = Db::open(dir.db()).unwrap();
    db.write(|tx| insert(tx, 41)).unwrap();
    let rows = db
        .query("SELECT id + 1, typeof(?) FROM games WHERE id = ?", &["x", "41"])
        .unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].long(0), 42);
    assert_eq!(rows[0].string(1).as_deref(), Some("text"));
}
