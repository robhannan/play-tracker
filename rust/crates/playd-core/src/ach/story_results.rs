//! `StoryResults.kt`: the `story_result` rows (state, confidence, members, DLC campaigns), the signature of a game's inputs,
//! and the recompute over a [`StoryStore`] (the database is `playd-db`'s `story` module).

use super::dlc::{self, DlcProgress};
use super::items::AchItem;
use super::story::{self, Confidence, Found, StoryGame, StoryIgdb, StoryOutcome};
use super::story_override::{self, StoredStoryOverride};
use crate::json::{JsonObject, OrgJson, org_json_string};
use crate::model::GameKey;
use crate::text::cmp_utf16;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::{BTreeSet, HashMap};

/// Bump when the classifier or this mapping changes meaning: every stored result is then recomputed once.
pub const VERSION: i32 = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum StoryState {
    Finished,
    NotFinished,
    NoStory,
    Unknown,
}

impl StoryState {
    pub fn wire(self) -> &'static str {
        match self {
            StoryState::Finished => "finished",
            StoryState::NotFinished => "not_finished",
            StoryState::NoStory => "no_story",
            StoryState::Unknown => "unknown",
        }
    }

    pub fn parse(s: &str) -> Option<StoryState> {
        [
            StoryState::Finished,
            StoryState::NotFinished,
            StoryState::NoStory,
            StoryState::Unknown,
        ]
        .into_iter()
        .find(|x| x.wire() == s)
    }
}

/// One achievement of an ending group (or the single pick shown as a suggestion).
#[derive(Clone, Debug, PartialEq)]
pub struct StoryMemberRow {
    pub name: String,
    pub source: String,
    pub earned: bool,
    pub at: Option<String>,
    pub campaign: Option<String>,
    pub missing: bool,
}

/// The precomputed answer for one game (see the Kotlin for which outcomes count).
#[derive(Clone, Debug, PartialEq)]
pub struct StoryResult {
    pub state: StoryState,
    pub confidence: Option<String>,
    pub manual: bool,
    pub ach_name: Option<String>,
    pub finished_at: Option<String>,
    pub members: Vec<StoryMemberRow>,
    pub all_of: bool,
    pub why: String,
    pub dlc: Vec<DlcProgress>,
}

impl StoryResult {
    /// A low-confidence automatic pick kept as a suggestion.
    pub fn suggestion(&self) -> bool {
        self.state == StoryState::Unknown && self.confidence.as_deref() == Some("low") && !self.members.is_empty()
    }

    /// The `members` column as a JSON object: `{"all", "dlc"?, "m": [{"n","s","e","d"?,"campaign"?,"missing"?}]}`; `None`
    /// when there are no members and no campaigns.
    pub fn members_value(&self) -> Option<Value> {
        if self.members.is_empty() && self.dlc.is_empty() {
            return None;
        }
        let mut o = JsonObject::new();
        o.insert("all".into(), json!(self.all_of));
        if !self.dlc.is_empty() {
            o.insert("dlc".into(), dlc::encode(&self.dlc));
        }
        let m = self
            .members
            .iter()
            .map(|m| {
                let mut e = JsonObject::new();
                e.insert("n".into(), json!(m.name));
                e.insert("s".into(), json!(m.source));
                e.insert("e".into(), json!(if m.earned { 1 } else { 0 }));
                if let Some(d) = &m.at {
                    e.insert("d".into(), json!(d));
                }
                if let Some(c) = &m.campaign {
                    e.insert("campaign".into(), json!(c));
                }
                if m.missing {
                    e.insert("missing".into(), json!(true));
                }
                Value::Object(e)
            })
            .collect();
        o.insert("m".into(), Value::Array(m));
        Some(Value::Object(o))
    }

    /// The `members` column's text (org.json's; its key order is not part of the contract, 4.2 compares it parsed).
    pub fn members_json(&self) -> Option<String> {
        self.members_value().map(|v| org_json_string(&v))
    }

    /// `StoryResult.parseMembers`: (all of, members); anything unreadable is "no members".
    pub fn parse_members(json: Option<&str>) -> (bool, Vec<StoryMemberRow>) {
        let none = (false, Vec::new());
        let Some(o) = json.filter(|j| !j.is_empty()).and_then(super::parse_object) else {
            return none;
        };
        let Some(a) = o.opt_array("m") else { return none };
        let mut out = Vec::new();
        for v in a {
            // getJSONObject: a member that is not an object makes the whole column unreadable
            let Some(m) = v.as_object() else { return none };
            let some = |k: &str| Some(m.opt_string_or(k, "")).filter(|s| !s.is_empty());
            out.push(StoryMemberRow {
                name: m.opt_string("n"),
                source: m.opt_string("s"),
                earned: m.opt_int_or("e", 0) == 1,
                at: some("d"),
                campaign: some("campaign"),
                missing: m.opt_boolean("missing"),
            });
        }
        (o.opt_boolean_or("all", false), out)
    }
}

/// A game as the recompute sees it: its derived id, name and source keys.
#[derive(Clone, Debug, PartialEq)]
pub struct StoryGameRef {
    pub id: i32,
    pub name: String,
    pub keys: Vec<GameKey>,
}

/// What `ach_items` holds for one key, cheaply: rows, earned rows, latest fetch.
#[derive(Clone, Debug, PartialEq)]
pub struct KeyStat {
    pub count: i32,
    pub earned: i32,
    pub fetched_at: String,
}

/// The IGDB details in use for a game (`igdb_meta` id and fetch time).
#[derive(Clone, Debug, PartialEq)]
pub struct IgdbMark {
    pub id: i64,
    pub fetched_at: String,
}

/// Where the recompute reads and writes (the database, or memory in tests). A failed read or write ends the recompute
/// with the error; nothing is written then.
pub trait StoryStore {
    type Error;
    fn games(&mut self) -> Result<Vec<StoryGameRef>, Self::Error>;
    fn key_stats(&mut self) -> Result<HashMap<GameKey, KeyStat>, Self::Error>;
    fn igdb_marks(&mut self) -> Result<HashMap<i32, IgdbMark>, Self::Error>;
    fn overrides(&mut self) -> Result<Vec<StoredStoryOverride>, Self::Error>;
    /// Game id to the signature its stored result was computed from.
    fn stored_sigs(&mut self) -> Result<HashMap<i32, String>, Self::Error>;
    fn items(&mut self, key: &GameKey) -> Result<Vec<AchItem>, Self::Error>;
    fn igdb_json(&mut self, id: i64) -> Result<Option<String>, Self::Error>;
    /// Stores `rows` (game id, signature, result) and deletes the rows of `remove`, atomically.
    fn write(&mut self, rows: &[(i32, String, StoryResult)], remove: &BTreeSet<i32>) -> Result<(), Self::Error>;
}

/// What one recompute did; `deferred`: stale games left for the next call because the time budget ran out.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoryStats {
    pub games: usize,
    pub stale: usize,
    pub computed: usize,
    pub deferred: usize,
    pub removed: usize,
    pub ms: i64,
}

/// `StoryResults.outcomeFor`: the items of all the game's keys, IGDB's view, and the latest decision naming any key.
pub fn outcome_for(
    name: &str,
    keys: &[GameKey],
    by_key: &HashMap<GameKey, Vec<AchItem>>,
    igdb_json: Option<&str>,
    overrides: &[StoredStoryOverride],
) -> StoryOutcome {
    let items: Vec<AchItem> = keys
        .iter()
        .flat_map(|k| by_key.get(k).into_iter().flatten().cloned())
        .collect();
    let latest = story_override::latest_for(overrides, keys);
    let other_picks = story_override::other_key_picks(overrides, keys, latest);
    story::classify(&StoryGame {
        name: name.to_string(),
        items,
        igdb: StoryIgdb::from_json(igdb_json),
        decision: latest.cloned(),
        other_picks,
    })
}

fn rows(o: &Found) -> Vec<StoryMemberRow> {
    if !o.members.is_empty() {
        o.members
            .iter()
            .map(|m| StoryMemberRow {
                name: m.story_ref.name.clone().unwrap_or_else(|| m.story_ref.ach_id.clone()),
                source: m.story_ref.source.clone(),
                earned: m.earned,
                at: m.earned_at.clone(),
                campaign: m.campaign.clone(),
                missing: m.missing,
            })
            .collect()
    } else {
        o.story_ref
            .iter()
            .map(|r| StoryMemberRow {
                name: r.name.clone().unwrap_or_else(|| r.ach_id.clone()),
                source: r.source.clone(),
                earned: o.earned,
                at: o.earned_at.clone(),
                campaign: None,
                missing: false,
            })
            .collect()
    }
}

/// `StoryResults.fromOutcome`: only HIGH and MEDIUM automatic results (and every manual one) count; a LOW pick is kept as an
/// unknown suggestion.
pub fn from_outcome(o: &StoryOutcome) -> StoryResult {
    let base = |state, why: &str| StoryResult {
        state,
        confidence: None,
        manual: false,
        ach_name: None,
        finished_at: None,
        members: Vec::new(),
        all_of: false,
        why: why.to_string(),
        dlc: Vec::new(),
    };
    match o {
        StoryOutcome::Story(f) => {
            let name = f.story_ref.as_ref().and_then(|r| r.name.clone());
            if f.manual || f.confidence != Confidence::Low {
                StoryResult {
                    confidence: Some(f.confidence.wire().into()),
                    manual: f.manual,
                    ach_name: name,
                    finished_at: if f.earned { f.earned_at.clone() } else { None },
                    members: if f.members.len() > 1 { rows(f) } else { Vec::new() },
                    all_of: f.all_of,
                    ..base(
                        if f.earned {
                            StoryState::Finished
                        } else {
                            StoryState::NotFinished
                        },
                        &f.why,
                    )
                }
            } else {
                StoryResult {
                    confidence: Some("low".into()),
                    ach_name: name,
                    members: rows(f),
                    ..base(StoryState::Unknown, &format!("low-confidence guess: {}", f.why))
                }
            }
        }
        StoryOutcome::NoStory { why, manual } => StoryResult {
            manual: *manual,
            ..base(StoryState::NoStory, why)
        },
        StoryOutcome::Unknown { why, .. } => base(StoryState::Unknown, why),
    }
}

fn hash(s: &str) -> String {
    Sha256::digest(s.as_bytes())
        .iter()
        .take(10)
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// `StoryResults.signature`: everything one game's result depends on. A plain text hashed with SHA-256 (no JSON in it), so
/// it is the Kotlin's exactly.
pub fn signature(
    g: &StoryGameRef,
    stats: &HashMap<GameKey, KeyStat>,
    igdb: Option<&IgdbMark>,
    stored: Option<&StoredStoryOverride>,
    dlc: &[&StoredStoryOverride],
) -> String {
    let mut s = format!("v{VERSION}|{}", g.name);
    let mut keys: Vec<&GameKey> = g.keys.iter().collect();
    keys.sort_by(|a, b| cmp_utf16(&a.source, &b.source).then_with(|| cmp_utf16(&a.source_game_id, &b.source_game_id)));
    for k in keys {
        s.push_str(&format!("|{}:{}", k.source, k.source_game_id));
        if let Some(st) = stats.get(k) {
            s.push_str(&format!(":{}:{}:{}", st.count, st.earned, st.fetched_at));
        }
    }
    s.push_str(&format!(
        "|ig{}:{}",
        igdb.map_or(0, |i| i.id),
        igdb.map_or("", |i| i.fetched_at.as_str())
    ));
    for c in dlc {
        s.push_str(&format!("|dlc{}:{}", c.id, c.observed_at));
    }
    s.push_str(&format!(
        "|ov{}:{}",
        stored.map_or(0, |o| o.id),
        stored.map_or("", |o| o.observed_at.as_str())
    ));
    hash(&s)
}

/// `StoryResults.recompute`: brings the stored results in line with the inputs, only for games whose signature changed.
/// `budget_ms` (with `clock`, milliseconds) stops classifying once spent; `only` limits the work to one game and deletes
/// nothing.
pub fn recompute<S: StoryStore + ?Sized>(
    store: &mut S,
    clock: &mut dyn FnMut() -> i64,
    budget_ms: Option<i64>,
    only: Option<i32>,
) -> Result<StoryStats, S::Error> {
    let t0 = clock();
    let games = store.games()?;
    let stats = store.key_stats()?;
    let marks = store.igdb_marks()?;
    let overrides = store.overrides()?;
    let sigs = store.stored_sigs()?;
    let dlc_by_key = story_override::dlc_by_key(&overrides);
    let choices = |g: &StoryGameRef| -> Vec<StoredStoryOverride> {
        g.keys
            .iter()
            .flat_map(|k| dlc_by_key.get(k).into_iter().flatten().cloned())
            .collect()
    };
    let current: HashMap<i32, String> = games
        .iter()
        .map(|g| {
            let ch = choices(g);
            let refs: Vec<&StoredStoryOverride> = ch.iter().collect();
            (
                g.id,
                signature(
                    g,
                    &stats,
                    marks.get(&g.id),
                    story_override::latest_stored_for(&overrides, &g.keys),
                    &refs,
                ),
            )
        })
        .collect();
    let stale: Vec<&StoryGameRef> = games
        .iter()
        .filter(|g| only.is_none_or(|o| g.id == o) && sigs.get(&g.id) != current.get(&g.id))
        .collect();
    let ids: BTreeSet<i32> = games.iter().map(|g| g.id).collect();
    let gone: BTreeSet<i32> = if only.is_some() {
        BTreeSet::new()
    } else {
        sigs.keys().copied().filter(|id| !ids.contains(id)).collect()
    };
    if stale.is_empty() && gone.is_empty() {
        return Ok(StoryStats {
            games: games.len(),
            stale: 0,
            computed: 0,
            deferred: 0,
            removed: 0,
            ms: clock() - t0,
        });
    }
    let mut out: Vec<(i32, String, StoryResult)> = Vec::new();
    for g in &stale {
        if budget_ms.is_some_and(|b| clock() - t0 > b) {
            break;
        }
        // A key belongs to one game: only this game's items are held at a time.
        let mut by_key: HashMap<GameKey, Vec<AchItem>> = HashMap::new();
        let mut in_order: Vec<AchItem> = Vec::new();
        for k in &g.keys {
            if stats.contains_key(k) && !by_key.contains_key(k) {
                let items = store.items(k)?;
                in_order.extend(items.iter().cloned());
                by_key.insert(k.clone(), items);
            }
        }
        let ig = match marks.get(&g.id) {
            Some(m) => store.igdb_json(m.id)?,
            None => None,
        };
        let mut result = from_outcome(&outcome_for(&g.name, &g.keys, &by_key, ig.as_deref(), &overrides));
        let list_all = matches!(result.state, StoryState::Finished | StoryState::NotFinished);
        // The Kotlin flattens a HashMap of the keys' items (JVM hash order); this takes them in the game's key order. Only the
        // order of add-ons detected from endings of a game with several keys could differ.
        result.dlc = dlc::resolve(&in_order, ig.as_deref(), &choices(g), list_all);
        out.push((g.id, current[&g.id].clone(), result));
    }
    if !out.is_empty() || !gone.is_empty() {
        store.write(&out, &gone)?;
    }
    Ok(StoryStats {
        games: games.len(),
        stale: stale.len(),
        computed: out.len(),
        deferred: stale.len() - out.len(),
        removed: gone.len(),
        ms: clock() - t0,
    })
}
