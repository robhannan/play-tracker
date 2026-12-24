//! The game page's share card: Share in the header opens it in a dialog, and share-card.ts paints the card on a canvas as a
//! PNG to share or save (adapted from the Replay summary card and its download). The card shows the game's art and its key
//! numbers; nothing in it links back to the report, whose address is private.
use super::{
    ach_view, brand, game_header,
    html::{self, Push, esc},
    overview, platform_icons, replay_page,
    report_data::{GameDetail, fmt},
    story_view,
};
use crate::{
    ach::story_results::StoryState,
    zone::{LocalDate, Zone},
};

/// The route suffix that streams the card's art through the receiver (`<game page>/card-art/poster` or `/backdrop`), as
/// the Replay card's covers do: images from other hosts can't be painted on a canvas that is then exported.
pub const ART: &str = "/card-art/";
pub const POSTER: &str = "poster";
pub const BACKDROP: &str = "backdrop";

/// What the game page has already worked out for its header and tracking details.
pub struct CardFacts<'a> {
    pub platform: &'a str,
    pub time: &'a str,
    pub first: Option<LocalDate>,
    pub last: Option<LocalDate>,
    pub days: usize,
    /// Every platform played, most played first, with its known minutes.
    pub platforms: &'a [(String, i32)],
    pub zone: &'a Zone,
}

/// Platforms listed by name in the split; any more are counted as "+ N more".
const SPLIT: usize = 4;

pub fn render(sb: &mut String, d: &GameDetail, f: &CardFacts) {
    let g = &d.game;
    let art = d.art.as_ref();
    sb.a(
        r#"<dialog class="sharecard" aria-label="Share card"><div class="scw"><div class="sc-box"><div class="gcard">"#,
    );
    if let Some(b) = art.and_then(|a| a.backdrop.as_ref()) {
        sb.a(format!(
            r#"<img class="gc-bd" src="{}" data-art="{BACKDROP}" alt=""{}>"#,
            esc(&b.src),
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    sb.a(r#"<div class="gc-h"><span class="gc-logo">"#)
        .a(brand::PLAYD_LOGO)
        .a("</span>");
    let both = fmt::pc_both(f.platforms.iter().map(|(p, _)| p.as_str()));
    if f.platforms.len() > 1 {
        // Several platforms: their marks in the header, their names and times in the split under the numbers.
        sb.a(r#"<b class="gc-pi">"#);
        for (p, _) in f.platforms.iter().take(SPLIT) {
            sb.a(platform_icons::use_icon(p));
        }
        sb.a("</b>");
    } else if !f.platform.is_empty() {
        sb.a("<b>")
            .a(platform_icons::use_icon(f.platform))
            .a(esc(&g.platform_name(f.platform, both)))
            .a("</b>");
    }
    sb.a(r#"</div><div class="gc-g"><span class="gc-po">"#);
    // The monogram sits under the poster, and shows when there is none or it fails to load.
    sb.a("<b>").a(esc(&html::monogram(&g.name))).a("</b>");
    if let Some(t) = art.and_then(|a| a.tile()) {
        sb.a(format!(
            r#"<img src="{}" data-art="{POSTER}" alt=""{}>"#,
            esc(t.large.as_deref().unwrap_or(&t.src)),
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    sb.a(r#"</span><div class="gc-t"><p class="gc-n">"#)
        .a(esc(&g.name))
        .a("</p>");
    if let Some(i) = d.info() {
        let meta: Vec<_> = i
            .release_date()
            .map(|d| d.year.to_string())
            .into_iter()
            .chain(i.developers.first().cloned())
            .collect();
        if !meta.is_empty() {
            sb.a(r#"<p class="gc-m">"#).a(esc(&meta.join(" · "))).a("</p>");
        }
    }
    let rating = d.prefs.rating.clamp(0, 5) as usize;
    if rating > 0 || d.prefs.favourite {
        sb.a(r#"<p class="gc-r" aria-label="Rating">"#);
        if rating > 0 {
            sb.a(r#"<span class="on">"#).a("★".repeat(rating)).a("</span>");
            if rating < 5 {
                sb.a(r#"<span class="off">"#).a("★".repeat(5 - rating)).a("</span>");
            }
        }
        if d.prefs.favourite {
            sb.a(r#"<span class="fav">♥</span>"#);
        }
        sb.a("</p>");
    }
    awards(sb, d, f.zone);
    sb.a(r#"</div></div><dl class="gc-s">"#);
    let cells = cells(d, f);
    for (label, value) in &cells {
        // First played always starts a row, so it and Last played sit side by side.
        let class = if *label == "First played" {
            r#" class="gc-first""#
        } else {
            ""
        };
        sb.a(format!("<div{class}><dt>{label}</dt><dd>{}</dd></div>", esc(value)));
    }
    sb.a("</dl>");
    split(sb, d, f, both);
    sb.a("</div>");
    wait(sb, overview::LOADER);
    sb.a("</div>");
    actions(
        sb,
        &format!(
            r#"<button type="button" class="sc-close sc-icon" aria-label="Close" title="Close">{}</button>"#,
            icon(CLOSE_PATH)
        ),
    );
    sb.a("</div></dialog>");
}

/// The cover over a card (inside its `.sc-box`) while its image is made (card-share.ts): [loader] is the Playd loader, by
/// reference where the page holds its artwork ([`overview::LOADER`]) or inline.
pub fn wait(sb: &mut String, loader: &str) {
    sb.a(r#"<div class="sc-wait" hidden>"#).a(loader).a("</div>");
}

/// A card's status line and its share (shown by card-share.ts where it can share) and download icon buttons, then [extra].
pub fn actions(sb: &mut String, extra: &str) {
    sb.a(r#"<p class="sc-status" role="status"></p><div class="sc-act">"#)
        .a(r#"<button type="button" class="sc-share sc-icon" aria-label="Share image" title="Share image" hidden>"#)
        .a(icon(game_header::SHARE_PATH))
        .a(r#"</button><button type="button" class="sc-save sc-icon" aria-label="Save image" title="Save image">"#)
        .a(icon(DOWNLOAD_PATH))
        .a("</button>")
        .a(extra)
        .a("</div>");
}

/// A download arrow into a tray (the Replay card's old download button).
const CLOSE_PATH: &str = "M6 6l12 12M18 6 6 18";
const DOWNLOAD_PATH: &str = "M12 3v12m-5-5 5 5 5-5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4";

fn icon(d: &str) -> String {
    format!(r#"<svg viewBox="0 0 24 24" aria-hidden="true"><path d="{d}"/></svg>"#)
}

/// Playtime by platform for a game played on more than one: a bar of each platform's share (when any time is known) and a
/// legend in the Replay's platform colours.
fn split(sb: &mut String, d: &GameDetail, f: &CardFacts, both: bool) {
    if f.platforms.len() < 2 {
        return;
    }
    sb.a(r#"<div class="gc-pl">"#);
    let total: i32 = f.platforms.iter().map(|(_, m)| m).sum();
    if total > 0 {
        sb.a(r#"<div class="gc-bar">"#);
        for (p, m) in f.platforms.iter().filter(|(_, m)| *m > 0) {
            sb.a(format!(
                r#"<i style="flex:{m};background:{}"></i>"#,
                replay_page::colour(p)
            ));
        }
        sb.a("</div>");
    }
    sb.a("<ul>");
    for (p, m) in f.platforms.iter().take(SPLIT) {
        sb.a(format!(r#"<li><i style="background:{}"></i>"#, replay_page::colour(p)))
            .a(platform_icons::use_icon(p))
            .a("<span>")
            .a(esc(&d.game.platform_name(p, both)))
            .a("</span>");
        if *m > 0 {
            sb.a(r#"<span class="m">"#).a(fmt::minutes(*m)).a("</span>");
        }
        sb.a("</li>");
    }
    if f.platforms.len() > SPLIT {
        sb.a(format!(
            r#"<li class="more"><span>+ {} more</span></li>"#,
            f.platforms.len() - SPLIT
        ));
    }
    sb.a("</ul></div>");
}

/// The completion marks as medallions, the Playd marks the report uses for them: the trophy for 100% and the controller (or the
/// stacked collection mark) for a finished story. A game can earn both. The marks are inline, not `<use>`, so share-card.ts can trace
/// their paths.
fn awards(sb: &mut String, d: &GameDetail, zone: &Zone) {
    let perfect = d.game.manual_perfect || ach_view::distinct_lists(&d.ach).iter().any(|r| r.completed());
    let story = d.story.as_ref().filter(|s| s.result.state == StoryState::Finished);
    if !perfect && story.is_none() {
        return;
    }
    sb.a(r#"<div class="gc-aws">"#);
    if perfect {
        award(sb, "perfect", brand::PLAYD_TROPHY, "100%", "Complete".into());
    }
    if let Some(s) = story {
        let (mark, what) = if s.is_collection() {
            (brand::PLAYD_COLLECTION, "Collection")
        } else {
            (brand::PLAYD_COMPLETED, "Story")
        };
        let sub = match story_view::day(s.result.finished_at.as_deref(), zone) {
            Some(day) => format!("{what} · {}", fmt::date_label(day)),
            None => what.to_string(),
        };
        award(sb, "done", mark, "Completed", sub);
    }
    sb.a("</div>");
}

fn award(sb: &mut String, class: &str, mark: &str, title: &str, sub: String) {
    sb.a(format!(r#"<div class="gc-aw {class}"><span class="gc-bm">"#))
        .a(mark_svg(mark))
        .a(r#"</span><p class="gc-bl"><b>"#)
        .a(title)
        .a("</b><small>")
        .a(esc(&sub))
        .a("</small></p></div>");
}

/// A brand mark without its `<title>` (the medallion's words say it), hidden from assistive tech.
fn mark_svg(svg: &str) -> String {
    let svg = match (svg.find("<title>"), svg.find("</title>")) {
        (Some(a), Some(b)) => format!("{}{}", &svg[..a], &svg[b + "</title>".len()..]),
        _ => svg.to_string(),
    };
    if svg.contains("aria-hidden") {
        svg
    } else {
        svg.replacen("<svg ", r#"<svg aria-hidden="true" "#, 1)
    }
}

/// The numbers under the art: at most six, the ones this game has.
fn cells(d: &GameDetail, f: &CardFacts) -> Vec<(&'static str, String)> {
    let mut out = vec![];
    if d.planned_only() {
        out.push(("Status", "On Start Playing".to_string()));
        if let Some(r) = d.info().and_then(|i| i.release_date()) {
            out.push(("Release", fmt::date_label(r)));
        }
        return out;
    }
    if d.historical.is_some() {
        out.push(("Status", "Played".to_string()));
    } else if f.time != "–" {
        out.push(("Playtime", f.time.to_string()));
    }
    if f.days > 0 {
        out.push((
            if f.days == 1 { "Day played" } else { "Days played" },
            f.days.to_string(),
        ));
    }
    let lists: Vec<_> = ach_view::distinct_lists(&d.ach)
        .into_iter()
        .filter(|r| r.source != crate::goals::SOURCE)
        .collect();
    if !lists.is_empty() {
        let earned: i32 = lists.iter().map(|r| r.earned).sum();
        let total = match lists.as_slice() {
            [r] => r.total.map(|n| format!(" / {n}")).unwrap_or_default(),
            _ => String::new(),
        };
        out.push(("Achievements", format!("{earned}{total}")));
    }
    if let Some(s) = &d.goals {
        out.push(("Goals", format!("{} / {}", s.done(), s.goals.len())));
    }
    if let Some(day) = f.first {
        out.push(("First played", fmt::date_label(day)));
    }
    if let Some(day) = f.last {
        out.push(("Last played", fmt::date_label(day)));
    }
    out.truncate(6);
    out
}

/// The [`wait`] cover and [`actions`] buttons, on both cards' pages.
pub const ACTIONS_CSS: &str = r##"
@keyframes sc-in{from{opacity:0}to{opacity:1}}
.sc-box{position:relative}
.sc-wait{position:absolute;inset:0;z-index:2;display:grid;place-items:center;border-radius:28px;background:#0b0a10a6;cursor:progress;animation:sc-in 200ms steps(1,end)}
.sc-wait[hidden]{display:none}.sc-wait svg{display:block;margin:0;width:64px;height:64px}
.sc-status{min-height:1.4em;margin:10px 0 0;text-align:center;font-size:.9rem;color:#d8d3e3}
.sc-act{display:flex;gap:10px;justify-content:center;flex-wrap:wrap;margin-top:6px}
.sc-act button{border:0;border-radius:999px;padding:10px 18px;font:inherit;font-weight:700;cursor:pointer;background:#2b2934;color:#fff}
.sc-act .sc-share,.sc-act .sc-save{background:#fff;color:#18171e}.can-share .sc-act .sc-save{background:#2b2934;color:#fff}
.sc-act .sc-icon{width:50px;height:50px;padding:0;display:grid;place-items:center;border-radius:50%}
.sc-icon svg{width:22px;height:22px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.sc-act button[hidden]{display:none}.sc-act button:disabled{opacity:.55;cursor:wait}
@media(hover:hover){.sc-act button:hover{filter:brightness(1.12)}}
"##;

pub const CSS: &str = r##"
.sharecard{border:0;padding:0;background:none;color:#fff;max-width:calc(100vw - 24px);width:424px;max-height:calc(100dvh - 24px);overflow:auto}
.sharecard::backdrop{background:#0b0a10d9}
.scw{padding:12px}
.gcard{position:relative;isolation:isolate;overflow:hidden;background:linear-gradient(145deg,#5123cc,#96144e 72%,#c34318);border-radius:28px;padding:22px;box-shadow:0 20px 60px #0008;color:#fff;
 font:16px/1.4 Roboto,system-ui,-apple-system,"Segoe UI","Helvetica Neue",Arial,sans-serif;text-align:left}
.gcard::before{content:"";position:absolute;z-index:-1;inset:-40%;background:repeating-radial-gradient(circle at 85% 25%,transparent 0 17px,#ffffff12 18px 20px)}
.gcard::after{content:"";position:absolute;z-index:-1;inset:0;background:linear-gradient(#0000 35%,#0b0a1066)}
.gc-bd{position:absolute;z-index:-2;inset:0;width:100%;height:100%;object-fit:cover;opacity:.3}
.gc-h{display:flex;align-items:center;justify-content:space-between;gap:12px;font-size:1.05rem}
.gc-logo svg{display:block;width:84px;height:auto;--accent:#fff;--btnfg:#6a3cff;--text:#fff}
.gc-h b{display:inline-flex;align-items:center;gap:.35em;font-weight:800}
.gc-h .ci{display:block;width:1.3em;height:1.2em;fill:currentColor}.gc-h .ci.pw{width:2.2em}
.gc-g{display:flex;gap:18px;margin-top:18px;align-items:center}
.gc-po{position:relative;flex:none;display:inline-flex;align-items:center;justify-content:center;overflow:hidden;width:130px;aspect-ratio:2/3;border-radius:14px;background:#ffffff26;
 font-size:1.8rem;font-weight:800;box-shadow:0 6px 20px #0006;transform:rotate(-3deg)}
.gc-po img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.gc-po img[src^="/v1/android-icon/"]{object-fit:contain;background:#fff}
.gc-t{min-width:0}.gc-t p{margin:0}
.gc-n{font-size:1.5rem;line-height:1.15;font-weight:900;letter-spacing:-.02em;overflow-wrap:anywhere}
.gc-m{margin-top:6px!important;font-size:.9rem;font-weight:600;opacity:.85}
.gc-r{margin-top:10px!important;font-size:1.25rem;letter-spacing:.08em}
.gc-r .on{color:#ffce68}.gc-r .off{color:#ffffff4d}.gc-r .fav{color:#fc8198;margin-left:.3em}
.gc-aws{display:grid;gap:10px;margin-top:14px}
.gc-aw{display:flex;align-items:center;gap:10px;min-width:0}
.gc-bm{flex:none;display:grid;place-items:center;width:44px;height:44px;border-radius:50%;color:#1c1430;box-shadow:0 4px 14px #0005,inset 0 0 0 2px #fff6}
.gc-bm svg{width:30px;height:30px}
.perfect .gc-bm{background:#ffce68}.done .gc-bm{background:#85ecc0}
.gc-bl{display:grid;line-height:1.15;min-width:0}
.gc-bl b{font-size:1.05rem;font-weight:900;letter-spacing:-.01em}
.perfect .gc-bl b{color:#ffdb8a}.done .gc-bl b{color:#a6f3d2}
.gc-bl small{font-size:.78rem;font-weight:600;opacity:.85}
.gc-s{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;margin:20px 0 0;border-top:1px dashed #fff8;padding-top:16px}
.gc-s:empty{display:none}
.gc-pi{gap:.45em!important}
.gc-pl{margin-top:18px;border-top:1px dashed #fff8;padding-top:14px}
.gc-s:empty+.gc-pl{margin-top:20px}
.gc-bar{display:flex;gap:3px;height:8px;margin-bottom:10px}
.gc-bar i{min-width:6px;border-radius:4px}
.gc-pl ul{list-style:none;margin:0;padding:0;display:grid;gap:6px}
.gc-pl li{display:flex;align-items:center;gap:8px;font-weight:700;font-size:.95rem;min-width:0}
.gc-pl li>i{flex:none;width:10px;height:10px;border-radius:50%}
.gc-pl .ci{flex:none;width:1.15em;height:1.05em;fill:currentColor}.gc-pl .ci.pw{width:1.9em}
.gc-pl span{overflow-wrap:anywhere}.gc-pl .m{margin-left:auto;white-space:nowrap;opacity:.85;padding-left:10px}
.gc-pl .more span{opacity:.75;font-weight:600;padding-left:18px}
.gc-s div{min-width:0}.gc-s .gc-first{grid-column:1}
.gc-s dt{font-size:.75rem;text-transform:uppercase;letter-spacing:.1em;font-weight:700;opacity:.8}
.gc-s dd{margin:2px 0 0;font-size:1.3rem;font-weight:900;letter-spacing:-.02em;overflow-wrap:anywhere}
@media(max-width:380px){.gcard{padding:16px}.gc-po{width:104px}.gc-n{font-size:1.25rem}.gc-g{gap:14px}}
"##;
