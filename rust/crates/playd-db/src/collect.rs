//! The collect run's writes (`Db.commitSource`, `Db.recordRun` with the byte counters; WP16 R5a).
use crate::{Result, Tx, art};
use playd_core::{json::JsonObject, model::Observation};

pub use art::IngestResult;

/// `commitSource`: one source's observations and its new state, in the caller's transaction.
pub fn commit_source(tx: &Tx, source: &str, list: &[Observation], state: &JsonObject) -> Result<IngestResult> {
    let r = art::insert_rows(tx, list)?;
    art::put_state(tx, source, state)?;
    Ok(r)
}

/// One row of `runs` (`recordRun`), the network counters included; `None` is SQL null.
pub struct RunRecord<'a> {
    pub source: &'a str,
    pub started_at: &'a str,
    pub finished_at: &'a str,
    pub ok: bool,
    pub error: Option<&'a str>,
    pub count: Option<i64>,
    pub cpu_ms: Option<i64>,
    pub rx_bytes: Option<i64>,
    pub tx_bytes: Option<i64>,
}

/// `recordRun`'s statement. Kotlin drops a failure to record (the caller ignores the error the same way).
pub fn record(tx: &Tx, r: &RunRecord<'_>) -> Result<()> {
    tx.execute(
        "INSERT INTO runs(source, started_at, finished_at, ok, error, count, cpu_ms, rx_bytes, tx_bytes) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
        rusqlite::params![
            r.source,
            r.started_at,
            r.finished_at,
            i64::from(r.ok),
            r.error,
            r.count,
            r.cpu_ms,
            r.rx_bytes,
            r.tx_bytes
        ],
    )?;
    Ok(())
}
