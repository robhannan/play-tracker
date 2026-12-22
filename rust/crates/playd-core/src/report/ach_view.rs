//! `report/AchView.kt`: Trophy sets, progress marks, achievement cards and the full list.

use super::html::{Push, esc};
use super::overview;
use super::report_data::fmt;
use super::want_to_play::java_text;
use super::{
    ach_filter, ach_icon, favicon, game_key, html, motion,
    report_data::{GameDetail, weeks},
    web_scripts,
};
use crate::ach::items::AchItem;
use crate::ach::row::AchRow;
use crate::json::OrgJson;
use crate::text::kt_is_blank;
use crate::zone::{Instant, LocalDate, Zone};

/// `distinctLists`: a title with several snapshots of one PlayStation trophy set (by `nps`, else `np`) counts once,
/// the newest snapshot; every other row stays.
pub fn distinct_lists(rows: &[AchRow]) -> Vec<AchRow> {
    if rows.iter().filter(|r| r.source == "psn").count() < 2 {
        return rows.to_vec();
    }
    let id = |row: &AchRow| -> Option<String> {
        if row.source != "psn" {
            return None;
        }
        let d = row.detail.as_ref()?;
        let nps = d
            .opt_array("nps")
            .map(|a| a.iter().map(array_opt_string).collect::<Vec<_>>().join(","))
            .filter(|s| !kt_is_blank(s));
        nps.or_else(|| Some(d.opt_string("np")).filter(|s| !kt_is_blank(s) && s != "null"))
    };
    let mut groups: Vec<(Option<String>, Vec<&AchRow>)> = Vec::new();
    for r in rows {
        let k = id(r);
        match groups.iter_mut().find(|(g, _)| *g == k) {
            Some(g) => g.1.push(r),
            None => groups.push((k, vec![r])),
        }
    }
    let mut out = Vec::new();
    for (k, snapshots) in groups {
        if k.is_none() {
            out.extend(snapshots.into_iter().cloned());
        } else {
            // `maxBy`: the first of the newest.
            let mut best = snapshots[0];
            for s in &snapshots[1..] {
                if crate::text::cmp_utf16(&s.fetched_at, &best.fetched_at).is_gt() {
                    best = s;
                }
            }
            out.push(best.clone());
        }
    }
    out
}

/// `JSONArray.optString(i)`: null is "", anything else its text.
fn array_opt_string(v: &serde_json::Value) -> String {
    if v.is_null() { String::new() } else { java_text(v) }
}

pub fn perfect(rows: Option<&[AchRow]>) -> bool {
    rows.is_some_and(|r| !r.is_empty() && distinct_lists(r).iter().any(AchRow::completed))
}

fn label(r: &AchRow) -> String {
    if r.source == "psn" {
        "PlayStation".into()
    } else {
        fmt::ach_source(&r.source)
    }
}

fn counts(r: &AchRow) -> String {
    match r.total {
        Some(t) => format!("{} of {t}", r.earned),
        None => format!("{} unlocked", r.earned),
    }
}

/// `markRow`: the list a card's mark shows, a complete one first, else the furthest along.
pub fn mark_row(rows: &[AchRow]) -> Option<&AchRow> {
    let l: Vec<&AchRow> = rows.iter().filter(|r| r.completed() || r.earned > 0).collect();
    if let Some(c) = l.iter().find(|r| r.completed()) {
        return Some(c);
    }
    // `maxByOrNull`: the first of the highest.
    let mut best: Option<&AchRow> = None;
    for r in l {
        if best.is_none_or(|b| r.percent() > b.percent()) {
            best = Some(r);
        }
    }
    best
}

/// `Span`: the first and last unlock days of a game's achievements, and on how many days.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Span {
    pub first: LocalDate,
    pub last: LocalDate,
    pub days: i32,
}

impl Span {
    pub fn years(&self) -> String {
        if self.first.year == self.last.year {
            self.first.year.to_string()
        } else {
            format!("{}\u{2013}{}", self.first.year, self.last.year)
        }
    }
}

pub fn span(rows: Option<&[AchRow]>, zone: &Zone) -> Option<Span> {
    let day = |iso: &Option<String>| iso.as_deref().and_then(Instant::parse).map(|i| i.date(zone));
    let with: Vec<&AchRow> = rows
        .unwrap_or(&[])
        .iter()
        .filter(|r| r.first_unlock.is_some() && r.last_unlock.is_some())
        .collect();
    let first = with.iter().filter_map(|r| day(&r.first_unlock)).min()?;
    let last = with.iter().filter_map(|r| day(&r.last_unlock)).max()?;
    Some(Span {
        first,
        last,
        days: with.iter().map(|r| r.unlock_days.unwrap_or(0)).sum(),
    })
}

/// `mark`: a card's achievement mark (the trophy at 100%, else a progress ring and the percentage).
pub fn mark(sb: &mut String, rows: Option<&[AchRow]>, manual_perfect: bool) {
    if manual_perfect {
        sb.a(r#"<span class="ach done" title="Marked by hand">"#)
            .a(overview::PERFECT)
            .a(" 100%</span>");
        return;
    }
    let lists = distinct_lists(rows.unwrap_or(&[]));
    let Some(r) = mark_row(&lists) else { return };
    let title = lists
        .iter()
        .filter(|l| l.completed() || l.earned > 0)
        .map(|l| {
            let tail = if l.completed() {
                ", 100%".to_string()
            } else {
                format!(" ({}%)", l.percent())
            };
            format!("{}: {}{tail}", label(l), counts(l))
        })
        .collect::<Vec<_>>()
        .join("; ");
    sb.a("<span class=\"ach")
        .a(if r.completed() { " done" } else { "" })
        .a("\" title=\"")
        .a(esc(&title))
        .a("\">");
    if r.completed() {
        sb.a(overview::PERFECT).a(" 100%");
    } else {
        let p = r.percent().to_string();
        sb.a("<i style=\"--p:").a(&p).a("%\"></i>").a(&p).a("%");
    }
    sb.a("</span>");
}

fn fraction(r: &AchRow) -> f64 {
    if r.completed() {
        1.0
    } else {
        r.total
            .filter(|&t| t > 0)
            .map_or(0., |t| (r.earned as f64 / t as f64).min(1.))
    }
}

pub fn ordered(mut rows: Vec<AchRow>) -> Vec<AchRow> {
    let rank = |r: &AchRow| match r.source.as_str() {
        "steam" => 0,
        "psn" => 1,
        "xbox" => 2,
        "android" => 3,
        _ => 9,
    };
    rows.sort_by(|a, b| {
        b.percent()
            .cmp(&a.percent())
            .then_with(|| fraction(b).total_cmp(&fraction(a)))
            .then_with(|| b.earned.cmp(&a.earned))
            .then_with(|| rank(a).cmp(&rank(b)))
            .then_with(|| crate::text::cmp_utf16(&a.source_game_id, &b.source_game_id))
    });
    rows
}

fn lists(rows: &[AchRow]) -> Vec<AchRow> {
    let mut rows = distinct_lists(rows);
    rows.retain(|r| r.source != crate::goals::SOURCE);
    ordered(rows)
}

fn entries<'a>(r: &AchRow, items: &'a [AchItem]) -> Vec<(&'a AchItem, Option<Instant>)> {
    items
        .iter()
        .filter(|i| i.source == r.source && i.source_game_id == r.source_game_id)
        .map(|i| {
            (
                i,
                if i.earned {
                    i.earned_at.as_deref().and_then(html::parse_instant)
                } else {
                    None
                },
            )
        })
        .collect()
}

pub fn section(sb: &mut String, d: &GameDetail, zone: &Zone, today: LocalDate) {
    let rows = lists(&d.ach);
    if rows.is_empty() {
        return;
    }
    sb.a(r#"<section id="achievements"><h2>Achievements <span class="sub">"#)
        .a(fmt::ach_summary(&rows))
        .a("</span>");
    if let Some(href) = game_key::game_href(&d.game) {
        sb.a(r#"<a class="achlink" href=""#)
            .a(esc(&href))
            .a(game_key::ACHIEVEMENTS)
            .a("\">View all ›</a>");
    }
    sb.a(r#"</h2><div class="cards">"#);
    for r in &rows {
        let list = entries(r, &d.achievement_items);
        // The summary can refresh before the items. Do not advertise a stale latest unlock.
        let latest = if list.iter().filter(|(i, _)| i.earned).count() as i32 >= r.earned {
            list.iter()
                .rev()
                .filter_map(|&(i, t)| Some((i, t?)))
                .max_by_key(|x| x.1)
        } else {
            None
        };
        card(sb, r, zone, today, latest);
    }
    sb.a("</div></section>");
}

fn platform_name(r: &AchRow) -> String {
    r.detail
        .as_ref()
        .map(|d| d.opt_string_or("plat", ""))
        .filter(|p| !p.is_empty())
        .map_or_else(|| label(r), |p| fmt::platform(&p, false))
}

fn card(sb: &mut String, r: &AchRow, zone: &Zone, today: LocalDate, latest: Option<(&AchItem, Instant)>) {
    let name = esc(&platform_name(r));
    sb.a(r#"<div class="card achc"#)
        .a(if r.completed() { " done" } else { "" })
        .a("\"><h3>")
        .a(&name);
    if r.completed() {
        sb.a(r#" <span class="pill gold">"#)
            .a(overview::PERFECT)
            .a("100%</span>");
    } else if r.base_only() {
        sb.a(r#" <span class="pill" title="All base game achievements earned">✓ Base game</span>"#);
    }
    let pct = r.percent();
    sb.a(format!(r#"<span class="total">{}</span></h3><div class="meter" role="progressbar" aria-label="{name} progress" aria-valuemin="0" aria-valuemax="100" aria-valuenow="{pct}"><i style="width:{pct}%"></i></div><p class="muted small">{pct}%"#,esc(&counts(r))));
    if let Some(total) = r.points_total.filter(|&v| v > 0) {
        sb.a(format!(" · Gamerscore {} of {total} G", r.points_earned.unwrap_or(0)));
    } else if let Some(n) = r.points_earned.filter(|&v| v > 0) {
        sb.a(format!(" · Gamerscore {n} G"));
    }
    if r.total.is_some()
        && let Some(v) = r.score_percent()
    {
        sb.a(format!(" ({v}%)"));
    }
    if r.source == "android"
        && let Some(xp) = r.detail.as_ref().map(|d| d.opt_long("xp")).filter(|&v| v > 0)
    {
        sb.a(format!(" · {xp} XP"));
    }
    if latest.is_none()
        && r.first_unlock.is_none()
        && let Some(last) = r
            .last_unlock
            .as_deref()
            .and_then(html::parse_instant)
            .map(|i| i.date(zone))
    {
        sb.a(" · Last unlock ")
            .a(html::last_played(Some(&last.to_string()), today));
    }
    sb.a("</p>");
    if let Some((i, t)) = latest {
        sb.a(r#"<div class="achlatest">"#);
        ach_icon::img(sb, i.icon.as_deref(), i.icon_locked.as_deref(), true);
        sb.a(r#"<div><div class="muted small">Latest unlock · "#)
            .a(html::last_played(Some(&t.date(zone).to_string()), today))
            .a("</div><strong>")
            .a(esc(&i.name))
            .a("</strong></div></div>");
    }
    if let Some(sp) = span(Some(std::slice::from_ref(r)), zone) {
        sb.a(r#"<p class="muted small">First achievement "#)
            .a(fmt::date_label(sp.first))
            .a(" · last ")
            .a(fmt::date_label(sp.last))
            .a("</p>");
    }
    if let Some(d) = r.detail.as_ref().filter(|d| r.source == "psn" && d.contains_key("db")) {
        sb.a(r#"<ul class="trophies">"#);
        for (cls, n, k, total) in [
            ("plat", "Platinum", "p", "dp"),
            ("gold", "Gold", "g", "dg"),
            ("silver", "Silver", "s", "ds"),
            ("bronze", "Bronze", "b", "db"),
        ] {
            let t = d.opt_int(total);
            if t > 0 {
                sb.a(format!(
                    r#"<li><i class="tr {cls}" aria-hidden="true"></i>{n} <b>{}/{t}</b></li>"#,
                    d.opt_int(k)
                ));
            }
        }
        sb.a("</ul>");
    }
    sb.a("</div>");
}

pub fn page(d: &GameDetail, zone: &Zone) -> String {
    let today = weeks::today(d.now, zone);
    let mut sb = String::new();
    sb.a(r#"<!DOCTYPE html><html lang="en-GB"><head><meta charset="utf-8">"#)
        .a(r#"<meta name="viewport" content="width=device-width, initial-scale=1">"#)
        .a(r#"<meta name="color-scheme" content="light dark"><meta name="referrer" content="no-referrer">"#)
        .a(favicon::LINK)
        .a("<title>Achievements · ")
        .a(esc(&d.game.name))
        .a(" - Playd</title><style>")
        .a(&*html::CSS)
        .a(CSS)
        .a(ach_icon::CSS)
        .a(ach_filter::CSS)
        .a(&*motion::CSS)
        .a("</style></head><body>")
        .a(&*overview::MARKS)
        .a(r#"<main class="achpage">"#);
    sb.a(html::secondary_header(
        "Achievements",
        Some(game_key::game_href(&d.game).as_deref().unwrap_or("/")),
        &d.game.name,
    ))
    .a(ach_filter::CONTROLS);
    let rows = lists(&d.ach);
    if rows.is_empty() {
        sb.a("<p>No achievements available.</p>");
    }
    for r in &rows {
        sb.a(r#"<section data-platform=""#).a(esc(&platform_name(r))).a("\">");
        card(&mut sb, r, zone, today, None);
        let mut items = entries(r, &d.achievement_items);
        items.sort_by_key(|(i, t)| std::cmp::Reverse((i.earned, *t)));
        sb.a(r#"<ul class="achlist">"#);
        for &(i, t) in &items {
            sb.a(format!(r#"<li data-earned="{}" "#, u8::from(i.earned)));
            if let Some(t) = t {
                sb.a(format!(
                    r#"data-time="{}" "#,
                    t.second * 1000 + i64::from(t.nano / 1_000_000)
                ));
            }
            let rarity = i.rarity.map(crate::json::java_double_string);
            if let Some(v) = &rarity {
                sb.a(format!(r#"data-rarity="{v}" "#));
            }
            sb.a(">");
            ach_icon::img(&mut sb, i.icon.as_deref(), i.icon_locked.as_deref(), i.earned);
            sb.a("<div><strong>").a(esc(&i.name)).a("</strong>");
            if let Some(desc) = &i.description {
                sb.a(r#"<div class="adesc small muted">"#).a(esc(desc)).a("</div>");
            }
            sb.a(if i.earned {
                r#"<div class="small ok">Unlocked"#
            } else {
                r#"<div class="small muted">Locked"#
            });
            if let Some(t) = t {
                sb.a(" · ").a(fmt::date_label(t.date(zone)));
            }
            sb.a("</div>");
            if let Some(v) = rarity {
                sb.a(r#"<div class="small muted">"#)
                    .a(v.strip_suffix(".0").unwrap_or(&v))
                    .a("% of players</div>");
            }
            sb.a("</div></li>");
        }
        sb.a("</ul>");
        let missing = r.total.unwrap_or(r.earned) - items.len() as i32;
        if items.is_empty() {
            sb.a(r#"<p class="amissing muted">Individual achievements are unavailable.</p>"#);
        } else if missing > 0 {
            let locked = r.source == "android" && items.len() as i32 == r.earned;
            sb.a(r#"<p class="amissing muted small""#)
                .a(if locked { " data-locked>" } else { ">" })
                .a(missing.to_string())
                .a(if locked {
                    " locked · Google Play Games only lists unlocked achievements."
                } else {
                    " more without details."
                })
                .a("</p>");
        }
        sb.a("</section>");
    }
    sb.a("</main><script>")
        .a(web_scripts::ACH_FILTER)
        .a(motion::JS)
        .a("</script></body></html>");
    sb
}

pub const CSS: &str = r#"
#achievements{position:relative}#achievements h2{display:flex;align-items:baseline;flex-wrap:wrap;gap:4px 8px}
.achlink{margin-left:auto;font-size:.85rem;font-weight:500;text-decoration:none}.achlink:after{content:"";position:absolute;inset:0;border-radius:16px}
@media(hover:hover){.achlink:hover:after{outline:1px solid var(--accent)}}.achlink:focus-visible:after{outline:1px solid var(--accent)}
.achpage{max-width:760px}.achpage section{border:0;border-radius:var(--panel);box-shadow:none;padding:18px}.achpage section>.card{border:0;padding:0;background:none}.achlist{list-style:none;padding:0;margin:0}
.achlatest,.achlist li{display:flex;align-items:center;gap:12px;border-top:1px solid var(--border);padding-top:10px;margin-top:10px;overflow-wrap:anywhere}
.achlist .ai,.achlatest .ai{width:40px;height:40px}.achlist .ok{color:var(--ok)}
.ach{display:inline-flex;align-items:center;gap:5px;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--border);color:var(--muted);white-space:nowrap;font-weight:500;vertical-align:middle;font-variant-numeric:tabular-nums}
.ach i{display:inline-block;width:26px;height:5px;border-radius:3px;background:linear-gradient(90deg,var(--accent) var(--p,0%),var(--border) var(--p,0%))}
.ach.done{border-color:var(--gold);color:var(--gold);background:var(--gold-bg)}
.achc .pill.gold{display:inline-flex;align-items:center;gap:4px;align-self:center}.achc .pill.gold svg{width:15px;height:14px;flex:none}
.meter{height:8px;border-radius:4px;background:var(--border);overflow:hidden;margin:8px 0 2px}.meter i{display:block;height:100%;background:var(--accent);border-radius:4px}
.achc.done .meter i{background:var(--ok)}
.achc h3{display:flex;flex-wrap:wrap;gap:4px 8px;align-items:baseline;margin:0}.achc .total{margin-left:auto}
.trophies{list-style:none;margin:8px 0 0;padding:0;display:flex;flex-wrap:wrap;gap:4px 14px;font-size:.85rem}.trophies li{display:flex;align-items:center;gap:6px}
.trophies b{font-variant-numeric:tabular-nums}
.tr{display:inline-block;width:10px;height:10px;border-radius:50%}.tr.plat{background:#7aa7d9}.tr.gold{background:#d9a520}.tr.silver{background:#9ca3ad}.tr.bronze{background:#b87333}
"#;
