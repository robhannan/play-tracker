//! Storage shared by the receiver and the later collection phases.
use crate::{Result, Tx, art, report_queries};
use playd_core::{ach::gpg, json::org_json_string, model::GameKey};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use std::io::Write;

pub fn record_run(
    tx: &Tx,
    source: &str,
    start: &str,
    end: &str,
    error: Option<&str>,
    count: Option<usize>,
    cpu: Option<i64>,
) -> Result<()> {
    tx.execute(
        "INSERT INTO runs(source, started_at, finished_at, ok, error, count, cpu_ms) VALUES(?,?,?,?,?,?,?)",
        params![source, start, end, error.is_none(), error, count.map(|n| n as i64), cpu],
    )?;
    Ok(())
}

/// All three sets of rows commit together. Count new items, not updates to existing ones.
pub fn commit_gpg(tx: &Tx, p: &gpg::Parsed) -> Result<(usize, usize)> {
    let count = || {
        tx.query_row("SELECT COUNT(*) FROM ach_items WHERE source = ?", [gpg::SOURCE], |r| {
            r.get::<_, i64>(0)
        })
    };
    let before = count()?;
    let stored = art::insert_rows(tx, &p.totals)?.stored;
    let mut games = tx.prepare_cached(
        "INSERT INTO achievements(source, source_game_id, earned, total, points_earned, points_total, completed, last_unlock, detail_json, fetched_at, status)
         VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_game_id) DO UPDATE SET
         earned=excluded.earned,total=excluded.total,points_earned=excluded.points_earned,points_total=excluded.points_total,
         completed=excluded.completed,last_unlock=excluded.last_unlock,detail_json=excluded.detail_json,fetched_at=excluded.fetched_at,status=excluded.status
         WHERE (earned,total,points_earned,points_total,completed,last_unlock,detail_json,status) IS NOT
         (excluded.earned,excluded.total,excluded.points_earned,excluded.points_total,excluded.completed,excluded.last_unlock,excluded.detail_json,excluded.status)")?;
    for g in &p.rows {
        let detail = g.detail.as_ref().map(|d| org_json_string(&Value::Object(d.clone())));
        games.execute(params![
            g.source,
            g.source_game_id,
            g.earned,
            g.total,
            g.points_earned,
            g.points_total,
            g.completed(),
            g.last_unlock,
            detail,
            g.fetched_at,
            g.status
        ])?;
    }
    let mut items = tx.prepare_cached(
        "INSERT INTO ach_items(source,source_game_id,ach_id,name,description,earned,earned_at,rarity,hidden,grp,fetched_at,icon,icon_locked)
         VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(source,source_game_id,ach_id) DO UPDATE SET
         name=excluded.name,description=excluded.description,earned=excluded.earned,earned_at=excluded.earned_at,
         rarity=COALESCE(excluded.rarity,ach_items.rarity),hidden=excluded.hidden,grp=excluded.grp,fetched_at=excluded.fetched_at,
         icon=COALESCE(excluded.icon,ach_items.icon),icon_locked=COALESCE(excluded.icon_locked,ach_items.icon_locked)")?;
    for i in &p.items {
        items.execute(params![
            i.source,
            i.source_game_id,
            i.ach_id,
            i.name,
            i.description,
            i.earned,
            i.earned_at,
            i.rarity,
            i.hidden,
            i.group,
            i.fetched_at,
            i.icon,
            i.icon_locked
        ])?;
    }
    Ok((stored, (count()? - before) as usize))
}

pub fn known_package(conn: &Connection, pkg: &str) -> Result<bool> {
    let k = GameKey::new("android", pkg);
    Ok(report_queries::is_known_key(conn, &k)?
        || report_queries::hidden_games(conn)?.iter().any(|g| g.keys.contains(&k)))
}

pub fn save_icon(tx: &Tx, pkg: &str, png: &[u8]) -> Result<()> {
    tx.execute(
        "INSERT OR REPLACE INTO android_icons(package,png) VALUES(?,?)",
        params![pkg, png],
    )?;
    Ok(())
}

pub fn read_icon(conn: &Connection, pkg: &str) -> Result<Option<Vec<u8>>> {
    Ok(conn
        .query_row("SELECT png FROM android_icons WHERE package=?", [pkg], |r| r.get(0))
        .optional()?)
}

pub struct Page {
    pub last: i64,
    pub count: usize,
    pub more: bool,
}

/// Only read lengths to decide the cut. A later append cannot change the selected id range.
pub fn page(conn: &Connection, since: i64, limit: i64) -> Result<Page> {
    let limit = limit.clamp(1, 5000);
    let mut stmt = conn.prepare(
        "SELECT id,length(CAST(source AS BLOB))+length(CAST(kind AS BLOB))+length(CAST(observed_at AS BLOB))+
         ifnull(length(CAST(source_game_id AS BLOB)),0)+ifnull(length(CAST(title AS BLOB)),0)+ifnull(length(CAST(platform AS BLOB)),0)+
         length(CAST(payload AS BLOB))+ifnull(length(CAST(dedupe_key AS BLOB)),0) FROM observations WHERE id>? ORDER BY id LIMIT ?")?;
    let mut rows = stmt.query(params![since, limit + 1])?;
    let mut page = Page {
        last: since,
        count: 0,
        more: false,
    };
    let mut bytes = 0;
    while let Some(row) = rows.next()? {
        bytes += row.get::<_, i64>(1)? + 160;
        if page.count == limit as usize || (page.count > 0 && bytes > 2 * 1024 * 1024) {
            page.more = true;
            break;
        }
        page.last = row.get(0)?;
        page.count += 1;
    }
    Ok(page)
}

pub fn export(conn: &Connection, since: i64, last: i64, out: &mut dyn Write) -> Result<()> {
    let mut stmt = conn.prepare(
        "SELECT id, source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key
         FROM observations WHERE id > ? AND id <= ? ORDER BY id",
    )?;
    let mut rows = stmt.query([since, last])?;
    while let Some(r) = rows.next()? {
        let raw = r.get::<_, String>(7)?;
        let payload = match serde_json::from_str(&raw) {
            Ok(o @ Value::Object(_)) => o,
            _ => Value::String(raw),
        };
        let line = json!({
            "id": r.get::<_, i64>(0)?,
            "source": r.get::<_, String>(1)?,
            "kind": r.get::<_, String>(2)?,
            "observed_at": r.get::<_, String>(3)?,
            "source_game_id": r.get::<_, Option<String>>(4)?,
            "title": r.get::<_, Option<String>>(5)?,
            "platform": r.get::<_, Option<String>>(6)?,
            "payload": payload,
            "dedupe_key": r.get::<_, Option<String>>(8)?,
        });
        writeln!(out, "{line}").map_err(crate::Error::Io)?;
    }
    Ok(())
}
