//! Helpers of the ported report tests (WP16 R3a): the Kotlin tests' row constructors with their defaults, the page
//! render with the tests' zone (London, `LocalZone.current`'s default), and Kotlin's `substringAfter`/`substringBefore`
//! (the whole string when the delimiter is missing). No regex crate: the tests that use `Regex` count or scan by hand.
#![allow(dead_code)]

use playd_core::model::GameKey;
use playd_core::report::html;
use playd_core::report::report_data::{
    ReportData, ReportDay, ReportGame, ReportKey, ReportSession, ReportSource, ReportTotal,
};
use playd_core::zone::{Instant, LocalDate, Zone};

pub fn at(s: &str) -> Instant {
    Instant::parse(s).unwrap()
}

pub fn date(s: &str) -> LocalDate {
    LocalDate::parse(s).unwrap()
}

pub fn london() -> Zone {
    Zone::london()
}

pub fn key(source: &str, id: &str) -> ReportKey {
    ReportKey::new(source, id, "exact")
}

pub fn key_how(source: &str, id: &str, how: &str) -> ReportKey {
    ReportKey::new(source, id, how)
}

pub fn kref(source: &str, id: &str) -> GameKey {
    GameKey::new(source, id)
}

pub fn game(id: i32, name: &str, keys: Vec<ReportKey>) -> ReportGame {
    ReportGame::new(id, name, keys)
}

pub fn day(id: i32, platform: &str, date: &str, minutes: i32, known: bool) -> ReportDay {
    ReportDay {
        game_id: id,
        platform: platform.into(),
        date: date.into(),
        minutes,
        known,
        basis: String::new(),
    }
}

pub fn total(
    id: i32,
    platform: &str,
    life: Option<i32>,
    tracked: i32,
    first: Option<&str>,
    last: Option<&str>,
    since: Option<&str>,
) -> ReportTotal {
    ReportTotal {
        game_id: id,
        platform: platform.into(),
        lifetime_minutes: life,
        tracked_minutes: tracked,
        first_played: first.map(Into::into),
        last_played: last.map(Into::into),
        tracked_since: since.map(Into::into),
        lifetime_at_least: false,
        tracked_days: 0,
        tracked_known: false,
    }
}

pub fn at_least(mut t: ReportTotal) -> ReportTotal {
    t.lifetime_at_least = true;
    t
}

pub fn session(id: Option<i32>, platform: &str, start: &str, end: Option<&str>, basis: &str) -> ReportSession {
    ReportSession {
        game_id: id,
        platform: platform.into(),
        start: start.into(),
        end: end.map(Into::into),
        basis: basis.into(),
    }
}

pub fn source(
    name: &str,
    last_ok: Option<&str>,
    last_run_at: Option<&str>,
    ok: Option<bool>,
    error: Option<&str>,
    count: Option<i32>,
) -> ReportSource {
    ReportSource {
        name: name.into(),
        last_ok: last_ok.map(Into::into),
        last_run_at: last_run_at.map(Into::into),
        last_run_ok: ok,
        error: error.map(Into::into),
        last_count: count,
    }
}

pub fn data(now: Instant) -> ReportData {
    ReportData {
        now,
        ..ReportData::default()
    }
}

/// `Html.render(data, csrf)` with the tests' defaults: London, no Settings values, not the home server.
pub fn render(data: &ReportData, csrf: &str) -> String {
    html::render(data, csrf, &london(), None, None)
}

/// Kotlin's `substringAfter`: the text after the first `delim`, or all of `s` when it is missing.
pub fn after<'a>(s: &'a str, delim: &str) -> &'a str {
    s.find(delim).map_or(s, |i| &s[i + delim.len()..])
}

/// Kotlin's `substringBefore`.
pub fn before<'a>(s: &'a str, delim: &str) -> &'a str {
    s.find(delim).map_or(s, |i| &s[..i])
}

/// Kotlin's `substringAfterLast`.
pub fn after_last<'a>(s: &'a str, delim: &str) -> &'a str {
    s.rfind(delim).map_or(s, |i| &s[i + delim.len()..])
}

/// Kotlin's `substringBeforeLast`.
pub fn before_last<'a>(s: &'a str, delim: &str) -> &'a str {
    s.rfind(delim).map_or(s, |i| &s[..i])
}

/// Non-overlapping occurrences, as `Regex(literal).findAll(s).count()`.
pub fn count(s: &str, pat: &str) -> usize {
    s.matches(pat).count()
}

/// `split(delim).drop(1)`.
pub fn parts<'a>(s: &'a str, delim: &str) -> Vec<&'a str> {
    s.split(delim).skip(1).collect()
}

/// Every `<tag …>` element opening (up to its `>`) that starts with `open`, e.g. `"<img "`.
pub fn tags<'a>(s: &'a str, open: &str) -> Vec<&'a str> {
    let mut out = Vec::new();
    let mut rest = s;
    while let Some(i) = rest.find(open) {
        let t = &rest[i..];
        let end = t.find('>').map_or(t.len(), |j| j + 1);
        out.push(&t[..end]);
        rest = &t[end..];
    }
    out
}

/// Removes every `start … end` span on one line (non-greedy), as `replace(Regex("start.*?end"), "")`: Kotlin's `.`
/// does not match a newline.
pub fn strip(s: &str, start: &str, end: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    while let Some(i) = rest.find(start) {
        let t = &rest[i + start.len()..];
        match t.find(end).filter(|j| !t[..*j].contains('\n')) {
            Some(j) => {
                out.push_str(&rest[..i]);
                rest = &t[j + end.len()..];
            }
            None => {
                out.push_str(&rest[..i + start.len()]);
                rest = t;
            }
        }
    }
    out.push_str(rest);
    out
}

/// `Regex("(src|href|action)=\"(https?:)?//", IGNORE_CASE).containsMatchIn(s)`: a link off the page.
pub fn links_out(s: &str) -> bool {
    let lower = s.to_ascii_lowercase();
    ["src=\"", "href=\"", "action=\""].iter().any(|a| {
        ["//", "http://", "https://", "http://", "https://"]
            .iter()
            .any(|b| lower.contains(&format!("{a}{b}")))
    })
}

/// `scriptHas` (Kotlin's test fixtures): `part` is in `js` once white space is removed and `"` reads as `'`.
pub fn script_has(js: &str, part: &str) -> bool {
    let norm = |s: &str| {
        s.chars()
            .filter(|c| !c.is_whitespace())
            .map(|c| if c == '"' { '\'' } else { c })
            .collect::<String>()
    };
    norm(js).contains(&norm(part))
}

/// The first `<tag …>` opening that starts with `open`, as `Regex("open[^>]*>").find(s)`.
pub fn first_tag<'a>(s: &'a str, open: &str) -> Option<&'a str> {
    tags(s, open).into_iter().next()
}

/// A small deterministic generator for the tests that only need varied data (Kotlin's use `java.util.Random(seed)`;
/// the values differ, the checks are about size and speed).
pub struct Lcg(pub u64);

impl Lcg {
    pub fn next_int(&mut self, bound: i32) -> i32 {
        self.0 = self
            .0
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        ((self.0 >> 33) % bound as u64) as i32
    }
}
