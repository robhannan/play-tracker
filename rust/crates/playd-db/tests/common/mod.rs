//! The handmade and synthetic golden databases built as the Kotlin server builds them (observations, seed rows, derive),
//! shared by the tests that read them back.
#![allow(dead_code)]

use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};

use playd_core::derive;
use playd_core::json::org_json_string;
use playd_core::zone::Zone;
use playd_db::derive::{read_derive_input, replace_derived, signature};
use playd_db::rusqlite::{Connection, params_from_iter, types::Value as Sql, types::ValueRef};
use playd_db::{Db, Error};
use playd_golden::{Row, Value, path, read_jsonl};

/// A directory of its own under the system's temporary directory, removed when dropped.
pub struct Scratch(PathBuf);

impl Scratch {
    pub fn new(name: &str) -> Scratch {
        static N: AtomicUsize = AtomicUsize::new(0);
        let n = N.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("playd-db-story-{}-{n}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Scratch(dir)
    }

    pub fn open(&self) -> Db {
        Db::open(self.0.join("play.db")).unwrap()
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// A corpus value as SQLite stores it: whole numbers as integers, other numbers as reals, objects as their JSON text.
pub fn sql(v: &Value) -> Sql {
    match v {
        Value::Null => Sql::Null,
        Value::Bool(b) => Sql::Integer(i64::from(*b)),
        Value::Number(n) => n.as_i64().map_or_else(|| Sql::Real(n.as_f64().unwrap()), Sql::Integer),
        Value::String(s) => Sql::Text(s.clone()),
        other => Sql::Text(org_json_string(other)),
    }
}

/// Inserts rows by column name, in file order.
pub fn insert_rows(conn: &Connection, table: &str, rows: &[Row]) {
    for r in rows {
        let cols: Vec<&str> = r.keys().map(String::as_str).collect();
        let marks = vec!["?"; cols.len()].join(", ");
        let sql_text = format!("INSERT INTO {table}({}) VALUES({marks})", cols.join(", "));
        conn.execute(&sql_text, params_from_iter(r.values().map(sql))).unwrap();
    }
}

pub fn observation(r: &Row) -> Row {
    let mut out = r.clone();
    out.insert("payload".into(), Value::String(org_json_string(&r["payload"])));
    out
}

pub fn select(conn: &Connection, table: &str) -> Vec<Row> {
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

/// Observations, seed rows, derive, recompute: the server's order after a collect run.
pub fn build(set: &str) -> (Scratch, Db) {
    let scratch = Scratch::new(set);
    let db = scratch.open();
    db.write(|tx| -> Result<(), Error> {
        let obs: Vec<Row> = read_jsonl(&format!("derive/{set}/observations.jsonl"))
            .iter()
            .map(observation)
            .collect();
        insert_rows(tx, "observations", &obs);
        let seed = path(&format!("derive/{set}/seed"));
        if seed.is_dir() {
            for table in ["achievements", "ach_items", "art", "runs"] {
                if seed.join(format!("{table}.jsonl")).exists() {
                    insert_rows(tx, table, &read_jsonl(&format!("derive/{set}/seed/{table}.jsonl")));
                }
            }
        }
        let input = read_derive_input(tx)?;
        let r = derive::run(&input, &mut |_| {}, &Zone::london());
        let sig = signature(tx)?;
        replace_derived(tx, &r, &sig)?;
        Ok(())
    })
    .unwrap();
    (scratch, db)
}
