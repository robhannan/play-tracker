//! `AchItems.kt`: one achievement or trophy (`ach_items`), the text and rarity rules, which keys to fetch items for
//! (`AchItemsPlan`), and Steam's rarity and schema answers (`SteamItems.parsePercentages`, `parseSchema`). The fetch loops
//! (`SteamItems.run`, `runIcons`, `runRarity`) are R5's.

use super::jregex::Regex;
use super::{kt_len, kt_take};
use crate::json::{JsonObject, OrgJson};
use crate::text::{cmp_utf16, kt_trim, kt_trim_end};
use crate::zone::{Instant, Zone};
use serde_json::{Value, json};
use std::cmp::Ordering;
use std::sync::LazyLock;

/// One achievement of one source key. `earned_at` is ISO UTC or `None` (not earned, or earned at an unknown time); `rarity`
/// the percentage of players who earned it; `group` the PSN trophy group (`None` = base game).
#[derive(Clone, Debug, PartialEq)]
pub struct AchItem {
    pub source: String,
    pub source_game_id: String,
    pub ach_id: String,
    pub name: String,
    pub description: Option<String>,
    pub earned: bool,
    pub earned_at: Option<String>,
    pub rarity: Option<f64>,
    pub hidden: bool,
    pub group: Option<String>,
    pub fetched_at: String,
    pub icon: Option<String>,
    pub icon_locked: Option<String>,
}

impl AchItem {
    /// The required fields; the rest as Kotlin's defaults (`group` null, `fetchedAt` "", no icons).
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        source: &str,
        source_game_id: &str,
        ach_id: &str,
        name: &str,
        description: Option<&str>,
        earned: bool,
        earned_at: Option<&str>,
        rarity: Option<f64>,
        hidden: bool,
    ) -> AchItem {
        AchItem {
            source: source.into(),
            source_game_id: source_game_id.into(),
            ach_id: ach_id.into(),
            name: name.into(),
            description: description.map(str::to_string),
            earned,
            earned_at: earned_at.map(str::to_string),
            rarity,
            hidden,
            group: None,
            fetched_at: String::new(),
            icon: None,
            icon_locked: None,
        }
    }
}

pub const MAX_DESC: usize = 300;
pub const MAX_NAME: usize = 120;

static SPACES: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+"));

fn clip(s: &str, n: usize) -> String {
    if kt_len(s) <= n {
        s.to_string()
    } else {
        format!("{}…", kt_trim_end(kt_take(s, n - 1)))
    }
}

fn tidy(s: Option<&str>, n: usize) -> Option<String> {
    let collapsed = SPACES.replace_all(s?, " ");
    let t = kt_trim(&collapsed);
    (!t.is_empty()).then(|| clip(t, n))
}

/// `AchItems.desc`: whitespace collapsed, at most [`MAX_DESC`] characters; `None` when empty.
pub fn desc(s: Option<&str>) -> Option<String> {
    tidy(s, MAX_DESC)
}

/// `AchItems.name`.
pub fn name(s: Option<&str>) -> Option<String> {
    tidy(s, MAX_NAME)
}

/// `AchItems.percent`: a number or a numeric string, 0 to 100, rounded to two decimals; `None` otherwise.
pub fn percent(v: Option<&Value>) -> Option<f64> {
    let d = match v? {
        Value::Number(n) => crate::json::JNum::of(n).double_value(),
        Value::String(s) => kt_to_double(kt_trim(s))?,
        _ => return None,
    };
    if d.is_nan() || !(0.0..=100.0).contains(&d) {
        return None;
    }
    Some((d * 100.0).round() / 100.0)
}

/// Kotlin's `toDoubleOrNull` for the texts sources send (`"12.3"`, `"1e2"`, `"NaN"`, `"Infinity"`, an `f`/`d` suffix).
fn kt_to_double(s: &str) -> Option<f64> {
    let body = s.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(s);
    let unsigned = body.trim_start_matches(['+', '-']);
    if unsigned == "NaN" || unsigned == "Infinity" {
        return body.replace("Infinity", "inf").parse().ok();
    }
    if unsigned.is_empty()
        || !unsigned
            .chars()
            .all(|c| c.is_ascii_digit() || matches!(c, '.' | 'e' | 'E' | '+' | '-'))
    {
        return None;
    }
    body.parse().ok()
}

// ---- which keys need their items ----

/// `ItemCand`: a game key that may need its items. `last_played` is `YYYY-MM-DD`; `extra` is PSN's `np1,np2|platform`.
#[derive(Clone, Debug, PartialEq)]
pub struct ItemCand {
    pub source: String,
    pub id: String,
    pub last_played: Option<String>,
    pub earned: i32,
    pub total: Option<i32>,
    pub extra: Option<String>,
}

impl ItemCand {
    pub fn key(&self) -> String {
        format!("{}:{}", self.source, self.id)
    }

    /// PSN: the trophy set ids of the title; empty for other sources.
    pub fn np_sets(&self) -> Vec<String> {
        if self.source != "psn" {
            return Vec::new();
        }
        let e = self.extra.as_deref().unwrap_or("");
        let before = e.split_once('|').map_or(e, |(a, _)| a);
        before
            .split(',')
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect()
    }

    pub fn set_count(&self) -> i32 {
        (self.np_sets().len() as i32).max(1)
    }
}

/// `ItemResult`: `ok` (items stored), `none` (answered, no items) or `err`.
#[derive(Clone, Debug, PartialEq)]
pub struct ItemResult {
    pub cand: ItemCand,
    pub status: String,
    pub story_candidate: bool,
}

pub const STATE: &str = "ach:items";
pub const MAX_FAILURES: i32 = 3;
pub const ICON_REFETCH_MAX: usize = 4;
pub const ICON_SCHEMA_MAX: usize = 5;
pub const RECHECK_AFTER_S: i64 = 3 * 3600;
pub const RETRY_AFTER_S: i64 = 3600;

fn entries(state: Option<&JsonObject>) -> Option<&JsonObject> {
    state?.opt_object("k")
}

fn newest(a: &ItemCand, b: &ItemCand) -> Ordering {
    cmp_utf16(
        b.last_played.as_deref().unwrap_or(""),
        a.last_played.as_deref().unwrap_or(""),
    )
    .then_with(|| cmp_utf16(&a.id, &b.id))
}

/// `AchItemsPlan.plan`: dirty, then the one re-check, then failures, then the first fill (newest first), then at most
/// `icon_max` icon backfills; at most `max` in all.
pub fn plan(
    cands: &[ItemCand],
    state: Option<&JsonObject>,
    source: &str,
    now: Instant,
    max: usize,
    icon_max: usize,
) -> Vec<ItemCand> {
    let k = entries(state);
    let (mut icon_fill, mut dirty, mut recheck, mut retry, mut fill) = (vec![], vec![], vec![], vec![], vec![]);
    for c in cands {
        if c.source != source || (c.total == Some(0) && c.earned == 0) {
            continue;
        }
        let Some(e) = k.and_then(|k| k.opt_object(&c.key())) else {
            fill.push(c.clone());
            continue;
        };
        let age = now.second - e.opt_long_or("t", 0);
        let played_since = c
            .last_played
            .as_deref()
            .is_some_and(|lp| cmp_utf16(lp, &e.opt_string_or("lp", "")) == Ordering::Greater);
        let moved = played_since || c.earned != e.opt_int_or("e", -1);
        let s = e.opt_string("s");
        if s != "err" && c.set_count() > e.opt_int_or("ns", 1) && !moved {
            fill.push(c.clone());
        } else if moved {
            dirty.push(c.clone());
        } else if e.opt_int_or("r", 0) == 1 && age >= RECHECK_AFTER_S {
            recheck.push(c.clone());
        } else if s == "err" && e.opt_int_or("f", 0) < MAX_FAILURES && age >= RETRY_AFTER_S {
            retry.push(c.clone());
        } else if s == "ok" && e.opt_int_or("ic", 0) != 1 && c.source != "steam" {
            icon_fill.push(c.clone());
        }
    }
    for v in [&mut dirty, &mut recheck, &mut retry, &mut fill, &mut icon_fill] {
        v.sort_by(newest);
    }
    icon_fill.truncate(icon_max);
    dirty
        .into_iter()
        .chain(recheck)
        .chain(retry)
        .chain(fill)
        .chain(icon_fill)
        .take(max)
        .collect()
}

/// `AchItemsPlan.unfilled`: games never fetched (or that gained trophy sets since).
pub fn unfilled(cands: &[ItemCand], state: Option<&JsonObject>, source: &str) -> usize {
    let k = entries(state);
    cands
        .iter()
        .filter(|c| {
            c.source == source
                && !(c.total == Some(0) && c.earned == 0)
                && match k.and_then(|k| k.opt_object(&c.key())) {
                    None => true,
                    Some(e) => e.opt_string("s") != "err" && c.set_count() > e.opt_int_or("ns", 1),
                }
        })
        .count()
}

/// `AchItemsPlan.iconUnfilled`.
pub fn icon_unfilled(cands: &[ItemCand], state: Option<&JsonObject>, source: &str) -> usize {
    let Some(k) = entries(state) else { return 0 };
    cands
        .iter()
        .filter(|c| {
            c.source == source
                && k.opt_object(&c.key())
                    .is_some_and(|e| e.opt_string("s") == "ok" && e.opt_int_or("ic", 0) != 1)
        })
        .count()
}

fn keys_where(state: Option<&JsonObject>, source: &str, max: usize, keep: impl Fn(&JsonObject) -> bool) -> Vec<String> {
    let Some(k) = entries(state) else { return Vec::new() };
    let prefix = format!("{source}:");
    let mut out: Vec<String> = k
        .iter()
        .filter(|(key, _)| key.starts_with(&prefix))
        .filter(|(_, v)| v.as_object().is_some_and(&keep))
        .map(|(key, _)| key.split_once(':').map_or(String::new(), |(_, id)| id.to_string()))
        .collect();
    out.sort_by(|a, b| cmp_utf16(a, b));
    out.truncate(max);
    out
}

/// `AchItemsPlan.rarityPlan`: items fetched, a story candidate, the rarity list not fetched yet.
pub fn rarity_plan(state: Option<&JsonObject>, source: &str, max: usize) -> Vec<String> {
    keys_where(state, source, max, |e| {
        e.opt_string("s") == "ok" && e.opt_int_or("c", 0) == 1 && e.opt_int_or("p", 0) != 1
    })
}

/// `AchItemsPlan.iconPlan`.
pub fn icon_plan(state: Option<&JsonObject>, source: &str, max: usize) -> Vec<String> {
    keys_where(state, source, max, |e| {
        e.opt_string("s") == "ok" && e.opt_int_or("ic", 0) != 1
    })
}

fn with_entries(state: Option<&JsonObject>) -> JsonObject {
    let mut next = state.cloned().unwrap_or_default();
    if !matches!(next.get("k"), Some(Value::Object(_))) {
        next.insert("k".into(), Value::Object(JsonObject::new()));
    }
    next
}

fn mark(state: Option<&JsonObject>, source: &str, id: &str, field: &str) -> JsonObject {
    let mut next = with_entries(state);
    if let Some(Value::Object(e)) = next.get_mut("k").and_then(|k| k.get_mut(format!("{source}:{id}"))) {
        e.insert(field.into(), json!(1));
    }
    next
}

/// `AchItemsPlan.markIcons`.
pub fn mark_icons(state: Option<&JsonObject>, source: &str, id: &str) -> JsonObject {
    mark(state, source, id, "ic")
}

/// `AchItemsPlan.markRarity`.
pub fn mark_rarity(state: Option<&JsonObject>, source: &str, id: &str) -> JsonObject {
    mark(state, source, id, "p")
}

/// `AchItemsPlan.record`: a copy of the state with `r` recorded.
pub fn record(state: Option<&JsonObject>, r: &ItemResult, now: Instant) -> JsonObject {
    let mut next = with_entries(state);
    let c = &r.cand;
    let old = entries(state).and_then(|k| k.opt_object(&c.key())).cloned();
    let yesterday = now.date(&Zone::utc()).plus_days(-1).to_string();
    let recent = c
        .last_played
        .as_deref()
        .is_some_and(|lp| cmp_utf16(lp, &yesterday) != Ordering::Less);
    let mut e = JsonObject::new();
    e.insert("s".into(), json!(r.status));
    e.insert("e".into(), json!(c.earned));
    e.insert("lp".into(), json!(c.last_played.clone().unwrap_or_default()));
    e.insert("t".into(), json!(now.second));
    if c.set_count() > 1 && r.status != "err" {
        e.insert("ns".into(), json!(c.set_count()));
    }
    if r.status == "err" {
        e.insert("f".into(), json!(old.as_ref().map_or(0, |o| o.opt_int_or("f", 0)) + 1));
        if let Some(o) = &old {
            for f in ["c", "p", "ic"] {
                if o.has(f) {
                    e.insert(f.into(), json!(o.opt_int(f)));
                }
            }
        }
    } else {
        if recent {
            e.insert("r".into(), json!(1));
        }
        if r.story_candidate {
            e.insert("c".into(), json!(1));
        }
        if old.as_ref().is_some_and(|o| o.opt_int_or("p", 0) == 1) {
            e.insert("p".into(), json!(1));
        }
        if c.source != "steam" || old.as_ref().is_some_and(|o| o.opt_int_or("ic", 0) == 1) {
            e.insert("ic".into(), json!(1));
        }
    }
    if let Some(Value::Object(k)) = next.get_mut("k") {
        k.insert(c.key(), Value::Object(e));
    }
    next
}

// ---- Steam's answers ----

/// `SteamItems.parsePercentages`: apiname to percent, in the answer's order (a repeated name keeps its first place).
pub fn parse_percentages(body: &str) -> Vec<(String, f64)> {
    let Some(arr) = super::parse_object(body).and_then(|o| {
        o.opt_object("achievementpercentages")
            .and_then(|p| p.opt_array("achievements"))
            .cloned()
    }) else {
        return Vec::new();
    };
    let mut out: Vec<(String, f64)> = Vec::new();
    for a in arr.iter().filter_map(Value::as_object) {
        let n = a.opt_string_or("name", "");
        if n.is_empty() {
            continue;
        }
        if let Some(p) = percent(a.opt("percent")) {
            put(&mut out, n, p);
        }
    }
    out
}

fn put<V>(out: &mut Vec<(String, V)>, k: String, v: V) {
    match out.iter_mut().find(|(x, _)| *x == k) {
        Some(slot) => slot.1 = v,
        None => out.push((k, v)),
    }
}

/// `SteamItems.SchemaIcon`.
#[derive(Clone, Debug, PartialEq)]
pub struct SchemaIcon {
    pub icon: Option<String>,
    pub locked: Option<String>,
}

/// `SteamItems.parseSchema`: apiname to its icons on the allowed host (entries with neither are left out).
pub fn parse_schema(body: &str, app_id: &str) -> Vec<(String, SchemaIcon)> {
    let Some(arr) = super::parse_object(body).and_then(|o| {
        o.opt_object("game")
            .and_then(|g| g.opt_object("availableGameStats"))
            .and_then(|s| s.opt_array("achievements"))
            .cloned()
    }) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for a in arr.iter().filter_map(Value::as_object) {
        let n = a.opt_string_or("name", "");
        if n.is_empty() {
            continue;
        }
        let ic = crate::art::urls::icon(Some(&a.opt_string_or("icon", "")), Some(app_id));
        let gr = crate::art::urls::icon(Some(&a.opt_string_or("icongray", "")), Some(app_id));
        if ic.is_some() || gr.is_some() {
            put(&mut out, n, SchemaIcon { icon: ic, locked: gr });
        }
    }
    out
}

/// `SteamItems.schemaUrl` (the key is URL-encoded as `URLEncoder` does).
pub fn schema_url(key: &str, app_id: &str) -> String {
    format!(
        "https://api.steampowered.com/ISteamUserStats/GetSchemaForGame/v2/?key={}&appid={app_id}&l=english&format=json",
        url_encode(key)
    )
}

/// `SteamItems.percentagesUrl`.
pub fn percentages_url(app_id: &str) -> String {
    format!(
        "https://api.steampowered.com/ISteamUserStats/GetGlobalAchievementPercentagesForApp/v2/?gameid={app_id}&format=json"
    )
}

/// `URLEncoder.encode(s, "UTF-8")`: letters, digits and `.-*_` kept, space as `+`, the rest as `%XX` of the UTF-8 bytes.
pub fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => out.push(b as char),
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn now() -> Instant {
        Instant::parse("2026-12-16T12:00:00Z").unwrap()
    }

    fn plus(s: i64) -> Instant {
        Instant {
            second: now().second + s,
            nano: 0,
        }
    }

    fn cand(src: &str, id: &str, lp: Option<&str>, earned: i32, total: Option<i32>, extra: Option<&str>) -> ItemCand {
        ItemCand {
            source: src.into(),
            id: id.into(),
            last_played: lp.map(str::to_string),
            earned,
            total,
            extra: extra.map(str::to_string),
        }
    }

    fn c(id: &str, lp: Option<&str>) -> ItemCand {
        cand("steam", id, lp, 3, Some(10), None)
    }

    fn res(cand: &ItemCand, status: &str, story: bool) -> ItemResult {
        ItemResult {
            cand: cand.clone(),
            status: status.into(),
            story_candidate: story,
        }
    }

    fn entry(s: &str, e: i32, lp: &str, f: i32) -> Value {
        json!({"s": s, "e": e, "lp": lp, "t": now().second - 86_400, "f": f, "r": 0})
    }

    fn state(e: &[(&str, Value)]) -> JsonObject {
        let k: JsonObject = e.iter().map(|(k, v)| (k.to_string(), v.clone())).collect();
        json!({ "k": k }).as_object().cloned().unwrap()
    }

    fn ids(v: &[ItemCand]) -> Vec<&str> {
        v.iter().map(|c| c.id.as_str()).collect()
    }

    fn k<'a>(s: &'a JsonObject, key: &str) -> &'a Value {
        &s["k"][key]
    }

    // AchItemsTest.descriptionsAreTrimmedAndRarityParsed
    #[test]
    fn descriptions_are_trimmed_and_rarity_parsed() {
        let long = "word ".repeat(100);
        let d = desc(Some(&format!("  {long}  "))).unwrap();
        assert_eq!(kt_len(&d), 300);
        assert!(d.ends_with('…'));
        assert_eq!(desc(Some("a \n  b")).as_deref(), Some("a b"));
        assert_eq!(desc(Some("   ")), None);
        assert_eq!(percent(Some(&json!("41.55"))), Some(41.55));
        assert_eq!(percent(Some(&json!(12))), Some(12.0));
        assert_eq!(percent(Some(&json!("x"))), None);
        assert_eq!(percent(Some(&json!(140))), None);
        assert_eq!(percent(None), None);
    }

    // AchItemsTest.steamPercentagesAndTheRequests (the parsing; the requests are R5's)
    #[test]
    fn steam_percentages() {
        let m = parse_percentages(&playd_golden::read_fixture("ach/steam_percent.json"));
        assert_eq!(m.len(), 4);
        assert_eq!(m.iter().find(|(k, _)| k == "ACH_STORY_END").map(|p| p.1), Some(41.55));
        assert!(parse_percentages("not json").is_empty());
        assert_eq!(
            percentages_url("480"),
            "https://api.steampowered.com/ISteamUserStats/GetGlobalAchievementPercentagesForApp/v2/?gameid=480&format=json"
        );
    }

    // AchItemsTest.plannerFillsNewestFirstThenRefetchesOnlyWhatMoved
    #[test]
    fn planner_fills_newest_first_then_refetches_only_what_moved() {
        let cands = vec![
            c("1", Some("2026-11-01")),
            c("2", Some("2026-12-10")),
            c("3", None),
            c("4", Some("2026-12-12")),
            c("5", Some("2026-10-01")),
            cand("psn", "6", Some("2026-12-14"), 3, Some(10), None),
        ];
        assert_eq!(
            ids(&plan(&cands, None, "steam", now(), 10, ICON_REFETCH_MAX)),
            ["4", "2", "1", "5", "3"]
        );
        assert_eq!(
            ids(&plan(&cands, None, "steam", now(), 2, ICON_REFETCH_MAX)),
            ["4", "2"]
        );
        let filled: Vec<(String, Value)> = cands
            .iter()
            .map(|c| {
                (
                    format!("steam:{}", c.id),
                    entry("ok", 3, c.last_played.as_deref().unwrap_or(""), 0),
                )
            })
            .collect();
        let filled = state(&filled.iter().map(|(k, v)| (k.as_str(), v.clone())).collect::<Vec<_>>());
        assert!(plan(&cands, Some(&filled), "steam", now(), 10, ICON_REFETCH_MAX).is_empty());
        let s = state(&[
            ("steam:1", entry("ok", 3, "2026-10-01", 0)),
            ("steam:2", entry("ok", 2, "2026-12-10", 0)),
            ("steam:4", entry("err", 3, "2026-12-12", 1)),
            ("steam:5", entry("err", 3, "2026-10-01", 3)),
            ("steam:3", entry("ok", 3, "", 0)),
        ]);
        assert_eq!(
            ids(&plan(&cands, Some(&s), "steam", now(), 10, ICON_REFETCH_MAX)),
            ["2", "1", "4"]
        );
        assert!(
            plan(
                &[cand("steam", "9", Some("2026-12-01"), 0, Some(0), None)],
                None,
                "steam",
                now(),
                5,
                ICON_REFETCH_MAX
            )
            .is_empty()
        );
    }

    // AchItemsTest.plannerOneRecheckAfterRecentPlay
    #[test]
    fn planner_one_recheck_after_recent_play() {
        let one = c("1", Some("2026-12-16"));
        let st = record(None, &res(&one, "ok", true), now());
        assert_eq!(k(&st, "steam:1")["r"], json!(1));
        assert!(
            plan(
                std::slice::from_ref(&one),
                Some(&st),
                "steam",
                plus(3600),
                5,
                ICON_REFETCH_MAX
            )
            .is_empty(),
            "not at once"
        );
        assert_eq!(
            plan(
                std::slice::from_ref(&one),
                Some(&st),
                "steam",
                plus(3 * 3600),
                5,
                ICON_REFETCH_MAX
            )
            .len(),
            1,
            "three hours on"
        );
        let again = record(Some(&st), &res(&one, "ok", true), plus(3 * 3600 + 10));
        assert_eq!(
            plan(
                std::slice::from_ref(&one),
                Some(&again),
                "steam",
                plus(10 * 3600),
                5,
                ICON_REFETCH_MAX
            )
            .len(),
            1
        );
        let quiet = record(None, &res(&c("2", Some("2026-11-01")), "ok", false), now());
        assert!(k(&quiet, "steam:2").get("r").is_none());
    }

    // AchItemsTest.plannerRarityOnlyForStoryCandidatesOnce
    #[test]
    fn planner_rarity_only_for_story_candidates_once() {
        let mut st = record(None, &res(&c("1", Some("2026-11-01")), "ok", true), now());
        st = record(Some(&st), &res(&c("2", Some("2026-11-01")), "ok", false), now());
        st = record(Some(&st), &res(&c("3", Some("2026-11-01")), "none", true), now());
        assert_eq!(rarity_plan(Some(&st), "steam", 5), ["1"]);
        st = mark_rarity(Some(&st), "steam", "1");
        assert!(rarity_plan(Some(&st), "steam", 5).is_empty());
        let kept = record(Some(&st), &res(&c("1", Some("2026-12-01")), "ok", true), now());
        assert_eq!(k(&kept, "steam:1")["p"], json!(1));
        let failed = record(Some(&kept), &res(&c("1", Some("2026-12-01")), "err", false), now());
        assert_eq!(k(&failed, "steam:1")["f"], json!(1));
        assert_eq!(k(&failed, "steam:1")["c"], json!(1));
    }

    // AchItemsTest.capsAndSizeEstimates
    #[test]
    fn caps_and_size_estimates() {
        let b = crate::ach::row::AchBudget::default();
        assert_eq!(
            (b.steam_requests, b.psn_item_requests, b.xbox_item_requests),
            (10, 12, 8)
        );
        assert!(b.steam_bytes + b.psn_item_bytes + b.xbox_item_bytes > 0 && b.run_cap_bytes == 950_000);
        // 300 games × 40 items × ~220 bytes stays under the 5 MB budget (a constant fact, checked by the Kotlin).
        let sample = AchItem {
            fetched_at: "2026-12-16T12:00:00Z".into(),
            ..AchItem::new(
                "psn",
                "PPSA01234_00",
                "12",
                "A trophy name of moderate length",
                Some("A description of about eighty characters, typical of a trophy or an achievement."),
                true,
                Some("2024-03-02T18:20:00Z"),
                Some(37.8),
                false,
            )
        };
        let approx = [&sample.source, &sample.source_game_id, &sample.ach_id, &sample.name]
            .iter()
            .map(|s| kt_len(s))
            .sum::<usize>()
            + kt_len(sample.description.as_deref().unwrap())
            + kt_len(sample.earned_at.as_deref().unwrap())
            + kt_len(&sample.fetched_at)
            + 8
            + 6;
        assert!(
            (150..=320).contains(&approx),
            "one row is about 220 bytes, got {approx}"
        );
    }

    // AchItemsTest.unfilledCountsOnlyGamesNeverFetched
    #[test]
    fn unfilled_counts_only_games_never_fetched() {
        let a = cand("psn", "1", Some("2026-12-01"), 3, Some(10), None);
        let b = cand("psn", "2", None, 0, Some(5), None);
        let empty = cand("psn", "3", None, 0, Some(0), None);
        let steam = cand("steam", "9", None, 1, Some(4), None);
        let cands = [a.clone(), b.clone(), empty, steam];
        assert_eq!(unfilled(&cands, None, "psn"), 2);
        let st = record(None, &res(&a, "ok", false), now());
        assert_eq!(unfilled(&cands, Some(&st), "psn"), 1);
        let st = record(Some(&st), &res(&b, "err", false), now());
        assert_eq!(unfilled(&cands, Some(&st), "psn"), 0);
        assert_eq!(unfilled(&cands, Some(&st), "steam"), 1);
    }

    // AchItemsTest.planCountsATitleWithMoreSetsAsUnfilledUntilAllAreFetched
    #[test]
    fn plan_counts_a_title_with_more_sets_as_unfilled_until_all_are_fetched() {
        let one = cand("psn", "CUSA20", Some("2026-12-10"), 3, Some(12), Some("NPWR10_00|ps4"));
        let three = ItemCand {
            extra: Some("NPWR10_00,NPWR11_00,NPWR12_00|ps4".into()),
            ..one.clone()
        };
        assert_eq!(three.set_count(), 3);
        let st = record(None, &res(&one, "ok", false), now());
        assert_eq!(unfilled(std::slice::from_ref(&one), Some(&st), "psn"), 0);
        assert!(plan(std::slice::from_ref(&one), Some(&st), "psn", now(), 5, ICON_REFETCH_MAX).is_empty());
        assert_eq!(unfilled(std::slice::from_ref(&three), Some(&st), "psn"), 1);
        assert_eq!(
            ids(&plan(
                std::slice::from_ref(&three),
                Some(&st),
                "psn",
                now(),
                5,
                ICON_REFETCH_MAX
            )),
            ["CUSA20"]
        );
        let done = record(Some(&st), &res(&three, "ok", false), now());
        assert_eq!(k(&done, "psn:CUSA20")["ns"], json!(3));
        assert_eq!(unfilled(std::slice::from_ref(&three), Some(&done), "psn"), 0);
        assert!(
            plan(
                std::slice::from_ref(&three),
                Some(&done),
                "psn",
                now(),
                5,
                ICON_REFETCH_MAX
            )
            .is_empty()
        );
        let failed = record(Some(&st), &res(&three, "err", false), now());
        assert_eq!(unfilled(std::slice::from_ref(&three), Some(&failed), "psn"), 0);
        assert_eq!(cand("psn", "A", None, 1, Some(2), Some("NPWR1_00|ps5")).set_count(), 1);
        assert_eq!(cand("psn", "A", None, 1, Some(2), None).set_count(), 1);
    }

    fn icon_now() -> Instant {
        Instant::parse("2026-12-17T12:00:00Z").unwrap()
    }

    fn ic(src: &str, id: &str) -> ItemCand {
        cand(
            src,
            id,
            Some("2026-12-01"),
            3,
            Some(10),
            (src == "psn").then_some("NPWR1_00|ps5"),
        )
    }

    fn old_state(keys: &[&str]) -> JsonObject {
        let k: JsonObject = keys
            .iter()
            .map(|key| {
                (
                    key.to_string(),
                    json!({"s": "ok", "e": 3, "lp": "2026-12-01", "t": icon_now().second - 100_000}),
                )
            })
            .collect();
        json!({ "k": k }).as_object().cloned().unwrap()
    }

    fn ok(c: &ItemCand) -> ItemResult {
        res(c, "ok", false)
    }

    // AchIconsTest.psnAndXboxBackfillByARefetchTwoGamesAtATimeAfterTheRealWork
    #[test]
    fn psn_and_xbox_backfill_by_a_refetch_after_the_real_work() {
        let now = icon_now();
        let mut cands: Vec<ItemCand> = (1..=5).map(|i| ic("xbox", &format!("x{i}"))).collect();
        cands.push(ic("xbox", "new"));
        let keys: Vec<String> = (1..=5).map(|i| format!("xbox:x{i}")).collect();
        let st = old_state(&keys.iter().map(String::as_str).collect::<Vec<_>>());
        assert_eq!(
            ids(&plan(&cands, Some(&st), "xbox", now, 6, ICON_REFETCH_MAX)),
            ["new", "x1", "x2", "x3", "x4"]
        );
        let old: Vec<ItemCand> = cands.iter().filter(|c| c.id != "new").cloned().collect();
        let mut s = st.clone();
        for _ in 1..=3 {
            for x in plan(&old, Some(&s), "xbox", now, 6, ICON_REFETCH_MAX) {
                s = record(Some(&s), &ok(&x), now);
            }
        }
        assert!(plan(&old, Some(&s), "xbox", now, 6, ICON_REFETCH_MAX).is_empty());
        assert_eq!(unfilled(&old, Some(&st), "xbox"), 0);
        assert_eq!(icon_unfilled(&cands, Some(&st), "xbox"), 5);
        assert_eq!(icon_unfilled(&cands, Some(&s), "xbox"), 0);
        assert_eq!(icon_unfilled(&[], Some(&st), "xbox"), 0);
    }

    // AchIconsTest.steamBackfillIsOneSchemaRequestPerGameOnceEach
    #[test]
    fn steam_backfill_is_one_schema_request_per_game_once_each() {
        let now = icon_now();
        let st = old_state(&["steam:10", "steam:20", "steam:30", "steam:40", "psn:p"]);
        assert_eq!(icon_plan(Some(&st), "steam", 3), ["10", "20", "30"]);
        assert!(plan(&[ic("steam", "10")], Some(&st), "steam", now, 6, ICON_REFETCH_MAX).is_empty());
        let mut s = st.clone();
        for id in ["10", "20", "30"] {
            s = mark_icons(Some(&s), "steam", id);
        }
        assert_eq!(icon_plan(Some(&s), "steam", 3), ["40"]);
        s = record(Some(&s), &ok(&ic("steam", "10")), now);
        assert_eq!(k(&s, "steam:10")["ic"], json!(1));
        s = record(Some(&s), &res(&ic("steam", "20"), "err", false), now);
        assert_eq!(k(&s, "steam:20")["ic"], json!(1));
        s = record(Some(&s), &ok(&ic("steam", "99")), now);
        assert!(icon_plan(Some(&s), "steam", 9).contains(&"99".to_string()));
        s = record(Some(&s), &ok(&ic("psn", "p")), now);
        assert_eq!(k(&s, "psn:p")["ic"], json!(1));
    }

    // AchIconsTest.steamSchemaGivesIconsAndGreyVariantsOnAllowedHostsOnly
    #[test]
    fn steam_schema_gives_icons_and_grey_variants_on_allowed_hosts_only() {
        let m = parse_schema(&playd_golden::read_fixture("ach/steam_schema.json"), "4000");
        let get = |k: &str| m.iter().find(|(n, _)| n == k).map(|(_, v)| v.clone());
        let base = "https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/";
        assert_eq!(get("ACH_ONE").unwrap().icon, Some(format!("{base}aaa111.jpg")));
        assert_eq!(get("ACH_ONE").unwrap().locked, Some(format!("{base}aaa111_gray.jpg")));
        assert_eq!(get("ACH_TWO").unwrap().icon, Some(format!("{base}bbb222.jpg")));
        assert!(get("ACH_BAD").is_none() && get("ACH_NONE").is_none());
        assert!(parse_schema("not json", "1").is_empty());
    }

    #[test]
    fn url_encoding_as_url_encoder() {
        assert_eq!(url_encode("a b+c/é*"), "a+b%2Bc%2F%C3%A9*");
        assert!(schema_url("k y", "4000").contains("key=k+y&appid=4000"));
    }
}
