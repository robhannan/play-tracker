//! `report/GamePage.kt`: Server-rendered game details from cached report data.

use super::{
    ach_view,
    art_view::{GameArt, SgdbAttention, SgdbMatchInfo},
    favicon, game_header, game_key, goal_view,
    html::{self, Push, esc},
    igdb_view, library_icons, motion, overview, platform_icons, played_platforms,
    rating_prompt::start_of_day,
    report_data::{GameDetail, KeyRef, ReportDay, ReportFact, ReportKey, ReportSession, ReportTotal, fmt, weeks},
    story_view, web_scripts,
};
use crate::{
    ach::dlc,
    art::{ArtRole, ArtStatus, sgdb::sgdb_id},
    derive::games,
    igdb::igdb_id,
    zone::{Instant, LocalDate, Zone},
};
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

const MONTHS: [&str; 12] = [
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

pub fn render(d: &GameDetail, csrf: &str, zone: &Zone) -> String {
    let g = &d.game;
    let today = weeks::today(d.now, zone);
    let mut seen = HashSet::new();
    let mut platforms: Vec<_> = d
        .totals
        .iter()
        .map(|t| &t.platform)
        .chain(d.days.iter().map(|r| &r.platform))
        .chain(d.facts.iter().map(|f| &f.platform))
        .filter(|p| !p.is_empty() && seen.insert(*p))
        .cloned()
        .collect();
    let both = fmt::pc_both(platforms.iter().map(String::as_str));
    let mut per: Vec<_> = d
        .totals
        .iter()
        .map(|t| (t, t.lifetime_minutes.unwrap_or(0) + t.tracked_minutes))
        .collect();
    per.sort_by_key(|(t, m)| (std::cmp::Reverse(*m), &t.platform));
    let main = per
        .first()
        .filter(|(_, m)| *m > 0)
        .map(|(t, _)| &t.platform)
        .or_else(|| {
            let mut counts = HashMap::new();
            for day in &d.days {
                *counts.entry(&day.platform).or_insert(0) += 1;
            }
            d.days
                .iter()
                .rev()
                .max_by_key(|r| counts[&r.platform])
                .map(|r| &r.platform)
        })
        .or_else(|| d.facts.first().map(|f| &f.platform))
        .map_or("", String::as_str);
    let dates = d.days.iter().filter_map(|r| fmt::parse_date(&r.date));
    let first = d
        .totals
        .iter()
        .filter_map(|t| fmt::local_date(t.first_played.as_deref(), zone))
        .chain(dates.clone())
        .min();
    let last = d
        .totals
        .iter()
        .filter_map(|t| fmt::local_date(t.last_played.as_deref(), zone))
        .chain(dates)
        .chain(
            d.facts
                .iter()
                .filter_map(|f| fmt::local_date(f.last_played.as_deref(), zone)),
        )
        .max();
    // Sprite symbols follow first appearance. The header orders platforms by playtime.
    let mut ids = vec![];
    for id in platforms.iter().flat_map(|p| g.editions(p)) {
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    platforms.sort_by_key(|p| {
        (
            std::cmp::Reverse(per.iter().find(|(t, _)| &t.platform == p).map_or(0, |(_, m)| *m)),
            p.clone(),
        )
    });
    let mut sb = String::with_capacity(128 * 1024);
    sb.a("<!DOCTYPE html>\n")
        .a(r#"<html lang="en-GB"><head><meta charset="utf-8">"#)
        .a(r#"<meta name="viewport" content="width=device-width, initial-scale=1">"#)
        .a(r#"<meta name="color-scheme" content="light dark"><meta name="referrer" content="no-referrer">"#)
        .a(favicon::LINK)
        .a(r#"<meta name="csrf" content=""#)
        .a(esc(csrf))
        .a("\"><title>")
        .a(esc(&g.name))
        .a(" - Playd</title><style>")
        .a(&*html::CSS)
        .a(ach_view::CSS)
        .a(&*story_view::CSS)
        .a(goal_view::CSS)
        .a(igdb_view::CSS)
        .a(game_header::PREFERENCE_CSS)
        .a(game_header::CSS)
        .a(CSS)
        .a(&*motion::CSS)
        .a("</style></head><body>")
        .a(platform_icons::sprite())
        .a(library_icons::sprite(&ids))
        .a(&*overview::MARKS)
        .a(&*overview::RELOAD)
        .a("<main>");
    let tracked = d.days.iter().map(|r| r.minutes).sum();
    let lifetime = d.totals.iter().map(|t| t.lifetime_minutes.unwrap_or(0)).sum();
    let least = d.totals.iter().any(|t| t.lifetime_at_least);
    let before = least || d.totals.iter().any(|t| t.lifetime_minutes.is_some());
    let any = before || d.days.iter().any(|d| d.known);
    let unknown = fmt::all_unknown(&d.totals);
    let some = fmt::some_unknown(&d.totals);
    let total = if unknown {
        fmt::UNKNOWN.into()
    } else if some {
        fmt::total_of(lifetime, tracked, least) + " + ?"
    } else if any {
        fmt::total_of(lifetime, tracked, least)
    } else {
        "–".into()
    };
    game_header::render(&mut sb, d, main, &platforms, &total, last);
    if d.planned_only() || d.historical.is_some() {
        if let Some(h) = &d.historical {
            story_view::played_controls(&mut sb, &h.page_key(), d.story.as_ref(), zone);
            sb.a(played_platforms::dialog(None));
        }
        if d.info().is_some_and(|i| i.has_content()) {
            igdb_view::about(&mut sb, d.igdb.as_ref());
        } else {
            sb.a(r#"<section class="about" id="about"><h2>About</h2><p class="muted">Game details are unavailable right now.</p><a href=""#)
        .a(esc(&igdb_id::search_url(&g.name)))
        .a(r#"" target="_blank" rel="noopener noreferrer">Search IGDB</a></section>"#);
        }
        if let Some(key) = d
            .wanted
            .as_ref()
            .map(|w| w.page_key())
            .or_else(|| d.historical.as_ref().map(|h| h.artwork_entry().page_key()))
        {
            let keys = esc(&html::keys_json(&[ReportKey::new(
                &key.source,
                &key.source_game_id,
                "saved",
            )]));
            sb.a(r##"<p class="edit-links"><a href="#art" aria-haspopup="dialog">Change artwork</a>"##);
            // A game marked played by hand is unmarked as from Discover's Played list (game-header.ts).
            if let Some(h) = &d.historical {
                // Asked on the page: the phone app's WebView answers `confirm()` with false without showing it.
                sb.a(format!(
                    r#"<button type="button" class="link" data-unplay="{}">Remove from played</button><span class="unplay-ask" role="group" aria-label="Remove from played" hidden>Remove from played? <button type="button" class="link" data-unplay-yes>Remove</button><button type="button" class="link" data-unplay-no>Cancel</button></span>"#,
                    h.igdb_id
                ));
            }
            sb.a("</p>");
            sheet(&mut sb, "Artwork", |sb| {
                sb.a(r#"<section id="art"><h2>Artwork</h2>"#);
                if let Some(art) = &d.art {
                    artwork_picker(sb, art, &keys, true);
                }
                sgdb_form(sb, d.art.as_ref().and_then(|a| a.match_.as_ref()), &g.name, &keys);
                sb.a("</section>");
            });
        }
        return finish(sb);
    }
    sb.a(r#"<div class="cols overview"><div class="col">"#);
    platforms_section(&mut sb, d, &per, both, zone);
    sb.a(r#"</div><div class="col">"#);
    ach_view::section(&mut sb, d, zone, today);
    goal_view::section(&mut sb, d.goals.as_ref(), game_key::link_key(g).as_ref(), zone);
    if d.goals.as_ref().is_none_or(|s| s.story().is_empty()) {
        story_view::section(&mut sb, d.story.as_ref(), zone);
    }
    story_view::dlc_section(&mut sb, d.story.as_ref(), zone, &dlc::covers_for(d.info()));
    sb.a("</div></div>");
    igdb_view::about(&mut sb, d.igdb.as_ref());
    sb.a(r#"<details class="tracking"><summary>Tracking details</summary><p class="muted">"#);
    if first.is_none() && last.is_none() {
        if let Some(span) = ach_view::span(Some(&d.ach), zone) {
            sb.a("Played ")
                .a(span.years())
                .a(r#" <span title="From the dates of earned achievements">(approx.)</span>"#);
        } else {
            sb.a("Not played since tracking began.");
        }
    } else {
        if let Some(f) = first {
            sb.a("First played ").a(fmt::date_label(f));
        }
        if first.is_some() && last.is_some() {
            sb.a(" · ");
        }
        if let Some(l) = last {
            sb.a("Last played ").a(html::last_played(Some(&l.to_string()), today));
        }
    }
    sb.a(r#"</p><div class="hero stats">"#);
    let mut stat = |label: &str, value: String, sub: String| {
        html::stat(&mut sb, label, &value, &sub, label == "Total", None, None, 0)
    };
    let note = if unknown {
        fmt::unknown_why(&d.totals[0].platform)
    } else if some {
        format!(
            "at least; {} time is unknown",
            d.totals
                .iter()
                .filter(|t| t.unknown())
                .map(|t| g.platform_name(&t.platform, both))
                .collect::<Vec<_>>()
                .join(" and ")
        )
    } else if !any {
        "time not reported".into()
    } else if least {
        "at least; imported figures are lower bounds".into()
    } else {
        String::new()
    };
    stat("Total", total, note);
    stat(
        "Before tracking",
        if unknown {
            fmt::UNKNOWN.into()
        } else if before {
            fmt::lifetime(&d.totals)
        } else {
            "–".into()
        },
        if unknown {
            String::new()
        } else if d.imported_days.is_empty() {
            "undated".into()
        } else {
            format!(
                "{} dated",
                fmt::minutes(d.imported_days.iter().map(|d| d.minutes).sum())
            )
        },
    );
    let since = d.days.iter().map(|r| r.date.as_str()).min().and_then(fmt::parse_date);
    stat(
        "Tracked",
        if unknown && !d.days.is_empty() {
            fmt::UNKNOWN.into()
        } else {
            fmt::minutes(tracked)
        },
        since.map_or_else(
            || "no tracked play yet".into(),
            |s| format!("since {}", fmt::date_label(s)),
        ),
    );
    let days = d.days.iter().map(|r| &r.date).collect::<HashSet<_>>().len();
    stat(
        if days == 1 { "Day played" } else { "Days played" },
        days.to_string(),
        if d.session_count > 0 {
            plural(d.session_count as usize, "session")
        } else {
            String::new()
        },
    );
    stat(
        "Last played",
        last.map_or_else(
            || "–".into(),
            |l| {
                html::upper_first(
                    &html::relative(today.epoch_day() - l.epoch_day()).unwrap_or_else(|| fmt::date_label(l)),
                )
            },
        ),
        last.map(fmt::date_label).unwrap_or_default(),
    );
    sb.a(r#"</div></details><div class="cols"><div class="col">"#);
    let spans = spans(d);
    history(&mut sb, d, &spans, both, today, zone);
    sb.a(r#"</div><div class="col">"#);
    activity(&mut sb, d, today);
    when_you_play(&mut sb, d, &spans, zone);
    facts_section(&mut sb, d, both, zone, today);
    sb.a("</div></div>");
    if !g.keys.is_empty() {
        sb.a(r#"<div class="edit"><button type="button" class="quiet" data-act="hide" data-keys=""#)
        .a(esc(&html::keys_json(&g.keys)))
        .a(r#"">Hide game</button><span class="muted small">Exclude all linked platforms from reports and totals. Restore from Hidden games on the report."#)
        .a(r#"</span><span class="msg" role="status"></span></div>"#);
    }
    attention(&mut sb, d);
    edit_sheets(&mut sb, d, both);
    if !g.keys.is_empty() && platforms.iter().any(|p| platform_icons::ids().contains(&p.as_str())) {
        sb.a(played_platforms::dialog(Some(&played_platforms::tracked_options(
            d, &platforms,
        ))));
    }
    sb.a(r#"<footer class="muted">Days are local ("#)
        .a(esc(zone.id()))
        .a("). A day's minutes come from each platform's own totals, so they are exact only where a session is listed. Game artwork loads from SteamGridDB, IGDB and the platforms' image servers.</footer>");
    finish(sb)
}

fn finish(mut sb: String) -> String {
    sb.a("</main><script>")
        .a(&*html::JS)
        .a(web_scripts::PREFERENCE_CONTROLS)
        .a(web_scripts::GAME_HEADER)
        .a(web_scripts::GOAL_VIEW)
        .a(motion::JS)
        .a("</script></body></html>");
    sb
}

fn plural(n: usize, word: &str) -> String {
    format!("{n} {word}{}", if n == 1 { "" } else { "s" })
}

fn platforms_section(sb: &mut String, d: &GameDetail, per: &[(&ReportTotal, i32)], both: bool, zone: &Zone) {
    sb.a(r#"<section id="platforms"><h2>Playtime by platform</h2>"#);
    if per.is_empty() {
        sb.a(r#"<p class="muted">No totals yet.</p></section>"#);
        return;
    }
    let grand: i32 = per.iter().map(|x| x.1).sum();
    let share = per.len() > 1 && grand > 0 && !per.iter().any(|(t, _)| t.unknown() || t.lifetime_at_least);
    if grand > 0 {
        sb.a(r#"<div class="bar" aria-hidden="true">"#);
        for &(t, m) in per {
            if m > 0 {
                sb.a(format!(
                    r#"<i class="{}" style="flex:{m}"></i>"#,
                    html::pcls(&d.game.platform_colour(&t.platform))
                ));
            }
        }
        for (t, _) in per {
            if t.unknown() {
                sb.a(format!(r#"<i class="unk" style="flex:{}"></i>"#, (grand / 8).max(1)));
            }
        }
        sb.a("</div>");
    }
    sb.a(r#"<div class="cards">"#);
    for &(t, m) in per {
        let days = d
            .days
            .iter()
            .filter(|r| r.platform == t.platform)
            .map(|r| &r.date)
            .collect::<HashSet<_>>()
            .len();
        sb.a(r#"<details class="card pl"><summary>"#);
        html::chip(sb, &t.platform, both, &d.game.editions(&t.platform));
        if t.unknown() {
            sb.a(r#"<span class="total unkt">"#)
                .a(fmt::UNKNOWN)
                .a(r#"</span></summary><p class="muted">"#)
                .a(esc(&fmt::unknown_why(&t.platform)))
                .a("</p>");
            if days > 0 {
                sb.a(r#"<p class="muted small">"#)
                    .a(plural(days, "day"))
                    .a(" marked as played</p>");
            }
            sb.a("</details>");
            continue;
        }
        sb.a(r#"<span class="total">"#)
            .a(esc(&fmt::total_one(t, m)))
            .a("</span>");
        if share {
            let tenths = (1000. * m as f64 / grand as f64).round() / 10.;
            sb.a(format!(r#"<small class="muted">{tenths:.1}%</small>"#));
        }
        sb.a(r#"</summary><p class="muted">"#);
        let mut parts = vec![];
        if let Some(n) = t.lifetime_minutes {
            parts.push(format!(
                "Before tracking {}",
                fmt::minutes_at_least(n, t.lifetime_at_least)
            ));
        } else if t.lifetime_at_least {
            parts.push(format!(
                "Before tracking: {}",
                fmt::LITTLE_WHILE.trim_start_matches("played ")
            ));
        }
        parts.push(format!("Tracked {}", fmt::minutes(t.tracked_minutes)));
        if days > 0 {
            parts.push(plural(days, "day"));
        }
        sb.a(parts.join(" · ")).a("</p>");
        if let Some(f) = fmt::local_date(t.first_played.as_deref(), zone) {
            sb.a(r#"<p class="muted small">First played "#)
                .a(fmt::date_label(f))
                .a("</p>");
        }
        sb.a("</details>");
    }
    sb.a("</div></section>");
}

fn activity(sb: &mut String, d: &GameDetail, today: LocalDate) {
    const WEEKS: usize = 26;
    let start = weeks::monday(today).plus_days(-7 * (WEEKS as i64 - 1));
    let mut mins = [0; WEEKS];
    let mut played = [false; WEEKS];
    for day in &d.days {
        let Some(date) = fmt::parse_date(&day.date) else {
            continue;
        };
        let idx = (date.epoch_day() - start.epoch_day()).div_euclid(7) as usize;
        if idx < WEEKS {
            mins[idx] += day.minutes;
            played[idx] = true;
        }
    }
    let active = played.iter().filter(|&&p| p).count();
    sb.a(format!(
        r#"<section id="activity"><h2>Activity <span class="sub">last {WEEKS} weeks</span>"#
    ));
    if active == 0 {
        sb.a(format!(
            r#"</h2><p class="muted">No tracked play in the last {WEEKS} weeks.</p></section>"#
        ));
        return;
    }
    sb.a(r#"<span class="total">"#)
        .a(fmt::minutes(mins.iter().sum()))
        .a(r#"</span></h2><div class="wk" role="img" aria-label="Minutes played per week, oldest first">"#);
    let max = *mins.iter().max().unwrap();
    let mut previous = 0;
    for (i, &m) in mins.iter().enumerate() {
        let mon = start.plus_days(i as i64 * 7);
        let pct = if !played[i] {
            0
        } else if m == 0 || max == 0 {
            6
        } else {
            (m * 100 / max).max(8)
        };
        let label = fmt::day_label(mon);
        let note = if !played[i] {
            "no play".into()
        } else if m == 0 {
            "played, time unknown".into()
        } else {
            fmt::minutes(m)
        };
        sb.a(format!(
            r#"<span title="Week of {}: {note}"><i{} style="height:{}%"></i><b>"#,
            label.split_once(' ').map_or(label.as_str(), |x| x.1),
            if pct == 0 { r#" class="z""# } else { "" },
            pct.max(2)
        ));
        if mon.month != previous {
            sb.a(&MONTHS[mon.month as usize - 1][..3]);
        }
        previous = mon.month;
        sb.a("</b></span>");
    }
    sb.a(format!(
        r#"</div><p class="muted small">Played in {} of {WEEKS}. Hover or tap a bar for its week.</p></section>"#,
        plural(active, "week")
    ));
}

struct Span<'a> {
    session: &'a ReportSession,
    start: Instant,
    end: Option<Instant>,
}

fn spans(d: &GameDetail) -> Vec<Span<'_>> {
    d.sessions
        .iter()
        .filter_map(|session| {
            let start = html::parse_instant(&session.start)?;
            let end = session
                .end
                .as_deref()
                .and_then(html::parse_instant)
                .filter(|&e| e >= start);
            Some(Span { session, start, end })
        })
        .collect()
}

fn seconds(a: Instant, b: Instant) -> i64 {
    b.second - a.second - i64::from(b.nano < a.nano)
}

fn band(left: f64, width: f64) -> String {
    let rounded = |x: f64| (x * 100.).round() / 100.;
    format!(r#"style="left:{:.2}%;width:{:.2}%""#, rounded(left), rounded(width))
}

fn history(sb: &mut String, d: &GameDetail, spans: &[Span], both: bool, today: LocalDate, zone: &Zone) {
    let mut months: BTreeMap<&str, BTreeMap<&str, Vec<&ReportDay>>> = BTreeMap::new();
    let mut platforms = BTreeSet::new();
    for r in d.days.iter().chain(&d.imported_days) {
        months
            .entry(crate::kt::take_utf16(&r.date, 7))
            .or_default()
            .entry(&r.date)
            .or_default()
            .push(r);
        platforms.insert(&r.platform);
    }
    let days: usize = months.values().map(BTreeMap::len).sum();
    sb.a(r#"<section id="history"><h2>Play history"#);
    if days == 0 {
        sb.a(r#"</h2><p class="muted">No tracked play yet."#);
        if d.totals.iter().filter_map(|r| r.lifetime_minutes).sum::<i32>() > 0 {
            sb.a(" The ")
                .a(fmt::lifetime(&d.totals))
                .a(" in the total was played before tracking began, so it has no dates.");
        }
        sb.a("</p></section>");
        return;
    }
    sb.a(r#" <span class="sub">"#).a(plural(days, "day"));
    if d.session_count > 0 {
        sb.a(" · ").a(plural(d.session_count as usize, "session"));
    }
    sb.a("</span></h2>");
    // A session crossing midnight draws a bar on each touched day, with one label on its start day.
    let mut by_date: HashMap<LocalDate, Vec<_>> = HashMap::new();
    let mut tracks = BTreeSet::new();
    for sp in spans {
        tracks.insert(&sp.session.platform);
        platforms.insert(&sp.session.platform);
        let start = sp.start.date(zone);
        let last = sp.end.unwrap_or(sp.start).date(zone);
        for n in 0..7 {
            let day = start.plus_days(n);
            if day > last {
                break;
            }
            by_date.entry(day).or_default().push(sp);
        }
    }
    if tracks.len() > 1 {
        sb.a(r#"<div class="hlg">"#);
        for p in tracks {
            sb.a(r#"<span class=""#)
                .a(html::pcls(&d.game.platform_colour(p)))
                .a("\"><i></i>")
                .a(esc(&d.game.platform_name(p, both)))
                .a("</span>");
        }
        sb.a("</div>");
    }
    for (n, (ym, days)) in months.into_iter().rev().enumerate() {
        let label = ym
            .split_once('-')
            .and_then(|(y, m)| {
                Some(format!(
                    "{} {}",
                    MONTHS.get(m.parse::<usize>().ok()?.checked_sub(1)?)?,
                    y.parse::<i32>().ok()?
                ))
            })
            .unwrap_or_else(|| esc(ym));
        let minutes = days.values().flatten().map(|r| r.minutes).sum();
        sb.a(format!(r#"<details class="mon"{}><summary><span>{label}</span><span class="sub">{}</span><span class="total">{}</span></summary><ul class="days">"#,if n<2{" open"}else{""},plural(days.len(),"day"),fmt::minutes(minutes)));
        sb.a(r#"<li class="htk" aria-hidden="true"><span></span><div><span>00</span><span>06</span><span>12</span><span>18</span>"#).a(r#"<span>24</span></div><span></span></li>"#);
        for (key, mut rows) in days.into_iter().rev() {
            let date = fmt::parse_date(key);
            rows.sort_by_key(|r| &r.platform);
            sb.a(r#"<li class="hd"><div class="hd-n">"#)
                .a(date.map(fmt::day_label).unwrap_or_else(|| esc(key)));
            if date == Some(today) {
                sb.a(r#" <span class="pill today">today</span>"#);
            }
            sb.a("</div>");
            let mut sessions = date.and_then(|d| by_date.remove(&d)).unwrap_or_default();
            sessions.sort_by_key(|s| s.start);
            if let Some(day) = date.filter(|_| !sessions.is_empty()) {
                // A local day may be 23 or 25 hours.
                let from = start_of_day(day, zone);
                let to = start_of_day(day.plus_days(1), zone);
                let pct = |a, b| seconds(a, b) as f64 * 100. / seconds(from, to) as f64;
                sb.a(r#"<div class="hd-t" role="img" aria-label="Sessions by time of day">"#);
                for sp in &sessions {
                    let a = sp.start.max(from);
                    let b = sp.end.unwrap_or(sp.start).min(to);
                    let left = pct(from, a);
                    let width = pct(a, b).max(0.6).min(100. - left);
                    sb.a(format!(
                        r#"<i class="{}" {} title="{}–{}"></i>"#,
                        html::pcls(&sp.session.platform),
                        band(left, width),
                        fmt::clock(sp.start, zone),
                        sp.end.map(|e| fmt::clock(e, zone)).unwrap_or_default()
                    ));
                }
                sb.a("</div>");
            } else {
                sb.a(r#"<div class="hd-t none">"#)
                    .a(if rows.iter().any(|r| r.basis == "sessions") {
                        "times not listed"
                    } else {
                        "no times reported"
                    })
                    .a("</div>");
            }
            sb.a(r#"<div class="hd-m">"#);
            if rows.iter().any(|r| r.known) {
                sb.a(fmt::minutes(rows.iter().filter(|r| r.known).map(|r| r.minutes).sum()));
            } else {
                sb.a(r#"<span class="muted">–</span>"#);
            }
            sb.a("</div>");
            let mut items = String::new();
            let multi = platforms.len() > 1;
            let chip = |s: &mut String, p: &str| {
                s.a("<span>");
                if multi {
                    html::chip(s, p, both, &d.game.editions(p));
                }
            };
            for sp in sessions {
                if Some(sp.start.date(zone)) != date {
                    continue;
                }
                chip(&mut items, &sp.session.platform);
                items
                    .a(fmt::clock(sp.start, zone))
                    .a("–")
                    .a(sp.end.map(|e| fmt::clock(e, zone)).unwrap_or_else(|| " no end".into()));
                if sp.session.basis != "exact" {
                    items
                        .a(r#" <span class="pill gold">"#)
                        .a(esc(&sp.session.basis))
                        .a("</span>");
                }
                items.a("</span>");
            }
            for r in &rows {
                if r.basis == "sessions" {
                    continue;
                }
                let note = match r.basis.as_str() {
                    "import" => "Sony data report",
                    "delta" => "from total change",
                    _ => "",
                };
                let text = if !r.known {
                    "time unknown".into()
                } else if rows.len() > 1 {
                    fmt::minutes(r.minutes)
                } else {
                    String::new()
                };
                if !multi && text.is_empty() && note.is_empty() {
                    continue;
                }
                chip(&mut items, &r.platform);
                items.a(text);
                if !note.is_empty() {
                    items.a(r#" <span class="muted">"#).a(note).a("</span>");
                }
                items.a("</span>");
            }
            if !items.is_empty() {
                sb.a(r#"<div class="hd-s">"#).a(items).a("</div>");
            }
            sb.a("</li>");
        }
        sb.a("</ul></details>");
    }
    if d.session_count > d.sessions.len() as i32 {
        sb.a(format!(
            r#"<p class="muted small">Session times are listed for the newest {} of {} sessions.</p>"#,
            d.sessions.len(),
            d.session_count
        ));
    }
    sb.a("</section>");
}

fn when_you_play(sb: &mut String, d: &GameDetail, spans: &[Span], zone: &Zone) {
    if spans.is_empty() {
        return;
    }
    let mut hours = [0i64; 24];
    let mut starts = [0; 24];
    let mut bands = String::new();
    for sp in spans {
        let (h, m) = fmt::hour_minute(sp.start, zone);
        starts[h as usize] += 1;
        let a = h * 60 + m;
        let mins = sp.end.map_or(0, |e| seconds(sp.start, e) / 60);
        let b = (a + mins).min(1440);
        bands
            .a("<i ")
            .a(band(a as f64 / 14.4, ((b - a) as f64 / 14.4).max(0.4)))
            .a("></i>");
        let Some(end) = sp.end else { continue };
        let mut t = sp.start;
        for _ in 0..72 {
            if t >= end {
                break;
            }
            let local = t.second + i64::from(zone.offset_seconds(t.second));
            let next = Instant::of_epoch_second(t.second + 3600 - local.rem_euclid(3600)).min(end);
            hours[fmt::hour_minute(t, zone).0 as usize] += seconds(t, next) / 60;
            t = next;
        }
    }
    sb.a(r#"<section id="when"><h2>When you play <span class="sub">"#);
    if d.session_count > spans.len() as i32 {
        sb.a(format!("newest {} sessions", spans.len()));
    } else {
        sb.a(plural(spans.len(), "session"));
    }
    sb.a(r#"</span></h2><div class="wyp" aria-hidden="true">"#)
        .a(bands)
        .a("</div>");
    let top = (0..24).rev().max_by_key(|&h| hours[h]).unwrap();
    let peak = hours[top];
    if peak > 0 {
        sb.a(r#"<div class="wyp-h" role="img" aria-label="Minutes played by hour of day">"#);
        for (h, &m) in hours.iter().enumerate() {
            sb.a(format!(
                r#"<i title="{h:02}:00 {}" style="height:{}%"></i>"#,
                fmt::minutes(m as i32),
                (m * 100 / peak).max(if m > 0 { 4 } else { 0 })
            ));
        }
        sb.a("</div>");
    }
    sb.a(r#"<div class="wyp-l" aria-hidden="true"><span>00</span><span>06</span><span>12</span><span>18</span><span>24</span></div>"#);
    if peak > 0 {
        let (mut lo, mut hi) = (top, top);
        while lo > 0 && hours[lo - 1] * 100 >= peak * 35 {
            lo -= 1;
        }
        while hi < 23 && hours[hi + 1] * 100 >= peak * 35 {
            hi += 1;
        }
        let start = (0..24).rev().max_by_key(|&h| starts[h]).unwrap();
        sb.a(format!(r#"<p class="small wyp-n">Mostly <b>{lo:02}:00–{:02}:00</b>. Sessions most often start between {start:02}:00 and {:02}:00.</p>"#,hi+1,start+1));
    }
    sb.a("</section>");
}

fn single<T: PartialEq>(mut values: impl Iterator<Item = T>) -> Option<T> {
    let first = values.next()?;
    values.all(|v| v == first).then_some(first)
}

fn facts_section(sb: &mut String, d: &GameDetail, both: bool, zone: &Zone, today: LocalDate) {
    sb.a(r#"<section id="platform-facts"><h2>From the platforms</h2><div class="cards">"#);
    let mut shown = false;
    // PSN groups editions by console. Other sources can report multiple platforms per key.
    let mut cards: BTreeMap<(&str, &str), Vec<&ReportFact>> = BTreeMap::new();
    for f in &d.facts {
        cards
            .entry((
                &f.source,
                if f.source == "psn" {
                    &f.platform
                } else {
                    &f.source_game_id
                },
            ))
            .or_default()
            .push(f);
    }
    for k in &d.game.keys {
        if matches!(k.source.as_str(), "mac" | "nintendo" | "android") {
            cards.entry((&k.source, &k.source_game_id)).or_default();
        }
    }
    for ((src, _), facts) in cards {
        let mut rows = String::new();
        let mut platforms: BTreeMap<_, Vec<_>> = BTreeMap::new();
        for &f in &facts {
            platforms.entry(&f.platform).or_default().push(f);
        }
        for (p, editions) in platforms {
            let has = editions.iter().any(|f| f.minutes.is_some());
            let least = editions.iter().any(|f| f.at_least || (has && f.minutes.is_none()));
            rows.a(r#"<li><span class="k">"#);
            html::chip(&mut rows, p, both, &d.game.editions(p));
            rows.a("</span><b>");
            if has {
                rows.a(fmt::minutes_at_least(
                    editions.iter().filter_map(|f| f.minutes).sum(),
                    least,
                ));
                if least {
                    rows.a(r#" <span class="muted">or more</span>"#);
                }
            } else {
                let note = match src {
                    _ if least => fmt::LITTLE_WHILE,
                    "xbox" => "not reported for this title",
                    "android" => "not reported by Google Play Games",
                    _ => "not reported",
                };
                rows.a(r#"<span class="muted">"#).a(note).a("</span>");
            }
            rows.a("</b></li>");
        }
        let mut kv = |k: &str, v: String| {
            rows.a(r#"<li><span class="k">"#)
                .a(esc(k))
                .a("</span><b>")
                .a(v)
                .a("</b></li>");
        };
        if !facts.is_empty()
            && let Some(n) = facts.iter().map(|f| f.play_count).sum::<Option<i32>>()
        {
            kv("Times played (PlayStation's count)", n.to_string());
        }
        if let Some(cat) = single(facts.iter().filter_map(|f| f.category.as_ref())) {
            kv("Category", esc(&cat.replace('_', " ")));
        }
        if let Some(id) = single(facts.iter().filter_map(|f| f.concept_id)) {
            kv("PlayStation concept", id.to_string());
        }
        if let Some(first) = facts
            .iter()
            .filter_map(|f| fmt::local_date(f.first_played.as_deref(), zone))
            .min()
        {
            kv("First played", fmt::date_label(first));
        }
        if let Some(last) = facts
            .iter()
            .filter_map(|f| fmt::local_date(f.last_played.as_deref(), zone))
            .max()
        {
            kv("Last played", html::last_played(Some(&last.to_string()), today));
        }
        if src == "nintendo" {
            let n = d
                .days
                .iter()
                .filter(|r| r.basis == "daily" && matches!(r.platform.as_str(), "switch" | "switch2"))
                .map(|r| &r.date)
                .collect::<HashSet<_>>()
                .len();
            if n > 0 {
                kv("Days with play reported", n.to_string());
            }
        }
        if matches!(src, "mac" | "android") {
            let n = d.sessions.iter().filter(|s| s.platform == src).count();
            if n > 0 {
                kv(
                    if src == "mac" {
                        "Sessions recorded by the Mac agent"
                    } else {
                        "Sessions recorded by the phone"
                    },
                    n.to_string(),
                );
            }
        }
        if rows.is_empty() {
            continue;
        }
        shown = true;
        sb.a(r#"<div class="card"><h3>"#).a(esc(&fmt::source(src)));
        if let Some(at) = facts
            .iter()
            .map(|f| f.observed_at.as_str())
            .max()
            .and_then(html::parse_instant)
        {
            if src.starts_with("import:") {
                sb.a(r#" <span class="sub">(imported "#)
                    .a(fmt::date_label(at.date(zone)))
                    .a(")</span>");
            } else {
                sb.a(r#" <span class="sub">as of "#)
                    .a(fmt::date_time(at, zone))
                    .a("</span>");
            }
        }
        sb.a("</h3>");
        if let Some(t) = single(facts.iter().filter_map(|f| f.title.as_ref())).filter(|t| *t != &d.game.name) {
            sb.a(r#"<p class="muted small">Listed as "#).a(esc(t)).a("</p>");
        }
        sb.a(r#"<ul class="kvs">"#).a(rows).a("</ul></div>");
    }
    sb.a("</div>");
    if !shown {
        sb.a(r#"<p class="muted">Nothing stored from the platforms for this game yet.</p>"#);
    }
    sb.a("</section>");
}

pub fn match_note(m: Option<&SgdbMatchInfo>) -> &'static str {
    let Some(m) = m else { return "no SteamGridDB match yet" };
    match m.how.as_deref() {
        Some("user") if m.status == ArtStatus::Failed => "set by you, but SteamGridDB has no game with this id",
        Some("user") => "set by you",
        how if matches!(m.status, ArtStatus::None | ArtStatus::Failed) => match how {
            Some("ambiguous") => "ambiguous: several SteamGridDB entries have this name",
            Some("failed") => "lookup failed, will retry",
            _ => "no SteamGridDB match",
        },
        Some("exact") => "matched by name",
        Some("near") => "matched by a close name",
        Some("steam") => "matched by Steam id",
        _ => "matched",
    }
}

fn sgdb_form(sb: &mut String, m: Option<&SgdbMatchInfo>, name: &str, keys: &str) {
    sb.a(r#"<p class="small" id="sgnow">SteamGridDB game: "#);
    if let Some(id) = m.and_then(|m| m.sgdb_id) {
        sb.a(format!(
            r#"<a href="{}" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">{id}</a>"#,
            sgdb_id::game_url(id)
        ));
        if let Some(name) = m.and_then(|m| m.name.as_ref()).filter(|n| !n.is_empty()) {
            sb.a(" · ").a(esc(name));
        }
        sb.a(" · ");
    }
    sb.a(match_note(m))
        .a(r#" · <a href=""#)
        .a(esc(&sgdb_id::search_url(name)))
        .a(r#"" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">Search on SteamGridDB</a></p>"#);
    sb.a(r#"<div class="edit sgform"><label for="sgid">SteamGridDB game</label>"#)
        .a(r#"<input id="sgid" type="text" maxlength="200" autocomplete="off" spellcheck="false" placeholder="ID or steamgriddb.com/game/...">"#)
        .a(r#"<button type="button" data-act="sgpin" data-keys=""#)
        .a(keys)
        .a(r#"">Use this</button><span class="msg" role="status"></span></div>"#);
}

fn artwork_picker(sb: &mut String, a: &GameArt, keys: &str, planned: bool) {
    let Some(id) = a.sgdb.as_ref().filter(|s| !s.cleared).and_then(|s| s.id) else {
        return;
    };
    sb.a(format!(r#"<div class="art-picker" data-keys="{keys}" data-id="{id}">"#));
    let mut row = |role: ArtRole, label: &str, src: Option<&str>, action: &str| {
        let current = html::esc_opt(src);
        let hero = a
            .backdrop
            .as_ref()
            .filter(|b| role == ArtRole::Landscape && b.width > b.height)
            .map(|b| b.src.as_str());
        sb.a(format!(
            r#"<div class="edit art-row" data-role="{}" data-current="{current}" data-hero="{}">
                <div class="art-preview">"#,
            role.wire(),
            html::esc_opt(hero)
        ));
        if !current.is_empty() {
            sb.a(format!(r#"<img loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror="this.remove()" src="{current}" alt="Current {label}">"#));
        } else {
            sb.a(r#"<span class="small muted">None</span>"#);
        }
        sb.a(format!(r#"</div><div><h3>{label}</h3><button type="button" class="quiet" data-act="art-options" aria-expanded="false">Choose {action}</button>"#));
        if a.custom_roles.contains(&role) {
            sb.a(format!(r#" <button type="button" class="quiet" data-act="art-select" aria-label="Use automatic {action}">Use automatic</button>"#));
        }
        sb.a(r#"</div><div class="art-results" hidden><div class="art-options"></div></div><span class="msg" role="status"></span></div>"#);
    };
    if !planned {
        row(
            ArtRole::Landscape,
            "Continue Playing thumbnail",
            a.wide_images().first().map(String::as_str),
            "thumbnail",
        );
    }
    row(
        ArtRole::Poster,
        "Poster",
        a.poster.as_ref().map(|r| r.src.as_str()),
        "poster",
    );
    row(
        ArtRole::Backdrop,
        "Backdrop",
        a.backdrop.as_ref().map(|r| r.src.as_str()),
        "backdrop",
    );
    row(ArtRole::Logo, "Logo", a.logo.as_ref().map(|r| r.src.as_str()), "logo");
    if !planned {
        row(
            ArtRole::Icon,
            "Calendar icon",
            a.icon.as_ref().map(|r| r.src.as_str()),
            "icon",
        );
    }
    sb.a("</div>");
}

fn art_section(sb: &mut String, d: &GameDetail) {
    let default = GameArt::default();
    let a = d.art.as_ref().unwrap_or(&default);
    let keys = esc(&html::keys_json(&d.game.keys));
    let use_grid = a.sgdb.as_ref().is_some_and(|s| !s.cleared && s.id.is_some());
    let cleared = a.sgdb.as_ref().is_some_and(|s| s.cleared);
    let label = match a.poster.as_ref() {
        Some(p) if p.src.starts_with("https://images.igdb.com/") => "Cover from IGDB.",
        Some(p) if p.src.starts_with(super::art_view::ICON_PATH) => "App icon from your Android phone.",
        None if d.game.keys.iter().any(|k| k.source == "android") => "No cover available.",
        _ if use_grid => "Art: SteamGridDB",
        _ if cleared => "Art: the platforms' images (you chose these)",
        _ => "Art: the platforms' images (no SteamGridDB art)",
    };
    sb.a(r#"<section id="art"><h2>Artwork</h2><p class="small">"#)
        .a(label)
        .a("</p>");
    if use_grid || cleared {
        let (act, source) = if use_grid {
            ("artplat", "platform")
        } else {
            ("artsgdb", "SteamGridDB")
        };
        sb.a(format!(r#"<div class="edit"><button type="button" class="quiet" data-act="{act}" data-keys="{keys}">Use {source} art</button><span class="msg" role="status"></span></div>"#));
    }
    if use_grid {
        sb.a(r#"<p class="muted small">Wrong game? Use the platforms' own images for this game, or set the SteamGridDB game below.</p>"#);
        artwork_picker(sb, a, &keys, false);
    }
    sgdb_form(sb, a.match_.as_ref(), &d.game.name, &keys);
    sb.a("</section>");
}

/// One edit dialog, opened from the header's More menu (or any `#id` link to a section inside it) by `game-header.ts`.
fn sheet(sb: &mut String, label: &str, body: impl FnOnce(&mut String)) {
    sb.a(format!(
        r#"<dialog class="sheet" aria-label="{label}"><div class="sheet-bar"><h2>{label}</h2><button type="button" class="sheet-close" aria-label="Close"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M6 18L18 6"/></svg></button></div>"#
    ));
    body(sb);
    sb.a("</dialog>");
}

/// Artwork or game details that need a pick: a line that opens the dialog to make it (the badge on the poster says the same).
fn attention(sb: &mut String, d: &GameDetail) {
    let Some(a) = d.art.as_ref().and_then(|a| a.attention) else {
        return;
    };
    let (text, links): (&str, &[(&str, &str)]) = match a {
        SgdbAttention::Ambiguous => (
            "SteamGridDB has more than one match for this game.",
            &[("art", "Choose artwork")],
        ),
        SgdbAttention::FailedPin => (
            "SteamGridDB doesn't know the ID set for this game.",
            &[("art", "Change artwork")],
        ),
        SgdbAttention::IgdbAmbiguous => (
            "IGDB has more than one match for this game.",
            &[("igdb", "Choose game details")],
        ),
        SgdbAttention::IgdbFailedPin => (
            "IGDB doesn't know the ID set for this game.",
            &[("igdb", "Manage game details")],
        ),
        SgdbAttention::Both => (
            "SteamGridDB and IGDB both have more than one match, or an unknown ID.",
            &[("art", "Choose artwork"), ("igdb", "Choose game details")],
        ),
    };
    sb.a(r#"<p class="edit-links attn">"#).a(text);
    for (id, label) in links {
        sb.a(format!(r##" <a href="#{id}" aria-haspopup="dialog">{label}</a>"##));
    }
    sb.a("</p>");
}

/// The header's More menu edits in dialogs: story and DLC, 100%, goals, game details, artwork and linked platforms.
fn edit_sheets(sb: &mut String, d: &GameDetail, both: bool) {
    let g = &d.game;
    if !g.keys.is_empty() {
        sheet(sb, "Story completion", |sb| {
            story_view::controls(sb, g, d.story.as_ref(), &dlc::names_for(d.info()))
        });
        sheet(sb, "100% completion", |sb| story_view::perfect_controls(sb, g));
        sheet(sb, "Goals", |sb| goal_view::controls(sb, g, d.goals.as_ref()));
    }
    sheet(sb, "Game details", |sb| {
        igdb_view::match_box(sb, d.igdb.as_ref(), &g.name, &g.keys)
    });
    sheet(sb, "Artwork", |sb| art_section(sb, d));
    sheet(sb, "Linked platforms", |sb| keys_section(sb, d, both));
    if let Some(k) = g.keys.first() {
        sheet(sb, "Merge with another game", |sb| {
            merge_section(sb, &g.name, &k.key_ref())
        });
    }
}

/// Merge this game with another tracked game or one added by hand, found by a live search. The list loads once when the
/// dialog opens (report.ts, `POST /v1/merge-options`), so the page doesn't carry the whole library, and typing filters it.
fn merge_section(sb: &mut String, name: &str, key: &KeyRef) {
    sb.a(format!(
        r#"<section id="merge" data-key="{}"><input type="search" id="merge-q" placeholder="Loading games…" aria-label="Search for a game to merge with {}" aria-controls="merge-hits" autocomplete="off" enterkeyhint="search" disabled><ul id="merge-hits"></ul><p class="msg" role="status"></p><div class="edit"><button type="button" data-act="merge" disabled>Merge</button></div>"#,
        esc(&html::key_str(key)),
        esc(name)
    ));
    sb.a(r#"<p class="muted small">Merging joins the two games and everything tracked for them. Undo it with "Reset" in Linked platforms. A game added by hand is folded into this one: its platforms join this game's, and its rating, favourite and Completed carry over when this game has none.</p></section>"#);
}

fn keys_section(sb: &mut String, d: &GameDetail, both: bool) {
    let g = &d.game;
    let by = |how: &str| g.keys.iter().filter(|k| k.how == how).cloned().collect::<Vec<_>>();
    let name = by("name");
    let user = by("user");
    let mut how = vec![];
    if !name.is_empty() {
        how.push(r#"<span class="pill name">merged by name</span>"#);
    }
    if !user.is_empty() {
        how.push(r#"<span class="pill">edited by you</span>"#);
    }
    sb.a(format!(
        r#"<section id="keys"><h2>Linked platforms <span class="sub">{}</span></h2>"#,
        g.keys.len()
    ));
    if !how.is_empty() {
        sb.a("<p>").a(how.join(" ")).a("</p>");
    }
    sb.a(r#"<ul class="kl">"#);
    let mut keys: Vec<_> = g.keys.iter().collect();
    keys.sort_by_key(|k| (&k.source, &k.source_game_id));
    // A primary-name choice requires distinct titles from the latest titled totals.
    let mut titles = HashMap::new();
    let mut platforms: HashMap<_, BTreeSet<_>> = HashMap::new();
    for f in &d.facts {
        let key = (&f.source, &f.source_game_id);
        platforms.entry(key).or_default().insert(&f.platform);
        if let Some(t) = f.title.as_deref().filter(|t| !crate::text::kt_is_blank(t))
            && titles.get(&key).is_none_or(|(at, _)| *at < &f.observed_at)
        {
            titles.insert(key, (&f.observed_at, games::generic_title(crate::text::kt_trim(t))));
        }
    }
    let can_swap = keys.len() > 1
        && keys
            .iter()
            .filter_map(|k| titles.get(&(&k.source, &k.source_game_id)).map(|x| &x.1))
            .collect::<HashSet<_>>()
            .len()
            > 1;
    for k in keys {
        let key = (&k.source, &k.source_game_id);
        let title = titles.get(&key).map(|x| &x.1).filter(|_| can_swap);
        sb.a("<li><div><strong>")
            .a(esc(&fmt::source(&k.source)))
            .a("</strong> <code>")
            .a(esc(&k.source_game_id))
            .a("</code>");
        if let Some(t) = title {
            sb.a(r#" <span class="muted">"#).a(esc(t)).a("</span>");
        }
        sb.a(r#"</div><div class="rm">"#);
        for p in platforms.get(&key).into_iter().flatten() {
            html::chip(sb, p, both, &g.editions(p));
            sb.a(" ");
        }
        sb.a(r#"<span class="pill"#)
            .a(if k.how == "name" { " name" } else { "" })
            .a("\">")
            .a(esc(&k.how))
            .a("</span>");
        if let Some(t) = title {
            if t == &g.name {
                sb.a(r#" <span class="pill">primary</span>"#);
            } else {
                sb.a(format!(r#" <button type="button" class="quiet" data-act="primary" data-k="{}" aria-label="Make {} the primary name">Make primary</button>"#,esc(&html::key_str(&k.key_ref())),esc(t)));
            }
        }
        sb.a("</div></li>");
    }
    sb.a("</ul>");
    if can_swap {
        sb.a(r#"<p class="muted small">The primary key gives this merged game its name; choose another key to switch it.</p>"#).a(r#"<span class="msg" role="status"></span>"#);
    }
    if !how.is_empty() {
        sb.a(r#"<div class="edit">"#);
        html::edit_buttons(sb, &name, &user);
        sb.a(r#"</div><p class="muted small">Split detaches the name-merged keys into a game of their own; Reset gives the automatic rules back."#).a(r#"</p>"#);
    } else {
        sb.a(r#"<p class="muted small">Each key is one game on one platform's store. This game is not merged by name and has not been edited. To join it with another game, use Merge with another game in the ••• menu."#)
        .a(r#"</p>"#);
    }
    sb.a("</section>");
}

pub const CSS: &str = r##"
#merge-q{width:100%;margin:4px 0}
#merge-hits{list-style:none;margin:6px 0;padding:0;max-height:min(50vh,360px);overflow-y:auto}
#merge-hits button{display:flex;width:100%;align-items:center;gap:12px;text-align:left;background:transparent;color:var(--text);border:0;border-radius:var(--r);padding:6px 8px;min-height:var(--control);font-weight:500}
#merge-hits .tile{width:42px;height:62px;border-radius:7px}
#merge-hits .mh-name{display:flex;flex-direction:column;gap:2px;min-width:0;overflow-wrap:anywhere}
#merge-hits button:hover{background:var(--surface)}
#merge-hits button[aria-pressed=true]{background:var(--btn);color:var(--btnfg)}
#merge-hits button[aria-pressed=true] small{color:inherit}
.art-picker{margin:16px 0}
.art-picker .art-row{display:grid;grid-template-columns:clamp(80px,22vw,136px) minmax(0,1fr);gap:8px 14px;align-items:center;padding:12px 0;border-top:1px solid var(--border)}
.art-row h3{font-size:1rem;margin:0 0 6px}.art-row .msg,.art-results{grid-column:1/-1}.art-row .msg:empty{display:none}
.art-preview{height:76px;display:grid;place-items:center}.art-preview img,.art-options img{display:block;width:100%;height:100%;object-fit:contain;border-radius:8px}
.art-preview img{max-height:76px}.art-row[data-role=poster] .art-preview,.art-row[data-role=poster] .art-preview img{height:104px;max-height:104px}
.art-options{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(var(--card,155px),100%),1fr));gap:10px}
.art-options button{padding:4px;border-radius:12px;min-width:0}
.art-options img{height:auto;aspect-ratio:var(--ratio,920/430);margin-bottom:5px}
.art-row[data-role=poster]{--ratio:2/3;--card:108px}.art-row[data-role=icon]{--ratio:1;--card:88px}
.art-row[data-role=logo] img{background:#24232c}.art-row[data-role=backdrop]{--ratio:3/1;--card:220px}
main>section,.col>section,.sheet section{border:none;border-radius:var(--panel);box-shadow:none;padding:clamp(16px,3vw,24px)}
main h2{font-size:clamp(1.2rem,2.5vw,1.4rem);font-weight:700;letter-spacing:-.4px;align-items:center}
main h2 .sub{letter-spacing:0}
.stctl .stbtns>label{flex-basis:100%;margin-top:6px}
.stctl label span{color:var(--muted);font-weight:400}
.tracking{margin:18px 0;border-block:1px solid var(--border)}
.tracking>summary{font-size:1rem;padding-block:16px}
.tracking>summary:after{top:22px}
.edit-links{margin:18px 0;display:flex;flex-wrap:wrap;gap:6px 14px;align-items:center}
.edit-links.attn{color:var(--muted);font-size:.92rem}
.edit-links button.link{background:none;border:0;padding:0;min-height:44px;font:inherit;color:var(--accent);text-decoration:underline;cursor:pointer}
.unplay-ask{display:inline-flex;gap:14px;align-items:center}.unplay-ask[hidden]{display:none}
.sheet{padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(94%,760px);max-width:760px;max-height:90vh;max-height:90dvh;overflow:auto;overscroll-behavior:contain;box-shadow:0 20px 64px #0006}
.sheet::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
.sheet-bar{position:sticky;top:0;z-index:3;display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 12px 12px clamp(16px,3vw,24px);background:var(--surface);border-bottom:1px solid var(--border)}
.sheet-bar h2{margin:0;font-size:1.2rem}
.sheet-bar+section>h2:first-child{display:none}
.sheet-close{flex:none;width:40px;height:40px;display:grid;place-items:center;padding:0;border-radius:50%;background:var(--raised);border:1px solid var(--border);color:var(--text)}
.sheet-close svg{width:18px;height:18px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round}
.sheet section{background:none;margin:0}
@media(max-width:540px){.sheet{width:100%;max-width:100%;height:100dvh;max-height:100dvh;border:0;border-radius:0}}
#platform-facts .card{border:0;padding:14px}
#platform-facts .cards:empty{display:none}
.overview .card{background:none;padding:8px 0;border:0}
.overview .cards{gap:0}
.overview .card p{font-size:.82rem}
.overview .bar{height:8px;margin-bottom:12px}
.overview .pl small{min-width:48px;text-align:right}
@media(min-width:701px){
 .cols.overview{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px}
 .overview section:first-child{margin-top:0}
 .overview>.col:first-child:has(+ .col:empty){grid-column:1/-1}
}
.stats{grid-template-columns:repeat(5,1fr)}
.wk{display:flex;gap:3px;align-items:flex-end;height:96px;margin:4px 0 22px}
.wk span{flex:1;min-width:0;height:100%;display:flex;flex-direction:column;justify-content:flex-end;align-items:center;position:relative}
.wk i{display:block;width:100%;background:var(--accent);border-radius:3px 3px 1px 1px;min-height:2px}
.wk i.z{background:var(--border)}
.wk b{position:absolute;bottom:-18px;left:0;font-size:.73rem;font-weight:500;color:var(--muted);white-space:nowrap}
details.mon{border-top:1px solid var(--border)}
details.mon:first-of-type{border-top:0}
details.mon summary{display:flex;gap:8px;align-items:baseline;padding:10px 0;font-weight:600;color:var(--text);font-size:.95rem;list-style:none}
details.mon summary::-webkit-details-marker{display:none}
details.mon summary:after{align-self:center}
details.mon summary .total{min-width:64px;text-align:right}
ul.days{list-style:none;margin:0;padding:0 0 8px}
.hd,.htk{display:grid;grid-template-columns:118px minmax(0,1fr) 64px;column-gap:12px}
.htk{font-size:.64rem;color:var(--muted);font-variant-numeric:tabular-nums;padding:0 0 2px}
.htk div,.wyp-l{display:flex;justify-content:space-between}
.hd{align-items:center;padding:7px 0;border-top:1px solid color-mix(in srgb,var(--border) 60%,transparent)}
.htk+.hd{border-top:0}
.hd-n{font-weight:600;font-size:.9rem;display:flex;flex-wrap:wrap;gap:4px 6px;align-items:center}
.hd-t{position:relative;height:12px;border-radius:3px;overflow:hidden;background:linear-gradient(to right,transparent calc(25% - 1px),var(--border) calc(25% - 1px) 25%,transparent 25% calc(50% - 1px),var(--border) calc(50% - 1px) 50%,transparent 50% calc(75% - 1px),var(--border) calc(75% - 1px) 75%,transparent 75%),color-mix(in srgb,var(--border) 40%,transparent)}
.hd-t i{position:absolute;top:0;bottom:0;border-radius:2px;background:var(--pf,var(--accent))}
.hd-t.none{background:none;height:auto;font-size:.75rem;color:var(--muted);font-style:italic}
.hd-m{text-align:right;white-space:nowrap;font-variant-numeric:tabular-nums;font-weight:600;font-size:.9rem}
.hd-s{grid-column:2/-1;display:flex;flex-wrap:wrap;gap:2px 14px;font-size:.8rem;color:var(--muted);font-variant-numeric:tabular-nums;margin-top:3px}
.hd-s>span{display:inline-flex;flex-wrap:wrap;gap:2px 6px;align-items:center}
.hd-s .chip{font-size:.66rem;padding:0 6px}
.hlg{display:flex;flex-wrap:wrap;gap:4px 12px;font-size:.78rem;color:var(--muted);margin:-4px 0 4px}
.hlg span{display:inline-flex;gap:5px;align-items:center}.hlg i{width:10px;height:6px;border-radius:2px;background:var(--pf)}
.wyp{position:relative;height:34px;border-radius:6px;overflow:hidden;background:color-mix(in srgb,var(--border) 45%,transparent)}
.wyp i{position:absolute;top:0;bottom:0;background:var(--accent);opacity:.28;border-radius:2px}
.wyp-h{display:flex;align-items:flex-end;gap:1px;height:28px;margin-top:10px}
.wyp-h i{flex:1;background:var(--accent);opacity:.55;border-radius:2px 2px 0 0}
.wyp-l{font-size:.64rem;color:var(--muted);margin-top:4px;font-variant-numeric:tabular-nums}
.wyp-n{margin:10px 0 0}
.pl summary{display:flex;align-items:center;gap:8px;font-size:.92rem;color:var(--text);list-style:none}
.pl summary::-webkit-details-marker{display:none}

.pl .chip{color:inherit;background:none;font-size:.88rem;padding:0;white-space:normal}
.pl .ci{color:var(--pf);margin:0 8px 0 0}
.pl .total{margin-left:auto}
.card.pl p{margin:2px 0 0}
.kvs,.kl{list-style:none;margin:0;padding:0}
.kvs li{display:flex;gap:12px;align-items:center;justify-content:space-between;padding:5px 0;border-top:1px solid var(--border);font-size:.88rem}
.kvs li:first-child{border-top:0}.kvs .k{color:var(--muted)}.kvs b{font-weight:600;text-align:right;font-variant-numeric:tabular-nums}
.kl li{padding:8px 0;border-top:1px solid var(--border)}.kl li:first-child{border-top:0}
.kl .rm{margin-top:4px}
@media (max-width:900px){.stats{grid-template-columns:repeat(3,1fr)}}
@media (max-width:640px){
 .stats{grid-template-columns:1fr 1fr}.stats .stat:last-child{grid-column:1/-1}
 .wk{gap:2px}.wk span:last-child b{left:auto;right:0}
 .hd-s{grid-column:1/-1;margin-top:6px}
 .hd,.htk{grid-template-columns:84px minmax(0,1fr) 68px;column-gap:8px}
}
"##;
