//! The SQLite side of the story recompute (WP16 R2c): `DbStoryStore.kt` and the stored-result read
//! (`DbStoryStore.result`). The recompute itself is `playd_core::ach::story_results::recompute`.

use std::collections::{BTreeSet, HashMap};

use playd_core::ach::dlc;
use playd_core::ach::items::AchItem;
use playd_core::ach::story_override::{self, StoredStoryOverride, StoryAction};
use playd_core::ach::story_results::{IgdbMark, KeyStat, StoryGameRef, StoryResult, StoryState, StoryStore};
use playd_core::model::GameKey;
use rusqlite::{Connection, params};
use serde_json::Value;

use crate::{Error, Result, query};

/// `Db.IGDB_SOURCE_RANK`: which platform's IGDB match a merged game uses when no match was pinned by hand.
pub const IGDB_SOURCE_RANK: &str =
    "CASE g.source WHEN 'steam' THEN 0 WHEN 'psn' THEN 1 WHEN 'xbox' THEN 2 WHEN 'nintendo' THEN 3 ELSE 9 END";

/// `PlayedChoice.PAGE_SOURCE`: the key source of a game marked played by hand (its id is the IGDB id).
pub const PLAYED_SOURCE: &str = "played";

/// `DbStoryStore`, on the writer's transaction (the recompute's write joins it).
///
/// `played` is the IGDB ids of the games currently marked played (`Db.playedGames(db).keys`): a hand "finished" on such
/// a game's page carries over to the library games matched to that IGDB id. Working that set out needs
/// `PlayedChoice.entries` and its platform list, which come with the report's port; until then the caller passes it
/// ([`DbStoryStore::with_played`]), and without it nothing carries over.
pub struct DbStoryStore<'a> {
    conn: &'a Connection,
    played: BTreeSet<i64>,
}

impl<'a> DbStoryStore<'a> {
    pub fn new(conn: &'a Connection) -> DbStoryStore<'a> {
        DbStoryStore {
            conn,
            played: BTreeSet::new(),
        }
    }

    pub fn with_played(conn: &'a Connection, played: BTreeSet<i64>) -> DbStoryStore<'a> {
        DbStoryStore { conn, played }
    }

    /// `readDecisions`: every stored story decision, oldest first; rows that don't parse are skipped.
    fn decisions(&self, filter: &str, args: &[&str]) -> Result<Vec<StoredStoryOverride>> {
        let sql = format!("SELECT id, observed_at, payload FROM observations WHERE kind = 'story'{filter} ORDER BY id");
        let mut out = Vec::new();
        for r in query(self.conn, &sql, args)? {
            let Ok(Value::Object(o)) = serde_json::from_str::<Value>(&r.string(2).unwrap_or_default()) else {
                continue;
            };
            if let Some(decision) = story_override::parse(&o) {
                out.push(StoredStoryOverride {
                    id: r.long(0),
                    observed_at: r.string(1).unwrap_or_default(),
                    decision,
                });
            }
        }
        Ok(out)
    }

    /// `trophies`: the decisions that may mark a game perfect by hand (or clear that).
    pub fn trophies(&self) -> Result<Vec<StoredStoryOverride>> {
        Ok(self
            .decisions(" AND payload LIKE '%perfect%'", &[])?
            .into_iter()
            .filter(|o| o.decision.action.is_trophy())
            .collect())
    }

    /// `recentManualFinishes`: undated hand "finished" decisions since `since` (ISO), by key, the latest time each.
    pub fn recent_manual_finishes(&self, since: &str) -> Result<HashMap<GameKey, String>> {
        Ok(self
            .decisions(" AND observed_at >= ?", &[since])?
            .into_iter()
            .filter(|o| o.decision.action == StoryAction::Finished && o.decision.date.is_none())
            .map(|o| (o.decision.game, o.observed_at))
            .collect())
    }
}

/// `PlayedChoice.finishes`: per played-page key, its latest decision when that is a "finished".
pub fn played_finishes(rows: &[StoredStoryOverride]) -> Vec<(GameKey, StoredStoryOverride)> {
    let mut keys: Vec<&GameKey> = Vec::new();
    for r in rows.iter().filter(|r| r.decision.game.source == PLAYED_SOURCE) {
        if !keys.contains(&&r.decision.game) {
            keys.push(&r.decision.game);
        }
    }
    keys.into_iter()
        .filter_map(|k| {
            let mine: Vec<StoredStoryOverride> = rows.iter().filter(|r| &r.decision.game == k).cloned().collect();
            let last = story_override::latest_stored_for(&mine, std::slice::from_ref(k))?;
            (last.decision.action == StoryAction::Finished).then(|| (k.clone(), last.clone()))
        })
        .collect()
}

impl StoryStore for DbStoryStore<'_> {
    type Error = Error;

    fn games(&mut self) -> Result<Vec<StoryGameRef>> {
        let mut keys: HashMap<i32, Vec<GameKey>> = HashMap::new();
        let aliases = query(
            self.conn,
            "SELECT game_id, source, source_game_id FROM game_aliases ORDER BY game_id, source, source_game_id",
            &[],
        )?;
        for r in aliases {
            keys.entry(r.int(0)).or_default().push(GameKey::new(
                r.string(1).unwrap_or_default(),
                r.string(2).unwrap_or_default(),
            ));
        }
        Ok(query(self.conn, "SELECT id, name FROM games ORDER BY id", &[])?
            .into_iter()
            .map(|r| StoryGameRef {
                id: r.int(0),
                name: r.string(1).unwrap_or_default(),
                keys: keys.remove(&r.int(0)).unwrap_or_default(),
            })
            .collect())
    }

    fn key_stats(&mut self) -> Result<HashMap<GameKey, KeyStat>> {
        let sql = "SELECT source, source_game_id, COUNT(*), TOTAL(earned), COALESCE(MAX(fetched_at), '') FROM ach_items \
                   GROUP BY source, source_game_id";
        Ok(query(self.conn, sql, &[])?
            .into_iter()
            .map(|r| {
                let key = GameKey::new(r.string(0).unwrap_or_default(), r.string(1).unwrap_or_default());
                (
                    key,
                    KeyStat {
                        count: r.int(2),
                        earned: r.double(3) as i32,
                        fetched_at: r.string(4).unwrap_or_default(),
                    },
                )
            })
            .collect())
    }

    fn igdb_marks(&mut self) -> Result<HashMap<i32, IgdbMark>> {
        // The same pick as the game page (IgdbPick.select) and the Games list: a hand pin first, then Steam, PSN, Xbox,
        // Nintendo, then the rest. A merged game classifies its story and DLC from the IGDB record its page shows.
        let sql = format!(
            "SELECT a.game_id, m.id, m.fetched_at FROM igdb_game g JOIN igdb_meta m ON m.id = g.igdb_id \
             JOIN game_aliases a ON a.source = g.source AND a.source_game_id = g.source_game_id WHERE g.status = 'ok' \
             ORDER BY a.game_id, CASE WHEN g.how = 'user' THEN 0 ELSE 1 END, {IGDB_SOURCE_RANK}, g.source, g.source_game_id"
        );
        let mut out = HashMap::new();
        for r in query(self.conn, &sql, &[])? {
            out.entry(r.int(0)).or_insert_with(|| IgdbMark {
                id: r.long(1),
                fetched_at: r.string(2).unwrap_or_default(),
            });
        }
        Ok(out)
    }

    fn overrides(&mut self) -> Result<Vec<StoredStoryOverride>> {
        let mut rows = self.decisions("", &[])?;
        let finishes = played_finishes(&rows);
        let active: Vec<i64> = self
            .played
            .iter()
            .copied()
            .filter(|id| finishes.iter().any(|(k, _)| k.source_game_id == id.to_string()))
            .collect();
        if finishes.is_empty() || active.is_empty() {
            return Ok(rows);
        }
        // The original time is kept, so a newer decision on a platform key wins.
        let ids: Vec<String> = active.iter().map(i64::to_string).collect();
        let sql = format!(
            "SELECT source, source_game_id, igdb_id FROM igdb_game WHERE status='ok' AND igdb_id IN ({})",
            ids.join(",")
        );
        let mut matched = Vec::new();
        for r in query(self.conn, &sql, &[])? {
            let page = r.long(2).to_string();
            let Some((_, row)) = finishes.iter().find(|(k, _)| k.source_game_id == page) else {
                continue;
            };
            let mut decision = row.decision.clone();
            decision.game = GameKey::new(r.string(0).unwrap_or_default(), r.string(1).unwrap_or_default());
            matched.push(StoredStoryOverride {
                id: row.id,
                observed_at: row.observed_at.clone(),
                decision,
            });
        }
        rows.extend(matched);
        Ok(rows)
    }

    fn stored_sigs(&mut self) -> Result<HashMap<i32, String>> {
        Ok(query(self.conn, "SELECT game_id, sig FROM story_result", &[])?
            .into_iter()
            .map(|r| (r.int(0), r.string(1).unwrap_or_default()))
            .collect())
    }

    fn items(&mut self, key: &GameKey) -> Result<Vec<AchItem>> {
        let sql = "SELECT ach_id, name, description, earned, earned_at, rarity, hidden, grp, fetched_at FROM ach_items \
                   WHERE source = ? AND source_game_id = ?";
        Ok(query(self.conn, sql, &[&key.source, &key.source_game_id])?
            .into_iter()
            .map(|r| AchItem {
                source: key.source.clone(),
                source_game_id: key.source_game_id.clone(),
                ach_id: r.string(0).unwrap_or_default(),
                name: r.string(1).unwrap_or_default(),
                description: r.string(2),
                earned: r.int(3) == 1,
                earned_at: r.string(4),
                rarity: (!r.is_null(5)).then(|| r.double(5)),
                hidden: r.int(6) == 1,
                group: r.string(7),
                fetched_at: r.string(8).unwrap_or_default(),
                icon: None,
                icon_locked: None,
            })
            .collect())
    }

    fn igdb_json(&mut self, id: i64) -> Result<Option<String>> {
        Ok(
            query(self.conn, "SELECT json FROM igdb_meta WHERE id = ?", &[&id.to_string()])?
                .first()
                .and_then(|r| r.string(0)),
        )
    }

    fn write(&mut self, rows: &[(i32, String, StoryResult)], remove: &BTreeSet<i32>) -> Result<()> {
        // The caller's transaction makes this atomic (`DbStoryStore.write` opens a nested one).
        for id in remove {
            self.conn
                .execute("DELETE FROM story_result WHERE game_id = ?", params![id])?;
        }
        if rows.is_empty() {
            return Ok(());
        }
        let mut st = self.conn.prepare(
            "INSERT OR REPLACE INTO story_result(game_id, state, confidence, manual, ach_name, finished_at, members, why, sig) \
             VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )?;
        for (id, sig, r) in rows {
            st.execute(params![
                i64::from(*id),
                r.state.wire(),
                r.confidence,
                i64::from(r.manual),
                r.ach_name,
                r.finished_at,
                r.members_json(),
                take_utf16(&r.why, 400),
                sig,
            ])?;
        }
        Ok(())
    }
}

/// `String.take(n)`: the first `n` UTF-16 units, not splitting a surrogate pair's first half off on its own unless
/// Kotlin would (it cuts by unit; a cut through a pair keeps the high surrogate, which SQLite stores as U+FFFD here).
fn take_utf16(s: &str, n: usize) -> String {
    let mut units = 0;
    let mut out = String::new();
    for c in s.chars() {
        let w = c.len_utf16();
        if units + w > n {
            if units < n {
                out.push('\u{FFFD}');
            }
            break;
        }
        units += w;
        out.push(c);
    }
    out
}

/// `DbStoryStore.result`: one game's stored result, or `None` (also for a state this build doesn't know).
pub fn result(conn: &Connection, game_id: i32) -> Result<Option<StoryResult>> {
    let rows = query(
        conn,
        "SELECT state, confidence, manual, ach_name, finished_at, members, why FROM story_result WHERE game_id = ?",
        &[&game_id.to_string()],
    )?;
    let Some(r) = rows.first() else { return Ok(None) };
    let Some(state) = StoryState::parse(&r.string(0).unwrap_or_default()) else {
        return Ok(None);
    };
    let members = r.string(5);
    let (all_of, list) = StoryResult::parse_members(members.as_deref());
    Ok(Some(StoryResult {
        state,
        confidence: r.string(1),
        manual: r.int(2) == 1,
        ach_name: r.string(3),
        finished_at: r.string(4),
        members: list,
        all_of,
        why: r.string(6).unwrap_or_default(),
        dlc: dlc::decode(members.as_deref()),
    }))
}

#[cfg(test)]
mod tests {
    use super::take_utf16;

    #[test]
    fn why_is_cut_by_utf16_units() {
        assert_eq!(take_utf16("abc", 2), "ab");
        assert_eq!(take_utf16("abc", 5), "abc");
        assert_eq!(take_utf16("a😀b", 2), "a\u{FFFD}");
        assert_eq!(take_utf16("a😀b", 3), "a😀");
    }
}
