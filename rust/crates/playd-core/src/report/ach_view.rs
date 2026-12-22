//! `report/AchView.kt`, the parts the main report uses: one list per trophy set ([`distinct_lists`]), [`perfect`],
//! the card's mark ([`mark`]), the unlock [`Span`] and the CSS. The achievements section and page are R3b's.

use super::html::{Push, esc};
use super::overview;
use super::report_data::fmt;
use super::want_to_play::java_text;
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
