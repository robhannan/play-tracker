//! The collect phases' reads that join R2d's tables with R3's saved games (WP16 R5c): `Db.sgdbGames` (tracked games,
//! Start Playing picks and games marked played), the saved IGDB ids `Db.igdbPlan` refreshes, and `DiscoverStore.due`.
use crate::art::{get_state, sgdb_tracked};
use crate::report_queries::{played_games, wanted_games};
use crate::{Result, query};
use playd_core::art::sgdb::{Scope, SgdbGameIn};
use playd_core::igdb::meta::{self, IgdbInfo};
use playd_core::json::OrgJson;
use playd_core::zone::LocalDate;
use rusqlite::Connection;
use std::collections::HashSet;

/// `cachedInfo`: the stored details of IGDB game `id`.
fn cached_info(conn: &Connection, id: i64) -> Result<Option<IgdbInfo>> {
    let rows = query(conn, "SELECT json FROM igdb_meta WHERE id = ?", &[&id.to_string()])?;
    Ok(rows.first().and_then(|r| meta::parse(r.string(0).as_deref())))
}

/// `Db.sgdbGames`: every merged game, then the Start Playing picks (their page key), then the games marked played that
/// are not saved too (historical scope, with the release year of their stored details).
pub fn sgdb_games(conn: &Connection) -> Result<Vec<SgdbGameIn>> {
    let t = sgdb_tracked(conn)?;
    let mut out = t.tracked;
    let mut saved_keys = HashSet::new();
    for entry in wanted_games(conn)? {
        let Some(id) = entry.igdb_id else { continue };
        let key = entry.page_key();
        let m = t.matches.get(&key).cloned();
        let steam = if m.is_none() {
            cached_info(conn, id)?.and_then(|i| i.steam_url)
        } else {
            None
        };
        let roles = t.roles.get(&key).cloned().unwrap_or_default();
        saved_keys.insert(key);
        out.push(entry.artwork_input(steam.as_deref(), m, roles));
    }
    for (_, played) in played_games(conn)? {
        let entry = played.artwork_entry();
        let key = entry.page_key();
        if saved_keys.contains(&key) {
            continue;
        }
        let m = t.matches.get(&key).cloned();
        let info = if m.is_none() {
            cached_info(conn, played.igdb_id)?
        } else {
            None
        };
        let roles = t.roles.get(&key).cloned().unwrap_or_default();
        let g = entry.artwork_input(info.as_ref().and_then(|i| i.steam_url.as_deref()), m, roles);
        out.push(SgdbGameIn {
            scope: Scope::Historical,
            release_year: info.as_ref().and_then(IgdbInfo::release_date).map(|d| d.year),
            ..g
        });
    }
    Ok(out)
}

/// The IGDB ids of Start Playing picks and played games (`wantedGames` then `playedGames`, without repeats), whose
/// details `Db.igdbPlan` refreshes.
pub fn saved_igdb_ids(conn: &Connection) -> Result<Vec<i64>> {
    let mut out: Vec<i64> = Vec::new();
    let wanted = wanted_games(conn)?.into_iter().filter_map(|w| w.igdb_id);
    let played = played_games(conn)?.into_iter().map(|(id, _)| id);
    for id in wanted.chain(played) {
        if !out.contains(&id) {
            out.push(id);
        }
    }
    Ok(out)
}

/// `DiscoverStore.due`: Discover's shelves were not refreshed on UTC `day` yet.
pub fn discover_due(conn: &Connection, day: LocalDate) -> Result<bool> {
    Ok(get_state(conn, "discover_date")?.map(|s| s.opt_string("day")) != Some(day.to_string()))
}
