//! `Db.kt`'s achievement writes and reads (WP16 R5c), the SQL word for word: `commitAch`, `commitAchItems`,
//! `commitIcons`, `commitRarity`, `achItemCands`, `achDatesStored`, `commitAchDates`, and `lastRuns` for one source.
//! Each write runs in the caller's [`Db::write`](crate::Db::write) (Kotlin's own transaction).
use crate::art::{object, put_state};
use crate::{Result, query};
use playd_core::ach::items::{self, AchItem, ItemCand};
use playd_core::ach::row::AchRow;
use playd_core::ach::xbox_dates::{DateRow, Stored};
use playd_core::json::{JsonObject, OrgJson};
use playd_core::zone::Instant;
use rusqlite::{Connection, params};
use std::collections::HashMap;

/// `Db.commitAch`: an upsert per row that skips an unchanged one (apart from its fetch time), and the states.
pub fn commit_ach(conn: &Connection, rows: &[AchRow], states: &[(&str, &JsonObject)]) -> Result<()> {
    if !rows.is_empty() {
        let mut st = conn.prepare_cached(
            "INSERT INTO achievements(source, source_game_id, earned, total, points_earned, points_total, completed, last_unlock, detail_json, fetched_at, status) \
             VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(source, source_game_id) DO UPDATE SET earned = excluded.earned, total = excluded.total, \
             points_earned = excluded.points_earned, points_total = excluded.points_total, completed = excluded.completed, last_unlock = excluded.last_unlock, \
             detail_json = excluded.detail_json, fetched_at = excluded.fetched_at, status = excluded.status \
             WHERE achievements.earned IS NOT excluded.earned OR achievements.total IS NOT excluded.total OR achievements.points_earned IS NOT excluded.points_earned \
             OR achievements.points_total IS NOT excluded.points_total OR achievements.completed IS NOT excluded.completed OR achievements.last_unlock IS NOT excluded.last_unlock \
             OR achievements.detail_json IS NOT excluded.detail_json OR achievements.status IS NOT excluded.status",
        )?;
        for r in rows {
            st.execute(params![
                r.source,
                r.source_game_id,
                r.earned,
                r.total,
                r.points_earned,
                r.points_total,
                i64::from(r.completed()),
                r.last_unlock,
                r.detail_json(),
                r.fetched_at,
                r.status
            ])?;
        }
    }
    for (name, state) in states {
        put_state(conn, name, state)?;
    }
    Ok(())
}

/// `Db.commitAchItems`: an upsert per item (a refetch keeps the stored rarity and icons when the new answer has none),
/// and the states.
pub fn commit_ach_items(conn: &Connection, list: &[AchItem], states: &[(&str, &JsonObject)]) -> Result<()> {
    if !list.is_empty() {
        let mut st = conn.prepare_cached(
            "INSERT INTO ach_items(source, source_game_id, ach_id, name, description, earned, earned_at, rarity, hidden, grp, fetched_at, icon, icon_locked) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) \
             ON CONFLICT(source, source_game_id, ach_id) DO UPDATE SET name = excluded.name, description = excluded.description, earned = excluded.earned, \
             earned_at = excluded.earned_at, rarity = COALESCE(excluded.rarity, ach_items.rarity), hidden = excluded.hidden, grp = excluded.grp, fetched_at = excluded.fetched_at, \
             icon = COALESCE(excluded.icon, ach_items.icon), icon_locked = COALESCE(excluded.icon_locked, ach_items.icon_locked)",
        )?;
        for i in list {
            st.execute(params![
                i.source,
                i.source_game_id,
                i.ach_id,
                i.name,
                i.description,
                i64::from(i.earned),
                i.earned_at,
                i.rarity,
                i64::from(i.hidden),
                i.group,
                i.fetched_at,
                i.icon,
                i.icon_locked
            ])?;
        }
    }
    for (name, state) in states {
        put_state(conn, name, state)?;
    }
    Ok(())
}

/// `Db.commitIcons`: the icons of one key's items (Steam's schema), by `ach_id`, and the items state.
pub fn commit_icons(
    conn: &Connection,
    source: &str,
    source_game_id: &str,
    by_ach_id: &[(String, Option<String>, Option<String>)],
    state: Option<&JsonObject>,
) -> Result<()> {
    let mut st = conn.prepare_cached(
        "UPDATE ach_items SET icon = COALESCE(?, icon), icon_locked = COALESCE(?, icon_locked) WHERE source = ? AND source_game_id = ? AND ach_id = ?",
    )?;
    for (id, icon, locked) in by_ach_id {
        st.execute(params![icon, locked, source, source_game_id, id])?;
    }
    if let Some(s) = state {
        put_state(conn, items::STATE, s)?;
    }
    Ok(())
}

/// `Db.commitRarity`: the rarity of one key's items (Steam's global percentages), by `ach_id`, and the items state.
pub fn commit_rarity(
    conn: &Connection,
    source: &str,
    source_game_id: &str,
    by_ach_id: &[(String, f64)],
    state: Option<&JsonObject>,
) -> Result<()> {
    let mut st =
        conn.prepare_cached("UPDATE ach_items SET rarity = ? WHERE source = ? AND source_game_id = ? AND ach_id = ?")?;
    for (id, r) in by_ach_id {
        st.execute(params![r, source, source_game_id, id])?;
    }
    if let Some(s) = state {
        put_state(conn, items::STATE, s)?;
    }
    Ok(())
}

/// `Db.achItemCands`: every summary row with achievements (status ok) as an item candidate: its counts, the last day a
/// game it belongs to was played, and for PSN `np[,np…]|platform` from the summary's detail.
pub fn ach_item_cands(conn: &Connection) -> Result<Vec<ItemCand>> {
    let rows = query(
        conn,
        "SELECT a.source, a.source_game_id, a.earned, a.total, a.detail_json, \
         (SELECT MAX(p.date) FROM game_aliases g JOIN play_days p ON p.game_id = g.game_id WHERE g.source = a.source AND g.source_game_id = a.source_game_id) \
         FROM achievements a WHERE a.status = 'ok'",
        &[],
    )?;
    Ok(rows
        .iter()
        .map(|r| {
            let source = r.string(0).unwrap_or_default();
            let extra = if source == "psn" {
                object(r.string(4)).map(|d| {
                    let nps: Vec<String> = d
                        .opt_array("nps")
                        .map(|a| {
                            (0..a.len())
                                .map(|i| a.opt_string(i))
                                .filter(|s| !s.is_empty())
                                .collect()
                        })
                        .unwrap_or_default();
                    let first = if nps.is_empty() {
                        d.opt_string("np")
                    } else {
                        nps.join(",")
                    };
                    format!("{first}|{}", d.opt_string("plat"))
                })
            } else {
                None
            };
            ItemCand {
                source,
                id: r.string(1).unwrap_or_default(),
                last_played: r.string(5),
                earned: r.int(2),
                total: (!r.is_null(3)).then(|| r.int(3)),
                extra,
            }
        })
        .collect())
}

/// `Db.achDatesStored`: what `ach_dates` holds per Xbox title id.
pub fn ach_dates_stored(conn: &Connection) -> Result<HashMap<String, Stored>> {
    let rows = query(
        conn,
        "SELECT source_game_id, earned, status, fetched_at FROM ach_dates WHERE source = 'xbox'",
        &[],
    )?;
    Ok(rows
        .iter()
        .map(|r| {
            let at = r.string(3).and_then(|s| Instant::parse(&s)).map_or(0, |i| i.second);
            (
                r.string(0).unwrap_or_default(),
                Stored {
                    earned: r.int(1),
                    status: r.string(2).unwrap_or_default(),
                    fetched_at: at,
                },
            )
        })
        .collect())
}

/// `Db.commitAchDates`: the rows, each replacing its title's earlier one.
pub fn commit_ach_dates(conn: &Connection, rows: &[DateRow]) -> Result<()> {
    let mut st = conn.prepare_cached(
        "INSERT OR REPLACE INTO ach_dates(source, source_game_id, earned, status, first_unlock, last_unlock, unlock_days, fetched_at) VALUES('xbox', ?, ?, ?, ?, ?, ?, ?)",
    )?;
    for r in rows {
        st.execute(params![
            r.title_id,
            r.earned,
            r.status,
            r.first,
            r.last,
            r.days,
            r.fetched_at
        ])?;
    }
    Ok(())
}

/// `Db.lastRuns().firstOrNull { it.source == source }`: the most recent run's `ok` and `error`.
pub fn last_run(conn: &Connection, source: &str) -> Result<Option<(bool, Option<String>)>> {
    let rows = query(
        conn,
        "SELECT source, started_at, finished_at, ok, error, count, cpu_ms FROM runs r WHERE rowid = \
         (SELECT rowid FROM runs WHERE source = r.source ORDER BY started_at DESC, rowid DESC LIMIT 1) ORDER BY source",
        &[],
    )?;
    Ok(rows
        .iter()
        .find(|r| r.string(0).as_deref() == Some(source))
        .map(|r| (r.int(3) == 1, r.string(4))))
}
