//! The artwork, SteamGridDB and IGDB tables and the decision reads from `Db.kt` (WP16 R2d): [`replay_art`], the art and
//! SteamGridDB writes ([`upsert_art_hints`], [`commit_sgdb`], [`pin_sgdb`], [`set_art_choice`]), the IGDB ones
//! ([`commit_igdb`], [`pin_igdb`]), the phases' inputs ([`sgdb_tracked`], [`artwork_game`], [`igdb_plan`]), the details
//! reads ([`igdb_briefs`], [`played_briefs`], [`igdb_meta_missing`]), the goal and preference decisions, `source_state`
//! ([`get_state`], [`put_state`]) and [`insert_rows`] / [`stamp_after`]. The SQL is `Db.kt`'s, word for word.
//!
//! Left to the steps that port their callers: `storeArtChoice`'s `Resolve.ArtChoice` (R3/R4: [`store_art_choice`] takes
//! the observations to store), `storeGoal` (it needs R2c's story overrides) and `storePref` (it needs R3's played games),
//! `savedArt`, `savedArtAll`, `artRows`, `igdbMatches` and `igdbDetail` (R3's views), and the Start Playing and played
//! inputs of `sgdbGames` and `igdbPlan` (R3's `WantToPlay` and `PlayedChoice`: the caller passes them in).

use std::collections::{HashMap, HashSet};

use playd_core::art::decision::{self as art_decision, StoredArt};
use playd_core::art::sgdb::{Scope, SgdbGameIn, SgdbMatchRow, SgdbRoleRow, SgdbWrite};
use playd_core::art::{ArtHint, ArtRole, ArtShape, ArtStatus};
use playd_core::goals::{self, StoredGoal};
use playd_core::igdb::IgdbRef;
use playd_core::igdb::meta::{self as igdb_meta, IgdbBrief};
use playd_core::igdb::pin::{self as igdb_pin, StoredIgdbPin};
use playd_core::igdb::run::{IgdbGameIn, IgdbMatchRow, IgdbPlan, IgdbWrite, planner};
use playd_core::json::{JsonObject, OrgJson, org_json_string};
use playd_core::model::{GameKey, Kind, Observation};
use playd_core::prefs::{self, StoredPref};
use playd_core::text::cmp_utf16;
use playd_core::zone::Instant;
use rusqlite::{Connection, params};
use serde_json::Value;

use crate::{Result, Tx, query};

/// `Db.ART_APPLIED`, `Db.IGDB_APPLIED`: the highest `art` observation id applied to the tables.
pub const ART_APPLIED: &str = "art_applied";
pub const IGDB_APPLIED: &str = "igdb_applied";

/// `Db.IGDB_SOURCE_RANK`.
pub const IGDB_SOURCE_RANK: &str =
    "CASE g.source WHEN 'steam' THEN 0 WHEN 'psn' THEN 1 WHEN 'xbox' THEN 2 WHEN 'nintendo' THEN 3 ELSE 9 END";

/// `IngestResult`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct IngestResult {
    pub stored: usize,
    pub duplicates: usize,
}

fn text(r: &crate::Row, i: usize) -> String {
    r.string(i).unwrap_or_default()
}

fn opt_long(r: &crate::Row, i: usize) -> Option<i64> {
    (!r.is_null(i)).then(|| r.long(i))
}

pub(crate) fn object(text: Option<String>) -> Option<JsonObject> {
    match serde_json::from_str::<Value>(&text?) {
        Ok(Value::Object(o)) => Some(o),
        _ => None,
    }
}

/// `Db.insertRows`: `INSERT OR IGNORE` on the dedupe key.
pub fn insert_rows(conn: &Connection, list: &[Observation]) -> Result<IngestResult> {
    if list.is_empty() {
        return Ok(IngestResult::default());
    }
    let mut st = conn.prepare_cached(
        "INSERT OR IGNORE INTO observations(source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
    )?;
    let mut stored = 0;
    for o in list {
        let payload = org_json_string(&Value::Object(o.payload.clone()));
        stored += st.execute(params![
            o.source,
            o.kind.wire(),
            o.observed_at,
            o.source_game_id,
            o.title,
            o.platform,
            payload,
            o.dedupe_key
        ])?;
    }
    Ok(IngestResult {
        stored,
        duplicates: list.len() - stored,
    })
}

/// `Db.stampAfter`: the time for a new decision of `kind`: `now`, or one second after the latest stored one when that is
/// not earlier than `now` cut to the second (so the newest decision sorts last).
pub fn stamp_after(conn: &Connection, kind: Kind, now: Instant) -> Result<Instant> {
    let rows = query(
        conn,
        "SELECT MAX(observed_at) FROM observations WHERE kind = ?",
        &[kind.wire()],
    )?;
    Ok(after(rows.first().and_then(|r| r.string(0)), now))
}

/// `stampAfter`'s rule: `now`, or one second after `last` when that is not earlier than `now` cut to the second.
pub fn after(last: Option<String>, now: Instant) -> Instant {
    match last.as_deref().and_then(Instant::parse) {
        Some(l)
            if l >= Instant {
                second: now.second,
                nano: 0,
            } =>
        {
            Instant {
                second: l.second + 1,
                nano: l.nano,
            }
        }
        _ => now,
    }
}

/// `Db.getState`: a `source_state` row's JSON object, `None` when missing or unreadable.
pub fn get_state(conn: &Connection, source: &str) -> Result<Option<JsonObject>> {
    let rows = query(conn, "SELECT state FROM source_state WHERE source = ?", &[source])?;
    Ok(rows.first().and_then(|r| object(r.string(0))))
}

/// `Db.putState`.
pub fn put_state(conn: &Connection, name: &str, state: &JsonObject) -> Result<()> {
    conn.execute(
        "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
        params![name, org_json_string(&Value::Object(state.clone()))],
    )?;
    Ok(())
}

/// `Db.goalDecisions`: every stored goal decision, in id order; unreadable payloads are skipped.
pub fn goal_decisions(conn: &Connection) -> Result<Vec<StoredGoal>> {
    let mut out = Vec::new();
    for r in query(
        conn,
        "SELECT id, observed_at, payload FROM observations WHERE kind = 'goal' ORDER BY id",
        &[],
    )? {
        let Some(o) = object(r.string(2)) else { continue };
        if let Some(decision) = goals::parse(&o) {
            out.push(StoredGoal {
                id: r.long(0),
                observed_at: text(&r, 1),
                decision,
            });
        }
    }
    Ok(out)
}

/// `Db.prefDecisions`: every stored preference, in id order (`prefsByKey`'s regrouping of Played keys needs R3's played
/// games and is left to it).
pub fn pref_decisions(conn: &Connection) -> Result<Vec<StoredPref>> {
    let mut out = Vec::new();
    for r in query(
        conn,
        "SELECT id, observed_at, payload FROM observations WHERE kind = 'pref' ORDER BY id",
        &[],
    )? {
        let Some(o) = object(r.string(2)) else { continue };
        if let Some(decision) = prefs::parse(&o) {
            out.push(StoredPref {
                id: r.long(0),
                observed_at: text(&r, 1),
                decision,
            });
        }
    }
    Ok(out)
}

/// `Db.storeArtChoice` without its `Resolve.ArtChoice`: `make` gets the start time (after every earlier `art`
/// observation) and returns the observations to store; they are applied with [`replay_art`] in the same transaction.
pub fn store_art_choice(tx: &Tx, now: Instant, make: impl FnOnce(Instant) -> Vec<Observation>) -> Result<()> {
    let rows = tx.query("SELECT MAX(observed_at) FROM observations WHERE kind = 'art'", &[])?;
    let start = after(rows.first().and_then(|r| r.string(0)), now);
    insert_rows(tx, &make(start))?;
    replay_art(tx, now)?;
    Ok(())
}

/// `Db.replayArt`: brings `sgdb_game`, the SteamGridDB `art` rows and `igdb_game` in line with the stored `art`
/// observations newer than the applied markers. Idempotent. Returns how many keys it applied.
pub fn replay_art(tx: &Tx, now: Instant) -> Result<usize> {
    let applied = get_state(tx, ART_APPLIED)?.map_or(0, |o| o.opt_long_or("id", 0));
    let applied_igdb = get_state(tx, IGDB_APPLIED)?.map_or(0, |o| o.opt_long_or("id", 0));
    let mut rows = Vec::new();
    let mut pins = Vec::new();
    for r in tx.query(
        "SELECT id, observed_at, payload FROM observations WHERE kind = 'art' ORDER BY id",
        &[],
    )? {
        let Some(o) = object(r.string(2)) else { continue };
        if let Some(decision) = art_decision::parse(&o) {
            rows.push(StoredArt {
                id: r.long(0),
                observed_at: text(&r, 1),
                decision,
            });
        } else if let Some(pin) = igdb_pin::parse(&o) {
            pins.push(StoredIgdbPin {
                id: r.long(0),
                observed_at: text(&r, 1),
                pin,
            });
        }
    }
    let top = rows.iter().map(|r| r.id).max().unwrap_or(0);
    let top_igdb = pins.iter().map(|p| p.id).max().unwrap_or(0);
    if top <= applied && top_igdb <= applied_igdb {
        return Ok(0);
    }
    let todo = if top > applied {
        art_decision::pending(&rows, applied)
    } else {
        Vec::new()
    };
    let todo_igdb = if top_igdb > applied_igdb {
        igdb_pin::pending(&pins, applied_igdb)
    } else {
        Vec::new()
    };
    for d in &todo {
        match d.sgdb_id {
            Some(id) => pin_sgdb(tx, std::slice::from_ref(&d.key), id, now)?,
            None => set_art_choice(tx, std::slice::from_ref(&d.key), d.use_platform, now)?,
        };
    }
    for p in &todo_igdb {
        pin_igdb(tx, std::slice::from_ref(&p.key), &p.ref_, now)?;
    }
    let marker = |id: i64| {
        let mut o = JsonObject::new();
        o.insert("id".into(), id.into());
        o
    };
    if top > applied {
        put_state(tx, ART_APPLIED, &marker(top))?;
    }
    if top_igdb > applied_igdb {
        put_state(tx, IGDB_APPLIED, &marker(top_igdb))?;
    }
    Ok(todo.len() + todo_igdb.len())
}

/// `Db.upsertArtHints`: the platform URLs sources reported; a row whose URL is unchanged is not written.
pub fn upsert_art_hints(conn: &Connection, hints: &[ArtHint]) -> Result<()> {
    if hints.is_empty() {
        return Ok(());
    }
    let mut st = conn.prepare_cached(
        "INSERT INTO art(source, source_game_id, role, origin, url, shape, status) VALUES(?, ?, ?, 'platform', ?, ?, 'ok') \
         ON CONFLICT(source, source_game_id, role, origin) DO UPDATE SET url = excluded.url, shape = excluded.shape WHERE art.url <> excluded.url",
    )?;
    for h in hints {
        st.execute(params![
            h.source,
            h.source_game_id,
            h.role.wire(),
            h.url,
            h.shape.wire()
        ])?;
    }
    Ok(())
}

/// `Db.artworkGame`: one matched key of SteamGridDB game `id`, for the picker.
pub fn artwork_game(conn: &Connection, id: i64) -> Result<Option<SgdbGameIn>> {
    let rows = query(
        conn,
        "SELECT source, source_game_id, name FROM sgdb_game WHERE sgdb_id = ? AND status = 'ok' LIMIT 1",
        &[&id.to_string()],
    )?;
    Ok(rows.first().map(|r| {
        let m = SgdbMatchRow {
            status: ArtStatus::Ok,
            sgdb_id: Some(id),
            name: r.string(2),
            tries: 0,
            next_try: None,
            how: None,
        };
        SgdbGameIn {
            key: GameKey::new(text(r, 0), text(r, 1)),
            name: m.name.clone().unwrap_or_default(),
            steam_app_id: None,
            last_played: None,
            match_: Some(m),
            roles: HashMap::new(),
            scope: Scope::Tracked,
            release_year: None,
        }
    }))
}

/// `Db.sgdbRoleRow`: an `ok` poster without a `full_url` needs its full-size address.
pub(crate) fn sgdb_role_row(
    role: ArtRole,
    status: ArtStatus,
    tries: i32,
    next_try: Option<String>,
    url: Option<String>,
    full_missing: bool,
) -> SgdbRoleRow {
    SgdbRoleRow {
        status,
        tries,
        next_try,
        url,
        needs_full: role == ArtRole::Poster && status == ArtStatus::Ok && full_missing,
    }
}

/// The tables `sgdbGames` reads: the merged games (`tracked`), and every match and image row by key, so the caller can
/// add Start Playing and played games (`WantToPlay.artworkInput`, R3) as `sgdbGames` does.
#[derive(Clone, Debug, Default)]
pub struct SgdbTables {
    pub tracked: Vec<SgdbGameIn>,
    pub matches: HashMap<GameKey, SgdbMatchRow>,
    pub roles: HashMap<GameKey, HashMap<ArtRole, SgdbRoleRow>>,
}

fn rank(k: &GameKey) -> i32 {
    match k.source.as_str() {
        "steam" => 0,
        "psn" => 1,
        "xbox" => 2,
        "nintendo" => 3,
        _ => 9,
    }
}

fn key_order(a: &GameKey, b: &GameKey) -> std::cmp::Ordering {
    rank(a)
        .cmp(&rank(b))
        .then_with(|| cmp_utf16(&a.source, &b.source))
        .then_with(|| cmp_utf16(&a.source_game_id, &b.source_game_id))
}

/// `Char.isDigit` on every character (Unicode digits, as Kotlin).
fn all_digits(s: &str) -> bool {
    !s.is_empty() && s.chars().all(playd_core::text::is_digit)
}

struct G {
    name: String,
    last: Option<String>,
    keys: Vec<GameKey>,
    platforms: Vec<String>,
}

/// The merged games in `games` order, with their keys and (for IGDB) platforms.
fn merged(conn: &Connection, platforms: bool) -> Result<Vec<G>> {
    let mut order = Vec::new();
    let mut games: HashMap<i32, G> = HashMap::new();
    for r in query(
        conn,
        "SELECT g.id, g.name, (SELECT MAX(p.date) FROM play_days p WHERE p.game_id = g.id) FROM games g",
        &[],
    )? {
        let id = r.int(0);
        if games
            .insert(
                id,
                G {
                    name: text(&r, 1),
                    last: r.string(2),
                    keys: Vec::new(),
                    platforms: Vec::new(),
                },
            )
            .is_none()
        {
            order.push(id);
        }
    }
    for r in query(conn, "SELECT game_id, source, source_game_id FROM game_aliases", &[])? {
        if let Some(g) = games.get_mut(&r.int(0)) {
            g.keys.push(GameKey::new(text(&r, 1), text(&r, 2)));
        }
    }
    if platforms {
        for r in query(
            conn,
            "SELECT game_id, platform FROM lifetime_totals UNION SELECT game_id, platform FROM play_days GROUP BY game_id, platform",
            &[],
        )? {
            if let Some(g) = games.get_mut(&r.int(0)) {
                let p = text(&r, 1);
                if !g.platforms.contains(&p) {
                    g.platforms.push(p);
                }
            }
        }
    }
    Ok(order.into_iter().filter_map(|id| games.remove(&id)).collect())
}

/// `Db.sgdbGames`' merged games, with every match and image row. A game's rows live under one of its keys: the key of its
/// best match row (cleared, then the user's `ok`, then `ok`, then any), else its best key.
pub fn sgdb_tracked(conn: &Connection) -> Result<SgdbTables> {
    let games = merged(conn, false)?;
    let mut matches = HashMap::new();
    for r in query(
        conn,
        "SELECT source, source_game_id, status, sgdb_id, name, tries, next_try, how FROM sgdb_game",
        &[],
    )? {
        matches.insert(
            GameKey::new(text(&r, 0), text(&r, 1)),
            SgdbMatchRow {
                status: ArtStatus::parse(r.string(2).as_deref()),
                sgdb_id: opt_long(&r, 3),
                name: r.string(4),
                tries: r.int(5),
                next_try: r.string(6),
                how: r.string(7),
            },
        );
    }
    let mut roles: HashMap<GameKey, HashMap<ArtRole, SgdbRoleRow>> = HashMap::new();
    for r in query(
        conn,
        "SELECT source, source_game_id, role, status, tries, next_try, url, full_url IS NULL FROM art WHERE origin = 'sgdb'",
        &[],
    )? {
        let Some(role) = ArtRole::parse(&text(&r, 2)) else {
            continue;
        };
        let row = sgdb_role_row(
            role,
            ArtStatus::parse(r.string(3).as_deref()),
            r.int(4),
            r.string(5),
            r.string(6),
            r.int(7) == 1,
        );
        roles
            .entry(GameKey::new(text(&r, 0), text(&r, 1)))
            .or_default()
            .insert(role, row);
    }
    let mut tracked = Vec::new();
    for g in games.into_iter().filter(|g| !g.keys.is_empty()) {
        let mut ks = g.keys;
        ks.sort_by(key_order);
        let with: Vec<&GameKey> = ks.iter().filter(|k| matches.contains_key(*k)).collect();
        let m = |k: &GameKey| &matches[k];
        let match_key = with
            .iter()
            .find(|k| m(k).status == ArtStatus::Cleared)
            .or_else(|| with.iter().find(|k| m(k).status == ArtStatus::Ok && m(k).by_user()))
            .or_else(|| with.iter().find(|k| m(k).status == ArtStatus::Ok))
            .or_else(|| with.first())
            .map(|k| (*k).clone());
        let key = match_key.unwrap_or_else(|| ks[0].clone());
        let steam = ks
            .iter()
            .find(|k| k.source == "steam" && all_digits(&k.source_game_id))
            .map(|k| k.source_game_id.clone());
        tracked.push(SgdbGameIn {
            name: g.name,
            steam_app_id: steam,
            last_played: g.last,
            match_: matches.get(&key).cloned(),
            roles: roles.get(&key).cloned().unwrap_or_default(),
            scope: Scope::Tracked,
            release_year: None,
            key,
        });
    }
    Ok(SgdbTables {
        tracked,
        matches,
        roles,
    })
}

/// `Db.commitSgdb`: a run's results. A new or changed match for a key drops that key's old SteamGridDB images; the
/// user's choice is never overwritten by automatic matching.
pub fn commit_sgdb(conn: &Connection, writes: &[SgdbWrite]) -> Result<()> {
    for w in writes {
        match w {
            SgdbWrite::Match {
                key,
                status,
                sgdb_id,
                name,
                how,
                tries,
                next_try,
                at,
            } => {
                let rows = query(
                    conn,
                    "SELECT sgdb_id, how FROM sgdb_game WHERE source = ? AND source_game_id = ?",
                    &[&key.source, &key.source_game_id],
                )?;
                let (old, old_how) = rows.first().map_or((None, None), |r| (opt_long(r, 0), r.string(1)));
                if old_how.as_deref() == Some("user") && how != "user" {
                    continue;
                }
                if old.is_some() && old != *sgdb_id {
                    conn.execute(
                        "DELETE FROM art WHERE origin = 'sgdb' AND source = ? AND source_game_id = ?",
                        params![key.source, key.source_game_id],
                    )?;
                }
                conn.execute(
                    "INSERT INTO sgdb_game(source, source_game_id, sgdb_id, name, how, status, tries, next_try, checked_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) \
                     ON CONFLICT(source, source_game_id) DO UPDATE SET sgdb_id = excluded.sgdb_id, name = excluded.name, how = excluded.how, status = excluded.status, \
                     tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at WHERE sgdb_game.status <> 'cleared'",
                    params![key.source, key.source_game_id, sgdb_id, name, how, status.wire(), tries, next_try, at],
                )?;
            }
            SgdbWrite::Art {
                key,
                role,
                status,
                stored,
                tries,
                next_try,
                at,
            } => {
                // A poster with no full image settles as "" (never asked again); other roles, and anything not found, keep NULL.
                let full = if *role == ArtRole::Poster {
                    stored.as_ref().map(|s| s.full.clone().unwrap_or_default())
                } else {
                    None
                };
                conn.execute(
                    "INSERT INTO art(source, source_game_id, role, origin, url, shape, w, h, status, tries, next_try, checked_at, full_url) VALUES(?, ?, ?, 'sgdb', ?, ?, ?, ?, ?, ?, ?, ?, ?) \
                     ON CONFLICT(source, source_game_id, role, origin) DO UPDATE SET url = excluded.url, shape = excluded.shape, w = excluded.w, h = excluded.h, \
                     status = excluded.status, tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at, full_url = excluded.full_url",
                    params![
                        key.source,
                        key.source_game_id,
                        role.wire(),
                        stored.as_ref().map_or("", |s| s.url.as_str()),
                        stored.as_ref().map_or(ArtShape::Square, |s| s.shape).wire(),
                        stored.as_ref().map(|s| s.width),
                        stored.as_ref().map(|s| s.height),
                        status.wire(),
                        tries,
                        next_try,
                        at,
                        full
                    ],
                )?;
            }
            SgdbWrite::Full { key, role, full, at } => {
                conn.execute(
                    "UPDATE art SET full_url = ?, checked_at = ? WHERE origin = 'sgdb' AND source = ? AND source_game_id = ? AND role = ? AND status = 'ok'",
                    params![full, at, key.source, key.source_game_id, role.wire()],
                )?;
            }
        }
    }
    Ok(())
}

/// `Db.pinSgdb`: the user says the game of `keys` is SteamGridDB game `sgdb_id`. Returns the number of keys handled.
pub fn pin_sgdb(conn: &Connection, keys: &[GameKey], sgdb_id: i64, now: Instant) -> Result<usize> {
    for k in keys {
        conn.execute(
            "DELETE FROM art WHERE origin = 'sgdb' AND source = ? AND source_game_id = ?",
            params![k.source, k.source_game_id],
        )?;
        conn.execute(
            "INSERT INTO sgdb_game(source, source_game_id, sgdb_id, name, how, status, tries, next_try, checked_at) \
             VALUES(?, ?, ?, NULL, 'user', 'ok', 0, ?4, ?4) \
             ON CONFLICT(source, source_game_id) DO UPDATE SET sgdb_id = excluded.sgdb_id, name = NULL, how = 'user', status = 'ok', tries = 0, \
             next_try = excluded.next_try, checked_at = excluded.checked_at",
            params![k.source, k.source_game_id, sgdb_id, now.iso()],
        )?;
    }
    Ok(keys.len())
}

/// `Db.setArtChoice`: `use_platform` marks every key `cleared`; the reverse puts matched rows back to `ok` and forgets
/// rows that had none. Returns the number of keys handled.
pub fn set_art_choice(conn: &Connection, keys: &[GameKey], use_platform: bool, now: Instant) -> Result<usize> {
    for k in keys {
        if use_platform {
            conn.execute(
                "INSERT INTO sgdb_game(source, source_game_id, status, how, checked_at) VALUES(?, ?, 'cleared', 'user', ?) \
                 ON CONFLICT(source, source_game_id) DO UPDATE SET status = 'cleared', next_try = NULL",
                params![k.source, k.source_game_id, now.iso()],
            )?;
        } else {
            conn.execute(
                "UPDATE sgdb_game SET status = 'ok', next_try = NULL WHERE status = 'cleared' AND sgdb_id IS NOT NULL AND source = ? AND source_game_id = ?",
                params![k.source, k.source_game_id],
            )?;
            conn.execute(
                "DELETE FROM sgdb_game WHERE status = 'cleared' AND sgdb_id IS NULL AND source = ? AND source_game_id = ?",
                params![k.source, k.source_game_id],
            )?;
        }
    }
    Ok(keys.len())
}

/// `Db.psnConcepts`: the PSN concept id of each PSN title id, from the latest `total` of each.
fn psn_concepts(conn: &Connection) -> Result<HashMap<String, i64>> {
    let mut out = HashMap::new();
    for r in query(
        conn,
        "SELECT source_game_id, payload FROM observations WHERE id IN (SELECT MAX(id) FROM observations WHERE source = 'psn' AND kind = 'total' GROUP BY source_game_id)",
        &[],
    )? {
        let id = object(r.string(1)).map_or(0, |o| o.opt_long_or("concept_id", 0));
        if id > 0 {
            out.insert(text(&r, 0), id);
        }
    }
    Ok(out)
}

/// `Db.igdbPlan`. `saved` are the IGDB ids of Start Playing picks and played games (R3's `wantedGames` and
/// `playedGames`), in Kotlin's order (`distinct` of the two lists); they get their details refreshed.
pub fn igdb_plan(conn: &Connection, now: Instant, saved: &[i64]) -> Result<IgdbPlan> {
    let games = merged(conn, true)?;
    let mut matches = HashMap::new();
    for r in query(
        conn,
        "SELECT source, source_game_id, status, igdb_id, name, tries, next_try, how FROM igdb_game",
        &[],
    )? {
        matches.insert(
            GameKey::new(text(&r, 0), text(&r, 1)),
            IgdbMatchRow {
                status: ArtStatus::parse(r.string(2).as_deref()),
                igdb_id: opt_long(&r, 3),
                name: r.string(4),
                tries: r.int(5),
                next_try: r.string(6),
                how: r.string(7),
            },
        );
    }
    // Details trimmed by an older IgdbMeta.VERSION count as never fetched (a `{}` keeps its time).
    let mut fetched: HashMap<i64, String> = HashMap::new();
    let like = format!("{{\"v\":{},%", igdb_meta::VERSION);
    for r in query(
        conn,
        "SELECT id, CASE WHEN json = '{}' OR json LIKE ? THEN fetched_at ELSE '' END FROM igdb_meta",
        &[&like],
    )? {
        fetched.insert(r.long(0), text(&r, 1));
    }
    let chosen: Vec<(G, GameKey)> = games
        .into_iter()
        .filter(|g| !g.keys.is_empty())
        .map(|mut g| {
            g.keys.sort_by(key_order);
            let with: Vec<&GameKey> = g.keys.iter().filter(|k| matches.contains_key(*k)).collect();
            let m = |k: &GameKey| &matches[k];
            let key = with
                .iter()
                .find(|k| m(k).by_user() && m(k).status == ArtStatus::Ok)
                .or_else(|| with.iter().find(|k| m(k).status == ArtStatus::Ok))
                .or_else(|| with.iter().find(|k| m(k).by_user()))
                .or_else(|| with.first())
                .map(|k| (*k).clone())
                .unwrap_or_else(|| g.keys[0].clone());
            (g, key)
        })
        .collect();
    let need_concept = chosen.iter().any(|(g, k)| {
        matches.get(k).map(|m| m.status) != Some(ArtStatus::Ok) && g.keys.iter().any(|k| k.source == "psn")
    });
    let concepts = if need_concept {
        psn_concepts(conn)?
    } else {
        HashMap::new()
    };
    let tracked: Vec<IgdbGameIn> = chosen
        .into_iter()
        .map(|(g, key)| {
            let steam = g
                .keys
                .iter()
                .find(|k| k.source == "steam" && all_digits(&k.source_game_id))
                .map(|k| k.source_game_id.clone());
            let concept = g
                .keys
                .iter()
                .find(|k| k.source == "psn" && concepts.contains_key(&k.source_game_id))
                .map(|k| concepts[&k.source_game_id]);
            let xbox = g
                .keys
                .iter()
                .find(|k| {
                    k.source == "xbox"
                        && all_digits(&k.source_game_id)
                        && playd_core::json::utf16_len(&k.source_game_id) <= 10
                })
                .and_then(|k| playd_core::kt::to_long_or_null(&k.source_game_id))
                .filter(|v| (1..=0xFFFF_FFFF).contains(v));
            let m = matches.get(&key).cloned();
            let meta_fetched_at = m
                .as_ref()
                .and_then(|m| m.igdb_id)
                .and_then(|id| fetched.get(&id).cloned());
            IgdbGameIn {
                key,
                name: g.name,
                steam_app_id: steam,
                psn_concept_id: concept,
                xbox_title_id: xbox,
                platforms: g.platforms,
                last_played: g.last,
                match_: m,
                meta_fetched_at,
                year: None,
            }
        })
        .collect();
    let mut seen = HashSet::new();
    let saved: Vec<(i64, Option<String>)> = saved
        .iter()
        .filter(|id| seen.insert(**id))
        .map(|id| (*id, fetched.get(id).cloned()))
        .collect();
    let today = now.date(&playd_core::zone::Zone::utc()).to_string();
    let upcoming: Vec<i64> = query(
        conn,
        "SELECT id FROM igdb_meta WHERE json <> '{}' AND (released IS NULL OR released > ?)",
        &[&today],
    )?
    .iter()
    .map(|r| r.long(0))
    .collect();
    Ok(planner::plan(&tracked, now, &saved, &upcoming))
}

/// `Db.commitIgdb`: an automatic match never replaces the user's pin; details replace the id's earlier row.
pub fn commit_igdb(conn: &Connection, writes: &[IgdbWrite]) -> Result<()> {
    for w in writes {
        match w {
            IgdbWrite::Match {
                key,
                status,
                igdb_id,
                name,
                how,
                tries,
                next_try,
                at,
            } => {
                let rows = query(
                    conn,
                    "SELECT how FROM igdb_game WHERE source = ? AND source_game_id = ?",
                    &[&key.source, &key.source_game_id],
                )?;
                if rows.first().and_then(|r| r.string(0)).as_deref() == Some("user") && how != "user" {
                    continue;
                }
                conn.execute(
                    "INSERT INTO igdb_game(source, source_game_id, igdb_id, name, how, status, tries, next_try, checked_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) \
                     ON CONFLICT(source, source_game_id) DO UPDATE SET igdb_id = excluded.igdb_id, name = excluded.name, how = excluded.how, status = excluded.status, \
                     tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at",
                    params![key.source, key.source_game_id, igdb_id, name, how, status.wire(), tries, next_try, at],
                )?;
            }
            IgdbWrite::Meta {
                igdb_id,
                json,
                genres,
                released,
                at,
                cover_id,
            } => {
                conn.execute(
                    "INSERT OR REPLACE INTO igdb_meta(id, json, fetched_at, genres, released, cover_id) VALUES(?, ?, ?, ?, ?, ?)",
                    params![igdb_id, json, at, genres, released, cover_id],
                )?;
            }
        }
    }
    Ok(())
}

/// `Db.pinIgdb`: the user says the game of `keys` is IGDB game `ref_` (an id, or a slug looked up by the next run).
pub fn pin_igdb(conn: &Connection, keys: &[GameKey], ref_: &IgdbRef, now: Instant) -> Result<usize> {
    let (id, slug) = match ref_ {
        IgdbRef::Id(id) => (Some(*id), None),
        IgdbRef::Slug(s) => (None, Some(s.as_str())),
    };
    for k in keys {
        conn.execute(
            "INSERT INTO igdb_game(source, source_game_id, igdb_id, name, how, status, tries, next_try, checked_at) \
             VALUES(?, ?, ?, ?, 'user', 'ok', 0, NULL, ?) \
             ON CONFLICT(source, source_game_id) DO UPDATE SET igdb_id = excluded.igdb_id, name = excluded.name, how = 'user', status = 'ok', tries = 0, \
             next_try = NULL, checked_at = excluded.checked_at",
            params![k.source, k.source_game_id, id, slug, now.iso()],
        )?;
    }
    Ok(keys.len())
}

/// `Db.igdbBriefs`: genres and first release date of every game with stored IGDB details, by game id (the same match
/// as the game page).
pub fn igdb_briefs(conn: &Connection) -> Result<HashMap<i32, IgdbBrief>> {
    let sql = format!(
        "SELECT a.game_id, m.genres, m.released FROM igdb_game g JOIN igdb_meta m ON m.id = g.igdb_id \
         JOIN game_aliases a ON a.source = g.source AND a.source_game_id = g.source_game_id WHERE g.status = 'ok' \
         ORDER BY a.game_id, CASE WHEN g.how = 'user' THEN 0 ELSE 1 END, {IGDB_SOURCE_RANK}, g.source, g.source_game_id"
    );
    let mut out = HashMap::new();
    for r in query(conn, &sql, &[])? {
        out.entry(r.int(0))
            .or_insert_with(|| igdb_meta::brief(r.string(1).as_deref(), r.string(2).as_deref()));
    }
    Ok(out)
}

fn distinct(ids: &[i64]) -> Vec<i64> {
    let mut seen = HashSet::new();
    ids.iter().copied().filter(|i| seen.insert(*i)).collect()
}

fn placeholders(n: usize) -> String {
    vec!["?"; n].join(",")
}

/// `Db.playedBriefs`: genres and first release date by IGDB id, for the given ids that have stored details.
pub fn played_briefs(conn: &Connection, ids: &[i64]) -> Result<HashMap<i64, IgdbBrief>> {
    let mut out = HashMap::new();
    for chunk in distinct(ids).chunks(500) {
        let args: Vec<String> = chunk.iter().map(i64::to_string).collect();
        let args: Vec<&str> = args.iter().map(String::as_str).collect();
        let sql = format!(
            "SELECT id, genres, released FROM igdb_meta WHERE id IN ({})",
            placeholders(chunk.len())
        );
        for r in query(conn, &sql, &args)? {
            out.insert(
                r.long(0),
                igdb_meta::brief(r.string(1).as_deref(), r.string(2).as_deref()),
            );
        }
    }
    Ok(out)
}

/// `Db.igdbMetaMissing`: the given ids, in order and without repeats, with no `igdb_meta` row (a `{}` row counts as
/// present).
pub fn igdb_meta_missing(conn: &Connection, ids: &[i64]) -> Result<Vec<i64>> {
    let wanted = distinct(ids);
    let mut present = HashSet::new();
    for chunk in wanted.chunks(500) {
        let args: Vec<String> = chunk.iter().map(i64::to_string).collect();
        let args: Vec<&str> = args.iter().map(String::as_str).collect();
        let sql = format!("SELECT id FROM igdb_meta WHERE id IN ({})", placeholders(chunk.len()));
        for r in query(conn, &sql, &args)? {
            present.insert(r.long(0));
        }
    }
    Ok(wanted.into_iter().filter(|i| !present.contains(i)).collect())
}
