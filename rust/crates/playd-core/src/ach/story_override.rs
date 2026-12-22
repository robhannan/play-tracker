//! `StoryOverride.kt`: a person's story decisions (observations of kind `story`), their validation, and which one applies
//! to a game.

use super::dlc::{DlcChoice, DlcMode};
use super::kt_len;
use crate::json::{JsonObject, OrgJson};
use crate::model::{GameKey, InvalidObservation, Kind, Observation};
use crate::text::{is_kt_whitespace, is_letter_or_digit, kt_trim};
use crate::zone::{Instant, LocalDate};
use serde_json::{Value, json};
use std::cmp::Ordering;
use std::collections::BTreeMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum StoryAction {
    /// "This achievement is the story one" (`ach`, and `also` for other endings).
    StoryAch,
    NoStory,
    /// Finished by hand, on `date` (`YYYY-MM-DD`, or none for "date unknown").
    Finished,
    NotFinished,
    /// A DLC campaign's decision; neither it nor the trophy ones replace the story decision.
    Dlc,
    Perfect,
    ResetPerfect,
    /// Forget every earlier story decision about this game.
    Reset,
}

impl StoryAction {
    pub const ALL: [StoryAction; 8] = [
        StoryAction::StoryAch,
        StoryAction::NoStory,
        StoryAction::Finished,
        StoryAction::NotFinished,
        StoryAction::Dlc,
        StoryAction::Perfect,
        StoryAction::ResetPerfect,
        StoryAction::Reset,
    ];

    pub fn wire(self) -> &'static str {
        match self {
            StoryAction::StoryAch => "story_ach",
            StoryAction::NoStory => "no_story",
            StoryAction::Finished => "finished",
            StoryAction::NotFinished => "not_finished",
            StoryAction::Dlc => "dlc",
            StoryAction::Perfect => "perfect",
            StoryAction::ResetPerfect => "reset_perfect",
            StoryAction::Reset => "reset",
        }
    }

    pub fn parse(s: &str) -> Option<StoryAction> {
        StoryAction::ALL.into_iter().find(|a| a.wire() == s)
    }

    pub fn is_trophy(self) -> bool {
        matches!(self, StoryAction::Perfect | StoryAction::ResetPerfect)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct AchRef {
    pub source: String,
    pub source_game_id: String,
    pub ach_id: String,
}

impl AchRef {
    pub fn new(source: &str, source_game_id: &str, ach_id: &str) -> AchRef {
        AchRef {
            source: source.into(),
            source_game_id: source_game_id.into(),
            ach_id: ach_id.into(),
        }
    }

    fn to_json(&self) -> Value {
        json!({"source": self.source, "source_game_id": self.source_game_id, "ach_id": self.ach_id})
    }
}

/// One entry per required ending, in the order of `ach` and `also`. `proof_only`: a platinum can prove completion without
/// saying when the campaign was finished.
#[derive(Clone, Debug, PartialEq)]
pub struct Campaign {
    pub name: String,
    pub proof_only: bool,
    pub alternate: Option<AchRef>,
}

/// A person's decision about one game's story (see the Kotlin for the payload).
#[derive(Clone, Debug, PartialEq)]
pub struct StoryOverride {
    pub game: GameKey,
    pub action: StoryAction,
    pub ach: Option<AchRef>,
    pub date: Option<String>,
    pub also: Vec<AchRef>,
    pub need_all: bool,
    pub campaigns: Vec<Campaign>,
    pub dlc: Option<DlcChoice>,
}

impl StoryOverride {
    pub fn new(game: GameKey, action: StoryAction) -> StoryOverride {
        StoryOverride {
            game,
            action,
            ach: None,
            date: None,
            also: Vec::new(),
            need_all: false,
            campaigns: Vec::new(),
            dlc: None,
        }
    }

    /// The stored payload.
    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert(
            "game".into(),
            json!({"source": self.game.source, "source_game_id": self.game.source_game_id}),
        );
        o.insert("action".into(), json!(self.action.wire()));
        if let Some(d) = &self.dlc {
            o.insert("dlc".into(), json!(d.name));
            o.insert("mode".into(), json!(d.mode.wire()));
        }
        if let Some(a) = &self.ach {
            o.insert("ach".into(), a.to_json());
        }
        if !self.also.is_empty() {
            o.insert(
                "also".into(),
                Value::Array(self.also.iter().map(AchRef::to_json).collect()),
            );
        }
        if self.need_all && !self.also.is_empty() {
            o.insert("need".into(), json!("all"));
        }
        if !self.campaigns.is_empty() {
            let a = self
                .campaigns
                .iter()
                .map(|c| {
                    let mut e = JsonObject::new();
                    e.insert("name".into(), json!(c.name));
                    if c.proof_only {
                        e.insert("proof_only".into(), json!(true));
                    }
                    if let Some(alt) = &c.alternate {
                        e.insert("alternate".into(), alt.to_json());
                    }
                    Value::Object(e)
                })
                .collect();
            o.insert("campaigns".into(), Value::Array(a));
        }
        if let Some(d) = &self.date {
            o.insert("date".into(), json!(d));
        }
        o
    }
}

/// A stored decision with its row id and time.
#[derive(Clone, Debug, PartialEq)]
pub struct StoredStoryOverride {
    pub id: i64,
    pub observed_at: String,
    pub decision: StoryOverride,
}

const MAX_PART: usize = 256;
pub const MAX_ALSO: usize = 8;

fn is_date_shape(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 10
        && b.iter().enumerate().all(|(i, c)| {
            if i == 4 || i == 7 {
                *c == b'-'
            } else {
                c.is_ascii_digit()
            }
        })
}

fn part(o: &JsonObject, k: &str) -> String {
    o.opt_string(k)
}

fn ach_ref(a: &JsonObject) -> Option<AchRef> {
    let (s, g, i) = (part(a, "source"), part(a, "source_game_id"), part(a, "ach_id"));
    (!s.is_empty() && !g.is_empty() && !i.is_empty() && kt_len(&i) <= MAX_PART).then_some(AchRef {
        source: s,
        source_game_id: g,
        ach_id: i,
    })
}

fn distinct<T: PartialEq + Clone>(v: &[T]) -> Vec<T> {
    let mut out: Vec<T> = Vec::new();
    for x in v {
        if !out.contains(x) {
            out.push(x.clone());
        }
    }
    out
}

/// `StoryOverrides.parse`: a stored payload, validated; `None` for anything that is not a valid decision.
pub fn parse(payload: &JsonObject) -> Option<StoryOverride> {
    let action = StoryAction::parse(&payload.opt_string_or("action", ""))?;
    let k = payload.opt_object("game")?;
    let s = Some(k.opt_string("source")).filter(|s| !s.is_empty() && kt_len(s) <= MAX_PART)?;
    let g = Some(k.opt_string("source_game_id")).filter(|s| !s.is_empty() && kt_len(s) <= MAX_PART)?;
    let ach = payload.opt_object("ach").and_then(ach_ref);
    let raw_also = payload.opt_array("also");
    let also: Vec<AchRef> = raw_also.map_or_else(Vec::new, |a| {
        a.iter()
            .take(MAX_ALSO)
            .filter_map(|v| v.as_object().and_then(ach_ref))
            .collect()
    });
    if action == StoryAction::StoryAch && ach.is_none() {
        return None;
    }
    let date = Some(payload.opt_string_or("date", "")).filter(|d| !d.is_empty());
    if let Some(d) = &date
        && (!is_date_shape(d) || LocalDate::parse(d).is_none())
    {
        return None;
    }
    let game = GameKey::new(s, g);
    if action == StoryAction::Dlc {
        let name = kt_trim(payload.opt("dlc")?.as_str()?).to_string();
        let mode = DlcMode::parse(&payload.opt_string("mode"))?;
        if !(1..=120).contains(&kt_len(&name)) || !name.chars().any(is_letter_or_digit) || payload.has("campaigns") {
            return None;
        }
        if mode != DlcMode::Finished && date.is_some() {
            return None;
        }
        if mode == DlcMode::Track {
            let ach = ach.as_ref()?;
            if payload.has("also") && raw_also.map(Vec::len) != Some(also.len()) {
                return None;
            }
            let mut all = vec![ach.clone()];
            all.extend(also.iter().cloned());
            if distinct(&all).len() != 1 + also.len() {
                return None;
            }
            if payload.has("need") && (payload.opt_string("need") != "all" || also.is_empty()) {
                return None;
            }
        } else if payload.has("ach") || payload.has("also") || payload.has("need") {
            return None;
        }
        return Some(StoryOverride {
            ach,
            date,
            also,
            need_all: payload.has("need"),
            dlc: Some(DlcChoice { name, mode }),
            ..StoryOverride::new(game, action)
        });
    }
    let pick = action == StoryAction::StoryAch;
    let more: Vec<AchRef> = if pick {
        distinct(
            &also
                .iter()
                .filter(|a| Some(*a) != ach.as_ref())
                .cloned()
                .collect::<Vec<_>>(),
        )
    } else {
        Vec::new()
    };
    let need_all = !more.is_empty() && payload.opt_string("need") == "all";
    let mut campaigns: Vec<Campaign> = Vec::new();
    if payload.has("campaigns") {
        let entries = payload.opt_array("campaigns")?;
        if !need_all || entries.len() != more.len() + 1 || raw_also.map(Vec::len) != Some(more.len()) {
            return None;
        }
        let mut used: Vec<AchRef> = ach.iter().cloned().chain(more.iter().cloned()).collect();
        for e in entries {
            let entry = e.as_object()?;
            let name = kt_trim(entry.opt("name")?.as_str()?).to_string();
            if name.chars().all(is_kt_whitespace)
                || kt_len(&name) > 120
                || campaigns.iter().any(|c| super::eq_ignore_case(&c.name, &name))
            {
                return None;
            }
            let alt = if entry.has("alternate") {
                Some(entry.opt_object("alternate").and_then(ach_ref)?)
            } else {
                None
            };
            if let Some(a) = &alt {
                if used.contains(a) {
                    return None;
                }
                used.push(a.clone());
            }
            campaigns.push(Campaign {
                name,
                proof_only: entry.opt_boolean("proof_only"),
                alternate: alt,
            });
        }
    }
    Some(StoryOverride {
        ach: if pick { ach } else { None },
        date: if action == StoryAction::Finished { date } else { None },
        also: more,
        need_all,
        campaigns,
        ..StoryOverride::new(game, action)
    })
}

/// `StoryOverrides.toObservation`: one observation stamped `at`, dedupe key `story:<new_id()>`.
pub fn to_observation(o: &StoryOverride, at: Instant, new_id: impl FnOnce() -> String) -> Observation {
    Observation {
        source: "manual".into(),
        kind: Kind::Story,
        observed_at: at.iso(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: o.payload(),
        dedupe_key: Some(format!("story:{}", new_id())),
    }
}

fn order(a: &StoredStoryOverride, b: &StoredStoryOverride) -> Ordering {
    crate::text::cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id))
}

/// `maxWithOrNull`: the first of the greatest.
fn latest<'a>(it: impl Iterator<Item = &'a StoredStoryOverride>) -> Option<&'a StoredStoryOverride> {
    it.fold(None, |best: Option<&StoredStoryOverride>, x| match best {
        Some(b) if order(x, b) != Ordering::Greater => Some(b),
        _ => Some(x),
    })
}

fn is_story(o: &StoryOverride) -> bool {
    !o.action.is_trophy() && o.dlc.is_none()
}

/// `StoryOverrides.manualPerfect`: the latest trophy decision across the keys is "perfect".
pub fn manual_perfect(all: &[StoredStoryOverride], keys: &[GameKey]) -> bool {
    latest(
        all.iter()
            .filter(|s| s.decision.action.is_trophy() && keys.contains(&s.decision.game)),
    )
    .is_some_and(|s| s.decision.action == StoryAction::Perfect)
}

/// `StoryOverrides.latestStoredFor`: the latest story decision (a reset included) naming one of `keys`.
pub fn latest_stored_for<'a>(all: &'a [StoredStoryOverride], keys: &[GameKey]) -> Option<&'a StoredStoryOverride> {
    latest(
        all.iter()
            .filter(|s| is_story(&s.decision) && keys.contains(&s.decision.game)),
    )
}

/// `StoryOverrides.latestFor`: as [`latest_stored_for`], `None` for a reset.
pub fn latest_for<'a>(all: &'a [StoredStoryOverride], keys: &[GameKey]) -> Option<&'a StoryOverride> {
    latest_stored_for(all, keys)
        .map(|s| &s.decision)
        .filter(|o| o.action != StoryAction::Reset)
}

/// `StoryOverrides.otherKeyPicks`: each other key's own latest plain pick, when the latest decision is a plain pick.
pub fn other_key_picks(
    all: &[StoredStoryOverride],
    keys: &[GameKey],
    latest_decision: Option<&StoryOverride>,
) -> Vec<AchRef> {
    let Some(l) =
        latest_decision.filter(|l| l.action == StoryAction::StoryAch && !l.need_all && l.campaigns.is_empty())
    else {
        return Vec::new();
    };
    // groupBy keeps the keys' first-seen order.
    let mut groups: Vec<(&GameKey, Vec<&StoredStoryOverride>)> = Vec::new();
    for s in all
        .iter()
        .filter(|s| is_story(&s.decision) && keys.contains(&s.decision.game) && s.decision.game != l.game)
    {
        match groups.iter_mut().find(|(g, _)| **g == s.decision.game) {
            Some(g) => g.1.push(s),
            None => groups.push((&s.decision.game, vec![s])),
        }
    }
    groups
        .into_iter()
        .filter_map(|(_, v)| latest(v.into_iter()).map(|s| &s.decision))
        .filter(|o| o.action == StoryAction::StoryAch && !o.need_all && o.campaigns.is_empty())
        .flat_map(|o| o.ach.iter().cloned().chain(o.also.iter().cloned()))
        .collect()
}

/// `StoryOverrides.parseBody`: the body of `POST /v1/story`.
pub fn parse_body(text: &str) -> Result<StoryOverride, InvalidObservation> {
    let o = super::parse_object(kt_trim(text)).ok_or_else(|| InvalidObservation("body is not JSON".into()))?;
    parse(&o).ok_or_else(|| InvalidObservation("not a valid story decision".into()))
}

/// The decisions of `all` grouped by the key they name (`groupBy { it.override.game }`), for the DLC choices.
pub fn dlc_by_key(all: &[StoredStoryOverride]) -> BTreeMap<GameKey, Vec<StoredStoryOverride>> {
    let mut m: BTreeMap<GameKey, Vec<StoredStoryOverride>> = BTreeMap::new();
    for s in all.iter().filter(|s| s.decision.dlc.is_some()) {
        m.entry(s.decision.game.clone()).or_default().push(s.clone());
    }
    m
}
