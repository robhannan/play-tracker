//! `report/PlatformCharts.kt`: the Games tracked tile's platform bar and the week's day bars.

use std::collections::{HashMap, HashSet};

use super::game_filter;
use super::html::{self, Push, esc};
use super::report_data::{ReportData, ReportDay, fmt};
use super::{brand, web_scripts};
use crate::text::cmp_utf16;
use crate::zone::LocalDate;

fn order<'a>(present: impl IntoIterator<Item = &'a String>) -> Vec<String> {
    let present: Vec<&String> = present.into_iter().collect();
    let mut out: Vec<String> = game_filter::ORDER
        .iter()
        .filter(|p| present.iter().any(|x| x == *p))
        .map(|p| p.to_string())
        .collect();
    let mut rest: Vec<String> = Vec::new();
    for p in present {
        if !game_filter::ORDER.contains(&p.as_str()) && !rest.contains(p) {
            rest.push(p.clone());
        }
    }
    rest.sort_by(|a, b| cmp_utf16(a, b));
    out.extend(rest);
    out
}

fn games(n: i32) -> String {
    if n == 1 { "1 game".into() } else { format!("{n} games") }
}

/// `gamesPerPlatform`: how many games each platform has time or days on.
pub fn games_per_platform(data: &ReportData) -> HashMap<String, i32> {
    let mut pairs: HashSet<(i32, &str)> = HashSet::new();
    for t in &data.totals {
        pairs.insert((t.game_id, &t.platform));
    }
    for d in &data.days {
        pairs.insert((d.game_id, &d.platform));
    }
    let mut m: HashMap<String, i32> = HashMap::new();
    for (_, p) in pairs {
        *m.entry(p.to_string()).or_insert(0) += 1;
    }
    m
}

pub fn games_tile(sb: &mut String, data: &ReportData) {
    let per = games_per_platform(data);
    sb.a(format!(
        r##"<div class="stat plat"><a href="#games"><span class="muted">{}Games tracked</span><strong>{}</strong></a>"##,
        brand::PLAYD_GAMES,
        data.games.len()
    ));
    if !per.is_empty() {
        let both = fmt::pc_both(per.keys().map(String::as_str));
        let ps = order(per.keys());
        let note = format!(
            "Games per platform. A game on two platforms counts once for each, so the segments can add up to more than {}.",
            data.games.len()
        );
        sb.a("<div class=\"bar ptb\" role=\"group\" title=\"")
            .a(esc(&note))
            .a("\" aria-label=\"")
            .a(esc(&note))
            .a("\">");
        for (i, p) in ps.iter().enumerate() {
            let t = format!("{}: {}", fmt::platform(p, both), games(per[p]));
            sb.a("<i class=\"")
                .a(html::pcls(p))
                .a("\" style=\"flex:")
                .a(per[p].to_string())
                .a("\" role=\"img\" tabindex=\"0\" data-pt=\"")
                .a(i.to_string());
            sb.a("\" aria-label=\"").a(esc(&t)).a("\"></i>");
        }
        sb.a("</div>");
        for p in &ps {
            sb.a("<template class=\"ptt\">");
            html::chip(sb, p, both, &[]);
            sb.a(" <span>").a(esc(&games(per[p]))).a("</span></template>");
        }
    }
    sb.a("</div>");
}

/// `dayText`: a day bar's accessible text.
pub fn day_text(d: LocalDate, by_plat: &HashMap<String, i32>, unknown: &HashSet<String>, both: bool) -> String {
    let label = fmt::day_label(d);
    let ps = order(by_plat.keys());
    if ps.is_empty() {
        return if unknown.is_empty() {
            format!("{label}: no play")
        } else {
            format!("{label}: time unknown")
        };
    }
    let sum: i32 = by_plat.values().sum();
    let list = ps
        .iter()
        .map(|p| format!("{} {}", fmt::platform(p, both), fmt::minutes(by_plat[p])))
        .collect::<Vec<_>>()
        .join(", ");
    let unk = if unknown.is_empty() {
        String::new()
    } else {
        format!(
            "; time unknown on {}",
            order(unknown.iter())
                .iter()
                .map(|p| fmt::platform(p, both))
                .collect::<Vec<_>>()
                .join(", ")
        )
    };
    format!("{label}: {} — {list}{unk}", fmt::minutes(sum))
}

pub fn day_bars(
    sb: &mut String,
    monday: LocalDate,
    today: LocalDate,
    by_date: &HashMap<String, Vec<&ReportDay>>,
    both: bool,
) {
    struct Day {
        date: LocalDate,
        by_plat: HashMap<String, i32>,
        unknown: HashSet<String>,
    }
    let days: Vec<Day> = (0..7)
        .map(|i| {
            let d = monday.plus_days(i);
            let rows: &[&ReportDay] = by_date.get(&d.to_string()).map_or(&[], Vec::as_slice);
            let mut m: HashMap<String, i32> = HashMap::new();
            for r in rows {
                if r.minutes > 0 {
                    *m.entry(r.platform.clone()).or_insert(0) += r.minutes;
                }
            }
            let unknown = rows
                .iter()
                .filter(|r| !r.known && r.minutes <= 0)
                .map(|r| r.platform.clone())
                .collect();
            Day {
                date: d,
                by_plat: m,
                unknown,
            }
        })
        .collect();
    let max = days.iter().map(|d| d.by_plat.values().sum::<i32>()).max().unwrap_or(0);
    if max <= 0 {
        return;
    }
    sb.a("<div class=\"spark\" role=\"group\" aria-label=\"Minutes per day by platform, Monday to Sunday\">");
    let letters = ['M', 'T', 'W', 'T', 'F', 'S', 'S'];
    for (i, day) in days.iter().enumerate() {
        let total: i32 = day.by_plat.values().sum();
        let text = day_text(day.date, &day.by_plat, &day.unknown, both);
        let unk_only = total == 0 && !day.unknown.is_empty();
        let pct = if total == 0 {
            if unk_only { 12 } else { 3 }
        } else {
            8.max(total * 100 / max)
        };
        if day.date > today {
            sb.a("<div class=\"sc\" aria-hidden=\"true\">");
        } else {
            sb.a("<div class=\"sc\" tabindex=\"0\" role=\"img\" title=\"")
                .a(esc(&text))
                .a("\" aria-label=\"")
                .a(esc(&text))
                .a("\">");
        }
        let state = if total == 0 {
            if unk_only { " unk" } else { " idle" }
        } else {
            ""
        };
        sb.a("<div class=\"sb")
            .a(if day.date == today { " now" } else { "" })
            .a(state);
        sb.a("\" style=\"height:").a(pct.to_string()).a("%\">");
        for p in order(day.by_plat.keys()) {
            sb.a("<i class=\"")
                .a(html::pcls(&p))
                .a("\" style=\"flex:")
                .a(day.by_plat[&p].to_string())
                .a("\"></i>");
        }
        sb.a("</div><b>").a(letters[i].to_string()).a("</b></div>");
    }
    sb.a("</div>");
}

pub const CSS: &str = r#"
.stat.plat .bar{height:8px;margin:8px 0 6px}
.bar.ptb{overflow:visible}.bar.ptb i{cursor:pointer;outline:none}.bar.ptb i:first-child{border-radius:3px 0 0 3px}.bar.ptb i:last-child{border-radius:0 3px 3px 0}.bar.ptb i:only-child{border-radius:3px}
.bar.ptb i.sel{box-shadow:0 0 0 2px var(--raised),0 0 0 3px var(--text)}
.ptip{position:absolute;z-index:40;top:0;left:0;white-space:nowrap;background:var(--raised);border:1px solid var(--border);border-radius:999px;box-shadow:0 6px 18px rgba(0,0,0,.25);padding:3px 10px 3px 4px;font-size:.8rem;display:flex;align-items:center;gap:6px;pointer-events:none}
.spark{position:relative;display:flex;gap:6px;align-items:flex-end;height:64px;margin:0 0 14px;padding:0 0 0 12px}
.sc{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:flex-end;height:100%;gap:3px;cursor:default}
.sc:focus{outline:none}.sc:focus b{color:var(--text)}
.sc:focus::after{content:attr(aria-label);position:absolute;left:12px;bottom:calc(100% + 4px);z-index:2;max-width:calc(100% - 12px);padding:3px 8px;border-radius:8px;border:1px solid var(--border);background:var(--raised);color:var(--text);font-size:.75rem;line-height:1.35;box-shadow:var(--shadow)}
.sb{display:flex;flex-direction:column-reverse;width:100%;max-width:34px;border-radius:4px 4px 2px 2px;overflow:hidden;min-height:2px;gap:1px;background:var(--border)}
.sb.idle{background:var(--border)}
.sb i{display:block;min-height:2px;background:var(--pf,#586069)}
.sb.unk{background:repeating-linear-gradient(135deg,var(--muted) 0 2px,transparent 2px 5px);opacity:.7}
.sb.now{outline:2px solid var(--accent);outline-offset:1px}
.sc b{font-size:.68rem;font-weight:500;color:var(--muted)}
"#;

pub const JS: &str = web_scripts::PLATFORM_CHARTS;
