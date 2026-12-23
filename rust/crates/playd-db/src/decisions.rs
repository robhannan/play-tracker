//! The report decisions' writes in `Db.kt` (WP16 R4c): `storeStoryOverride`, `storePlayedCompletion`, `attachPlayed`,
//! `storeGoal` and `storePref`. Each runs inside the caller's write transaction; an [`DecisionError::Invalid`] is the
//! Kotlin `InvalidObservation` (a 400) and rolls the transaction back. `new_id` makes each dedupe key's id (a random UUID
//! in production), in the order Kotlin asks for them.

use std::collections::HashSet;

use playd_core::ach::story_override::{self, StoryAction, StoryOverride};
use playd_core::ach::story_results::{StoryState, StoryStore};
use playd_core::goals::{self, GoalDecision, StoredGoal};
use playd_core::model::{InvalidObservation, Kind};
use playd_core::prefs::{self, Pref, PrefDecision};
use playd_core::report::played_choice::{self, PlayedChoice};
use playd_core::report::report_data::KeyRef;
use playd_core::report::{platform_icons, played_platforms};
use playd_core::zone::{Instant, Zone};

use crate::art::{goal_decisions, insert_rows, stamp_after};
use crate::report_queries::{played_games, prefs_by_key};
use crate::story::{self, DbStoryStore};
use crate::{Error, Tx, query};

#[derive(Debug)]
pub enum DecisionError {
    Invalid(InvalidObservation),
    Db(Error),
}

impl From<Error> for DecisionError {
    fn from(e: Error) -> Self {
        DecisionError::Db(e)
    }
}

impl From<rusqlite::Error> for DecisionError {
    fn from(e: rusqlite::Error) -> Self {
        DecisionError::Db(Error::Sqlite(e))
    }
}

impl From<InvalidObservation> for DecisionError {
    fn from(e: InvalidObservation) -> Self {
        DecisionError::Invalid(e)
    }
}

pub type Result<T> = std::result::Result<T, DecisionError>;

fn invalid(msg: &str) -> DecisionError {
    DecisionError::Invalid(InvalidObservation(msg.into()))
}

/// `SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?`, else "unknown game key".
fn game_of(tx: &Tx, k: &KeyRef) -> Result<i32> {
    let rows = query(
        tx,
        "SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?",
        &[&k.source, &k.source_game_id],
    )?;
    rows.first()
        .map(|r| r.int(0))
        .ok_or_else(|| invalid("unknown game key"))
}

/// The keys of a game, in SQLite's order.
fn keys_of(tx: &Tx, game_id: i32) -> Result<Vec<KeyRef>> {
    Ok(query(
        tx,
        "SELECT source, source_game_id FROM game_aliases WHERE game_id = ?",
        &[&game_id.to_string()],
    )?
    .into_iter()
    .map(|r| KeyRef::new(r.string(0).unwrap_or_default(), r.string(1).unwrap_or_default()))
    .collect())
}

/// `storeStoryOverride`: checks the decision names this game's own keys and achievements, stores it after every earlier
/// `story` row and returns the game id (the caller recomputes that game's result).
pub fn store_story_override(
    tx: &Tx,
    o: &StoryOverride,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<i32> {
    let game_id = game_of(tx, &o.game)?;
    let own: HashSet<(String, String)> = keys_of(tx, game_id)?
        .into_iter()
        .map(|k| (k.source, k.source_game_id))
        .collect();
    let refs = o
        .ach
        .iter()
        .chain(o.also.iter())
        .chain(o.campaigns.iter().filter_map(|c| c.alternate.as_ref()));
    for a in refs {
        if !own.contains(&(a.source.clone(), a.source_game_id.clone())) {
            return Err(invalid("achievement is not one of this game's"));
        }
    }
    let start = stamp_after(tx, Kind::Story, now)?;
    insert_rows(tx, &[story_override::to_observation(o, start, &mut *new_id)])?;
    Ok(game_id)
}

/// `storePlayedCompletion`: Completed on a game added by hand (`finished` or `reset` only).
pub fn store_played_completion(
    tx: &Tx,
    o: &StoryOverride,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<()> {
    let at = stamp_after(tx, Kind::Story, now)?;
    if o.action != StoryAction::Finished && o.action != StoryAction::Reset {
        return Err(invalid("Invalid completion action"));
    }
    if !played_games(tx)?.iter().any(|(_, e)| e.page_key() == o.game) {
        return Err(invalid("unknown game key"));
    }
    insert_rows(tx, &[story_override::to_observation(o, at, &mut *new_id)])?;
    Ok(())
}

/// `attachPlayed`: folds the played entry `played` into the tracked game of `tracked` as decisions the game page could
/// make itself (platforms, rating, favourite, bookmark, Completed), then unmarks the entry. Returns the tracked game's id and
/// whether a story decision was stored.
pub fn attach_played(
    tx: &Tx,
    played: &KeyRef,
    tracked: &KeyRef,
    now: Instant,
    new_id: &mut dyn FnMut() -> String,
) -> Result<(i32, bool)> {
    let entry: PlayedChoice = played_games(tx)?
        .into_iter()
        .map(|(_, e)| e)
        .find(|e| e.page_key() == *played)
        .ok_or_else(|| invalid("unknown game key"))?;
    let game_id = game_of(tx, tracked)?;
    let keys = keys_of(tx, game_id)?;
    let by_key = prefs_by_key(tx)?;
    let current = prefs::current(
        &keys
            .iter()
            .flat_map(|k| by_key.get(k).cloned().unwrap_or_default())
            .collect::<Vec<_>>(),
    );
    let carried = prefs::current(by_key.get(played).map(Vec::as_slice).unwrap_or_default());
    let mut decisions: Vec<PrefDecision> = Vec::new();
    if !entry.platforms.is_empty() {
        let id = game_id.to_string();
        let icons = platform_icons::ids();
        let platform = query(
            tx,
            "SELECT platform, SUM(m) FROM (SELECT platform, COALESCE(minutes, 0) AS m FROM lifetime_totals WHERE game_id = ? \
             UNION ALL SELECT platform, minutes FROM play_days WHERE game_id = ?) GROUP BY platform ORDER BY SUM(m) DESC",
            &[&id, &id],
        )?
        .into_iter()
        .filter_map(|r| r.string(0))
        .find(|p| icons.contains(&p.as_str()));
        if let Some(platform) = platform {
            let base: Vec<i32> = current
                .platform_overrides
                .get(&platform)
                .cloned()
                .unwrap_or_else(|| played_platforms::tracked_id(&platform).into_iter().collect());
            let allowed = played_platforms::ids();
            let mut merged = base.clone();
            for p in entry.platforms.iter().filter(|p| allowed.contains(p)) {
                if !merged.contains(p) {
                    merged.push(*p);
                }
            }
            if merged.len() != base.len() {
                decisions.push(PrefDecision::platform(tracked.clone(), &platform, merged));
            }
        }
    }
    if current.rating == 0 && carried.rating > 0 {
        decisions.push(PrefDecision::new(tracked.clone(), Pref::Rating, carried.rating));
    }
    if !current.favourite && carried.favourite {
        decisions.push(PrefDecision::new(tracked.clone(), Pref::Favourite, 1));
    }
    if !current.bookmark && carried.bookmark {
        decisions.push(PrefDecision::new(tracked.clone(), Pref::Bookmark, 1));
    }
    let finished = DbStoryStore::new(tx)
        .played_completions()?
        .into_iter()
        .rev()
        .find(|(k, _)| k == played)
        .is_some_and(|(_, r)| r.state == StoryState::Finished);
    let story = finished && story::result(tx, game_id)?.map(|r| r.state) != Some(StoryState::Finished);
    let pref_at = stamp_after(tx, Kind::Pref, now)?;
    let mut rows: Vec<_> = decisions
        .iter()
        .map(|d| prefs::to_observation(d, pref_at, &new_id()))
        .collect();
    if story {
        let at = stamp_after(tx, Kind::Story, now)?;
        let o = StoryOverride::new(tracked.clone(), StoryAction::Finished);
        rows.push(story_override::to_observation(&o, at, &mut *new_id));
    }
    let unmarked = PlayedChoice { played: false, ..entry };
    let at = stamp_after(tx, Kind::Played, now)?;
    rows.push(unmarked.observation(at, &new_id()));
    insert_rows(tx, &rows)?;
    Ok((game_id, story))
}

/// `storeGoal`: stores a goal decision for the game of its key. Progress must name a goal of the current list. A new
/// list, or progress on a story goal, also stores the story decision the list implies when it differs from the one in
/// force. Returns the game id and whether a story decision was stored.
pub fn store_goal(
    tx: &Tx,
    d: &GoalDecision,
    now: Instant,
    zone: &Zone,
    new_id: &mut dyn FnMut() -> String,
) -> Result<(i32, bool)> {
    let game_id = game_of(tx, d.game())?;
    let keys = keys_of(tx, game_id)?;
    let stored: Vec<StoredGoal> = goal_decisions(tx)?
        .into_iter()
        .filter(|s| keys.contains(s.decision.game()))
        .collect();
    let before = goals::sheet(&stored);
    if let GoalDecision::Progress { goal, .. } = d {
        let Some(b) = &before else {
            return Err(invalid("this game has no goals"));
        };
        if !b.goals.iter().any(|g| &g.def.id == goal) {
            return Err(invalid("unknown goal"));
        }
    }
    let at = stamp_after(tx, Kind::Goal, now)?;
    let obs = goals::to_observation(d, at, &new_id());
    insert_rows(tx, std::slice::from_ref(&obs))?;
    let mut story = false;
    if goals::touches_story(d, before.as_ref()) {
        let mut all = stored;
        all.push(StoredGoal {
            id: i64::MAX,
            observed_at: obs.observed_at.clone(),
            decision: d.clone(),
        });
        let want = goals::sheet(&all).and_then(|s| goals::story_decision(&s, d.game(), zone));
        if let Some(want) = want {
            let overrides = DbStoryStore::new(tx).overrides()?;
            let current = story_override::latest_for(&overrides, &keys);
            if goals::story_differs(&want, current.map(|o| (o.action.wire(), o.date.as_deref()))) {
                let action = if want.finished {
                    StoryAction::Finished
                } else {
                    StoryAction::NotFinished
                };
                let o = StoryOverride {
                    date: want.date.clone(),
                    ..StoryOverride::new(want.game.clone(), action)
                };
                let at = stamp_after(tx, Kind::Story, now)?;
                insert_rows(tx, &[story_override::to_observation(&o, at, &mut *new_id)])?;
                story = true;
            }
        }
    }
    Ok((game_id, story))
}

/// `storePref`: stores a preference for the game of its key, after every earlier one.
pub fn store_pref(tx: &Tx, d: &PrefDecision, now: Instant, new_id: &mut dyn FnMut() -> String) -> Result<()> {
    let known = if let Some(platform) = &d.tracked_platform {
        !query(
            tx,
            "SELECT 1 FROM game_aliases a WHERE a.source = ? AND a.source_game_id = ? AND (\
             EXISTS (SELECT 1 FROM lifetime_totals WHERE game_id = a.game_id AND platform = ?) OR \
             EXISTS (SELECT 1 FROM play_days WHERE game_id = a.game_id AND platform = ?) OR \
             EXISTS (SELECT 1 FROM observations WHERE source = a.source AND source_game_id = a.source_game_id AND kind = 'total' AND platform = ?))",
            &[&d.game.source, &d.game.source_game_id, platform, platform, platform],
        )?
        .is_empty()
    } else if d.game.source == played_choice::PAGE_SOURCE {
        played_games(tx)?.iter().any(|(_, e)| e.page_key() == d.game)
    } else {
        !query(
            tx,
            "SELECT 1 FROM game_aliases WHERE source = ? AND source_game_id = ?",
            &[&d.game.source, &d.game.source_game_id],
        )?
        .is_empty()
    };
    if !known {
        return Err(invalid("unknown game key"));
    }
    let at = stamp_after(tx, Kind::Pref, now)?;
    insert_rows(tx, &[prefs::to_observation(d, at, &new_id())])?;
    Ok(())
}
