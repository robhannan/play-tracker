//! `core/derive/Totals.kt`: `total` / `daily` / `session` observations to per-series dated minutes.
//!
//! Totals: per series, snapshots in time order. The first is a lifetime total, not play that day. Each later one adds
//! (minutes - previous minutes) on the local date of its `last_played`; when the window since the previous snapshot spans
//! several local dates, the delta is spread evenly over them (integer minutes; the remainder goes one minute each to the
//! latest dates, so the sum always matches). The window starts at the previous `last_played`, but no earlier than the
//! previous snapshot's observation. When `last_played` is absent, or no later than the previous snapshot's observation
//! (stale: carried forward by the source), the whole delta goes on the local date of the snapshot that saw it.
//! A fall in minutes is ignored and logged, and the lower value becomes the baseline.
//! Unknown minutes (null) give a marker day (0 minutes, not known) for a later `last_played`.
//!
//! Imports (`import:<name>` sources): their totals never make a delta or a marker day; the series' lifetime is its latest
//! snapshot, and `at_least: true` is carried to the lifetime entry. Their `daily` observations are days of basis `import`.

use std::collections::{BTreeMap, HashMap};

use crate::json::OrgJson;
use crate::model::{Kind, Observation, is_import_source};
use crate::zone::{Instant, LocalDate, Zone, civil_from_days, days_from_civil};

/// One game as one source knows it, on one platform. Steam's deck/mac/steam are three series of one source game id.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct SeriesKey {
    pub source: String,
    pub source_game_id: String,
    pub platform: String,
}

/// How a day's minutes were found. Higher beats lower: sessions > daily > delta > import.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Basis {
    Import,
    Delta,
    Daily,
    Sessions,
}

impl Basis {
    pub fn wire(self) -> &'static str {
        match self {
            Basis::Import => "import",
            Basis::Delta => "delta",
            Basis::Daily => "daily",
            Basis::Sessions => "sessions",
        }
    }
}

/// Minutes on one local date from one series. `known` false: "played, but not how long" (minutes 0).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DayEntry {
    pub key: SeriesKey,
    pub date: String,
    pub minutes: i32,
    pub known: bool,
    pub basis: Basis,
}

/// The first total seen for a series: play from before tracking began. `minutes` `None` when the source didn't say.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LifetimeEntry {
    pub key: SeriesKey,
    pub minutes: Option<i32>,
    pub first_played: Option<String>,
    pub as_of: String,
    pub at_least: bool,
}

/// One closed session of a series, as whole-second UTC ISO times.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionEntry {
    pub key: SeriesKey,
    pub start: String,
    pub end: String,
}

#[derive(Clone, Debug, Default)]
pub struct TotalsResult {
    pub days: Vec<DayEntry>,
    pub lifetime: Vec<LifetimeEntry>,
    pub sessions: Vec<SessionEntry>,
}

/// Times are epoch seconds; `NONE` is absent.
pub(crate) const NONE: i64 = i64::MIN;

struct Snap {
    at: i64,
    observed_iso: String,
    minutes: Option<i32>,
    last_played: i64,
    first_played: Option<String>,
    at_least: bool,
}

/// `Totals.compute`. The order of the result lists is not a contract (derive sorts what it writes); here it is the series
/// key order, where the Kotlin code's is a `HashMap`'s.
pub fn compute(observations: &[Observation], log: &mut dyn FnMut(&str), zone: &Zone) -> TotalsResult {
    let mut days = Vec::new();
    let mut lifetime = Vec::new();
    let mut totals: HashMap<SeriesKey, Vec<Snap>> = HashMap::new();
    let mut daily: HashMap<(SeriesKey, String), (i64, Option<i32>)> = HashMap::new();
    let mut sessions: HashMap<(SeriesKey, i64), (i64, i64)> = HashMap::new(); // (key, start) -> (observed at, end or NONE)

    for o in observations {
        let Some(id) = &o.source_game_id else { continue };
        let plat = o.platform.as_deref().unwrap_or(&o.source);
        let key = SeriesKey {
            source: o.source.clone(),
            source_game_id: id.clone(),
            platform: plat.to_string(),
        };
        let at = parse(Some(&o.observed_at));
        if at == NONE {
            continue;
        }
        let p = &o.payload;
        match o.kind {
            Kind::Total => totals.entry(key).or_default().push(Snap {
                at,
                observed_iso: o.observed_at.clone(),
                minutes: minutes(p),
                last_played: parse(p.opt_str("last_played")),
                first_played: p.opt_str("first_played").map(str::to_string),
                at_least: p.opt_bool("at_least") == Some(true),
            }),
            Kind::Daily => {
                let Some(date) = p.opt_str("date").and_then(LocalDate::parse) else {
                    continue;
                };
                let k = (key, date.to_string());
                let replace = daily.get(&k).is_none_or(|old| at >= old.0);
                if replace {
                    daily.insert(k, (at, minutes(p)));
                }
            }
            Kind::Session => {
                let start = parse(p.opt_str("start"));
                if start == NONE {
                    continue;
                }
                let end = parse(p.opt_str("end"));
                let k = (key, start);
                // The same session may arrive open, then closed: keep one with an end, else the latest.
                let better = match sessions.get(&k) {
                    None => true,
                    Some(&(old_at, old_end)) => {
                        (end != NONE && old_end == NONE) || ((end != NONE) == (old_end != NONE) && at >= old_at)
                    }
                };
                if better {
                    sessions.insert(k, (at, end));
                }
            }
            _ => {}
        }
    }

    let mut series: Vec<(SeriesKey, Vec<Snap>)> = totals.into_iter().collect();
    series.sort_by(|a, b| cmp_series(&a.0, &b.0));
    for (key, mut list) in series {
        // A stable sort, as Kotlin's sortWith: ties keep the observations' order.
        list.sort_by(|a, b| {
            a.at.cmp(&b.at)
                .then(a.minutes.unwrap_or(-1).cmp(&b.minutes.unwrap_or(-1)))
                .then(a.last_played.cmp(&b.last_played))
        });
        if is_import_source(&key.source) {
            let s = list.last().expect("a series has a snapshot");
            lifetime.push(LifetimeEntry {
                key: key.clone(),
                minutes: s.minutes,
                first_played: s.first_played.clone(),
                as_of: s.observed_iso.clone(),
                at_least: s.at_least,
            });
            continue;
        }
        let mut prev: Option<&Snap> = None;
        for s in &list {
            let p = prev.replace(s);
            let Some(p) = p else {
                lifetime.push(LifetimeEntry {
                    key: key.clone(),
                    minutes: s.minutes,
                    first_played: s.first_played.clone(),
                    as_of: s.observed_iso.clone(),
                    at_least: false,
                });
                continue;
            };
            let Some(sm) = s.minutes else {
                if s.last_played != NONE && s.last_played > p.last_played {
                    days.push(DayEntry {
                        key: key.clone(),
                        date: day_string(zone.epoch_day(s.last_played)),
                        minutes: 0,
                        known: false,
                        basis: Basis::Delta,
                    });
                }
                continue;
            };
            let Some(pm) = p.minutes else { continue }; // no baseline to measure from
            let d = sm - pm;
            if d < 0 {
                log(&format!(
                    "negative delta ignored: {}/{} {} {d} min",
                    key.source, key.platform, key.source_game_id
                ));
                continue;
            }
            if d == 0 {
                continue;
            }
            // A `last_played` no later than the previous snapshot can't be this play's: it is unknown or stale (Steam's
            // hourly GetRecentlyPlayedGames has no `rtime_last_played`, so the source carries the old one forward). Then the
            // play is dated by the snapshot that saw it, not spread back to the previous one: snapshots are stored only on a
            // change, so that one may be weeks old, while sources are polled hourly.
            if s.last_played == NONE || s.last_played <= p.at {
                days.push(DayEntry {
                    key: key.clone(),
                    date: day_string(zone.epoch_day(s.at)),
                    minutes: d,
                    known: true,
                    basis: Basis::Delta,
                });
                continue;
            }
            let end_day = zone.epoch_day(s.last_played);
            let start_day = zone.epoch_day((if p.last_played != NONE { p.last_played } else { p.at }).max(p.at));
            if start_day >= end_day {
                days.push(DayEntry {
                    key: key.clone(),
                    date: day_string(end_day),
                    minutes: d,
                    known: true,
                    basis: Basis::Delta,
                });
                continue;
            }
            let n = (end_day - start_day + 1) as i32;
            let (base, rem) = (d / n, d % n);
            for i in 0..n {
                let m = base + i32::from(i >= n - rem);
                if m > 0 {
                    days.push(DayEntry {
                        key: key.clone(),
                        date: day_string(start_day + i64::from(i)),
                        minutes: m,
                        known: true,
                        basis: Basis::Delta,
                    });
                }
            }
        }
    }

    let mut dailies: Vec<_> = daily.into_iter().collect();
    dailies.sort_by(|a, b| cmp_series(&a.0.0, &b.0.0).then_with(|| a.0.1.cmp(&b.0.1)));
    for ((key, date), (_, m)) in dailies {
        let basis = if is_import_source(&key.source) {
            Basis::Import
        } else {
            Basis::Daily
        };
        days.push(DayEntry {
            key,
            date,
            minutes: m.unwrap_or(0),
            known: m.is_some(),
            basis,
        });
    }

    let mut open: Vec<_> = sessions.into_iter().collect();
    open.sort_by(|a, b| cmp_series(&a.0.0, &b.0.0).then(a.0.1.cmp(&b.0.1)));
    let mut seconds: BTreeMap<(SeriesKey, String), i64> = BTreeMap::new();
    let mut closed = Vec::new();
    for ((key, start), (_, end)) in open {
        if end == NONE {
            continue; // still open: not counted yet, and not listed either (it is once its closed copy arrives)
        }
        if end < start {
            log(&format!(
                "session ends before it starts ignored: {}/{}",
                key.source, key.platform
            ));
            continue;
        }
        let dk = (key.clone(), day_string(zone.epoch_day(start)));
        *seconds.entry(dk).or_default() += end - start;
        closed.push(SessionEntry {
            key,
            start: Instant::of_epoch_second(start).to_string(),
            end: Instant::of_epoch_second(end).to_string(),
        });
    }
    for ((key, date), sec) in seconds {
        days.push(DayEntry {
            key,
            date,
            minutes: ((sec + 30) / 60) as i32,
            known: true,
            basis: Basis::Sessions,
        });
    }

    TotalsResult {
        days,
        lifetime,
        sessions: closed,
    }
}

/// `(o.opt(k) as? Number)?.toInt()`, kept only when not negative.
fn minutes(p: &crate::json::JsonObject) -> Option<i32> {
    p.opt_number("minutes").map(|n| n.int_value()).filter(|&m| m >= 0)
}

fn cmp_series(a: &SeriesKey, b: &SeriesKey) -> std::cmp::Ordering {
    use crate::text::cmp_utf16;
    cmp_utf16(&a.source, &b.source)
        .then_with(|| cmp_utf16(&a.source_game_id, &b.source_game_id))
        .then_with(|| cmp_utf16(&a.platform, &b.platform))
}

/// `Totals.date`: the local date of an instant, as text.
pub fn date(epoch_second: i64, zone: &Zone) -> String {
    day_string(zone.epoch_day(epoch_second))
}

/// `Clock.parse`: epoch seconds of the `YYYY-MM-DDTHH:MM:SS[.fff]Z` text the app stores, by hand (no range check on the
/// day of the month, as Kotlin's fast path); anything else as `Instant.parse` reads it; `NONE` when neither does.
pub fn parse(s: Option<&str>) -> i64 {
    let Some(s) = s else { return NONE };
    let b = s.as_bytes();
    let n = b.len();
    if s.is_ascii()
        && n >= 20
        && b[n - 1] == b'Z'
        && b[4] == b'-'
        && b[7] == b'-'
        && b[10] == b'T'
        && b[13] == b':'
        && b[16] == b':'
        && (n == 20 || (n >= 22 && b[19] == b'.'))
    {
        let num = |at: usize, len: usize| -> i64 {
            let mut v = 0;
            for &c in &b[at..at + len] {
                if !c.is_ascii_digit() {
                    return -1;
                }
                v = v * 10 + i64::from(c - b'0');
            }
            v
        };
        let (y, mo, d) = (num(0, 4), num(5, 2), num(8, 2));
        let (h, mi, se) = (num(11, 2), num(14, 2), num(17, 2));
        if y >= 0
            && (1..=12).contains(&mo)
            && (1..=31).contains(&d)
            && (0..=23).contains(&h)
            && (0..=59).contains(&mi)
            && (0..=59).contains(&se)
            && (20..n - 1).all(|i| b[i].is_ascii_digit())
        {
            return days_from_civil(y, mo, d) * 86_400 + h * 3600 + mi * 60 + se;
        }
    }
    Instant::parse(s).map_or(NONE, |i| i.second)
}

/// `Clock.dayString`: `YYYY-MM-DD` for days since 1970-01-01 (four year digits, as the Kotlin code writes them).
pub fn day_string(days: i64) -> String {
    let (y, m, d) = civil_from_days(days);
    let y = y as i32;
    let digit = |v: i32| char::from(b'0' + (v.rem_euclid(10)) as u8);
    let mut s = String::with_capacity(10);
    for v in [y / 1000, y / 100, y / 10, y] {
        s.push(digit(v));
    }
    s.push('-');
    s.push(digit(m as i32 / 10));
    s.push(digit(m as i32));
    s.push('-');
    s.push(digit(d as i32 / 10));
    s.push(digit(d as i32));
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fast_parser_matches_instant_parse_and_falls_back() {
        for s in [
            "2026-12-15T10:00:00Z",
            "1970-01-01T00:00:00Z",
            "2019-04-02T21:15:30.500000Z",
            "2000-02-29T23:59:59Z",
            "2026-07-01T23:30:00.1Z",
            "1969-12-31T23:59:59Z",
            "2100-03-01T00:00:00Z",
        ] {
            assert_eq!(parse(Some(s)), Instant::parse(s).unwrap().second, "{s}");
        }
        for s in [
            None,
            Some(""),
            Some("x"),
            Some("2026-12-15"),
            Some("2026-13-15T10:00:00Z"),
            Some("2026-12-15T25:00:00Z"),
            Some("2026-12-15T10:00:00"),
            Some("2026-12-15T10:00:0aZ"),
        ] {
            assert_eq!(parse(s), NONE, "{s:?}");
        }
        // The fast path takes a day the month doesn't have, as Kotlin's does (31 February is 3 March).
        assert_eq!(parse(Some("2026-02-31T00:00:00Z")), parse(Some("2026-03-03T00:00:00Z")));
        // Other forms go to Instant.parse.
        assert_eq!(
            parse(Some("2026-12-15T11:00:00+01:00")),
            parse(Some("2026-12-15T10:00:00Z"))
        );
    }

    #[test]
    fn day_string_round_trips_every_day_for_150_years() {
        let mut d = LocalDate::of(1950, 1, 1).unwrap();
        let end = LocalDate::of(2100, 12, 31).unwrap();
        while d <= end {
            assert_eq!(day_string(d.epoch_day()), d.to_string());
            assert_eq!(
                days_from_civil(d.year.into(), d.month.into(), d.day.into()),
                d.epoch_day()
            );
            d = d.plus_days(1);
        }
    }

    #[test]
    fn london_dates() {
        let z = Zone::london();
        for s in [
            "2026-07-01T23:30:00Z",
            "2026-01-01T12:00:00Z",
            "2026-10-25T00:30:00Z",
            "2026-10-25T01:30:00Z",
            "2026-03-29T00:30:00Z",
            "2026-03-29T01:30:00Z",
        ] {
            let i = Instant::parse(s).unwrap();
            assert_eq!(date(i.second, &z), i.date(&z).to_string(), "{s}");
        }
        assert_eq!(date(parse(Some("2026-07-01T23:00:00Z")), &z), "2026-07-02");
    }
}
