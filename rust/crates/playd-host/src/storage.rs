//! Storage hooks of ReceiverServer. Runs are best effort and separate from the data transaction.
use crate::{Host, Response};
use playd_core::{
    ach::gpg,
    kt::to_long_or_null,
    model::{Kind, Observation},
    receiver::*,
};
use playd_db::{art, receiver as db};
use serde_json::json;
use std::{io, sync::Arc};

pub fn ingest(host: &dyn Host, rows: &[Observation]) -> playd_db::Result<art::IngestResult> {
    let result = host.db().write(|tx| art::insert_rows(tx, rows))?;
    if rows.iter().any(|o| o.source == "android") {
        let now = host.now().iso();
        let _ = host
            .db()
            .write(|tx| db::record_run(tx, "android", &now, &now, None, Some(result.stored), None));
    }
    if result.stored > 0 {
        host.request_derive();
        if rows.iter().any(|o| o.kind == Kind::Art) {
            host.db().write(|tx| art::replay_art(tx, host.now()))?;
        }
    }
    Ok(result)
}

/// A `runs` row for one accepted batch from a sender (the report's "Last send"); best effort, as the phone's.
pub fn record_send(host: &dyn Host, source: &str, stored: usize) {
    let now = host.now().iso();
    let _ = host
        .db()
        .write(|tx| db::record_run(tx, source, &now, &now, None, Some(stored), None));
}

pub fn store_gpg(host: &dyn Host, p: &gpg::Parsed) -> Result<Response, Response> {
    let start = host.now().iso();
    let result = host.db().write(|tx| db::commit_gpg(tx, p));
    let end = host.now().iso();
    let (error, count) = match &result {
        Ok((_, n)) => (None, Some(*n)),
        // Keep the JDBC class name for SQLite failures without storing the SQL or its arguments.
        Err(playd_db::Error::Sqlite(_)) => (Some("not stored: SQLiteException"), None),
        Err(_) => (Some("not stored: storage failed"), None),
    };
    let _ = host
        .db()
        .write(|tx| db::record_run(tx, gpg::RUN_SOURCE, &start, &end, error, count, None));
    let (stored, _) = result.map_err(|_| Response::error(500, "storage failed"))?;
    host.request_derive();
    Ok(Response::json(
        200,
        json!({"games":p.games,"achievements":p.achievements,"skipped":p.skipped,"stored":stored}),
    ))
}

pub fn export(head: &Head, host: Arc<dyn Host>) -> Result<Response, Response> {
    if !matches_token(&host.receiver_token(), head.bearer()) {
        return Err(UNAUTHORIZED.into());
    }
    let since = match head.query("since") {
        None => 0,
        Some(s) => to_long_or_null(&s)
            .filter(|v| *v >= 0)
            .ok_or_else(|| Response::error(400, "bad since"))?,
    };
    let limit = match head.query("limit") {
        None => 5000,
        Some(s) => to_long_or_null(&s)
            .filter(|v| (1..=i64::from(i32::MAX)).contains(v))
            .ok_or_else(|| Response::error(400, "bad limit"))?,
    };
    let page = host
        .db()
        .read(|c| db::page(c, since, limit))
        .map_err(|_| Response::error(500, "export failed"))?;
    Ok(Response::stream("application/x-ndjson; charset=utf-8", move |out| {
        host.db()
            .read(|c| db::export(c, since, page.last, out))
            .map_err(io::Error::other)
    })
    .header("X-Last-Id", page.last.to_string())
    .header("X-More", if page.more { "1" } else { "0" })
    .header("X-Count", page.count.to_string()))
}
