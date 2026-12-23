//! DiscoverView.kt. Cached recommendation shelves, charts and toolbar search.

pub const CSS: &str = r#"
/* The same row as the Library's Hidden games, with the chevron pointing at the dialog it opens. */
.discover-foot{margin:32px 0 16px;border-block:1px solid var(--border)}
#discover .discover-foot button.quiet[data-open]{display:flex;align-items:center;gap:8px;width:100%;min-height:56px;padding:0;border:0;border-radius:0;background:none;color:var(--text);font-size:1rem;font-weight:600;text-align:left}
#discover .discover-foot button.quiet[data-open]:after{content:"";width:7px;height:7px;margin:0 5px 0 auto;border:solid var(--muted);border-width:0 2px 2px 0;transform:rotate(-45deg)}
.discover-foot span{color:var(--muted);font-weight:500;font-variant-numeric:tabular-nums}
/* The heading and note stay put; only the titles scroll. */
.pick-scroll.hidden-list{display:flex;flex-direction:column;min-height:0;overflow:hidden;padding:22px 20px 14px}
.hidden-list h3{display:block;margin:0 52px 6px 0;font-size:1.35rem;letter-spacing:-.4px}
.hidden-list>p{margin:0 0 10px;font-size:.88rem}
.hidden-list ul{list-style:none;margin:0;padding:0;min-height:0;overflow:auto;overscroll-behavior:contain}
.hidden-list li{display:flex;align-items:center;gap:10px;justify-content:space-between;border-top:1px solid var(--border);font-size:.92rem;padding:2px 0}
.hidden-list li button{background:none;border:0;color:var(--accent);padding:0 4px 0 10px;min-height:44px;font-size:.86rem}
.hidden-list li button:hover{text-decoration:underline}
#chart-period{flex:0 1 auto;font-size:.85rem;font-weight:500}
#discover button[data-open]:hover b{color:var(--accent)}
#discover .discover-strip button{min-width:0;overflow-wrap:anywhere}
#discover h3{font-size:1.2rem;margin:24px 0 12px;justify-content:space-between;flex-wrap:wrap}
#discover .spotlight{position:relative;isolation:isolate;overflow:hidden;border-radius:18px;color:white;background:linear-gradient(135deg,#5e4998,#17132b)}
/* Every slide shares one grid cell, so the carousel keeps the tallest slide's height while browsing. */
#discover .spotlights{position:relative;user-select:none;-webkit-user-select:none}
.spotlights>div:first-child{display:grid}
#discover .spotlights .spotlight{grid-area:1/1;touch-action:pan-y pinch-zoom}
#discover .spotlights .spotlight[hidden]{display:block!important;visibility:hidden}
.spotlight>img,.spotlight:before{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.spotlight:before{content:"";background:linear-gradient(90deg,#0c0918f5,#0c0918b8 52%,#0c091822);z-index:-1}
.spotlight>div{padding:clamp(20px,4vw,44px);max-width:620px}
.spotlight strong{color:#d4caff;text-transform:uppercase;letter-spacing:1.6px;font-size:.75rem}
#discover .spotlight h3{font-size:clamp(1.9rem,4vw,3rem);line-height:1.1;letter-spacing:-1px;margin:12px 0}
.spotlight .synopsis{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
.spotlight button{border-radius:24px;padding:9px 14px;background:#bbaaff;color:#150e27;border-color:transparent}
.spotlight button[data-open]{background:#151326a8;color:white;border-color:#ffffff66}
.discover-strip{display:flex;gap:var(--poster-gap);overflow-x:auto;scroll-snap-type:x proximity;padding:4px}
#discover button[data-open]:not(.spotlight button){color:inherit;background:none;border:0;text-align:left;padding:0}
.discover-strip button{flex:0 0 clamp(116px,30vw,158px);scroll-snap-align:start;display:flex;flex-direction:column;gap:4px}
.pick-cover{display:grid;place-items:center;position:relative;overflow:hidden;color:white;font-size:1.6rem;font-weight:700}
span.pick-cover{background:linear-gradient(145deg,#7153c1,#36256b)}
.pick-cover img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.discover-strip .pick-cover,.discover-chart .pick-cover{width:100%;aspect-ratio:var(--poster-ratio);border-radius:var(--poster-radius);margin-bottom:4px}
.discover-strip small{color:var(--muted);font-weight:400;font-size:.8rem}
.discover-chart:not([hidden]){display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,300px),1fr));gap:0 24px;margin-top:8px}
#discover .discover-chart button[data-open]{display:flex;align-items:center;gap:var(--row-gap);padding:var(--row-pad) 0;border-top:1px solid var(--border)}
.discover-chart em{color:var(--accent);font-size:1.1rem;min-width:40px}
.discover-chart .pick-cover{flex:none;font-size:.82rem;width:var(--thumb-width);margin:0;border-radius:var(--thumb-radius)}
.discover-chart small{margin-left:auto;color:var(--ok);white-space:nowrap}
#pick-dialog{color:var(--text);background:var(--surface);border:0;border-radius:22px;width:min(94%,540px);padding:0;overflow:hidden;box-shadow:0 24px 90px #0007}
#pick-dialog::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#pick-dialog form{position:absolute;top:12px;right:12px;z-index:2}
#pick-dialog form button{width:40px;height:40px;display:grid;place-items:center;background:var(--raised);color:var(--text);border:1px solid var(--border);border-radius:50%;padding:0}
#pick-dialog>div{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.pick-scroll{overflow:auto;overscroll-behavior:contain}
.pick-art{position:relative;isolation:isolate;overflow:hidden;background:radial-gradient(ellipse at top left,#57448c,#151027 80%);color:white}
.pick-art>img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.pick-art:after{content:"";position:absolute;inset:0;background:linear-gradient(transparent 12%,#09071385 44%,#090713f7);z-index:-1}
.pick-heading{display:flex;gap:16px;align-items:flex-end;padding:68px 20px 20px}
.pick-art>img+.pick-heading{padding-top:clamp(94px,24vw,136px)}
.pick-heading>.pick-cover{width:23%;aspect-ratio:264/374;object-fit:cover;border-radius:9px;box-shadow:0 3px 14px #0006;outline:1px solid #ffffff38;flex:none}
#pick-dialog h3{display:block;font-size:clamp(1.35rem,5.6vw,1.9rem);line-height:1.09;letter-spacing:-.55px;margin:5px 0 7px;text-shadow:0 1px 6px #0008}
.pick-heading small,.pick-heading div>span{font-size:.81rem;line-height:1.4;display:block;text-shadow:0 1px 5px #000}
.pick-heading small{font-weight:650;color:#e0d8ff}
.pick-body{padding:18px 20px;line-height:1.55}
.pick-body p{margin:16px 0 0}
.pick-body a{display:inline-block;margin-top:14px;font-size:.86rem;text-decoration:none;font-weight:600}
.pick-meta,.pick-meta span{display:flex;gap:8px;align-items:center;flex-wrap:wrap;font-size:.81rem;font-weight:600}
.pick-meta:empty{display:none}
.pick-score{margin-right:6px}
.pick-score b{display:grid;place-items:center;width:39px;height:39px;font-size:.95rem;border-radius:50%;background:radial-gradient(closest-side,var(--surface) 81%,transparent 84%),conic-gradient(var(--accent) var(--score),var(--border) 0)}
.pick-platform{padding:5px 10px;border-radius:8px;background:var(--raised);color:var(--text)}
.pick-platform svg{width:15px;height:15px;fill:currentColor}.pick-platform .pw{width:22px}
.pick-reason{padding:12px 15px;margin-top:16px;border-radius:13px;background:var(--accent-bg);font-weight:600;font-size:.91rem}
.pick-reason strong{display:block;color:var(--accent);font-size:.72rem;letter-spacing:1.1px;text-transform:uppercase;margin-bottom:3px}
.pick-reason b{white-space:nowrap;color:var(--gold);margin-left:4px}
.pick-actions{flex:none;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;border-top:1px solid var(--border);padding:14px 18px}
#pick-dialog .edit{margin:0;display:grid}
#pick-dialog .edit button{background:var(--btn);color:var(--btnfg);width:100%;border:0;border-radius:24px;min-height:44px;padding:6px 8px}
#pick-dialog .msg:empty{display:none}
#pick-dialog [data-dismiss]{grid-column:1/-1;color:var(--muted);border:0;padding:8px;min-height:44px}
@media(max-width:380px){.pick-actions{padding:10px}.pick-actions button{font-size:.81rem}.pick-heading{gap:12px;padding-inline:16px}}
@media(max-width:540px){
 .spotlight>div{padding-top:106px}
 .spotlight:before{background:linear-gradient(0deg,#0c0918 5%,#0c0918cf 58%,transparent)}
}
@media print{#discover{display:none}}
"#;

use super::html::{Push, esc};
use super::report_data::{KeyRef, fmt};
use super::{game_key, html, jvm_json, played_choice, played_platforms, want_to_play};
use crate::igdb::{
    discover::{self, Discovery, Taste},
    platforms,
};
use crate::json::{JsonObject, OrgJson, Value};
use crate::zone::LocalDate;
use std::cmp::Reverse;
use std::collections::{HashMap, HashSet};

fn banner(g: &Discovery) -> Option<String> {
    g.backdrop
        .as_ref()
        .map(|id| format!("https://images.igdb.com/igdb/image/upload/t_screenshot_big/{id}.jpg"))
}

fn poster(g: &Discovery) -> String {
    let mut b = String::from(r#"<span class="pick-cover" aria-hidden="true">"#);
    b.a(esc(&html::monogram(&g.info.name)));
    if let Some(a) = g.choice().cover() {
        b.a(format!(
            r#"<img src="{}" alt=""{}>"#,
            esc(&a.src),
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    b.a("</span>");
    b
}

pub fn search(hits: &[Discovery], library: &HashMap<i64, KeyRef>, unmatched: &HashMap<String, Vec<KeyRef>>) -> String {
    let mut b = String::new();
    let mut editions = HashMap::<_, usize>::new();
    for g in hits {
        *editions.entry(want_to_play::key(&g.info.name)).or_default() += 1
    }
    for g in hits {
        let name = want_to_play::key(&g.info.name);
        let key = library.get(&g.id).or_else(|| match unmatched.get(&name)?.as_slice() {
            [only] if editions[&name] == 1 => Some(only),
            _ => None,
        });
        if let Some(k) = key {
            b.a(format!(r#"<a class="search-hit" href="{}">"#, esc(&game_key::href(k))));
        } else {
            b.a(format!(
                r#"<button type="button" class="search-hit" data-open="{}" aria-haspopup="dialog">"#,
                g.id
            ));
        }
        b.a(poster(g)).a("<b>").a(esc(&g.info.name)).a("</b>");
        if let Some(y) = g.release_year() {
            b.a(format!("<small>{y}</small>"));
        }
        if key.is_some() {
            b.a("</a>");
        } else {
            b.a("</button>");
            detail(&mut b, g, &[], "search-pick")
        }
    }
    b
}

fn detail(b: &mut String, g: &Discovery, similar: &[&Taste], prefix: &str) {
    let info = &g.info;
    let id = g.id;
    b.a(format!(
        r#"<template id="{prefix}-{id}"><div class="pick-scroll"><div class="pick-art">"#
    ));
    if let Some(src) = banner(g) {
        b.a(format!(
            r#"<img src="{}" alt="" onerror="{}">"#,
            esc(&src),
            html::ON_ERROR_DROP
        ));
    }
    b.a(r#"<div class="pick-heading">"#).a(poster(g)).a("<div>");
    if let Some(dev) = info.developers.first() {
        b.a("<small>").a(esc(dev)).a("</small>");
    }
    b.a(r#"<h3 id="pick-name">"#).a(esc(&info.name)).a("</h3>");
    let facts = [info.release_date().map(date), info.genres.first().cloned()]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>();
    if !facts.is_empty() {
        b.a("<span>").a(esc(&facts.join(" · "))).a("</span>");
    }
    b.a(r#"</div></div></div><div class="pick-body"><div class="pick-meta">"#);
    if let Some(score) = g.score() {
        let source = if info.critic_score.is_some() {
            "Critics"
        } else {
            "Players"
        };
        b.a(format!(
            r#"<span class="pick-score"><b style="--score:{score}%">{score}</b>{source}</span>"#
        ));
    }
    for &p in &g.platforms {
        if let Some(label) = platforms::name(p) {
            b.a(format!(
                r#"<span class="pick-platform">{}<span class="platform-name">{}</span></span>"#,
                played_platforms::icon(p),
                esc(label)
            ));
        }
    }
    b.a("</div>");
    if !similar.is_empty() {
        b.a(r#"<div class="pick-reason"><strong>✦ Similar to</strong>"#);
        for t in similar.iter().take(3) {
            let rating = if t.prefs.rating >= 4 {
                format!("{} ★", t.prefs.rating)
            } else {
                "♥ Favourite".into()
            };
            b.a(format!("<div>{} <b>{rating}</b></div>", esc(&t.info.name)));
        }
        b.a("</div>");
    }
    if let Some(summary) = &info.summary {
        b.a("<p>").a(esc(summary)).a("</p>");
    }
    if let Some(url) = &info.igdb_url {
        b.a(format!(
            r#"<a href="{}" target="_blank" rel="noopener noreferrer">View on IGDB ↗</a>"#,
            esc(url)
        ));
    }
    b.a(r#"</div></div><div class="pick-actions">"#);
    html::want_button(b, &g.choice(), false);
    let page = game_key::href(&KeyRef::new(played_choice::PAGE_SOURCE, id.to_string()));
    b.a(format!(r#"<div class="edit"><button type="button" data-act="played" data-page="{page}" data-played="{id}">Played</button>
            <span class="msg" role="status"></span></div><button class="quiet" data-dismiss="{id}">Not interested</button></div></template>"#));
}

// Locale.UK's abbreviated September differs from Fmt's fixed three-letter labels.
fn date(d: LocalDate) -> String {
    if d.month == 9 {
        format!("{} Sept {}", d.day, d.year)
    } else {
        fmt::date_label(d)
    }
}

fn reason(t: &Taste) -> String {
    let rating = if t.prefs.rating >= 4 {
        format!("{}★", t.prefs.rating)
    } else {
        "Favourite".into()
    };
    format!("Because you loved {} · {rating}", t.info.name)
}

struct Slide<'a> {
    title: &'static str,
    game: &'a Discovery,
    reason: Option<String>,
}

fn slide<'a>(
    slides: &mut Vec<Slide<'a>>,
    title: &'static str,
    entries: &[&'a Discovery],
    caption: impl Fn(&Discovery) -> String,
) {
    if let Some(&game) = entries.iter().find(|g| !slides.iter().any(|s| s.game.id == g.id)) {
        slides.push(Slide {
            title,
            game,
            reason: Some(caption(game)),
        })
    }
}

fn spotlights(b: &mut String, slides: &[Slide], personal: bool) {
    let multiple = slides.len() > 1;
    if multiple {
        b.a(r#"<div class="spotlights" role="group" aria-label="Discover spotlights"><div aria-live="polite" aria-atomic="true">"#);
    }
    for (i, s) in slides.iter().enumerate() {
        let g = s.game;
        let want = g.choice();
        b.a(format!(
            r#"<article class="spotlight"{}>"#,
            if i == 0 { "" } else { " hidden" }
        ));
        if let Some(src) = banner(g).or_else(|| want.cover().map(|c| c.src)) {
            b.a(format!(
                r#"<img src="{}" alt="" onerror="{}"{}>"#,
                esc(&src),
                html::ON_ERROR_DROP,
                if i == 0 { "" } else { r#" loading="lazy""# }
            ));
        }
        b.a(format!(
            "<div><strong>✦ {}</strong><h3>{}</h3>",
            esc(s.title),
            esc(&g.info.name)
        ));
        if let Some(why) = &s.reason {
            b.a("<p>").a(esc(why)).a("</p>");
        }
        if let Some(summary) = &g.info.summary {
            b.a(r#"<p class="synopsis">"#).a(esc(summary)).a("</p>");
        }
        b.a(format!(r#"<div class="edit"><button data-act="want" data-choice="{}">+ Start Playing</button>
                    <button data-open="{}">Details</button><span class="msg" role="status"></span></div></div></article>"#, esc(&want.payload_text()), g.id));
    }
    if multiple {
        b.a(r#"</div><div class="spotlight-dots" hidden>"#);
        for (i, s) in slides.iter().enumerate() {
            let label = esc(&format!("{} of {} · {}", i + 1, slides.len(), s.title));
            b.a(format!(
                r#"<button type="button" aria-label="{label}" title="{label}" aria-pressed="{}"></button>"#,
                i == 0
            ));
        }
        b.a("</div></div>");
    }
    if !personal {
        b.a(r#"<p class="muted">Rate games four or five stars or mark favourites to personalise your picks.</p>"#);
    }
}

// Preserve first appearance for the detail templates, including games used on multiple shelves.
struct Shelves<'a> {
    html: String,
    hero: Option<i64>,
    used: Vec<&'a Discovery>,
}
impl<'a> Shelves<'a> {
    fn shelf(&mut self, title: &str, entries: &[&'a Discovery], caption: impl Fn(&Discovery) -> String) {
        let mut cards = entries
            .iter()
            .copied()
            .filter(|g| Some(g.id) != self.hero)
            .take(12)
            .peekable();
        if cards.peek().is_none() {
            return;
        }
        self.html
            .a(format!(r#"<h3>{}</h3><div class="discover-strip">"#, esc(title)));
        for g in cards {
            self.used.push(g);
            self.html.a(format!(
                r#"<button data-open="{}">{}<b>{}</b><small>{}</small></button>"#,
                g.id,
                poster(g),
                esc(&g.info.name),
                esc(&caption(g))
            ));
        }
        self.html.a("</div>");
    }
    fn chart(&mut self, cache: &JsonObject, day: LocalDate, popular: &[&'a Discovery], current: &HashMap<i64, i32>) {
        let periods: Vec<_> = [7, 30]
            .into_iter()
            .map(|n| {
                (
                    n,
                    discover::ranks(cache, day.plus_days(-n))
                        .into_iter()
                        .collect::<HashMap<_, _>>(),
                )
            })
            .filter(|(_, v)| !v.is_empty())
            .collect();
        let b = &mut self.html;
        b.a("<h3>Trending games");
        if !periods.is_empty() {
            b.a(r#" <select aria-label="Chart period" id="chart-period"><option value="0">Popular now</option>"#);
            for (n, _) in &periods {
                b.a(format!(r#"<option value="{n}">Rising · {n} days</option>"#));
            }
            b.a("</select>");
        }
        b.a(r#"</h3><small class="muted">Excludes games you’ve played or marked “Not interested”.<br>"#);
        if periods.is_empty() {
            b.a("Popular now · ");
        }
        b.a(format!("IGDB visits · Top 100 · {}</small>", date(day)));
        for (n, before) in std::iter::once((0, HashMap::new())).chain(periods) {
            let rise = |g: &Discovery| before.get(&g.id).copied().unwrap_or(101) - current[&g.id];
            let mut rows = popular.to_vec();
            if n != 0 {
                rows.retain(|g| rise(g) > 0);
                rows.sort_by_key(|g| Reverse(rise(g)))
            }
            b.a(format!(
                r#"<div class="discover-chart" data-period="{n}" {}>"#,
                if n == 0 { "" } else { "hidden" }
            ));
            if rows.is_empty() {
                b.a("<p>No games climbed the chart in this period.</p>");
            }
            for g in rows.into_iter().take(6) {
                self.used.push(g);
                let change = if n == 0 {
                    String::new()
                } else if !before.contains_key(&g.id) {
                    "New".into()
                } else {
                    format!("↑ {}", rise(g))
                };
                b.a(format!(
                    r#"<button data-open="{}"><em>#{}</em>{}<b>{}</b><small>{change}</small></button>"#,
                    g.id,
                    current[&g.id],
                    poster(g),
                    esc(&g.info.name)
                ));
            }
            b.a("</div>");
        }
    }
}

/// Not interested: a quiet button at the foot of Discover and the list it opens in the pick dialog.
fn not_interested(b: &mut String, entries: &[(String, String)]) {
    if entries.is_empty() {
        return;
    }
    b.a(format!(
        r#"<p class="discover-foot"><button type="button" class="quiet" data-open="hidden" aria-haspopup="dialog">Not interested <span>{}</span></button></p>"#,
        entries.len()
    ));
    b.a(
        r#"<template id="pick-hidden"><div class="pick-scroll hidden-list"><h3 id="pick-name">Not interested</h3>
                <p class="muted">Discover leaves these out. Restore one to see it again.</p><ul>"#,
    );
    for (id, title) in entries {
        let name = esc(title);
        b.a(format!(
            r#"<li><span>{name}</span><button data-restore="{}" aria-label="Restore {name}">Restore</button></li>"#,
            esc(id)
        ));
    }
    b.a("</ul></div></template>");
}

pub fn render(
    cache: &JsonObject,
    candidates: &[Discovery],
    tastes: &[Taste],
    hidden: &JsonObject,
    today: LocalDate,
    configured: bool,
    played: &[(i64, String)],
) -> String {
    let played_ids: HashSet<_> = played.iter().map(|p| p.0).collect();
    let games: Vec<_> = candidates
        .iter()
        .filter(|g| !played_ids.contains(&g.id))
        .cloned()
        .collect();
    let ranked = discover::rank(&games, tastes);
    let chart_day = cache
        .opt_object("history")
        .and_then(|o| o.keys().max())
        .and_then(|s| LocalDate::parse(s));
    let current: HashMap<_, _> = chart_day
        .map(|d| discover::ranks(cache, d))
        .unwrap_or_default()
        .into_iter()
        .collect();
    let mut popular: Vec<_> = games.iter().filter(|g| current.contains_key(&g.id)).collect();
    popular.sort_by_key(|g| current[&g.id]);
    let mut dated: Vec<_> = games.iter().filter_map(|g| Some((g.info.release_date()?, g))).collect();
    dated.sort_by_key(|v| v.0);
    let recent: Vec<_> = dated
        .iter()
        .rev()
        .filter(|(d, _)| (today.plus_days(-29)..=today).contains(d))
        .map(|v| v.1)
        .collect();
    let soon: Vec<_> = dated
        .iter()
        .filter(|(d, _)| (today.plus_days(1)..=today.plus_days(180)).contains(d))
        .map(|v| v.1)
        .collect();
    let mut gems: Vec<_> = games
        .iter()
        .filter(|g| g.info.user_score.unwrap_or(0) >= 80 && matches!(g.info.user_count, Some(10..=99)))
        .collect();
    gems.sort_by_key(|g| Reverse(g.info.user_score));
    let mut liked: Vec<_> = tastes.iter().filter(|t| t.weight() > 0).collect();
    liked.sort_by_key(|t| Reverse(t.weight()));
    let devs: HashSet<_> = liked.iter().flat_map(|t| &t.info.developers).collect();
    let developer = |g: &Discovery| g.info.developers.iter().find(|v| devs.contains(v)).cloned();
    let from_devs: Vec<_> = ranked
        .iter()
        .map(|s| &s.game)
        .filter(|g| developer(g).is_some())
        .collect();
    let reasons: HashMap<_, _> = ranked
        .iter()
        .filter(|s| s.points > 0)
        .filter_map(|s| Some((s.game.id, s.reason.as_ref()?)))
        .collect();
    let picks: Vec<_> = ranked
        .iter()
        .filter(|s| reasons.contains_key(&s.game.id))
        .map(|s| &s.game)
        .collect();
    let why = |g: &Discovery| reason(reasons[&g.id]);
    let released = |g: &Discovery| date(g.info.release_date().unwrap());
    let mut slides = vec![];
    slide(&mut slides, "Top pick for you", &picks, why);
    slide(&mut slides, "Trending now", &popular, |g| {
        format!("#{} on IGDB right now", current[&g.id])
    });
    slide(&mut slides, "New release", &recent, |g| {
        format!("Released {}", released(g))
    });
    slide(&mut slides, "Coming soon", &soon, |g| format!("Out {}", released(g)));
    slide(&mut slides, "Hidden gem", &gems, |g| {
        format!(
            "{}/100 from {} player ratings",
            g.info.user_score.unwrap(),
            g.info.user_count.unwrap()
        )
    });
    slide(&mut slides, "From developers you love", &from_devs, |g| {
        format!("By {}", developer(g).unwrap())
    });
    if slides.is_empty()
        && let Some(s) = ranked.first()
    {
        slides.push(Slide {
            title: "Featured game",
            game: &s.game,
            reason: None,
        })
    }
    let hero = slides.first().map(|s| s.game.id);
    let mut view = Shelves {
        html: String::new(),
        hero,
        used: slides.iter().map(|s| s.game).collect(),
    };
    if hero.is_none() {
        let message = if !configured {
            "Connect IGDB in Settings to get new releases and recommendations."
        } else if !cache.contains_key("feeds") {
            "Discover will fill in after the next IGDB sync."
        } else {
            "No more games to show on your platforms. Check back after the next sync."
        };
        view.html.a(format!(r#"<p class="muted">{message}</p>"#));
    } else {
        spotlights(&mut view.html, &slides, !liked.is_empty())
    }
    view.shelf("New releases", &recent, released);
    if !popular.is_empty()
        && let Some(day) = chart_day
    {
        view.chart(cache, day, &popular, &current)
    }
    let more: Vec<_> = picks.into_iter().filter(|g| Some(g.id) != hero).take(8).collect();
    view.shelf("More for you", &more, why);
    let seeds: Vec<_> = liked
        .iter()
        .filter(|t| {
            t.info
                .similar
                .iter()
                .any(|s| Some(s.id) != hero && games.iter().any(|g| g.id == s.id))
        })
        .collect();
    if !seeds.is_empty() {
        let seed = seeds[today.epoch_day().rem_euclid(seeds.len() as i64) as usize];
        let similar: Vec<_> = ranked
            .iter()
            .map(|s| &s.game)
            .filter(|g| seed.info.similar.iter().any(|v| v.id == g.id))
            .collect();
        view.shelf(&format!("Because you loved {}", seed.info.name), &similar, |g| {
            g.info.genres.first().cloned().unwrap_or_default()
        });
    }
    view.shelf("Coming soon", &soon, released);
    view.shelf("Hidden gems", &gems, |g| {
        format!(
            "{}/100 · {} ratings",
            g.info.user_score.unwrap(),
            g.info.user_count.unwrap()
        )
    });
    view.shelf("From developers you love", &from_devs, |g| developer(g).unwrap());
    let mut b = view.html;
    let mut order = jvm_json::Obj::new();
    for key in hidden.keys() {
        order.put(key, Value::Null);
    }
    let dismissed: Vec<_> = order
        .jvm_order()
        .iter()
        .map(|(k, _)| (k.clone(), hidden.opt_string(k)))
        .collect();
    not_interested(&mut b, &dismissed);
    if hero.is_some() {
        b.a(r#"<p class="small muted">Games and artwork from IGDB. Release dates may vary by region.</p>"#);
    }
    let mut seen = HashSet::new();
    for g in view.used {
        if seen.insert(g.id) {
            let similar: Vec<_> = liked
                .iter()
                .copied()
                .filter(|t| t.info.similar.iter().any(|s| s.id == g.id))
                .collect();
            detail(&mut b, g, &similar, "pick");
        }
    }
    b
}
