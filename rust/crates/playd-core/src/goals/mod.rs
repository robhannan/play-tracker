//! `goals/`: a game's custom goals and progress (`Goals.kt`), the typed list ([`text`], `GoalText.kt` and
//! `GoalTemplates`) and the markers ([`icons`], `GoalIcons.kt`).
//!
//! A decision is stored as an observation of kind `goal` (source `manual`, dedupe key `goal:<uuid>`); derive never reads
//! it. The game is named by any of its keys ([`GameKey`], Kotlin's `KeyRef`).
//!
//! Two results name types another step owns: Kotlin's `storyDecision` returns `ach.StoryOverride` and `achRow` returns
//! `ach.AchRow` (R2c). Here they are [`GoalStory`] and [`GoalAchRow`], which carry the same fields.

pub mod icons;
pub mod text;

use std::collections::HashMap;

use crate::json::{JsonObject, OrgJson, Value, utf16_len};
use crate::model::{GameKey, InvalidObservation, Kind, Observation};
use crate::text::{cmp_utf16, kt_trim};
use crate::zone::{Instant, Zone};

/// `Goals.SOURCE`: the achievement source a goal sheet stands in for.
pub const SOURCE: &str = "goals";
pub const MAX_GOALS: usize = 40;
pub const MAX_NAME: usize = 80;
pub const MAX_COUNT: i32 = 100_000;
const MAX_PART: usize = 256;

fn invalid(m: impl Into<String>) -> InvalidObservation {
    InvalidObservation(m.into())
}

/// Which part of a game's goals a goal belongs to: finishing the story, or the rest of a 100% run.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum GoalGroup {
    Story,
    Full,
}

impl GoalGroup {
    pub fn wire(self) -> &'static str {
        match self {
            GoalGroup::Story => "story",
            GoalGroup::Full => "full",
        }
    }

    pub fn parse(s: &str) -> Option<GoalGroup> {
        [GoalGroup::Story, GoalGroup::Full].into_iter().find(|g| g.wire() == s)
    }
}

/// One goal of a list: `id` is stable across edits (a slug of the name), `total` is how many there are, when known.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GoalDef {
    pub id: String,
    pub name: String,
    pub group: GoalGroup,
    pub icon: String,
    pub total: Option<i32>,
}

impl GoalDef {
    pub fn to_json(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("id".into(), self.id.clone().into());
        o.insert("name".into(), self.name.clone().into());
        o.insert("group".into(), self.group.wire().into());
        o.insert("icon".into(), self.icon.clone().into());
        if let Some(t) = self.total {
            o.insert("total".into(), t.into());
        }
        o
    }
}

/// A person's decision about a game's goals.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum GoalDecision {
    /// The goal list (replaces any earlier list; progress is kept by goal id).
    SetList { game: GameKey, goals: Vec<GoalDef> },
    /// Removes the list and its progress.
    Clear { game: GameKey },
    /// Progress on one goal: `count` found so far, `total` (overrides the list's), `done`, and when ([`at`], ISO UTC;
    /// else the decision's time, unless `time_unknown`).
    Progress {
        game: GameKey,
        goal: String,
        done: bool,
        count: Option<i32>,
        total: Option<i32>,
        at: Option<String>,
        time_unknown: bool,
    },
}

fn key_json(k: &GameKey) -> Value {
    let mut o = JsonObject::new();
    o.insert("source".into(), k.source.clone().into());
    o.insert("source_game_id".into(), k.source_game_id.clone().into());
    Value::Object(o)
}

impl GoalDecision {
    pub fn game(&self) -> &GameKey {
        match self {
            GoalDecision::SetList { game, .. } | GoalDecision::Clear { game } | GoalDecision::Progress { game, .. } => {
                game
            }
        }
    }

    /// The stored payload.
    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("game".into(), key_json(self.game()));
        match self {
            GoalDecision::SetList { goals, .. } => {
                o.insert("action".into(), "list".into());
                o.insert(
                    "goals".into(),
                    Value::Array(goals.iter().map(|g| Value::Object(g.to_json())).collect()),
                );
            }
            GoalDecision::Clear { .. } => {
                o.insert("action".into(), "clear".into());
            }
            GoalDecision::Progress {
                goal,
                done,
                count,
                total,
                at,
                time_unknown,
                ..
            } => {
                o.insert("action".into(), "progress".into());
                o.insert("goal".into(), goal.clone().into());
                o.insert("done".into(), (*done).into());
                if let Some(c) = count {
                    o.insert("count".into(), (*c).into());
                }
                if let Some(t) = total {
                    o.insert("total".into(), (*t).into());
                }
                if let Some(a) = at {
                    o.insert("at".into(), a.clone().into());
                }
                if *time_unknown {
                    o.insert("time_unknown".into(), true.into());
                }
            }
        }
        o
    }
}

/// A stored decision with its row id and time.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredGoal {
    pub id: i64,
    pub observed_at: String,
    pub decision: GoalDecision,
}

/// One goal's current state. `at` is ISO UTC, or `None` when not done or done at an unknown time.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GoalStatus {
    pub def: GoalDef,
    pub count: Option<i32>,
    pub total: Option<i32>,
    pub done: bool,
    pub at: Option<String>,
}

/// A game's goals with their progress, in list order.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GoalSheet {
    pub goals: Vec<GoalStatus>,
}

impl GoalSheet {
    pub fn done(&self) -> usize {
        self.goals.iter().filter(|g| g.done).count()
    }

    pub fn complete(&self) -> bool {
        !self.goals.is_empty() && self.goals.iter().all(|g| g.done)
    }

    pub fn story(&self) -> Vec<&GoalStatus> {
        self.goals.iter().filter(|g| g.def.group == GoalGroup::Story).collect()
    }

    pub fn full(&self) -> Vec<&GoalStatus> {
        self.goals.iter().filter(|g| g.def.group == GoalGroup::Full).collect()
    }

    /// The latest completion time, or `None`.
    pub fn last_done(&self) -> Option<String> {
        self.goals
            .iter()
            .filter_map(|g| g.at.clone())
            .max_by(|a, b| cmp_utf16(a, b))
    }
}

/// The story decision a goal list implies (`ach.StoryOverride` with action `finished` or `not_finished`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GoalStory {
    pub game: GameKey,
    pub finished: bool,
    /// The local day of the last story goal, `YYYY-MM-DD`; `None` when not finished or a time is unknown.
    pub date: Option<String>,
}

impl GoalStory {
    /// The `StoryAction` wire name.
    pub fn action(&self) -> &'static str {
        if self.finished { "finished" } else { "not_finished" }
    }
}

/// `achRow`'s result (`ach.AchRow(source, sourceGameId, earned, total, lastUnlock = …)`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GoalAchRow {
    pub source: &'static str,
    pub source_game_id: String,
    pub earned: usize,
    pub total: usize,
    pub last_unlock: Option<String>,
}

fn is_id(s: &str) -> bool {
    (1..=48).contains(&s.len())
        && s.bytes()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
}

// ---- parsing (stored payloads and request bodies share the shape) ----

fn key(o: &JsonObject) -> Option<GameKey> {
    let k = o.opt_object("game")?;
    let part = |name: &str| {
        let v = k.opt_string(name);
        (!v.is_empty() && utf16_len(&v) <= MAX_PART).then_some(v)
    };
    Some(GameKey::new(part("source")?, part("source_game_id")?))
}

fn count(o: &JsonObject, name: &str, min: i64) -> Result<Option<i32>, InvalidObservation> {
    if !o.has(name) || o.is_null(name) {
        return Ok(None);
    }
    let v = o
        .opt_number(name)
        .ok_or_else(|| invalid(format!("{name} must be a number")))?;
    let n = v.long_value();
    if n < min || n > i64::from(MAX_COUNT) || v.double_value() % 1.0 != 0.0 {
        return Err(invalid(format!("{name} is out of range")));
    }
    Ok(Some(n as i32))
}

/// `parse`: a stored payload; `None` when it is not a valid goal decision.
pub fn parse(o: &JsonObject) -> Option<GoalDecision> {
    parse_strict(o).ok()
}

fn parse_strict(o: &JsonObject) -> Result<GoalDecision, InvalidObservation> {
    let game = key(o).ok_or_else(|| invalid("game is missing"))?;
    match o.opt_string("action").as_str() {
        "clear" => Ok(GoalDecision::Clear { game }),
        "list" => {
            let goals = if let Some(a) = o.opt_array("goals") {
                let mut goals = Vec::with_capacity(a.len());
                for (i, v) in a.iter().enumerate() {
                    let g = v
                        .as_object()
                        .ok_or_else(|| invalid(format!("goal {i} is not an object")))?;
                    goals.push(def(g)?);
                }
                new_ids(&mut goals);
                goals
            } else if o.has("text") {
                text::parse(&o.opt_string("text"))?
            } else {
                return Err(invalid("goals are missing"));
            };
            if goals.is_empty() {
                return Err(invalid("the list has no goals"));
            }
            if goals.len() > MAX_GOALS {
                return Err(invalid(format!("at most {MAX_GOALS} goals")));
            }
            let mut ids: Vec<&str> = goals.iter().map(|g| g.id.as_str()).collect();
            ids.sort_unstable();
            ids.dedup();
            if ids.len() != goals.len() {
                return Err(invalid("goal ids repeat"));
            }
            Ok(GoalDecision::SetList { game, goals })
        }
        "progress" => {
            let id = o.opt_string("goal");
            if !is_id(&id) {
                return Err(invalid("goal is missing"));
            }
            let at_text = o.opt_string_or("at", "");
            let at = if at_text.is_empty() {
                None
            } else {
                Some(
                    Instant::parse(&at_text)
                        .ok_or_else(|| invalid("at is not a time"))?
                        .iso(),
                )
            };
            let done = o.opt_boolean_or("done", false);
            let unknown = done && o.opt_boolean_or("time_unknown", false);
            let count_v = count(o, "count", 0)?;
            let total_v = count(o, "total", 1)?;
            Ok(GoalDecision::Progress {
                game,
                goal: id,
                done,
                count: count_v,
                total: total_v,
                at: if done && !unknown { at } else { None },
                time_unknown: unknown,
            })
        }
        _ => Err(invalid("action must be list, clear or progress")),
    }
}

fn def(o: &JsonObject) -> Result<GoalDef, InvalidObservation> {
    let raw_name = o.opt_string("name");
    let name = kt_trim(&raw_name);
    if name.is_empty() || utf16_len(name) > MAX_NAME {
        return Err(invalid("a goal has no name"));
    }
    // A goal added on the game page has no id yet: `new_ids` makes one from its name.
    let id = o.opt_string_or("id", "");
    if !id.is_empty() && !is_id(&id) {
        return Err(invalid("a goal has no id"));
    }
    let group = GoalGroup::parse(&o.opt_string("group")).unwrap_or(GoalGroup::Full);
    let icon = o.opt_string("icon");
    let icon = if icons::is_name(&icon) {
        icon
    } else {
        icons::guess(name, group).to_string()
    };
    Ok(GoalDef {
        id,
        name: name.to_string(),
        group,
        icon,
        total: count(o, "total", 1)?,
    })
}

/// Ids for goals that came without one: the slug of the name, as the text form makes them, with `-2`, `-3`… when the
/// list already uses it.
fn new_ids(goals: &mut [GoalDef]) {
    let mut used: std::collections::HashSet<String> = goals
        .iter()
        .filter(|g| !g.id.is_empty())
        .map(|g| g.id.clone())
        .collect();
    for g in goals.iter_mut().filter(|g| g.id.is_empty()) {
        let base = text::slug(&g.name);
        let mut id = base.clone();
        let mut i = 2;
        while !used.insert(id.clone()) {
            id = format!("{base}-{i}");
            i += 1;
        }
        g.id = id;
    }
}

/// `parseBody`: the body of `POST /v1/goals`, where a list may be given as `text`. The error is a 400.
///
/// serde reads the body; org.json's `JSONObject(text)` also takes some non-JSON (single quotes, unquoted keys,
/// trailing text), which this refuses.
pub fn parse_body(body: &str) -> Result<GoalDecision, InvalidObservation> {
    match serde_json::from_str::<Value>(kt_trim(body)) {
        Ok(Value::Object(o)) => parse_strict(&o),
        _ => Err(invalid("body is not JSON")),
    }
}

/// `toObservation`: `new_id` is a fresh UUID (`UUID.randomUUID()` in Kotlin; the caller makes it).
pub fn to_observation(d: &GoalDecision, at: Instant, new_id: &str) -> Observation {
    Observation {
        source: "manual".into(),
        kind: Kind::Goal,
        observed_at: at.iso(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: d.payload(),
        dedupe_key: Some(format!("goal:{new_id}")),
    }
}

// ---- state ----

/// `sheet`: the current goals of one game from the decisions that name its keys (any order; replayed by time, then id):
/// the latest list, with the latest progress per goal id. `None` when there is no list (never set, or cleared).
pub fn sheet(decisions: &[StoredGoal]) -> Option<GoalSheet> {
    let mut sorted: Vec<&StoredGoal> = decisions.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id)));
    let mut list: Option<&Vec<GoalDef>> = None;
    let mut progress: HashMap<&str, (&GoalDecision, &str)> = HashMap::new();
    for s in sorted {
        match &s.decision {
            GoalDecision::SetList { goals, .. } => list = Some(goals),
            GoalDecision::Clear { .. } => {
                list = None;
                progress.clear();
            }
            p @ GoalDecision::Progress { goal, .. } => {
                progress.insert(goal.as_str(), (p, s.observed_at.as_str()));
            }
        }
    }
    let l = list?;
    Some(GoalSheet {
        goals: l
            .iter()
            .map(|d| {
                let Some((
                    GoalDecision::Progress {
                        done,
                        count,
                        total,
                        at,
                        time_unknown,
                        ..
                    },
                    when,
                )) = progress.get(d.id.as_str())
                else {
                    return GoalStatus {
                        def: d.clone(),
                        count: None,
                        total: d.total,
                        done: false,
                        at: None,
                    };
                };
                let total = total.or(d.total);
                let done = *done || matches!((total, count), (Some(t), Some(c)) if *c >= t);
                let at = (done && !time_unknown).then(|| at.clone().unwrap_or_else(|| when.to_string()));
                GoalStatus {
                    def: d.clone(),
                    count: *count,
                    total,
                    done,
                    at,
                }
            })
            .collect(),
    })
}

/// `storyDecision`: the story decision a goal list implies, or `None` when it has no story goal: all story goals done is
/// `finished` on the local day of the last of them (unknown when any of them was done at an unknown time), anything less
/// `not_finished`.
pub fn story_decision(s: &GoalSheet, game: &GameKey, zone: &Zone) -> Option<GoalStory> {
    let st = s.story();
    if st.is_empty() {
        return None;
    }
    if !st.iter().all(|g| g.done) {
        return Some(GoalStory {
            game: game.clone(),
            finished: false,
            date: None,
        });
    }
    let date = if st.iter().any(|g| g.at.is_none()) {
        None
    } else {
        st.iter()
            .filter_map(|g| g.at.as_deref())
            .max_by(|a, b| cmp_utf16(a, b))
            .and_then(Instant::parse)
            .map(|i| i.date(zone).to_string())
    };
    Some(GoalStory {
        game: game.clone(),
        finished: true,
        date,
    })
}

/// `storyDiffers`: true when `want` says something other than the decision now in force (`current`, `None` for none or
/// a reset). R4 maps the stored `StoryOverride` to its action wire name and date.
pub fn story_differs(want: &GoalStory, current: Option<(&str, Option<&str>)>) -> bool {
    match current {
        None => true,
        Some((action, date)) => action != want.action() || date != want.date.as_deref(),
    }
}

/// `touchesStory`: a new list, or progress on one of the list's story goals.
pub fn touches_story(d: &GoalDecision, before: Option<&GoalSheet>) -> bool {
    match d {
        GoalDecision::SetList { .. } => true,
        GoalDecision::Progress { goal, .. } => before.is_some_and(|b| b.story().iter().any(|g| &g.def.id == goal)),
        GoalDecision::Clear { .. } => false,
    }
}

/// `achRow`: the sheet as one achievement list (source [`SOURCE`]); complete when every goal is done.
pub fn ach_row(s: &GoalSheet, key: &GameKey) -> GoalAchRow {
    GoalAchRow {
        source: SOURCE,
        source_game_id: format!("{}|{}", key.source, key.source_game_id),
        earned: s.done(),
        total: s.goals.len(),
        last_unlock: s.last_done(),
    }
}
