//! `report/LibrarySpotlight.kt`: the Library's spotlight slides (most played, a favourite, on this day, nearly
//! there), one category opening each day.

use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap};

use super::art_view::GameArt;
use super::played_choice::{self, PlayedChoice};
use super::report_data::{ReportData, ReportGame, ReportTotal, fmt};
use super::{ach_view, game_key};
use crate::prefs::GamePrefs;
use crate::text::cmp_utf16;
use crate::zone::LocalDate;

#[derive(Clone, Debug)]
pub struct Pick {
    pub title: String,
    pub caption: String,
    pub name: String,
    pub href: Option<String>,
    pub art: Option<GameArt>,
    pub game: Option<ReportGame>,
}

pub fn slides(
    data: &ReportData,
    today: LocalDate,
    home_id: Option<i32>,
    historical: &[PlayedChoice],
    totals: &BTreeMap<i32, Vec<ReportTotal>>,
) -> Vec<Pick> {
    let mut leaders: Vec<Pick> = Vec::new();
    let mut favourites: Vec<Pick> = Vec::new();
    let mut anniversaries: Vec<Pick> = Vec::new();
    let mut close: Vec<Pick> = Vec::new();
    let mut longest = 0i64;
    let matches = |day: &LocalDate| day.year < today.year && day.month == today.month && day.day == today.day;
    let mut dates: HashMap<i32, LocalDate> = data
        .older_play_dates
        .iter()
        .filter(|(_, d)| matches(d))
        .map(|(k, v)| (*k, *v))
        .collect();
    if let Some(day_games) = &data.day_games {
        for (day, plays) in day_games {
            if matches(day) {
                for play in plays {
                    let e = dates.entry(play.game_id).or_insert(*day);
                    *e = (*e).max(*day);
                }
            }
        }
    }
    for game in &data.games {
        let id = game.id;
        let entry = |title: &str, caption: String| Pick {
            title: title.into(),
            caption,
            name: game.name.clone(),
            href: game_key::game_href(game),
            art: data.art.get(&id).cloned(),
            game: Some(game.clone()),
        };
        let times: &[ReportTotal] = totals.get(&id).map_or(&[], Vec::as_slice);
        let minutes: i64 = times
            .iter()
            .map(|t| i64::from(t.lifetime_minutes.unwrap_or(0)) + i64::from(t.tracked_minutes))
            .sum();
        if minutes > 0 && minutes >= longest {
            if minutes > longest {
                leaders.clear();
            }
            longest = minutes;
            let time = fmt::total(times) + if fmt::some_unknown(times) { " + ?" } else { "" };
            leaders.push(entry("Most played", format!("{time} played in total")));
        }
        if let Some(c) = favourite(data.game_prefs.get(&id)) {
            favourites.push(entry("Personal favourite", c));
        }
        if let Some(d) = dates.get(&id) {
            anniversaries.push(entry("On this day", format!("You played on {}", fmt::date_label(*d))));
        }
        if game.manual_perfect {
            continue;
        }
        let Some(ach) = data.ach.get(&id) else { continue };
        let lists = ach_view::distinct_lists(ach);
        if lists.iter().any(|l| l.completed()) {
            continue;
        }
        // `maxByOrNull`: the first of the highest.
        let mut row = None;
        for l in lists
            .iter()
            .filter(|l| l.total.is_some_and(|t| l.earned < t) && l.percent() >= 90)
        {
            if row.is_none_or(|r: &crate::ach::row::AchRow| l.percent() > r.percent()) {
                row = Some(l);
            }
        }
        let Some(row) = row else { continue };
        let remaining = row.total.unwrap_or(0) - row.earned;
        let unit = match (row.source == "psn", remaining == 1) {
            (true, true) => "trophy",
            (true, false) => "trophies",
            (false, true) => "achievement",
            (false, false) => "achievements",
        };
        close.push(entry(
            "Nearly there",
            format!("{remaining} {unit} left on {}", fmt::ach_source(&row.source)),
        ));
    }
    for game in historical {
        let Some(caption) = favourite(data.played_prefs.get(&game.page_key())) else {
            continue;
        };
        let art = played_choice::art(game.cover_id.as_deref(), data.played_art.get(&game.page_key()));
        favourites.push(Pick {
            title: "Personal favourite".into(),
            caption,
            name: game.title.clone(),
            href: Some(game_key::href(&game.page_key())),
            art,
            game: None,
        });
    }
    let groups: Vec<Vec<Pick>> = [leaders, favourites, anniversaries, close]
        .into_iter()
        .filter(|g| !g.is_empty())
        .collect();
    if groups.is_empty() {
        return Vec::new();
    }
    // Prefer alternatives to Home for the daily opener, but keep every category reachable by swiping.
    let preferred: Vec<Vec<Pick>> = groups
        .iter()
        .map(|g| {
            g.iter()
                .filter(|p| p.game.as_ref().is_none_or(|x| Some(x.id) != home_id))
                .cloned()
                .collect()
        })
        .collect();
    let mut eligible: Vec<usize> = (0..preferred.len()).filter(|i| !preferred[*i].is_empty()).collect();
    if eligible.is_empty() {
        eligible = (0..groups.len()).collect();
    }
    let day = today.epoch_day();
    let n = eligible.len() as i64;
    let first = eligible[day.rem_euclid(n) as usize];
    let cycle = day.div_euclid(n);
    (0..groups.len())
        .map(|offset| {
            let index = (first + offset) % groups.len();
            let mut sorted = if preferred[index].is_empty() {
                groups[index].clone()
            } else {
                preferred[index].clone()
            };
            sorted.sort_by(|a, b| cmp_opt(&a.href, &b.href).then_with(|| cmp_utf16(&a.name, &b.name)));
            sorted[cycle.rem_euclid(sorted.len() as i64) as usize].clone()
        })
        .collect()
}

/// `compareBy` on a nullable string: null first.
fn cmp_opt(a: &Option<String>, b: &Option<String>) -> Ordering {
    match (a, b) {
        (None, None) => Ordering::Equal,
        (None, Some(_)) => Ordering::Less,
        (Some(_), None) => Ordering::Greater,
        (Some(a), Some(b)) => cmp_utf16(a, b),
    }
}

fn favourite(prefs: Option<&GamePrefs>) -> Option<String> {
    let p = prefs?;
    if p.rating >= 4 {
        Some(format!("You rated it {} out of 5", p.rating))
    } else if p.favourite {
        Some("You marked this as a favourite".into())
    } else {
        None
    }
}
