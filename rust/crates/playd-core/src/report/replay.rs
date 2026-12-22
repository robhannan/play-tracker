//! Replay statistics on the local calendar, from report/Replay.kt.

use super::art_view::GameArt;
use super::report_data::{HeatUnk, ReportDay, ReportGame, ReportSession, fmt};
use crate::text::{cmp_utf16, lowercase};
use crate::zone::{Instant, LocalDate, Zone};
use std::cmp::{Ordering, Reverse};
use std::collections::{BTreeMap as Map, BTreeSet as Set};

/// The year the Replay link opens: last year until 14 January, then this year.
pub fn default_year(now: Instant, zone: &Zone) -> i32 {
    let d = now.date(zone);
    if d.month == 1 && d.day <= 14 {
        d.year - 1
    } else {
        d.year
    }
}

pub const TOP: usize = 5;
pub const MIN_SESSIONS: usize = 5;
pub const MONTHS: [&str; 12] = [
    "January",
    "February",
    "March",
    "April",
    "May",
    "June",
    "July",
    "August",
    "September",
    "October",
    "November",
    "December",
];
pub const WEEKDAYS: [&str; 7] = [
    "Monday",
    "Tuesday",
    "Wednesday",
    "Thursday",
    "Friday",
    "Saturday",
    "Sunday",
];

#[derive(Clone, Debug, Default)]
pub struct ReplayUnlock {
    pub game_id: i32,
    pub name: String,
    pub earned_at: String,
    pub rarity: Option<f64>,
    pub icon: Option<String>,
    pub source: String,
}

/// The loader bounds timestamps loosely in UTC. Compute filters them to the local year.
/// First-seen dates span all years and distinguish returning games from new ones.
#[derive(Default)]
pub struct ReplayInput {
    pub now: Instant,
    pub year: i32,
    pub games: Vec<ReportGame>,
    pub days: Vec<ReportDay>,
    pub sessions: Vec<ReportSession>,
    pub unlocks: Vec<ReplayUnlock>,
    pub evidence: Map<LocalDate, Vec<HeatUnk>>,
    pub first_seen: Map<i32, LocalDate>,
    pub finished: Map<i32, LocalDate>,
    pub completed: Set<i32>,
    pub art: Map<i32, GameArt>,
    pub years: Vec<i32>,
    pub tracked_since: Option<LocalDate>,
}

#[derive(Clone, Debug)]
pub struct ReplayGame<'a> {
    pub game: &'a ReportGame,
    pub minutes: i32,
    pub unknown: bool,
    pub days: usize,
    pub achievements: usize,
    pub platforms: Vec<String>,
    pub first_day: LocalDate,
    pub last_day: LocalDate,
    pub months: usize,
}

pub struct ReplayPlatform {
    pub platform: String,
    pub minutes: i32,
    pub days: usize,
    pub games: usize,
}

#[derive(Clone, Copy, Debug)]
pub struct ReplayStreak {
    pub days: i64,
    pub from: LocalDate,
    pub to: LocalDate,
}

pub struct ReplayDay {
    pub date: LocalDate,
    pub minutes: i32,
    pub games: Vec<i32>,
}

pub struct ReplayPersona {
    pub key: &'static str,
    pub title: String,
    pub why: String,
}

pub struct ReplaySources {
    pub tracked: usize,
    pub imported: usize,
    pub evidence_only: usize,
}

pub struct ReplayStats<'a> {
    pub year: i32,
    pub partial: bool,
    pub minutes: i32,
    pub has_unknown: bool,
    pub approximate: bool,
    pub active_days: usize,
    pub days_in_year: usize,
    pub games: Vec<ReplayGame<'a>>,
    pub platforms: Vec<ReplayPlatform>,
    pub months: [i32; 12],
    pub month_days: [i32; 12],
    pub busiest_month: Option<usize>,
    pub weekdays: [i32; 7],
    pub streak: Option<ReplayStreak>,
    pub busiest_day: Option<ReplayDay>,
    pub hours: Option<[i32; 24]>,
    pub session_count: usize,
    pub longest_session: Option<(&'a ReportSession, i32)>,
    pub new_games: Vec<ReplayGame<'a>>,
    pub unlocks: usize,
    pub unlock_games: usize,
    pub rarest: Option<&'a ReplayUnlock>,
    pub unlock_day: Option<(LocalDate, usize)>,
    pub finished: Vec<(ReplayGame<'a>, LocalDate)>,
    pub completed: Vec<ReplayGame<'a>>,
    pub persona: Option<ReplayPersona>,
    pub sources: ReplaySources,
}

#[derive(Default)]
struct GameTotals {
    minutes: i32,
    unknown: bool,
    days: Set<LocalDate>,
    unlocks: Vec<LocalDate>,
    platforms: Map<String, i32>,
}

#[derive(Default)]
struct PlatformTotals {
    minutes: i32,
    days: Set<LocalDate>,
    games: Set<i32>,
}

fn add(n: &mut i32, m: i32) {
    *n = n.wrapping_add(m)
}

fn sum(values: impl IntoIterator<Item = i32>) -> i32 {
    values.into_iter().fold(0, i32::wrapping_add)
}

pub fn compute<'a>(input: &'a ReplayInput, zone: &Zone) -> ReplayStats<'a> {
    let year = input.year;
    let today = input.now.date(zone);
    let partial = today.year == year;
    let last = if partial {
        today
    } else {
        LocalDate::of(year, 12, 31).unwrap()
    };
    let by_id: Map<_, _> = input.games.iter().map(|g| (g.id, g)).collect();
    let mut totals = Map::<i32, GameTotals>::new();
    let mut platforms = Map::<String, PlatformTotals>::new();
    let mut day_minutes = Map::new();
    let mut day_games = Map::<LocalDate, Set<i32>>::new();
    let mut tracked = Set::new();
    let mut imported = Set::new();
    for row in &input.days {
        let id = row.game_id;
        if !by_id.contains_key(&id) {
            continue;
        }
        let Some(d) = fmt::parse_date(&row.date).filter(|d| d.year == year) else {
            continue;
        };
        let m = if row.known { row.minutes.max(0) } else { 0 };
        let g = totals.entry(id).or_default();
        g.days.insert(d);
        g.unknown |= !row.known;
        add(&mut g.minutes, m);
        add(g.platforms.entry(row.platform.clone()).or_default(), m);
        add(day_minutes.entry(d).or_default(), m);
        day_games.entry(d).or_default().insert(id);
        let p = platforms.entry(row.platform.clone()).or_default();
        p.games.insert(id);
        p.days.insert(d);
        add(&mut p.minutes, m);
        if row.basis == "import" {
            imported.insert(d);
        } else {
            tracked.insert(d);
        }
    }
    for (&d, rows) in &input.evidence {
        if d.year != year {
            continue;
        }
        for row in rows {
            if !by_id.contains_key(&row.game_id) {
                continue;
            }
            let g = totals.entry(row.game_id).or_default();
            g.unknown |= g.days.insert(d);
            day_games.entry(d).or_default().insert(row.game_id);
        }
    }
    let mut unlock_days = Map::<_, usize>::new();
    let mut rarest: Option<&ReplayUnlock> = None;
    for u in &input.unlocks {
        if !by_id.contains_key(&u.game_id) {
            continue;
        }
        let Some(d) = fmt::local_date(Some(&u.earned_at), zone).filter(|d| d.year == year) else {
            continue;
        };
        totals.entry(u.game_id).or_default().unlocks.push(d);
        *unlock_days.entry(d).or_default() += 1;
        if u.rarity.is_some_and(|r| r > 0.)
            && rarest.is_none_or(|v| (u.rarity, &u.earned_at) < (v.rarity, &v.earned_at))
        {
            rarest = Some(u)
        }
    }
    // Unlocks supply fallback dates for a game with no play or evidence rows.
    let has_unknown = totals.values().any(|g| g.unknown);
    let mut games = Vec::new();
    for (id, mut g) in totals {
        if g.days.is_empty() {
            g.days.extend(&g.unlocks)
        }
        let mut ordered: Vec<_> = g.platforms.into_iter().collect();
        ordered.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| cmp_utf16(&a.0, &b.0)));
        games.push(ReplayGame {
            game: by_id[&id],
            minutes: g.minutes,
            unknown: g.unknown || g.minutes == 0,
            days: g.days.len(),
            achievements: g.unlocks.len(),
            platforms: ordered.into_iter().map(|(p, _)| p).collect(),
            first_day: *g.days.first().unwrap(),
            last_day: *g.days.last().unwrap(),
            months: g.days.iter().map(|d| d.month).collect::<Set<_>>().len(),
        });
    }
    games.sort_by(rank);
    let mut platforms: Vec<_> = platforms
        .into_iter()
        .map(|(platform, p)| ReplayPlatform {
            platform,
            minutes: p.minutes,
            days: p.days.len(),
            games: p.games.len(),
        })
        .collect();
    platforms.sort_by(|a, b| {
        b.minutes
            .cmp(&a.minutes)
            .then(b.days.cmp(&a.days))
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
    });
    let mut months = [0; 12];
    let mut month_days = [0; 12];
    let mut weekdays = [0; 7];
    for (&d, &m) in &day_minutes {
        add(&mut months[d.month as usize - 1], m);
        add(&mut weekdays[fmt::day_of_week(d) as usize - 1], m)
    }
    for d in day_games.keys() {
        month_days[d.month as usize - 1] += 1
    }
    let busiest_month = (0..12)
        .rev()
        .max_by_key(|&i| (months[i], month_days[i]))
        .filter(|&i| months[i] > 0 || month_days[i] > 0)
        .map(|i| i + 1);
    let busiest_day = day_minutes
        .iter()
        .max_by_key(|(_, m)| **m)
        .filter(|(_, m)| **m > 0)
        .map(|(&date, &minutes)| ReplayDay {
            date,
            minutes,
            games: day_games[&date].iter().copied().collect(),
        });

    let mut hours = [0; 24];
    let mut session_count = 0;
    let mut longest_session = None;
    for s in &input.sessions {
        if !s.game_id.is_some_and(|id| by_id.contains_key(&id)) {
            continue;
        }
        let (Some(a), Some(b)) = (Instant::parse(&s.start), s.end.as_deref().and_then(Instant::parse)) else {
            continue;
        };
        let mins = (b.second - a.second) / 60;
        if b <= a || a.date(zone).year != year || mins > 1440 {
            continue;
        }
        session_count += 1;
        if longest_session.is_none_or(|(_, m)| mins as i32 > m) {
            longest_session = Some((s, mins as i32))
        }
        // Advance on the instant timeline so the repeated autumn hour counts twice.
        let mut t = a.second;
        while t < b.second {
            let local = t + zone.offset_seconds(t) as i64;
            let stop = b.second.min(t + 3600 - local.rem_euclid(3600));
            add(
                &mut hours[(local.rem_euclid(86400) / 3600) as usize],
                ((stop - t) / 60) as i32,
            );
            t = stop;
        }
    }
    let mut finished = Vec::new();
    let ranked: Map<_, _> = games.iter().map(|g| (g.game.id, g)).collect();
    for (&id, &d) in &input.finished {
        if d.year == year
            && let Some(&game) = by_id.get(&id)
        {
            let g = ranked.get(&id).copied().cloned().unwrap_or_else(|| ReplayGame {
                game,
                minutes: 0,
                unknown: true,
                days: 0,
                achievements: 0,
                platforms: vec![],
                first_day: d,
                last_day: d,
                months: 1,
            });
            finished.push((g, d));
        }
    }
    finished.sort_by_key(|(_, d)| *d);
    let mut stats = ReplayStats {
        year,
        partial,
        minutes: sum(day_minutes.values().copied()),
        has_unknown,
        approximate: !imported.is_empty(),
        active_days: day_games.len(),
        days_in_year: (last.epoch_day() - LocalDate::of(year, 1, 1).unwrap().epoch_day() + 1) as usize,
        platforms,
        months,
        month_days,
        busiest_month,
        weekdays,
        streak: streak(day_games.keys().copied()),
        busiest_day,
        hours: (session_count >= MIN_SESSIONS && sum(hours) > 0).then_some(hours),
        session_count,
        longest_session,
        new_games: games
            .iter()
            .filter(|g| input.first_seen.get(&g.game.id).unwrap_or(&g.first_day).year == year)
            .cloned()
            .collect(),
        unlocks: unlock_days.values().sum(),
        unlock_games: games.iter().filter(|g| g.achievements > 0).count(),
        rarest,
        unlock_day: unlock_days.into_iter().max_by_key(|(_, n)| *n),
        finished,
        completed: games
            .iter()
            .filter(|g| input.completed.contains(&g.game.id))
            .cloned()
            .collect(),
        games,
        persona: None,
        sources: ReplaySources {
            tracked: tracked.len(),
            imported: imported.difference(&tracked).count(),
            evidence_only: day_games.len() - day_minutes.len(),
        },
    };
    stats.persona = persona(&stats);
    stats
}

pub fn rank(a: &ReplayGame, b: &ReplayGame) -> Ordering {
    (b.minutes, b.days, b.achievements)
        .cmp(&(a.minutes, a.days, a.achievements))
        .then_with(|| cmp_utf16(&lowercase(&a.game.name), &lowercase(&b.game.name)))
}

/// Longest consecutive run in ascending distinct dates. Later runs win ties.
pub fn streak(sorted: impl IntoIterator<Item = LocalDate>) -> Option<ReplayStreak> {
    let mut best = None;
    let mut current: Option<ReplayStreak> = None;
    for to in sorted {
        let from = current.filter(|s| s.to.plus_days(1) == to).map_or(to, |s| s.from);
        let days = to.epoch_day() - from.epoch_day() + 1;
        current = Some(ReplayStreak { days, from, to });
        if best.is_none_or(|s: ReplayStreak| days >= s.days) {
            best = current
        }
    }
    best
}

pub fn persona(s: &ReplayStats) -> Option<ReplayPersona> {
    let top = s.games.first()?;
    let make = |key, title: &str, why| {
        Some(ReplayPersona {
            key,
            title: title.into(),
            why,
        })
    };
    if let Some(h) = s.hours {
        let total = sum(h) as f64;
        let late = sum([h[22], h[23], h[0], h[1], h[2], h[3]]) as f64 / total;
        if late >= 0.4 {
            return make(
                "owl",
                "The Night Owl",
                format!("{}% of your sessions' time came after 10 pm.", (late * 100.).round()),
            );
        }
        let early = sum(h[5..11].iter().copied()) as f64 / total;
        if early >= 0.35 {
            return make(
                "lark",
                "The Early Bird",
                format!("{}% of your sessions' time came before 11 am.", (early * 100.).round()),
            );
        }
    }
    if s.minutes >= 600 && top.minutes as f64 >= s.minutes as f64 * 0.45 {
        return make(
            "devotee",
            "The Devotee",
            format!(
                "{} took {}% of your time.",
                top.game.name,
                (top.minutes as f64 / s.minutes as f64 * 100.).round()
            ),
        );
    }
    let done = s.completed.len() + s.finished.len();
    if done >= 3 {
        return make(
            "finisher",
            "The Finisher",
            format!("You saw {done} things through to the end."),
        );
    }
    if s.new_games.len() >= 8 {
        return make(
            "explorer",
            "The Explorer",
            format!("{} games were new to you.", s.new_games.len()),
        );
    }
    let weekend = s.weekdays[5].wrapping_add(s.weekdays[6]) as f64 / s.minutes as f64;
    if s.minutes >= 600 && weekend >= 0.55 {
        return make(
            "weekender",
            "The Weekender",
            format!(
                "{}% of your play landed on Saturdays and Sundays.",
                (weekend * 100.).round()
            ),
        );
    }
    if let Some(st) = s.streak.filter(|st| st.days >= 14) {
        return make(
            "streaker",
            "The Regular",
            format!("You played {} days in a row.", st.days),
        );
    }
    if s.games.len() >= 4 && (top.minutes as f64) < s.minutes as f64 * 0.25 {
        return make(
            "sampler",
            "The Sampler",
            "No single game took more than a quarter of your time.".into(),
        );
    }
    if let Some(p) = s.platforms.first() {
        let name = fmt::platform(&p.platform, false);
        make(
            "loyal",
            &format!("The {name} Loyalist"),
            format!("{name} carried your year."),
        )
    } else {
        make(
            "player",
            "The Player",
            format!("{} games, {} days.", s.games.len(), s.active_days),
        )
    }
}

pub fn big(m: i32) -> (i32, &'static str) {
    match m {
        120..=i32::MAX => (m.wrapping_add(30) / 60, "hours"),
        60..=119 => (1, "hour"),
        1 => (1, "minute"),
        _ => (m, "minutes"),
    }
}

pub fn favourite_weekday(s: &ReplayStats) -> Option<usize> {
    (0..7)
        .max_by_key(|&i| (s.weekdays[i], Reverse(i)))
        .filter(|&i| s.weekdays[i] > 0)
        .map(|i| i + 1)
}

pub fn peak(hours: &[i32; 24]) -> (usize, &'static str) {
    let h = (0..24).rev().max_by_key(|&i| hours[i]).unwrap();
    (
        h,
        match h {
            5..=11 => "in the morning",
            12..=17 => "in the afternoon",
            18..=21 => "in the evening",
            _ => "late at night",
        },
    )
}
