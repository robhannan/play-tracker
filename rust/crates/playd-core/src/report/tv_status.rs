//! Plain-text overview for the TV screen (TvStatus.kt).
use super::report_data::{ReportData, ReportSource, fixes, fmt, weeks};
use crate::zone::{Instant, Zone};
use std::collections::HashMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    Ready,
    Waiting,
    Warning,
}

pub struct Source {
    pub label: String,
    pub pill: &'static str,
    pub ok: Option<bool>,
    pub detail: String,
    pub error: Option<String>,
    pub fix: Option<String>,
}

pub struct TvStatus {
    pub updated: String,
    pub state: State,
    pub week_minutes: i32,
    pub delta_minutes: i32,
    pub comparison: String,
    pub top_game: Option<String>,
    pub top_minutes: i32,
    pub top_time: String,
    pub games: usize,
    pub days_played: usize,
    pub per_day: [i32; 7],
    pub today_index: usize,
    pub sources: Vec<Source>,
}

impl TvStatus {
    pub fn attention(&self) -> usize {
        self.sources.iter().filter(|s| s.ok == Some(false)).count()
    }
    pub fn from(data: &ReportData, zone: &Zone) -> Self {
        let today = data.now.date(zone);
        let monday = weeks::monday(today);
        let this = weeks::dates(monday);
        let last = weeks::dates(monday.plus_days(-7));
        let mut per_day = [0i32; 7];
        let mut played = [false; 7];
        let mut previous = 0i32;
        let mut totals = HashMap::<i32, i32>::new();
        let mut rows = vec![];
        for row in &data.days {
            if let Some(i) = this.iter().position(|d| *d == row.date) {
                rows.push(row);
                played[i] = true;
                per_day[i] = per_day[i].wrapping_add(row.minutes);
                let minutes = totals.entry(row.game_id).or_default();
                *minutes = minutes.wrapping_add(row.minutes);
            } else if last.contains(&row.date) {
                previous = previous.wrapping_add(row.minutes)
            }
        }
        let week_minutes = per_day.into_iter().fold(0, i32::wrapping_add);
        let games = totals.len();
        // The first row wins equal totals and equal last-played dates.
        let id = rows
            .iter()
            .rev()
            .filter(|r| totals[&r.game_id] > 0)
            .max_by_key(|r| totals[&r.game_id])
            .or_else(|| rows.iter().rev().max_by_key(|r| &r.date))
            .map(|r| r.game_id);
        let top_minutes = id.map_or(0, |i| totals[&i]);
        let mut top = rows.iter().filter(|r| Some(r.game_id) == id);
        let top_time = if !top.clone().any(|r| r.known) {
            "Time unknown".into()
        } else {
            fmt::minutes(top_minutes) + if top.any(|r| !r.known) { " + ?" } else { "" }
        };
        let comparison = if week_minutes == 0 && previous == 0 {
            if games == 1 {
                "1 game".into()
            } else {
                format!("{games} games")
            }
        } else if week_minutes == previous {
            "Same as last week".into()
        } else {
            "vs last week".into()
        };
        let updated = data
            .sources
            .iter()
            .filter_map(|s| Instant::parse(s.last_ok.as_deref()?))
            .max();
        let mut sources: Vec<_> = data.sources.iter().map(|s| source(s, zone)).collect();
        sources.sort_by_key(|s| s.ok != Some(false));
        let state = if sources.iter().any(|s| s.ok == Some(false)) {
            State::Warning
        } else if updated.is_none() {
            State::Waiting
        } else {
            State::Ready
        };
        Self {
            updated: updated.map_or_else(
                || "No data collected yet".into(),
                |t| format!("Updated {}", fmt::ago(t, data.now)),
            ),
            state,
            week_minutes,
            delta_minutes: week_minutes.wrapping_sub(previous),
            comparison,
            top_game: id.map(|id| {
                data.games
                    .iter()
                    .find(|g| g.id == id)
                    .map_or_else(|| "?".into(), |g| g.name.clone())
            }),
            top_minutes,
            top_time,
            games,
            days_played: played.iter().filter(|&&v| v).count(),
            per_day,
            today_index: fmt::day_of_week(today) as usize - 1,
            sources,
        }
    }
}

fn source(s: &ReportSource, zone: &Zone) -> Source {
    let bad = s.last_run_ok == Some(false);
    let verb = if matches!(s.name.as_str(), "android" | "gpg" | "import:3ds") {
        "Last send"
    } else {
        "Last good run"
    };
    let at = |iso: &str| Instant::parse(iso).map(|t| fmt::date_time(t, zone));
    let mut detail = format!(
        "{verb}: {}",
        s.last_ok.as_deref().and_then(at).as_deref().unwrap_or("never")
    );
    if s.last_run_ok == Some(true)
        && let Some(n) = s.last_count
    {
        detail.push_str(&format!(" ({n} new)"))
    }
    let error = bad.then(|| {
        let when = s
            .last_run_at
            .as_deref()
            .and_then(at)
            .map(|v| format!(" {v}"))
            .unwrap_or_default();
        format!("Failed{when}: {}", s.error.as_deref().unwrap_or("unknown error"))
    });
    Source {
        label: fmt::source(&s.name),
        pill: match s.last_run_ok {
            Some(true) => "ok",
            Some(false) => "needs attention",
            None => "not run yet",
        },
        ok: s.last_run_ok,
        detail,
        error,
        fix: if bad {
            fixes::for_error(&s.name, s.error.as_deref())
        } else {
            None
        },
    }
}

pub fn day_letter(i: usize) -> &'static str {
    ["M", "T", "W", "T", "F", "S", "S"][i]
}

pub fn trend(delta: i32) -> String {
    match delta.cmp(&0) {
        std::cmp::Ordering::Greater => format!("↗ {}", fmt::minutes(delta)),
        std::cmp::Ordering::Less => format!("↘ {}", fmt::minutes(delta.wrapping_neg())),
        _ => String::new(),
    }
}
