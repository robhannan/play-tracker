//! `XboxParse.kt` and `XboxEdition.kt`: Xbox via OpenXBL.
//!
//! Titles kept: `type` "Game" with an all-digit titleId and a lastTimePlayed after 2000. Platform: `pc` when `devices` is listed
//! and has no Xbox, else `xbox`. Stats (`MinutesPlayed`) are one request per title, so a run fetches only [`plan`]'s picks.
//!
//! State: `{"t": {"<titleId>": {"l": lastPlayedEpochSeconds, "m": minutes?, "r": 1?}}, "editions": {"<titleId>": platformId}}`.
//! An entry exists once stats were fetched; `r` asks for one re-fetch (the history moved but the minutes did not).

use std::cmp::Ordering;
use std::collections::{BTreeSet, HashMap};

use super::art_hint::{ArtCand, ArtHint, ArtSet, ArtShape};
use super::{BadResponse, Diff, all_digits, bad, non_empty, obj, parse_object};
use crate::derive::games::pc_title;
use crate::http::equals_ignore_case;
use crate::json::{JNum, JsonObject, OrgJson, Value};
use crate::model::{Kind, Observation};
use crate::text::{cmp_utf16, kt_trim};
use crate::zone::Instant;

pub const SOURCE: &str = "xbox";
pub const PLATFORM: &str = "xbox";
/// 2000-01-01; Xbox uses year 0001 for "never".
const MIN_VALID_LAST_PLAYED: i64 = 946_684_800;

/// `XboxAchievement` (`ach/Ach.kt`): the `achievement` object of a title-history entry, which `XboxParse.achOf` reads.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct XboxAchievement {
    pub current: i32,
    pub total: i32,
    pub current_score: i32,
    pub total_score: i32,
    pub percent: i32,
    pub base_completed: bool,
}

/// `XboxEdition`: the edition a title ID stands for.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum XboxEdition {
    Windows,
    X360,
    One,
    Series,
}

impl XboxEdition {
    pub const ALL: [XboxEdition; 4] = [
        XboxEdition::Windows,
        XboxEdition::X360,
        XboxEdition::One,
        XboxEdition::Series,
    ];

    /// IGDB's platform id.
    pub fn platform_id(self) -> i32 {
        match self {
            XboxEdition::Windows => 6,
            XboxEdition::X360 => 12,
            XboxEdition::One => 49,
            XboxEdition::Series => 169,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            XboxEdition::Windows => "Windows",
            XboxEdition::X360 => "Xbox 360",
            XboxEdition::One => "Xbox One",
            XboxEdition::Series => "Xbox Series X|S",
        }
    }

    /// The Kotlin constant's name (`X360`), as the golden corpus writes it.
    pub fn constant(self) -> &'static str {
        match self {
            XboxEdition::Windows => "WINDOWS",
            XboxEdition::X360 => "X360",
            XboxEdition::One => "ONE",
            XboxEdition::Series => "SERIES",
        }
    }

    /// `fromHistory`. A 360 title can also list One and Series through backwards compatibility.
    pub fn from_history(name: Option<&str>, devices: &BTreeSet<String>, media_type: &str) -> Option<XboxEdition> {
        let only = |d: &str| devices.len() == 1 && devices.contains(d);
        let pc_devices = !devices.is_empty() && devices.iter().all(|d| d == "PC" || d == "Win32");
        if pc_title(name) || pc_devices {
            Some(XboxEdition::Windows)
        } else if devices.contains("Xbox360") || media_type == "Xbox360Game" || media_type == "XboxArcadeGame" {
            Some(XboxEdition::X360)
        } else if only("XboxOne") {
            Some(XboxEdition::One)
        } else if only("XboxSeries") {
            Some(XboxEdition::Series)
        } else {
            None
        }
    }

    /// `resolve`: the stored edition (0 is "ambiguous"), else the catalogue only when it has one possible Xbox release (360).
    pub fn resolve(
        name: Option<&str>,
        id: &str,
        editions: Option<&JsonObject>,
        releases: impl FnOnce() -> Vec<i32>,
    ) -> Option<XboxEdition> {
        if pc_title(name) {
            return Some(XboxEdition::Windows);
        }
        if let Some(e) = editions.filter(|e| e.has(id)) {
            let n = e.opt_int(id);
            return XboxEdition::ALL.into_iter().find(|x| x.platform_id() == n);
        }
        let consoles: BTreeSet<i32> = releases()
            .into_iter()
            .filter(|r| matches!(r, 11 | 12 | 49 | 169))
            .collect();
        (consoles.len() == 1 && consoles.contains(&12)).then_some(XboxEdition::X360)
    }
}

/// `XboxTitle`: one title of the account's title history. `last_played` is epoch seconds.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct XboxTitle {
    pub id: String,
    pub name: Option<String>,
    pub last_played: i64,
    pub platform: String,
    pub art: ArtSet,
    pub ach: Option<XboxAchievement>,
    /// `devices` lists Xbox360: picks the achievements endpoint of the unlock-dates fetch.
    pub legacy360: bool,
    pub modern_devices: bool,
    pub edition: Option<XboxEdition>,
}

impl XboxTitle {
    /// `XboxTitle(id, name, lastPlayed)` with the defaults.
    pub fn new(id: &str, name: Option<&str>, last_played: i64) -> XboxTitle {
        XboxTitle {
            id: id.into(),
            name: name.map(str::to_string),
            last_played,
            platform: PLATFORM.into(),
            art: ArtSet::default(),
            ach: None,
            legacy360: false,
            modern_devices: false,
            edition: None,
        }
    }
}

/// `JSONObject(body).optJSONObject("content")`.
fn content(body: &str) -> Option<JsonObject> {
    parse_object(body).and_then(|o| o.opt_object("content").cloned())
}

/// `parseTitles`.
pub fn parse_titles(body: &str) -> Result<Vec<XboxTitle>, BadResponse> {
    let content = content(body).ok_or_else(|| bad("not an OpenXBL response"))?;
    let arr = content.opt_array("titles").ok_or_else(|| bad("no titles array"))?;
    let mut out = Vec::with_capacity(arr.len());
    for v in arr {
        let Some(t) = v.as_object() else { continue };
        if t.opt_string_or("type", "") != "Game" {
            continue;
        }
        let id = t.opt_string_or("titleId", "");
        if id.is_empty() || !all_digits(&id) {
            continue;
        }
        let devices: BTreeSet<String> = t
            .opt_array("devices")
            .map(|a| (0..a.len()).map(|i| a.opt_string_or(i, "")).collect())
            .unwrap_or_default();
        let pc_only = !devices.is_empty() && !devices.iter().any(|d| d.starts_with("Xbox"));
        let lp = t
            .opt_object("titleHistory")
            .map(|h| h.opt_string_or("lastTimePlayed", ""))
            .filter(|s| !s.is_empty())
            .and_then(|s| Instant::parse(&s))
            .map(|i| i.second);
        let Some(lp) = lp else { continue };
        if lp < MIN_VALID_LAST_PLAYED {
            continue;
        }
        let name = non_empty(t.opt_string_or("name", ""));
        let edition = XboxEdition::from_history(name.as_deref(), &devices, &t.opt_string("mediaItemType"));
        out.push(XboxTitle {
            id,
            name,
            last_played: lp,
            platform: if pc_only { "pc" } else { PLATFORM }.into(),
            art: art_of(t),
            ach: ach_of(t),
            legacy360: devices.contains("Xbox360"),
            modern_devices: devices.contains("XboxOne") || devices.contains("XboxSeries"),
            edition,
        });
    }
    Ok(out)
}

/// `artOf`: `images[]` (`{url, type}`) and `displayImage`. Poster: Poster, BoxArt, BrandedKeyArt, displayImage, Tile.
/// Backdrop: SuperHeroArt, else TitledHeroArt. No logo.
pub fn art_of(t: &JsonObject) -> ArtSet {
    let mut by_type: HashMap<String, String> = HashMap::new();
    if let Some(imgs) = t.opt_array("images") {
        for v in imgs {
            let Some(o) = v.as_object() else { continue };
            let ty = o.opt_string_or("type", "");
            let url = o.opt_string_or("url", "");
            if !ty.is_empty() && !url.is_empty() {
                by_type.entry(ty).or_insert(url);
            }
        }
    }
    let get = |ty: &str| by_type.get(ty).cloned();
    let display = t.opt_str("displayImage").filter(|s| !s.is_empty()).map(str::to_string);
    let poster = get("Poster")
        .map(|u| ArtCand::new(u, ArtShape::Portrait))
        .or_else(|| get("BoxArt").map(|u| ArtCand::new(u, ArtShape::Square)))
        .or_else(|| get("BrandedKeyArt").map(|u| ArtCand::new(u, ArtShape::Portrait)))
        .or_else(|| display.map(|u| ArtCand::new(u, ArtShape::Square)))
        .or_else(|| get("Tile").map(|u| ArtCand::new(u, ArtShape::Square)));
    let backdrop = get("SuperHeroArt")
        .or_else(|| get("TitledHeroArt"))
        .map(|u| ArtCand::new(u, ArtShape::Landscape));
    ArtSet {
        poster,
        backdrop,
        logo: None,
    }
}

/// `x.toString()` of a value org.json holds: a string as is, a number as Java writes it, `null`, `true`, or JSON text.
fn java_to_string(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Number(n) => JNum::of(n).to_java_string(),
        Value::Null => "null".into(),
        Value::Bool(b) => b.to_string(),
        other => crate::json::org_json_string(other),
    }
}

/// `parseXuid`: the account's xuid (`content.xuid`), or `None` when absent or not digits. Never logged.
pub fn parse_xuid(body: &str) -> Option<String> {
    let x = content(body)?.opt("xuid").map(java_to_string)?;
    let x = kt_trim(&x);
    (!x.is_empty() && all_digits(x)).then(|| x.to_string())
}

/// `achOf`: the title's `achievement` block; negative numbers read as 0.
pub fn ach_of(t: &JsonObject) -> Option<XboxAchievement> {
    let a = t.opt_object("achievement")?;
    let n = |k: &str| a.opt_int_or(k, 0).max(0);
    Some(XboxAchievement {
        current: n("currentAchievements"),
        total: n("totalAchievements"),
        current_score: n("currentGamerscore"),
        total_score: n("totalGamerscore"),
        percent: n("progressPercentage"),
        base_completed: a.opt_int_or("baseGameCompleted", 0) == 1,
    })
}

/// `artHints`.
pub fn art_hints(titles: &[XboxTitle]) -> Vec<ArtHint> {
    titles.iter().flat_map(|t| t.art.hints(SOURCE, &t.id)).collect()
}

/// Kotlin's `toDoubleOrNull()` after `trim()`: Java's decimal float syntax with an optional `f`/`d` suffix. (Java's hex floats,
/// `0x1p3`, are not read; OpenXBL sends plain digits.)
fn to_double(s: &str) -> Option<f64> {
    let t = s.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(s);
    let body = t.strip_prefix(['+', '-']).unwrap_or(t);
    let ok = body
        .bytes()
        .all(|c| c.is_ascii_digit() || matches!(c, b'.' | b'e' | b'E' | b'+' | b'-'))
        || body == "NaN"
        || body == "Infinity";
    if !ok {
        return None;
    }
    match body {
        "NaN" => Some(f64::NAN),
        "Infinity" => Some(if t.starts_with('-') {
            f64::NEG_INFINITY
        } else {
            f64::INFINITY
        }),
        _ => t.parse().ok(),
    }
}

/// `parseMinutes`: MinutesPlayed (the largest, if several), or `None` when the title has none. `Err` for a body that is not a
/// stats response.
pub fn parse_minutes(body: &str) -> Result<Option<i32>, BadResponse> {
    let content = content(body).ok_or_else(|| bad("not an OpenXBL response"))?;
    let Some(lists) = content.opt_array("statlistscollection") else {
        return Ok(None);
    };
    let mut best: Option<i32> = None;
    for l in lists {
        let Some(stats) = l.as_object().and_then(|o| o.opt_array("stats")) else {
            continue;
        };
        for s in stats {
            let Some(s) = s.as_object() else { continue };
            if !equals_ignore_case(&s.opt_string_or("name", ""), "MinutesPlayed") {
                continue;
            }
            let Some(v) = s
                .opt("value")
                .map(java_to_string)
                .and_then(|v| to_double(kt_trim(&v)))
                .filter(|v| *v >= 0.0 && *v <= f64::from(i32::MAX))
            else {
                continue;
            };
            let m = v as i32;
            if best.is_none_or(|b| m > b) {
                best = Some(m);
            }
        }
    }
    Ok(best)
}

/// `plan`: which titles to fetch stats for this run: moved or re-check first, then never fetched; each group newest first
/// (then by id); at most `max`.
pub fn plan<'a>(titles: &'a [XboxTitle], state: Option<&JsonObject>, max: usize) -> Vec<&'a XboxTitle> {
    let prev = state.and_then(|s| s.opt_object("t"));
    let mut moved = Vec::new();
    let mut fresh = Vec::new();
    for t in titles {
        match prev.and_then(|p| p.opt_object(&t.id)) {
            None => fresh.push(t),
            Some(p) if t.last_played != p.opt_long_or("l", 0) || p.opt_int_or("r", 0) == 1 => moved.push(t),
            Some(_) => {}
        }
    }
    let order = |a: &&XboxTitle, b: &&XboxTitle| -> Ordering {
        b.last_played.cmp(&a.last_played).then_with(|| cmp_utf16(&a.id, &b.id))
    };
    moved.sort_by(order);
    fresh.sort_by(order);
    moved.into_iter().chain(fresh).take(max).collect()
}

/// `diff`: `fetched` holds the titles whose stats were fetched this run (`None` = no MinutesPlayed); titles not in it keep
/// their state, so they stay in the queue. Emits on first fetch, when minutes rose or first became known, and when the
/// history moved while minutes are unknown; never on a fall (the higher value is kept). Editions are refreshed for every
/// title.
pub fn diff(
    titles: &[XboxTitle],
    fetched: &HashMap<String, Option<i32>>,
    state: Option<&JsonObject>,
    observed_at: Instant,
) -> Diff {
    let prev = state.and_then(|s| s.opt_object("t"));
    let mut next = prev.cloned().unwrap_or_default();
    let mut out = Vec::new();
    let at = observed_at.iso();
    for t in titles {
        let Some(&m) = fetched.get(&t.id) else { continue };
        let p = prev.and_then(|p| p.opt_object(&t.id));
        let prev_m = p.filter(|p| p.has("m")).map(|p| p.opt_int("m"));
        let moved = p.is_some_and(|p| p.opt_long_or("l", 0) != t.last_played);
        let emit = match (p, m, prev_m) {
            (None, _, _) => true,
            (_, Some(_), None) => true, // minutes first became known
            (_, Some(m), Some(pm)) => m > pm,
            (_, None, None) => moved,
            (_, None, Some(_)) => false,
        };
        // Never lower the known minutes.
        let keep = match (m, prev_m) {
            (Some(m), None) => Some(m),
            (Some(m), Some(pm)) if m >= pm => Some(m),
            _ => prev_m,
        };
        let mut e = obj([("l", t.last_played.into())]);
        if let Some(k) = keep {
            e.insert("m".into(), k.into());
        }
        // History moved but minutes did not: stats may lag, look once more next run.
        if !emit && moved && m.is_some() && p.map(|p| p.opt_int_or("r", 0)) != Some(1) {
            e.insert("r".into(), 1.into());
        }
        next.insert(t.id.clone(), Value::Object(e));
        if !emit {
            continue;
        }
        let lp_iso = Instant::of_epoch_second(t.last_played).iso();
        out.push(Observation {
            source: SOURCE.into(),
            kind: Kind::Total,
            observed_at: at.clone(),
            source_game_id: Some(t.id.clone()),
            title: t.name.clone(),
            platform: Some(t.platform.clone()),
            payload: obj([
                ("minutes", m.map_or(Value::Null, Value::from)),
                ("last_played", lp_iso.clone().into()),
                ("first_played", Value::Null),
            ]),
            dedupe_key: Some(format!(
                "xbox:{}:{}:{lp_iso}",
                t.id,
                m.map_or("na".to_string(), |m| m.to_string())
            )),
        });
    }
    // Refresh even unchanged titles without emitting totals or using stats requests. Zero records an ambiguous device
    // list, so a catalogue guess cannot override it.
    let mut editions = state
        .and_then(|s| s.opt_object("editions"))
        .cloned()
        .unwrap_or_default();
    for t in titles {
        editions.insert(t.id.clone(), t.edition.map_or(0, XboxEdition::platform_id).into());
    }
    (
        out,
        obj([("t", Value::Object(next)), ("editions", Value::Object(editions))]),
    )
}
