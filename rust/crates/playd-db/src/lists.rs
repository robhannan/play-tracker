//! The list decisions of `Db.kt` (WP16 R4d): Continue Playing, Start Playing and played games, each in one transaction
//! stamped after the latest decision of its kind, and the reads `DiscoverStore` makes. The SQL is `Db.kt`'s and
//! `DiscoverStore.kt`'s, word for word. The caller supplies the clock and the decision ids (`new_id`, a UUID in production).
use crate::{Error, Result, Row, Tx, art, query, report_queries};
use playd_core::{
    ach::story_override::{self, StoryAction, StoryOverride},
    igdb::{discover::Taste, meta, platforms},
    model::{InvalidObservation, Kind, Observation},
    prefs,
    report::{
        continue_playing::ContinueChoice,
        played_choice::{self, PlayedChoice},
        report_data::KeyRef,
        want_to_play::{Move, WantToPlay},
    },
    zone::Instant,
};
use rusqlite::Connection;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

/// A refused decision (a 400 with its message), a storage failure, or another exception Kotlin lets out (all 500s).
#[derive(Debug)]
pub enum StoreError {
    Invalid(InvalidObservation),
    Db(Error),
    Failed(&'static str),
}

impl From<Error> for StoreError {
    fn from(e: Error) -> StoreError {
        StoreError::Db(e)
    }
}

impl From<rusqlite::Error> for StoreError {
    fn from(e: rusqlite::Error) -> StoreError {
        StoreError::Db(Error::Sqlite(e))
    }
}

impl From<InvalidObservation> for StoreError {
    fn from(e: InvalidObservation) -> StoreError {
        StoreError::Invalid(e)
    }
}

fn invalid(m: &str) -> StoreError {
    StoreError::Invalid(InvalidObservation(m.into()))
}

fn text(r: &Row, i: usize) -> String {
    r.string(i).unwrap_or_default()
}

/// `storeListDecision`: the rows `rows` makes for the decision time, inserted in the caller's transaction.
fn store_list_decision(
    tx: &Tx,
    kind: Kind,
    now: Instant,
    rows: impl FnOnce(&Tx, Instant) -> Result<Vec<Observation>, StoreError>,
) -> Result<(), StoreError> {
    let at = art::stamp_after(tx, kind, now)?;
    let list = rows(tx, at)?;
    art::insert_rows(tx, &list)?;
    Ok(())
}

/// `Db.storePlayed`.
pub fn store_played(
    tx: &Tx,
    choice: &PlayedChoice,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<(), StoreError> {
    store_list_decision(tx, Kind::Played, now, |_, at| {
        Ok(vec![choice.observation(at, &new_id())])
    })
}

/// `Db.storePlayedMany`: games already marked played are left as they are; each new game in `completed` also gets an
/// undated "finished" story decision. Returns how many games were stored.
pub fn store_played_many(
    tx: &Tx,
    choices: &[PlayedChoice],
    completed: &HashSet<i64>,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<usize, StoreError> {
    let played: HashSet<i64> = report_queries::played_games(tx)?.into_iter().map(|e| e.0).collect();
    let mut seen = HashSet::new();
    let fresh: Vec<&PlayedChoice> = choices
        .iter()
        .filter(|c| c.played && !played.contains(&c.igdb_id) && seen.insert(c.igdb_id))
        .collect();
    let at = art::stamp_after(tx, Kind::Played, now)?;
    let finished_at = art::stamp_after(tx, Kind::Story, now)?;
    let mut rows: Vec<Observation> = fresh.iter().map(|c| c.observation(at, &new_id())).collect();
    for c in fresh.iter().filter(|c| completed.contains(&c.igdb_id)) {
        let o = StoryOverride::new(c.page_key(), StoryAction::Finished);
        rows.push(story_override::to_observation(&o, finished_at, &mut *new_id));
    }
    art::insert_rows(tx, &rows)?;
    Ok(fresh.len())
}

/// `Db.storeWant`.
pub fn store_want(
    tx: &Tx,
    choice: &WantToPlay,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<(), StoreError> {
    store_list_decision(tx, Kind::Want, now, |_, at| Ok(vec![choice.observation(at, &new_id())]))
}

/// `Db.moveWant`. The id is taken before the list is checked, as Kotlin evaluates the arguments first.
pub fn move_want(tx: &Tx, mv: &Move, now: Instant, new_id: &mut dyn FnMut() -> String) -> Result<(), StoreError> {
    store_list_decision(tx, Kind::Want, now, |tx, at| {
        let entries = report_queries::wanted_games(tx)?;
        let id = new_id();
        Ok(vec![mv.observation(&entries, at, &id)?])
    })
}

/// `Db.storeContinue`: one decision per key of the game, resolved inside the transaction.
pub fn store_continue(
    tx: &Tx,
    choice: &ContinueChoice,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<(), StoreError> {
    store_list_decision(tx, Kind::Drop, now, |tx, at| {
        let keys = query(
            tx,
            "SELECT source, source_game_id FROM game_aliases WHERE game_id = (SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?)",
            &[&choice.game.source, &choice.game.source_game_id],
        )?;
        if keys.is_empty() {
            return Err(invalid("unknown game key"));
        }
        Ok(keys
            .iter()
            .map(|r| {
                let c = ContinueChoice {
                    game: KeyRef::new(text(r, 0), text(r, 1)),
                    drop: choice.drop,
                };
                c.observation(at, &new_id())
            })
            .collect())
    })
}

/// `DiscoverStore.platforms`: the IGDB platforms of everything played.
pub fn platforms(conn: &Connection) -> Result<BTreeSet<i32>> {
    let rows = query(
        conn,
        "SELECT platform FROM lifetime_totals UNION SELECT platform FROM play_days",
        &[],
    )?;
    let names: Vec<String> = rows.iter().map(|r| text(r, 0)).collect();
    Ok(platforms::ids_for(names.iter().map(String::as_str)))
}

fn liked(p: &prefs::GamePrefs) -> bool {
    p.favourite || (1..=2).contains(&p.rating) || p.rating >= 4
}

/// `DiscoverStore.tastes`: the rated tracked games with IGDB details (by game id), then the rated games added by hand
/// whose IGDB game is not in the library. `Err` for a played key that is not a number (Kotlin's `toLong` throws).
pub fn tastes(conn: &Connection) -> Result<Vec<Taste>, StoreError> {
    let prefs = report_queries::prefs_by_key(conn)?;
    if prefs.is_empty() {
        return Ok(Vec::new());
    }
    let mut groups: Vec<(i32, Vec<KeyRef>)> = Vec::new();
    let mut index: HashMap<i32, usize> = HashMap::new();
    for r in query(conn, "SELECT game_id, source, source_game_id FROM game_aliases", &[])? {
        let id = r.int(0);
        let i = *index.entry(id).or_insert_with(|| {
            groups.push((id, Vec::new()));
            groups.len() - 1
        });
        groups[i].1.push(KeyRef::new(text(&r, 1), text(&r, 2)));
    }
    let ratings: BTreeMap<i32, prefs::GamePrefs> = groups
        .iter()
        .map(|(id, keys)| {
            let all: Vec<_> = keys
                .iter()
                .flat_map(|k| prefs.get(k).cloned().unwrap_or_default())
                .collect();
            (*id, prefs::current(&all))
        })
        .filter(|(_, p)| liked(p))
        .collect();
    let mut manual: HashMap<i64, prefs::GamePrefs> = HashMap::new();
    for (k, v) in &prefs {
        if k.source != played_choice::PAGE_SOURCE {
            continue;
        }
        let id =
            playd_core::kt::to_long_or_null(&k.source_game_id).ok_or(StoreError::Failed("NumberFormatException"))?;
        let p = prefs::current(v);
        if liked(&p) {
            manual.insert(id, p);
        }
    }
    let mut historical = Vec::new();
    if !manual.is_empty() {
        let ids = manual.keys().map(i64::to_string).collect::<Vec<_>>().join(",");
        let sql = format!(
            "SELECT id, json FROM igdb_meta WHERE id IN ({ids}) AND NOT EXISTS \
             (SELECT 1 FROM igdb_game g JOIN game_aliases a ON a.source=g.source AND a.source_game_id=g.source_game_id \
             WHERE g.status='ok' AND g.igdb_id=igdb_meta.id)"
        );
        for r in query(conn, &sql, &[])? {
            if let Some(info) = meta::parse(r.string(1).as_deref()) {
                historical.push(Taste {
                    info,
                    prefs: manual[&r.long(0)].clone(),
                });
            }
        }
    }
    if ratings.is_empty() {
        return Ok(historical);
    }
    let ids = ratings.keys().map(i32::to_string).collect::<Vec<_>>().join(",");
    let sql = format!(
        "SELECT a.game_id, m.json FROM game_aliases a JOIN igdb_game g ON g.source=a.source AND g.source_game_id=a.source_game_id \
         JOIN igdb_meta m ON m.id=g.igdb_id WHERE g.status='ok' AND a.game_id IN ({ids}) \
         ORDER BY a.game_id, CASE WHEN g.how='user' THEN 0 ELSE 1 END, {}, g.source, g.source_game_id",
        art::IGDB_SOURCE_RANK
    );
    let mut result: Vec<(i32, Taste)> = Vec::new();
    for r in query(conn, &sql, &[])? {
        let id = r.int(0);
        if result.iter().any(|(g, _)| *g == id) {
            continue;
        }
        if let Some(info) = meta::parse(r.string(1).as_deref()) {
            result.push((
                id,
                Taste {
                    info,
                    prefs: ratings[&id].clone(),
                },
            ));
        }
    }
    Ok(result.into_iter().map(|(_, t)| t).chain(historical).collect())
}

/// `DiscoverStore.search`'s title match: per game with no IGDB match on any key, its name key and first key (by source
/// and id), for the names in `names`, in game order of first key.
pub fn unmatched_games(conn: &Connection, names: &HashSet<String>) -> Result<Vec<(String, KeyRef)>> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    if names.is_empty() {
        return Ok(out);
    }
    let rows = query(
        conn,
        "SELECT g.id, g.name, a.source, a.source_game_id FROM games g JOIN game_aliases a ON a.game_id=g.id \
         WHERE g.id NOT IN (SELECT k.game_id FROM game_aliases k JOIN igdb_game m \
         ON k.source=m.source AND k.source_game_id=m.source_game_id WHERE m.status='ok') \
         ORDER BY a.source, a.source_game_id",
        &[],
    )?;
    for r in rows {
        let name = playd_core::report::want_to_play::key(&text(&r, 1));
        if names.contains(&name) && seen.insert(r.int(0)) {
            out.push((name, KeyRef::new(text(&r, 2), text(&r, 3))));
        }
    }
    Ok(out)
}

/// `DiscoverStore.report`'s exclusions: every matched IGDB id and every library game's name key.
pub fn matched_ids_and_names(conn: &Connection) -> Result<(HashSet<i64>, HashSet<String>)> {
    let ids = query(conn, "SELECT DISTINCT igdb_id FROM igdb_game WHERE status='ok'", &[])?
        .iter()
        .map(|r| r.long(0))
        .collect();
    let names = query(conn, "SELECT name FROM games", &[])?
        .iter()
        .map(|r| playd_core::report::want_to_play::key(&text(r, 0)))
        .collect();
    Ok((ids, names))
}
