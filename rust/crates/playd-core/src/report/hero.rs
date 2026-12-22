//! `report/Hero.kt`: the banner behind the header (the last game played, its art, logo, platform and how long ago)
//! and the Library spotlight slides.

use std::cmp::Ordering;
use std::collections::{BTreeSet, HashMap};

use super::art_view::{ArtRef, GameArt};
use super::html::{self, Push, esc};
use super::library_spotlight::Pick as SpotlightPick;
use super::report_data::{ReportData, ReportGame, fmt};
use super::{ach_view, game_key, platform_icons};
use crate::text::cmp_utf16;
use crate::zone::{Instant, LocalDate, Zone};

/// `Pick`: the game, platform and day the header shows.
#[derive(Clone, Debug)]
pub struct Pick<'a> {
    pub game: &'a ReportGame,
    pub platform: String,
    pub date: LocalDate,
}

/// `lastPlayed`: the latest day any game was played (by day, then the moment, then minutes).
pub fn last_played<'a>(data: &'a ReportData, zone: &Zone) -> Option<Pick<'a>> {
    struct Cand {
        game_id: i32,
        platform: String,
        date: LocalDate,
        minutes: i32,
        session: Option<Instant>,
    }
    let mut m: HashMap<(i32, String, LocalDate), Cand> = HashMap::new();
    fn cand<'m>(m: &'m mut HashMap<(i32, String, LocalDate), Cand>, g: i32, p: &str, d: LocalDate) -> &'m mut Cand {
        m.entry((g, p.to_string(), d)).or_insert_with(|| Cand {
            game_id: g,
            platform: p.to_string(),
            date: d,
            minutes: 0,
            session: None,
        })
    }
    for d in &data.days {
        let Some(date) = fmt::parse_date(&d.date) else { continue };
        cand(&mut m, d.game_id, &d.platform, date).minutes += d.minutes;
    }
    for t in &data.totals {
        let Some(date) = t.last_played.as_deref().and_then(fmt::parse_date) else {
            continue;
        };
        cand(&mut m, t.game_id, &t.platform, date);
    }
    for s in &data.sessions {
        let Some(gid) = s.game_id else { continue };
        let Some(start) = Instant::parse(&s.start) else {
            continue;
        };
        let last = s
            .end
            .as_deref()
            .and_then(Instant::parse)
            .filter(|e| *e > start)
            .unwrap_or(start);
        if let Some(c) = m.get_mut(&(gid, s.platform.clone(), start.date(zone)))
            && c.session.is_none_or(|it| last > it)
        {
            c.session = Some(last);
        }
    }
    let moment = |c: &Cand| -> Option<Instant> {
        c.session.or_else(|| {
            data.seen_at
                .get(&(c.game_id, c.platform.clone()))
                .copied()
                .filter(|it| {
                    let day = it.date(zone);
                    day == c.date || day == c.date.plus_days(1)
                })
        })
    };
    let known: HashMap<i32, &ReportGame> = data.games.iter().map(|g| (g.id, g)).collect();
    let order = |a: &Cand, b: &Cand| -> Ordering {
        a.date
            .cmp(&b.date)
            .then_with(|| moment(a).cmp(&moment(b)))
            .then_with(|| a.minutes.cmp(&b.minutes))
            .then_with(|| b.game_id.cmp(&a.game_id))
            .then_with(|| cmp_utf16(&b.platform, &a.platform))
    };
    let mut best: Option<&Cand> = None;
    for c in m.values().filter(|c| known.contains_key(&c.game_id)) {
        if best.is_none_or(|b| order(b, c) == Ordering::Less) {
            best = Some(c);
        }
    }
    let best = best?;
    Some(Pick {
        game: known[&best.game_id],
        platform: best.platform.clone(),
        date: best.date,
    })
}

/// `image`: the banner image, the backdrop, else the poster (blurred).
pub fn image(art: Option<&GameArt>) -> Option<(&ArtRef, bool)> {
    let art = art?;
    art.backdrop
        .as_ref()
        .map(|b| (b, false))
        .or_else(|| art.poster.as_ref().map(|p| (p, true)))
}

pub fn header(
    sb: &mut String,
    data: &ReportData,
    pick: Option<&Pick>,
    today: LocalDate,
    both: &BTreeSet<i32>,
    title: &str,
    nav: &str,
) {
    let img = pick.and_then(|p| image(data.art.get(&p.game.id)));
    let (Some(pick), Some((r, blurred))) = (pick, img) else {
        sb.a("<header>").a(title).a(nav).a("</header>");
        return;
    };
    sb.a("<header class=\"hb\"><img class=\"hbimg")
        .a(if blurred { " pz" } else { "" })
        .a("\" src=\"")
        .a(esc(&r.src))
        .a("\" width=\"")
        .a(r.width.to_string());
    sb.a("\" height=\"").a(r.height.to_string());
    sb.a("\" alt=\"\" aria-hidden=\"true\" loading=\"eager\" fetchpriority=\"high\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"");
    sb.a(html::ON_ERROR_DROP).a("\">");
    sb.a("<div class=\"hbtop\">").a(title).a(nav).a("</div>");
    let href = game_key::game_href(pick.game);
    let label = fmt::platform(&pick.platform, both.contains(&pick.game.id));
    let ago = html::relative(today.epoch_day() - pick.date.epoch_day()).unwrap_or_else(|| "today".into());
    match &href {
        Some(h) => sb.a("<a class=\"hbcap\" href=\"").a(esc(h)).a("\">"),
        None => sb.a("<span class=\"hbcap\">"),
    };
    sb.a("<span class=\"hbl\">Last played</span>");
    game_logo(sb, &pick.game.name, data.art.get(&pick.game.id));
    sb.a("<span class=\"hbt\">")
        .a(platform_icons::svg(&pick.platform, &label, "pi"));
    sb.a(esc(&label)).a(" · ").a(esc(&ago)).a("</span>");
    if href.is_some() {
        sb.a("<span class=\"game-link\">Game details <span aria-hidden=\"true\">›</span></span></a>");
    } else {
        sb.a("</span>");
    }
    sb.a("</header>");
}

fn game_logo(sb: &mut String, name: &str, art: Option<&GameArt>) {
    if let Some(logo) = art.and_then(|a| a.logo.as_ref()) {
        // Keep the aspect ratio. The name replaces the logo if the image fails.
        let h = 128;
        let w = 1.max(java_round(
            f64::from(h) * f64::from(logo.width) / f64::from(logo.height.max(1)),
        ));
        sb.a("<span class=\"hbn\"><img class=\"hblogo\" src=\"")
            .a(esc(&logo.src))
            .a("\" width=\"")
            .a(w.to_string())
            .a("\" height=\"")
            .a(h.to_string())
            .a("\"");
        sb.a(html::img_attrs(html::ON_ERROR_LOGO))
            .a(" alt=\"")
            .a(esc(name))
            .a("\"></span>");
    } else {
        sb.a("<span class=\"hbn\">").a(esc(name)).a("</span>");
    }
}

/// `Math.round(double).toInt()`: half up, saturating.
pub(crate) fn java_round(x: f64) -> i32 {
    (x + 0.5).floor().clamp(f64::from(i32::MIN), f64::from(i32::MAX)) as i32
}

pub fn library(sb: &mut String, slides: &[SpotlightPick], data: &ReportData) {
    if slides.len() == 1 {
        slide(sb, &slides[0], data, false);
        return;
    }
    sb.a(r#"<div id="spotlights" role="group" aria-label="Library spotlights"><div aria-live="polite" aria-atomic="true">"#);
    for (i, pick) in slides.iter().enumerate() {
        slide(sb, pick, data, i != 0);
    }
    sb.a(r#"</div><div class="spotlight-dots" hidden>"#);
    for (i, pick) in slides.iter().enumerate() {
        let label = format!("{} of {} · {}", i + 1, slides.len(), pick.title);
        sb.a(format!(
            r#"<button type="button" aria-label="{label}" title="{label}" aria-pressed="{}"></button>"#,
            i == 0
        ));
    }
    sb.a("</div></div>");
}

fn slide(sb: &mut String, pick: &SpotlightPick, data: &ReportData, hidden: bool) {
    let art = pick.art.as_ref();
    let wide = art.and_then(|a| {
        a.backdrop
            .as_ref()
            .map(|b| b.src.clone())
            .or_else(|| a.wide_images().into_iter().next())
    });
    sb.a(format!(
        r#"<div class="library-spotlight"{}>"#,
        if hidden { " hidden" } else { "" }
    ));
    if let Some(src) = wide
        .clone()
        .or_else(|| art.and_then(|a| a.poster.as_ref().map(|p| p.src.clone())))
    {
        let cls = if wide.is_none() { "blurred" } else { "wide" };
        sb.a(format!(
            r#"<img class="{cls}" src="{}" alt=""{}>"#,
            esc(&src),
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    if let Some(h) = &pick.href {
        sb.a(format!(r#"<a href="{}">"#, esc(h)));
    }
    sb.a(format!(
        r#"<div class="spotlight-copy"><strong>✦ {}</strong>"#,
        esc(&pick.title)
    ));
    game_logo(sb, &pick.name, art);
    sb.a(format!(r#"<div class="spotlight-meta">{}"#, esc(&pick.caption)));
    if let Some(g) = &pick.game {
        ach_view::mark(sb, data.ach.get(&g.id).map(Vec::as_slice), g.manual_perfect);
    }
    sb.a("</div></div>");
    if pick.href.is_some() {
        sb.a("</a>");
    }
    sb.a("</div>");
}

pub const CSS: &str = r#"
.report header{display:block;margin:0;border-radius:18px 18px 0 0}
.hb{position:relative;overflow:hidden;isolation:isolate;background:#181720;color:#fff;--text:#fff;--accent:#b59cff;--btnfg:#16151a;--muted:#d0cddc}
.hb:after{content:"";position:absolute;inset:0;z-index:-1;background:linear-gradient(90deg,#11111ce8,#13111d88 32%,transparent 75%),linear-gradient(#11121b99,transparent 35%,transparent 55%,var(--bg))}
.hbimg{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;object-position:63% 35%;z-index:-2}
.hbimg.pz{inset:-24px;width:calc(100% + 48px);height:calc(100% + 48px);filter:blur(16px) brightness(.72)}
.report header:not(.hb),.hbtop{display:flex;align-items:center;gap:4%;padding:16px 4%;flex-wrap:nowrap}
.report header h1 svg{width:clamp(76px,11vw,108px)}
.report nav{flex:1;align-items:center;gap:6px 2vw;flex-wrap:wrap}
.report nav a{white-space:nowrap;padding:8px 0;background:none;border:0;border-radius:0;font-size:.83rem}
.report nav a:first-child{box-shadow:inset 0 -2px var(--accent)}
.report nav a.replay{padding:5px 12px;border-radius:999px;background:linear-gradient(110deg,#6a3cff,#c2185b 60%,#ff8f1f);color:#fff;font-weight:700;white-space:nowrap}
.report nav a.replay svg{width:1.4em;height:1.4em;vertical-align:-.35em;margin-right:5px}
@media(hover:hover){.report nav a.replay:hover{color:#fff;filter:brightness(1.12)}}
.sync{display:flex;align-items:center;gap:9px;margin-left:auto}
.sync:before{content:"";background:#73dbb8;width:7px;height:7px;border-radius:50%;box-shadow:0 0 0 4px #73dbb820}
.sync.warning:before{background:var(--bad)}.sync.waiting:before{background:#aaa}
.hbcap{display:flex;align-items:flex-start;flex-direction:column;gap:14px;width:fit-content;max-width:70%;padding:3% 4% 5%;text-decoration:none;color:white;text-shadow:0 2px 8px #0009}
.hbl{color:#ded0ff;letter-spacing:1.2px;text-transform:uppercase;font-size:.71rem;font-weight:700}
.hbn{font-size:clamp(1.6rem,4vw,3rem);line-height:1.1;font-weight:700;max-width:100%}
.hblogo{display:block;width:auto;height:auto;max-width:min(36vw,300px);max-height:clamp(80px,14vw,148px);filter:drop-shadow(0 2px 6px #0008)}
.hblogo[src*=".steamstatic.com/"]{filter:drop-shadow(0 0 .7px #fffd) drop-shadow(0 0 5px #fff4) drop-shadow(0 1px 4px #0006)}
.hbt,.game-link{display:flex;align-items:center;gap:8px;font-size:.83rem}
.hbt .pi{width:20px;height:20px}.hbt .pw{width:30px}
.game-link{font-weight:600;background:#714dd6;border-radius:28px;padding:0 18px;min-height:39px;margin-top:6px;text-shadow:none;gap:14px}
.game-link span{font-size:1.3rem;line-height:1}@media(hover:hover){.hbcap:hover .game-link{background:#845ff0}}
@media(max-width:660px){
 .report nav a:first-child,.sync span{display:none}
 .report nav{justify-content:flex-end;gap:4px 12px}.report .sync{margin:0;padding:12px 6px}
 .report header:not(.hb),.hbtop{padding:9px 4%}
 .hbcap{padding:20px 4% 32px;max-width:82%}.hblogo{max-width:45vw;max-height:90px}
 .game-link{min-height:36px;padding:0 14px}
}
@media(max-width:360px){.report nav{gap:6px}.report nav a.replay{padding:5px 8px}.report nav a.replay svg{display:none}}
"#;
