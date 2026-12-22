//! `report/Heatmap.kt`: the Activity heatmap (a year of days by play level), its day cards' data and the hour rows
//! `ReportQueries` turns into "played, time unknown" days.

use std::collections::{BTreeMap, HashMap, HashSet};

use super::html::{self, Push, esc};
use super::jvm_json::{J, Obj};
use super::report_data::{HeatPlay, HeatUnk, ReportData, fmt};
use super::{game_key, platform_icons, web_scripts};
use crate::text::cmp_utf16;
use crate::zone::{Instant, LocalDate, Zone};

pub const WINDOW_DAYS: i64 = 371;
pub const THRESHOLDS: [i32; 3] = [30, 90, 180];

pub fn level(minutes: i32, active: bool) -> i32 {
    if !active {
        0
    } else if minutes >= THRESHOLDS[2] {
        4
    } else if minutes >= THRESHOLDS[1] {
        3
    } else if minutes >= THRESHOLDS[0] {
        2
    } else {
        1
    }
}

/// `daily`: minutes per day, the loaded window's or summed from the days.
pub fn daily(data: &ReportData) -> BTreeMap<LocalDate, i32> {
    if let Some(d) = &data.daily {
        return d.clone();
    }
    let mut out = BTreeMap::new();
    for d in &data.days {
        let Some(date) = fmt::parse_date(&d.date) else { continue };
        *out.entry(date).or_insert(0) += d.minutes;
    }
    out
}

pub const IMPORT_SOURCE: &str = "Sony data report";

pub fn tracked_since(data: &ReportData, daily: &BTreeMap<LocalDate, i32>) -> Option<LocalDate> {
    let a = data.tracked_since.as_deref().and_then(fmt::parse_date);
    let b = daily.keys().next().copied();
    [a, b].into_iter().flatten().min()
}

pub const MAX_LISTED: i32 = 8;

/// `dayGames`: the games of each day, the loaded window's or folded from the days (one row per game and platform).
pub fn day_games(data: &ReportData) -> BTreeMap<LocalDate, Vec<HeatPlay>> {
    if let Some(d) = &data.day_games {
        return d.clone();
    }
    let mut out: BTreeMap<LocalDate, Vec<HeatPlay>> = BTreeMap::new();
    for d in &data.days {
        let Some(date) = fmt::parse_date(&d.date) else { continue };
        let l = out.entry(date).or_default();
        match l
            .iter_mut()
            .find(|p| p.game_id == d.game_id && p.platform == d.platform)
        {
            Some(p) => {
                p.minutes += d.minutes;
                p.known = p.known || d.known;
            }
            None => l.push(HeatPlay {
                game_id: d.game_id,
                minutes: d.minutes,
                known: d.known,
                imported: false,
                platform: d.platform.clone(),
            }),
        }
    }
    out
}

/// `HourRow`: a game's evidence of play in one UTC hour (`YYYY-MM-DDTHH`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HourRow {
    pub game_id: i32,
    pub hour: String,
    pub count: i32,
}

fn local_day(hour: &str, zone: &Zone) -> Option<LocalDate> {
    Instant::parse(&format!("{hour}:00:00Z")).map(|i| i.date(zone))
}

/// `unknownDays`: per local day, each game's achievements unlocked and whether it was last played then. `zone` is
/// `LocalZone.current` in Kotlin.
pub fn unknown_days(ach: &[HourRow], last_played: &[HourRow], zone: &Zone) -> BTreeMap<LocalDate, Vec<HeatUnk>> {
    // A `HashMap<Int, HeatUnk>` per day in Kotlin: for derive's dense ids it lists them in ascending order.
    let mut sums: BTreeMap<LocalDate, BTreeMap<i32, HeatUnk>> = BTreeMap::new();
    for r in ach {
        let Some(day) = local_day(&r.hour, zone) else { continue };
        let e = sums.entry(day).or_default().entry(r.game_id).or_insert(HeatUnk {
            game_id: r.game_id,
            achievements: 0,
            last_played: false,
        });
        e.achievements += r.count;
    }
    for r in last_played {
        let Some(day) = local_day(&r.hour, zone) else { continue };
        sums.entry(day)
            .or_default()
            .entry(r.game_id)
            .and_modify(|e| e.last_played = true)
            .or_insert(HeatUnk {
                game_id: r.game_id,
                achievements: 0,
                last_played: true,
            });
    }
    sums.into_iter().map(|(d, m)| (d, m.into_values().collect())).collect()
}

pub fn day_title(d: LocalDate, kind: char, minutes: i32, games: usize) -> String {
    let what = match kind {
        'n' => "no data (before tracking began)".to_string(),
        '0' => "no play".to_string(),
        'a' => "played, time unknown".to_string(),
        _ if minutes > 0 => fmt::minutes(minutes),
        _ => "played, time unknown".to_string(),
    };
    let head = format!("{}: {what}", fmt::day_label(d));
    if games > 0 && kind != 'n' && kind != '0' {
        format!(
            "{head}, {}",
            if games == 1 {
                "1 game".to_string()
            } else {
                format!("{games} games")
            }
        )
    } else {
        head
    }
}

/// `TipRow`: one line of a day card.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TipRow {
    pub game_id: i32,
    pub platform: String,
    pub minutes: i32,
    pub ach: i32,
    pub last: bool,
}

pub fn tip_rows(play: &[HeatPlay], unk: &[HeatUnk], name: &dyn Fn(i32) -> String) -> Vec<TipRow> {
    let mut known: Vec<&HeatPlay> = play.iter().filter(|p| p.minutes > 0).collect();
    known.sort_by(|a, b| {
        (-a.minutes)
            .cmp(&-b.minutes)
            .then_with(|| cmp_utf16(&name(a.game_id), &name(b.game_id)))
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
    });
    let mut unknown: Vec<&HeatPlay> = play.iter().filter(|p| p.minutes <= 0).collect();
    unknown.sort_by(|a, b| {
        cmp_utf16(&name(a.game_id), &name(b.game_id)).then_with(|| cmp_utf16(&a.platform, &b.platform))
    });
    let mut unk: Vec<&HeatUnk> = unk.iter().collect();
    unk.sort_by(|a, b| {
        (-a.achievements)
            .cmp(&-b.achievements)
            .then_with(|| cmp_utf16(&name(a.game_id), &name(b.game_id)))
    });
    let row = |game_id: i32, platform: &str, minutes: i32, ach: i32, last: bool| TipRow {
        game_id,
        platform: platform.into(),
        minutes,
        ach,
        last,
    };
    known
        .into_iter()
        .map(|p| row(p.game_id, &p.platform, p.minutes, 0, false))
        .chain(unknown.into_iter().map(|p| row(p.game_id, &p.platform, -1, 0, false)))
        .chain(
            unk.into_iter()
                .map(|u| row(u.game_id, "", -1, u.achievements, u.last_played)),
        )
        .collect()
}

/// `tipJson`: the day cards' data, with `<`, `>`, `&` and the line separators escaped for a `<template>`.
pub fn tip_json(games: Vec<J>, chips: Vec<J>, days: Obj) -> String {
    let mut o = Obj::new();
    o.put("g", games)
        .put("p", chips)
        .put("d", days)
        .put("cdn", CDN)
        .put("pre", game_key::PREFIX)
        .put("max", MAX_LISTED);
    o.to_string()
        .replace('<', "\\u003c")
        .replace('>', "\\u003e")
        .replace('&', "\\u0026")
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029")
}

const CDN: &str = "https://cdn2.steamgriddb.com";

fn kind(
    d: LocalDate,
    since: Option<LocalDate>,
    daily: &BTreeMap<LocalDate, i32>,
    imported: &BTreeMap<LocalDate, i32>,
    has_unk: bool,
) -> char {
    let digit = |n: i32| char::from(b'0' + n as u8);
    if daily.contains_key(&d) && since.is_none_or(|s| d >= s) {
        digit(level(daily.get(&d).copied().unwrap_or(0), true))
    } else if imported.get(&d).copied().unwrap_or(0) > 0 && !daily.contains_key(&d) {
        // Imported play only (Sony's data report): shown like tracked play, by the user's choice.
        digit(level(imported.get(&d).copied().unwrap_or(0), true))
    } else if has_unk {
        // No play at all, but evidence of play (achievements, last played).
        'a'
    } else if since.is_none_or(|s| d < s) {
        'n'
    } else {
        digit(level(0, false))
    }
}

const MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

pub fn render(sb: &mut String, data: &ReportData, today: LocalDate, both: &std::collections::BTreeSet<i32>) {
    let daily = daily(data);
    let since = tracked_since(data, &daily);
    let year_ago = today.plus_days(-364);
    let first = year_ago.plus_days(-i64::from(fmt::day_of_week(year_ago) - 1));
    let weeks = ((today.epoch_day() - first.epoch_day()) / 7) as i32 + 1;
    let played = daily.keys().filter(|d| **d >= first && **d <= today).count();
    let imported = data
        .imported_daily
        .iter()
        .filter(|(d, m)| **m > 0 && !daily.contains_key(d) && **d >= first && **d <= today)
        .count();
    let total = played + imported;
    let plays = day_games(data);
    let names: HashMap<i32, &str> = data.games.iter().map(|g| (g.id, g.name.as_str())).collect();
    let name_of = |id: i32| -> String {
        names
            .get(&id)
            .map_or_else(|| "Unknown game".to_string(), |n| n.to_string())
    };
    let day_play = |d: LocalDate| -> Vec<HeatPlay> {
        let Some(l) = plays.get(&d) else { return Vec::new() };
        let own: Vec<HeatPlay> = l.iter().filter(|p| !p.imported).cloned().collect();
        if own.is_empty() { l.clone() } else { own }
    };
    let day_unk = |d: LocalDate| -> Vec<HeatUnk> {
        let ids: HashSet<i32> = day_play(d).iter().map(|p| p.game_id).collect();
        data.unknown_days.get(&d).map_or_else(Vec::new, |l| {
            l.iter().filter(|u| !ids.contains(&u.game_id)).cloned().collect()
        })
    };
    let unk_only = (0..i64::from(weeks) * 7)
        .filter(|i| {
            let d = first.plus_days(*i);
            d <= today && kind(d, since, &daily, &data.imported_daily, !day_unk(d).is_empty()) == 'a'
        })
        .count();
    let summary = format!(
        "{} in the last 12 months{}",
        if total == 1 {
            "1 day played".to_string()
        } else {
            format!("{total} days played")
        },
        if unk_only > 0 {
            format!(", {unk_only} more with time unknown")
        } else {
            String::new()
        }
    );

    sb.a("<div class=\"stat heat\" id=\"heat\" role=\"group\" aria-label=\"Daily play, last 12 months. ")
        .a(&summary)
        .a(".\"><span class=\"muted\">Last 12 months</span>");
    sb.a("<div class=\"hm\" style=\"--w:")
        .a(weeks.to_string())
        .a("\"><div class=\"hm-m\" aria-hidden=\"true\">");
    // A label where a month begins, and at the first column for the month already running; none that would crowd the
    // one before or run off the right.
    let mut labels: Vec<(i32, u8)> = Vec::new();
    for w in 0..weeks {
        let monday = first.plus_days(i64::from(w) * 7);
        let start =
            (0..7)
                .map(|i| monday.plus_days(i))
                .find(|d| d.day == 1)
                .or(if w == 0 { Some(monday) } else { None });
        let Some(start) = start else { continue };
        if w > weeks - 3 || labels.last().is_some_and(|l| w - l.0 < 4) {
            continue;
        }
        if labels.len() == 1 && labels[0].0 == 0 && w < 4 && start.day == 1 {
            // The partial first month gives way to the next.
            labels.clear();
        }
        labels.push((w, start.month));
    }
    for (w, m) in &labels {
        sb.a("<em style=\"grid-column:")
            .a((w + 1).to_string())
            .a("\">")
            .a(MONTHS[usize::from(*m) - 1])
            .a("</em>");
    }
    sb.a("</div><div class=\"hm-y\" data-first=\"")
        .a(first.to_string())
        .a("\" id=\"hm\">");
    let mut game_idx: Vec<i32> = Vec::new();
    let mut chip_idx: Vec<String> = Vec::new();
    let mut chips: Vec<J> = Vec::new();
    let mut tip_days = Obj::new();
    for w in 0..weeks {
        for r in 0..7 {
            let d = first.plus_days(i64::from(w) * 7 + r);
            if d > today {
                sb.a("<i class=\"f\"></i>");
                continue;
            }
            let unk = day_unk(d);
            let k = kind(d, since, &daily, &data.imported_daily, !unk.is_empty());
            let rows = if k == 'n' || k == '0' {
                Vec::new()
            } else {
                tip_rows(&day_play(d), &unk, &name_of)
            };
            if !rows.is_empty() {
                let mut s = String::new();
                for row in &rows {
                    let mut pi = 0;
                    if !row.platform.is_empty() {
                        let pc_both = both.contains(&row.game_id) && (row.platform == "pc" || row.platform == "steam");
                        let label = fmt::platform(&row.platform, pc_both);
                        let key = format!("{}|{label}", row.platform);
                        let idx = match chip_idx.iter().position(|c| *c == key) {
                            Some(i) => i,
                            None => {
                                let wide = i32::from(platform_icons::use_icon(&row.platform).contains(" pw"));
                                chips.push(J::A(vec![html::pcls(&row.platform).into(), label.into(), wide.into()]));
                                chip_idx.push(key);
                                chips.len() - 1
                            }
                        };
                        pi = 1 + idx;
                    }
                    if !s.is_empty() {
                        s.push(';');
                    }
                    let gi = match game_idx.iter().position(|g| *g == row.game_id) {
                        Some(i) => i,
                        None => {
                            game_idx.push(row.game_id);
                            game_idx.len() - 1
                        }
                    };
                    s.a(format!("{gi},{pi},{}", row.minutes));
                    if row.ach > 0 || row.last {
                        s.a(format!(",{},{}", row.ach, i32::from(row.last)));
                    }
                }
                tip_days.put(&(i64::from(w) * 7 + r).to_string(), s);
            }
            let minutes = daily
                .get(&d)
                .or_else(|| data.imported_daily.get(&d))
                .copied()
                .unwrap_or(0);
            let distinct: HashSet<i32> = rows.iter().map(|r| r.game_id).collect();
            let text = esc(&day_title(d, k, minutes, distinct.len()));
            sb.a("<i");
            if !(k == '0' && d != today) {
                let cls = match k {
                    'n' => "n".to_string(),
                    'a' => "a".to_string(),
                    _ => format!("l{k}"),
                };
                sb.a(" class=\"").a(cls).a(if d == today { " tod" } else { "" }).a("\"");
            }
            // A day with no play (or before tracking) carries no title: the script writes the same text.
            if !((k == '0' && d != today) || k == 'n') {
                sb.a(" title=\"").a(&text).a("\"");
            }
            sb.a("></i>");
        }
    }
    let mut game_table: Vec<J> = Vec::new();
    for id in &game_idx {
        let g = data.games.iter().find(|g| g.id == *id);
        let art = data.art.get(id);
        let icon = art.and_then(|a| a.icon.as_ref()).map(|r| r.src.clone());
        let tile = art.and_then(|a| a.tile()).map(|r| r.src.clone());
        let img = icon.clone().or(tile.clone()).unwrap_or_default();
        let img = match img.strip_prefix(CDN) {
            Some(rest) if rest.starts_with('/') => rest.to_string(),
            _ => img,
        };
        let href = g
            .and_then(game_key::game_href)
            .map(|h| h.strip_prefix(game_key::PREFIX).map(str::to_string).unwrap_or(h))
            .unwrap_or_default();
        game_table.push(J::A(vec![
            name_of(*id).into(),
            href.into(),
            img.into(),
            i32::from(icon.is_none() && tile.is_some()).into(),
            html::monogram(&name_of(*id)).into(),
        ]));
    }
    sb.a("</div></div>");
    // The day card (filled and placed by the script) and its data, before the caption so a keyboard user tabs from a
    // day into the card's links.
    sb.a("<div class=\"hm-tip\" id=\"hmt\" role=\"tooltip\" hidden></div>");
    sb.a("<template id=\"hmj\">")
        .a(tip_json(game_table, chips, tip_days))
        .a("</template>");
    sb.a("<div class=\"hm-f\"><span class=\"muted\" id=\"hmd\">")
        .a(&summary)
        .a("</span>");
    sb.a("<span class=\"hm-leg muted\" aria-hidden=\"true\">Less <i></i><i class=\"l1\"></i><i class=\"l2\"></i><i class=\"l3\"></i><i class=\"l4\"></i> More");
    if since.is_some_and(|s| s > first) {
        sb.a(" <i class=\"n\"></i> no data");
    }
    if unk_only > 0 {
        sb.a(" <i class=\"a\"></i> played, time unknown");
    }
    sb.a("</span></div></div>");
}

pub const CSS: &str = r#"
:root{--l0:#e8e5ef;--l1:#d9d0f7;--l2:#b2a0ee;--l3:#8566de;--l4:#5135a4}
@media (prefers-color-scheme:dark){:root{--l0:#26242b;--l1:#2c2358;--l2:#4a3a99;--l3:#7561d6;--l4:#b5a8ff}}
.hero .heat{grid-column:1/-1;gap:8px}
.hm{width:100%}
.hm-m,.hm-y{display:grid;grid-template-columns:repeat(var(--w),minmax(0,1fr));gap:2px}
.hm-m{margin-bottom:3px;height:.9rem}
.hm-m em{font-style:normal;font-size:.7rem;line-height:.9rem;color:var(--muted);white-space:nowrap}
.hm-y{grid-template-rows:repeat(7,auto);grid-auto-flow:column}
.hm-y i,.hm-leg i{display:block;aspect-ratio:1;border-radius:1px;background:var(--l0)}
.hm-y i.l1,.hm-leg i.l1{background:var(--l1)}.hm-y i.l2,.hm-leg i.l2{background:var(--l2)}.hm-y i.l3,.hm-leg i.l3{background:var(--l3)}.hm-y i.l4,.hm-leg i.l4{background:var(--l4)}
.hm-y i.n,.hm-leg i.n{background:transparent;box-shadow:inset 0 0 0 1px var(--border)}
.hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient(135deg,var(--l3) 0 1px,var(--l0) 1px 3px)}
.hm-y i[title]{cursor:pointer}
.hm-y i[role=button]{cursor:pointer}.hm-y i:focus{outline:none}.hm-y i:focus-visible,.hm-y i.sel{outline:2px solid var(--text);outline-offset:1px;position:relative;z-index:1}
.hm-y i.f{visibility:hidden}.hm-y i.tod{outline:1.5px solid var(--accent);outline-offset:0}
.hm-f{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:4px 16px;font-size:.8rem}
.hm-leg{display:inline-flex;align-items:center;gap:3px}.hm-leg i{width:10px;height:10px;border-radius:2px}
@media (min-width:760px){.hm-m,.hm-y{gap:3px}.hm-y i{border-radius:3px}}
.hero .heat{position:relative}
.hm-tip{position:absolute;z-index:30;left:0;top:0;width:320px;max-width:calc(100% - 16px);box-sizing:border-box;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);box-shadow:0 10px 28px rgba(0,0,0,.3);padding:8px 12px;font-size:.85rem;line-height:1.35;pointer-events:none}
.hm-tip.pin{pointer-events:auto}
.hm-th{display:flex;justify-content:space-between;align-items:baseline;gap:12px;font-weight:600;padding-bottom:6px;margin-bottom:2px;border-bottom:1px solid var(--border)}
.hm-th .hm-tot{font-weight:500;color:var(--muted);white-space:nowrap}
.hm-tr{display:grid;grid-template-columns:24px minmax(0,1fr) auto;gap:0 10px;align-items:center;padding:5px 0}
.hm-ic{position:relative;overflow:hidden;width:24px;height:24px;border-radius:6px;background:var(--accent-bg);color:var(--accent);display:flex;align-items:center;justify-content:center;font-size:.62rem;font-weight:600}
.hm-ic b{display:none}.hm-ic.na b{display:inline}
.hm-ic img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;object-position:center top}.hm-ic img.ct{object-fit:contain;object-position:center}
.hm-tn{min-width:0}
.hm-nm{display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-weight:600;color:var(--text);text-decoration:none}@media(hover:hover){a.hm-nm:hover{text-decoration:underline}}
.hm-ch{display:block;margin-top:1px}.hm-ch .chip{font-size:.66rem;line-height:1.45;padding:0 6px}
.hm-tt{text-align:right;white-space:nowrap;display:flex;flex-direction:column;align-items:flex-end}
.hm-tt strong{font-size:.9rem;font-weight:600}.hm-tt small{font-size:.72rem;color:var(--muted)}.hm-un{color:var(--muted)}
.hm-more{color:var(--muted);font-size:.78rem;padding-top:4px}
"#;

pub const JS: &str = web_scripts::HEATMAP;
