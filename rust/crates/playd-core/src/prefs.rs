//! `prefs/Prefs.kt`: a per-game choice of the person's own: a rating, favourite, bookmark or platform correction. Stored as
//! an observation of kind `pref` (source `manual`, dedupe key `pref:<uuid>`); derive never reads it.

use std::collections::{BTreeMap, BTreeSet, HashMap};

use crate::art::decision::key_json;
use crate::igdb::platforms::played_ids;
use crate::json::{JNum, JsonObject, OrgJson, Value, utf16_len};
use crate::model::{GameKey, InvalidObservation, Kind, Observation};
use crate::text::{cmp_utf16, kt_trim};
use crate::zone::Instant;

const MAX_PART: usize = 256;

/// `report.PlatformIcons.IDS`: the tracked platforms a correction may name (R3's report owns the icons).
pub const PLATFORM_ICON_IDS: [&str; 11] = [
    "ps5", "ps4", "switch2", "switch", "xbox", "steam", "ea", "pc", "deck", "mac", "android",
];

fn invalid(m: &str) -> InvalidObservation {
    InvalidObservation(m.into())
}

/// `Pref`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Pref {
    Rating,
    Favourite,
    Bookmark,
    Platform,
}

impl Pref {
    pub fn wire(self) -> &'static str {
        match self {
            Pref::Rating => "rating",
            Pref::Favourite => "favourite",
            Pref::Bookmark => "bookmark",
            Pref::Platform => "platform",
        }
    }

    pub fn max(self) -> Option<i32> {
        match self {
            Pref::Rating => Some(5),
            Pref::Favourite | Pref::Bookmark => Some(1),
            Pref::Platform => None,
        }
    }

    pub fn parse(s: &str) -> Option<Pref> {
        [Pref::Rating, Pref::Favourite, Pref::Bookmark, Pref::Platform]
            .into_iter()
            .find(|p| p.wire() == s)
    }
}

/// `PrefDecision`: one manual preference. A platform decision replaces the whole set for one tracked platform.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PrefDecision {
    pub game: GameKey,
    pub pref: Pref,
    pub value: i32,
    pub tracked_platform: Option<String>,
    /// In the order given, without repeats (Kotlin's `LinkedHashSet`).
    pub platforms: Vec<i32>,
}

impl PrefDecision {
    pub fn new(game: GameKey, pref: Pref, value: i32) -> PrefDecision {
        PrefDecision {
            game,
            pref,
            value,
            tracked_platform: None,
            platforms: Vec::new(),
        }
    }

    /// The platform-correction constructor.
    pub fn platform(game: GameKey, tracked_platform: &str, platforms: Vec<i32>) -> PrefDecision {
        PrefDecision {
            game,
            pref: Pref::Platform,
            value: 0,
            tracked_platform: Some(tracked_platform.into()),
            platforms,
        }
    }

    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("game".into(), key_json(&self.game));
        o.insert("pref".into(), self.pref.wire().into());
        let value: Value = if self.pref == Pref::Platform {
            Value::Array(self.platforms.iter().map(|&p| p.into()).collect())
        } else {
            self.value.into()
        };
        o.insert("value".into(), value);
        // JSONObject.put(name, null) removes the key
        if let Some(t) = &self.tracked_platform {
            o.insert("trackedPlatform".into(), t.clone().into());
        }
        o
    }
}

/// `StoredPref`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredPref {
    pub id: i64,
    pub observed_at: String,
    pub decision: PrefDecision,
}

/// `GamePrefs`: `set` includes cleared scalar preferences; platform overrides hold only active corrections.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct GamePrefs {
    pub rating: i32,
    pub favourite: bool,
    pub bookmark: bool,
    pub set: BTreeSet<Pref>,
    pub platform_overrides: BTreeMap<String, Vec<i32>>,
}

impl GamePrefs {
    pub fn is_selected(&self, p: Pref, value: i32) -> bool {
        match p {
            Pref::Rating => self.rating >= value,
            Pref::Favourite => self.favourite,
            Pref::Bookmark => self.bookmark,
            Pref::Platform => self.platform_overrides.values().any(|v| v.contains(&value)),
        }
    }
}

/// `integer`: a number whose `toInt()` is the same value.
fn integer(raw: Option<&Value>) -> Result<i32, InvalidObservation> {
    let Some(Value::Number(n)) = raw else {
        return Err(invalid("value must be a number"));
    };
    let n = JNum::of(n);
    let v = n.int_value();
    if n.double_value() != f64::from(v) {
        return Err(invalid("value is out of range"));
    }
    Ok(v)
}

/// `parse`: a stored payload; `None` when it is not a valid decision.
pub fn parse(o: &JsonObject) -> Option<PrefDecision> {
    parse_strict(o).ok()
}

fn parse_strict(o: &JsonObject) -> Result<PrefDecision, InvalidObservation> {
    let k = o.opt_object("game").ok_or_else(|| invalid("game is missing"))?;
    let part = |name: &str| {
        let v = k.opt_string(name);
        (!v.is_empty() && utf16_len(&v) <= MAX_PART)
            .then_some(v)
            .ok_or_else(|| invalid("game is missing"))
    };
    let s = part("source")?;
    let g = part("source_game_id")?;
    let pref = Pref::parse(&o.opt_string("pref")).ok_or_else(|| invalid("unknown preference"))?;
    let raw = o.opt("value");
    let game = GameKey::new(s, g);
    if pref == Pref::Platform {
        let platform = o.opt_string("trackedPlatform");
        if !PLATFORM_ICON_IDS.contains(&platform.as_str()) {
            return Err(invalid("unknown tracked platform"));
        }
        let allowed = played_ids();
        let ids: Vec<i32> = if let Some(Value::Array(a)) = raw {
            if a.len() > allowed.len() {
                return Err(invalid("too many platforms"));
            }
            let mut out: Vec<i32> = Vec::new();
            for v in a {
                let i = integer(Some(v))?;
                if !out.contains(&i) {
                    out.push(i);
                }
            }
            out
        } else {
            // Older clients and backups used one ID, with zero for Automatic.
            let i = integer(raw)?;
            if i == 0 { Vec::new() } else { vec![i] }
        };
        if !ids.iter().all(|i| allowed.contains(i)) {
            return Err(invalid("unknown platform choice"));
        }
        return Ok(PrefDecision::platform(game, &platform, ids));
    }
    let value = integer(raw)?;
    if !(0..=pref.max().expect("scalar prefs have a maximum")).contains(&value) {
        return Err(invalid("value is out of range"));
    }
    Ok(PrefDecision::new(game, pref, value))
}

/// `parseBody`: the body of `POST /v1/prefs`. The error is a 400. serde reads it; org.json's `JSONObject(text)` also
/// takes some non-JSON, which this refuses.
pub fn parse_body(body: &str) -> Result<PrefDecision, InvalidObservation> {
    match serde_json::from_str::<Value>(kt_trim(body)) {
        Ok(Value::Object(o)) => parse_strict(&o),
        _ => Err(invalid("body is not JSON")),
    }
}

/// `toObservation`: `new_id` is a fresh UUID (the caller makes it).
pub fn to_observation(d: &PrefDecision, at: Instant, new_id: &str) -> Observation {
    Observation {
        source: "manual".into(),
        kind: Kind::Pref,
        observed_at: at.iso(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: d.payload(),
        dedupe_key: Some(format!("pref:{new_id}")),
    }
}

/// `current`: one game's choices from the decisions that name its keys (any order; replayed by time, then id): the
/// latest value of each pref wins.
pub fn current(decisions: &[StoredPref]) -> GamePrefs {
    let mut sorted: Vec<&StoredPref> = decisions.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id)));
    let mut last: HashMap<Pref, i32> = HashMap::new();
    let mut platforms: BTreeMap<String, Vec<i32>> = BTreeMap::new();
    for s in sorted {
        let d = &s.decision;
        if d.pref == Pref::Platform {
            let key = d
                .tracked_platform
                .clone()
                .expect("a platform decision names its platform");
            if d.platforms.is_empty() {
                platforms.remove(&key);
            } else {
                platforms.insert(key, d.platforms.clone());
            }
        } else {
            last.insert(d.pref, d.value);
        }
    }
    GamePrefs {
        rating: last.get(&Pref::Rating).copied().unwrap_or(0),
        favourite: last.get(&Pref::Favourite).copied().unwrap_or(0) > 0,
        bookmark: last.get(&Pref::Bookmark).copied().unwrap_or(0) > 0,
        set: last.keys().copied().collect(),
        platform_overrides: platforms,
    }
}
