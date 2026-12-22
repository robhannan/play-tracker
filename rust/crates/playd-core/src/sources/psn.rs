//! `PsnParse.kt`: PSN played-games parsing and diffing (`PsnParse`), the token plan and parsing (`PsnAuth`) and when to fetch
//! (`PsnSchedule`).
//!
//! `playDuration` is `PT<h>H<m>M<s>S` with any part dropped when zero, hours unbounded; the parser also takes weeks, days and
//! fractions. State: `{"titles": {"<titleId>": {"m": minutes, "lp": "…Z"?, "c": conceptId?}}}`; titles absent from a response
//! keep their entry.

use std::collections::{HashMap, HashSet};

use super::art_hint::{ArtCand, ArtHint, ArtSet, ArtShape};
use super::{BadResponse, Diff, bad, non_empty, obj, parse_object, str_or_null};
use crate::http::url_decode;
use crate::json::{JsonObject, OrgJson, Value};
use crate::model::{Kind, Observation};
use crate::text::{kt_trim, uppercase};
use crate::zone::Instant;

pub const SOURCE: &str = "psn";

/// `platformOf`: `ps5_native_game` is ps5, `ps4_game` ps4, anything else is not a title the source keeps.
pub fn platform_of(category: Option<&str>) -> Option<&'static str> {
    match category? {
        "ps5_native_game" => Some("ps5"),
        "ps4_game" => Some("ps4"),
        _ => None,
    }
}

/// `PsnTitle`: one played title of `gamelist/v2/users/me/titles`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PsnTitle {
    pub title_id: String,
    pub name: Option<String>,
    pub category: String,
    pub platform: String,
    pub play_count: Option<i32>,
    /// `None` when `playDuration` is missing or not a duration.
    pub minutes: Option<i32>,
    pub first_played: Option<String>,
    pub last_played: Option<String>,
    /// `concept.id`: the same for the PS4 and PS5 versions of one game; derive links them by it.
    pub concept_id: Option<i64>,
    pub art: ArtSet,
}

/// `PsnPage`: one page of titles; `next_offset` is where the next page starts, `None` on the last page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PsnPage {
    pub titles: Vec<PsnTitle>,
    pub next_offset: Option<i32>,
    pub total: Option<i32>,
}

const SCALE: [i128; 5] = [7 * 86_400, 86_400, 3_600, 60, 1];
const UNITS: [u8; 5] = *b"WDHMS";
/// Fractions are summed exactly to this many digits (Kotlin's `BigDecimal` keeps them all; only a duration with more digits
/// that lands within 10^-18 s of a whole second could floor differently).
const FRACTION_DIGITS: usize = 18;

/// `durationSeconds`: whole seconds of an ISO-8601 duration of weeks, days, hours, minutes and seconds (the fraction of a
/// second dropped); `None` when it is not one. Years and months are refused (no fixed length).
pub fn duration_seconds(text: Option<&str>) -> Option<i64> {
    let t = uppercase(kt_trim(text.unwrap_or("")));
    if t.encode_utf16().count() < 3 || t.ends_with('T') {
        return None;
    }
    // ^P(n W)?(n D)?(T(n H)?(n M)?(n S)?)?$ where n is \d+(\.\d+)? (ASCII digits).
    let b = t.as_bytes();
    if b.first() != Some(&b'P') {
        return None;
    }
    let mut pos = 1;
    let mut groups: [Option<(usize, usize, usize)>; 5] = [None; 5];
    for unit in 0..2 {
        groups[unit] = number_then(b, &mut pos, UNITS[unit]);
    }
    if b.get(pos) == Some(&b'T') {
        pos += 1;
        for unit in 2..5 {
            groups[unit] = number_then(b, &mut pos, UNITS[unit]);
        }
    }
    if pos != b.len() {
        return None;
    }
    let one = 10_i128.pow(FRACTION_DIGITS as u32);
    let mut total: i128 = 0;
    for (i, g) in groups.iter().enumerate() {
        let Some((a, dot, z)) = *g else { continue };
        let whole: i128 = t[a..dot].parse().ok()?;
        let mut f = t.get(dot + 1..z).unwrap_or("").to_string();
        f.truncate(FRACTION_DIGITS);
        let f = format!("{f:0<width$}", width = FRACTION_DIGITS);
        let part: i128 = f.parse().ok()?;
        let v = whole.checked_mul(one)?.checked_add(part)?.checked_mul(SCALE[i])?;
        total = total.checked_add(v)?;
    }
    // BigDecimal.toLong(): the low 64 bits of the floor.
    Some(total.div_euclid(one) as i64)
}

/// One `\d+(\.\d+)?` followed by `unit` at `pos`: (start, end of the whole digits, end of the number), and `pos` moves past
/// the unit. Nothing moves when there is none.
fn number_then(b: &[u8], pos: &mut usize, unit: u8) -> Option<(usize, usize, usize)> {
    let digits = |from: usize| from + b[from..].iter().take_while(|c| c.is_ascii_digit()).count();
    let start = *pos;
    let dot = digits(start);
    if dot == start {
        return None;
    }
    let mut end = dot;
    if b.get(dot) == Some(&b'.') {
        end = digits(dot + 1);
        if end == dot + 1 {
            return None;
        }
    }
    if b.get(end) != Some(&unit) {
        return None;
    }
    *pos = end + 1;
    Some((start, dot, end))
}

/// `durationMinutes`: floor(total seconds / 60), at most `Int.MAX_VALUE`; `None` when the text is not a duration.
pub fn duration_minutes(text: Option<&str>) -> Option<i32> {
    duration_seconds(text).map(|s| (s / 60).min(i64::from(i32::MAX)) as i32)
}

/// `instantOrNull`: `Instant.parse(s).iso()`.
fn instant_or_null(s: Option<&str>) -> Option<String> {
    s.filter(|s| !s.is_empty()).and_then(Instant::parse).map(|i| i.iso())
}

/// `parsePage`. Titles with an unknown category or no titleId are skipped.
pub fn parse_page(body: &str) -> Result<PsnPage, BadResponse> {
    let root = parse_object(body).ok_or_else(|| bad("not JSON"))?;
    let arr = root.opt_array("titles").ok_or_else(|| bad("no titles array"))?;
    let mut titles = Vec::with_capacity(arr.len());
    for v in arr {
        let Some(t) = v.as_object() else { continue };
        let Some(id) = non_empty(t.opt_string_or("titleId", "")) else {
            continue;
        };
        let category = t.opt_string_or("category", "");
        let Some(platform) = platform_of(Some(&category)) else {
            continue;
        };
        titles.push(PsnTitle {
            title_id: id,
            name: non_empty(t.opt_string_or("name", ""))
                .or_else(|| t.opt_str("localizedName").filter(|s| !s.is_empty()).map(str::to_string)),
            category,
            platform: platform.into(),
            play_count: t.has("playCount").then(|| t.opt_int("playCount")),
            minutes: duration_minutes(t.opt_str("playDuration")),
            first_played: instant_or_null(t.opt_str("firstPlayedDateTime")),
            last_played: instant_or_null(t.opt_str("lastPlayedDateTime")),
            concept_id: t
                .opt_object("concept")
                .map(|c| c.opt_long_or("id", 0))
                .filter(|&c| c > 0),
            art: art_of(t),
        });
    }
    Ok(PsnPage {
        titles,
        next_offset: root.has("nextOffset").then(|| root.opt_int("nextOffset")),
        total: root.has("totalItemCount").then(|| root.opt_int("totalItemCount")),
    })
}

/// `artOf`: from `media.images`, else `concept.media.images` (`{url, type}`, the first of each type wins). Poster: portrait
/// banner, else the square MASTER (or `imageUrl`), else the 16:9 cover. Backdrop: background layer, 16:9 banner, cover, 4:3
/// banner. Logo: LOGO.
pub fn art_of(t: &JsonObject) -> ArtSet {
    let mut by_type: HashMap<String, String> = HashMap::new();
    let holders = [
        t.opt_object("media"),
        t.opt_object("concept").and_then(|c| c.opt_object("media")),
    ];
    for holder in holders.into_iter().flatten() {
        let Some(imgs) = holder.opt_array("images") else {
            continue;
        };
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
    let poster = get("PORTRAIT_BANNER")
        .map(|u| ArtCand::new(u, ArtShape::Portrait))
        .or_else(|| {
            get("MASTER")
                .or_else(|| t.opt_str("imageUrl").filter(|s| !s.is_empty()).map(str::to_string))
                .map(|u| ArtCand::new(u, ArtShape::Square))
        })
        .or_else(|| get("GAMEHUB_COVER_ART").map(|u| ArtCand::new(u, ArtShape::Landscape)));
    let backdrop = [
        "BACKGROUND_LAYER_ART",
        "SIXTEEN_BY_NINE_BANNER",
        "GAMEHUB_COVER_ART",
        "FOUR_BY_THREE_BANNER",
    ]
    .iter()
    .find_map(|ty| get(ty))
    .map(|u| ArtCand::new(u, ArtShape::Landscape));
    ArtSet {
        poster,
        backdrop,
        logo: get("LOGO"),
    }
}

/// `artHints`: one set per titleId.
pub fn art_hints(titles: &[PsnTitle]) -> Vec<ArtHint> {
    titles.iter().flat_map(|t| t.art.hints(SOURCE, &t.title_id)).collect()
}

/// `nextOffset`: the page's own nextOffset when it advances, else offset + count while under the total; `None` to stop.
pub fn next_offset(page: &PsnPage, offset: i32) -> Option<i32> {
    if page.titles.is_empty() && page.next_offset.is_none() {
        return None;
    }
    if let Some(n) = page.next_offset {
        return (n > offset).then_some(n);
    }
    let total = page.total?;
    let n = offset.wrapping_add(page.titles.len() as i32);
    (!page.titles.is_empty() && n < total).then_some(n)
}

/// `diff`: totals for titles whose minutes or last-played changed (first sight with minutes > 0 emits), and the new state.
/// Never emits for a missing duration, a fall, or zero minutes; a lower value is recorded, so a later return to the old value
/// has the old key (a no-op in the database).
pub fn diff(titles: &[PsnTitle], state: Option<&JsonObject>, observed_at: Instant) -> Diff {
    let prev = state.and_then(|s| s.opt_object("titles"));
    let mut next = prev.cloned().unwrap_or_default();
    let mut out = Vec::new();
    let at = observed_at.iso();
    let mut seen = HashSet::new();
    for t in titles {
        if !seen.insert(t.title_id.as_str()) {
            continue;
        }
        let p = prev.and_then(|p| p.opt_object(&t.title_id));
        let prev_lp = p.and_then(|p| non_empty(p.opt_string_or("lp", "")));
        let lp = t.last_played.clone().or_else(|| prev_lp.clone());
        let Some(minutes) = t.minutes else {
            // Nothing usable: keep what we had (and learn a last-played or concept if there is one).
            if let Some(p) = p {
                let mut kept = p.clone();
                if let Some(lp) = &lp {
                    kept.insert("lp".into(), lp.clone().into());
                }
                if let Some(c) = t.concept_id {
                    kept.insert("c".into(), c.into());
                }
                next.insert(t.title_id.clone(), Value::Object(kept));
            }
            continue;
        };
        // A concept id the state hasn't seen re-emits once (same minutes), so totals stored before WP7 gain the link.
        let new_concept = t.concept_id.is_some() && p.map(|p| p.opt_long_or("c", 0)) != t.concept_id;
        let changed = match p {
            None => true,
            Some(p) => {
                let pm = p.opt_int_or("m", 0);
                minutes > pm || (minutes == pm && lp != prev_lp) || new_concept
            }
        };
        if changed && minutes > 0 {
            let concept = t.concept_id.map_or(Value::Null, Value::from);
            out.push(Observation {
                source: SOURCE.into(),
                kind: Kind::Total,
                observed_at: at.clone(),
                source_game_id: Some(t.title_id.clone()),
                title: t.name.clone(),
                platform: Some(t.platform.clone()),
                payload: obj([
                    ("minutes", minutes.into()),
                    ("last_played", str_or_null(lp.as_deref())),
                    ("first_played", str_or_null(t.first_played.as_deref())),
                    ("category", t.category.clone().into()),
                    ("play_count", t.play_count.map_or(Value::Null, Value::from)),
                    ("concept_id", concept),
                ]),
                dedupe_key: Some(format!(
                    "psn:{}:{minutes}:{}{}",
                    t.title_id,
                    lp.as_deref().unwrap_or("-"),
                    t.concept_id.map(|c| format!(":c{c}")).unwrap_or_default()
                )),
            });
        }
        let mut s = obj([("m", minutes.into())]);
        if let Some(lp) = &lp {
            s.insert("lp".into(), lp.clone().into());
        }
        let c = t
            .concept_id
            .or_else(|| p.map(|p| p.opt_long_or("c", 0)).filter(|&c| c > 0));
        if let Some(c) = c {
            s.insert("c".into(), c.into());
        }
        next.insert(t.title_id.clone(), Value::Object(s));
    }
    (out, obj([("titles", Value::Object(next))]))
}

// ---- PsnAuth ----

/// `PsnTokens`: the tokens of a token-endpoint answer. Never printed or logged.
#[derive(Clone, PartialEq, Eq)]
pub struct PsnTokens {
    pub access: String,
    pub refresh: Option<String>,
    pub expires_in_seconds: i64,
    pub refresh_expires_in_seconds: Option<i64>,
}

impl std::fmt::Debug for PsnTokens {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "PsnTokens(expires in {} s)", self.expires_in_seconds)
    }
}

/// `PsnAuthStep`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PsnAuthStep {
    UseAccess,
    Refresh,
    Npsso,
}

pub const NEEDS_NPSSO: &str = "PSN needs a new NPSSO";
/// The secrets-store key of the refresh token.
pub const REFRESH_KEY: &str = "psn.refresh";
/// Refresh the access token when it expires within this long.
pub const REFRESH_MARGIN_SECONDS: i64 = 300;

/// `PsnAuth.plan`: a cached access token while it has more than [`REFRESH_MARGIN_SECONDS`] left; the refresh token when present
/// and not known to be expired; the NPSSO last. Empty when there is nothing to authenticate with.
pub fn auth_plan(
    now: Instant,
    access_expires_at: Option<Instant>,
    refresh_expires_at: Option<Instant>,
    has_refresh: bool,
    has_npsso: bool,
) -> Vec<PsnAuthStep> {
    let mut out = Vec::new();
    if access_expires_at.is_some_and(|a| a.second - now.second > REFRESH_MARGIN_SECONDS) {
        out.push(PsnAuthStep::UseAccess);
    }
    if has_refresh && refresh_expires_at.is_none_or(|r| r > now) {
        out.push(PsnAuthStep::Refresh);
    }
    if has_npsso {
        out.push(PsnAuthStep::Npsso);
    }
    out
}

/// `PsnAuth.authCode`: the `code` query parameter of a redirect Location; `Ok(None)` when absent or empty. `Err` where Kotlin's
/// `URLDecoder` throws (a bad `%` escape), which ends the run with an unexpected error there.
pub fn auth_code(location: Option<&str>) -> Result<Option<String>, String> {
    let Some(loc) = location else { return Ok(None) };
    let q = loc.split_once('?').map_or("", |(_, q)| q);
    let q = q.split_once('#').map_or(q, |(q, _)| q);
    if q.is_empty() {
        return Ok(None);
    }
    for pair in q.split('&') {
        let k = pair.split_once('=').map_or(pair, |(k, _)| k);
        if k == "code" {
            let v = pair.split_once('=').map_or("", |(_, v)| v);
            return Ok(non_empty(url_decode(v)?));
        }
    }
    Ok(None)
}

/// `PsnAuth.parseTokens`: `None` when the body is not JSON or has no access token.
pub fn parse_tokens(body: &str) -> Option<PsnTokens> {
    let o = parse_object(body)?;
    let access = non_empty(o.opt_string_or("access_token", ""))?;
    Some(PsnTokens {
        access,
        refresh: non_empty(o.opt_string_or("refresh_token", "")),
        expires_in_seconds: o.opt_long_or("expires_in", 0),
        refresh_expires_in_seconds: o
            .has("refresh_token_expires_in")
            .then(|| o.opt_long("refresh_token_expires_in")),
    })
}

// ---- PsnSchedule ----

/// `PsnSchedule.FETCH_EVERY`: the titles list (about 692 KB, uncompressed) at most every 3 hours.
pub const FETCH_EVERY_SECONDS: i64 = 3 * 3600;
/// `PsnSchedule.TOLERANCE`: the hourly job may come a few minutes early.
pub const TOLERANCE_SECONDS: i64 = 20 * 60;
pub const KEY_TITLES_AT: &str = "titles_at";
pub const KEY_FORCE: &str = "force_next";

/// `PsnFetchDecision`: fetch now, or skip until `next_after`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PsnFetchDecision {
    pub fetch: bool,
    pub reason: &'static str,
    pub next_after: Option<Instant>,
}

fn plus(i: Instant, seconds: i64) -> Instant {
    Instant {
        second: i.second + seconds,
        nano: i.nano,
    }
}

/// `PsnSchedule.titlesAt`.
pub fn titles_at(state: Option<&JsonObject>) -> Option<Instant> {
    state
        .and_then(|s| non_empty(s.opt_string_or(KEY_TITLES_AT, "")))
        .and_then(|s| Instant::parse(&s))
}

/// `PsnSchedule.decide`.
pub fn decide(state: Option<&JsonObject>, now: Instant) -> PsnFetchDecision {
    let fetch = |reason| PsnFetchDecision {
        fetch: true,
        reason,
        next_after: None,
    };
    if state.is_some_and(|s| s.opt_boolean_or(KEY_FORCE, false)) {
        return fetch("forced");
    }
    let Some(last) = titles_at(state) else {
        return fetch("no earlier fetch");
    };
    // A last fetch in the future (clock set back) must not block fetching for hours.
    if last > plus(now, TOLERANCE_SECONDS) {
        return fetch("clock went back");
    }
    let due = plus(last, FETCH_EVERY_SECONDS - TOLERANCE_SECONDS);
    if now >= due {
        fetch("interval elapsed")
    } else {
        PsnFetchDecision {
            fetch: false,
            reason: "interval not elapsed",
            next_after: Some(plus(last, FETCH_EVERY_SECONDS)),
        }
    }
}

/// `PsnSchedule.stamped`: the state after a successful fetch, without `force_next`.
pub fn stamped(state: &mut JsonObject, now: Instant) {
    state.remove(KEY_FORCE);
    state.insert(KEY_TITLES_AT.into(), now.iso().into());
}

/// `PsnSchedule.withForceNext`: a copy of the state (or a fresh one) with the override set.
pub fn with_force_next(state: Option<&JsonObject>) -> JsonObject {
    let mut s = state.cloned().unwrap_or_default();
    s.insert(KEY_FORCE.into(), true.into());
    s
}
