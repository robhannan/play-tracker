//! `report/GameHeader.kt`: The game page header, shortcuts, platform selection and preferences.

use super::{
    ach_view, brand, game_key,
    html::{self, Push, esc},
    igdb_view, overview, played_platforms,
    report_data::{GameDetail, fmt},
    want_to_play::WantToPlay,
};
use crate::{
    ach::story_results::StoryState,
    prefs::{GamePrefs, Pref},
    zone::LocalDate,
};
use std::sync::LazyLock;

fn icon(path: &str) -> String {
    format!(r#"<svg aria-hidden="true" viewBox="0 0 24 24"><path d="{path}"/></svg>"#)
}

const CALENDAR: &str = "M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2ZM7 3v4M17 3v4M3 10h18";

pub static CLOCK: LazyLock<String> = LazyLock::new(|| icon("M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2"));
pub static CALENDAR_ICON: LazyLock<String> = LazyLock::new(|| icon(CALENDAR));
pub static CALENDAR_CHECK: LazyLock<String> = LazyLock::new(|| icon(&format!("{CALENDAR}M9 15.5l2 2 4-4")));
pub static STAR: LazyLock<String> =
    LazyLock::new(|| icon("M12 2l3.2 6.5 7.2 1-5.2 5.1 1.2 7.1L12 18.3l-6.4 3.4 1.2-7.1-5.2-5.1 7.2-1Z"));
pub static HEART: LazyLock<String> =
    LazyLock::new(|| icon("M12 21S2 15 2 8.5C2 3 8 1 12 6 16 1 22 3 22 8.5 22 15 12 21 12 21Z"));

pub const PREFERENCE_CSS: &str = r#"
.pref-spark{position:absolute;pointer-events:none;width:5px;height:9px;background:currentColor;
 clip-path:polygon(50% 0,65% 35%,100% 50%,65% 65%,50% 100%,35% 65%,0 50%,35% 35%)}
"#;

static CUP: LazyLock<String> =
    LazyLock::new(|| icon("M6 3h12v6a6 6 0 0 1-12 0ZM6 5H2q0 7 5 7M18 5h4q0 7-5 7M12 15v5M8 21h8"));
static HISTORY: LazyLock<String> = LazyLock::new(|| icon("M3 4v6h6M3 10a9 9 0 1 1 2 8M12 7v5l3 2"));
static VIDEO: LazyLock<String> =
    LazyLock::new(|| icon("M2 12Q2 5 5 5Q12 4 19 5Q22 5 22 12T19 19Q12 20 5 19Q2 19 2 12ZM10 9v6l5-3Z"));
/// The share mark (also on the share card's share button).
pub(crate) const SHARE_PATH: &str = "M8 11 16 6M8 13l8 5M8 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0M22 5a3 3 0 1 1-6 0 3 3 0 1 1 6 0M22 19a3 3 0 1 1-6 0 3 3 0 1 1 6 0";
static SHARE: LazyLock<String> = LazyLock::new(|| icon(SHARE_PATH));

pub fn render(
    sb: &mut String,
    d: &GameDetail,
    platform: &str,
    platforms: &[String],
    time: &str,
    last: Option<LocalDate>,
) {
    let g = &d.game;
    let art = d.art.as_ref();
    let bd = art.and_then(|a| a.backdrop.as_ref());
    let logo = art.and_then(|a| a.logo.as_ref());
    let all = ach_view::distinct_lists(&d.ach);
    let lists: Vec<_> = all.iter().filter(|r| r.source != crate::goals::SOURCE).collect();
    let info = d.info();
    let key = d
        .historical
        .as_ref()
        .map(|h| h.page_key())
        .or_else(|| game_key::link_key(g))
        .as_ref()
        .map(html::key_str)
        .unwrap_or_default();
    let saved = d.prefs.set.iter().map(|p| p.wire()).collect::<Vec<_>>().join(" ");
    sb.a(format!(
        r#"<div class="gamehead" data-key="{}" data-saved="{saved}">"#,
        esc(&key)
    ));
    if let Some(b) = bd {
        sb.a(format!(
            r#"<img class="bdimg" src="{}" width="{}" height="{}" alt="" aria-hidden="true"{}>"#,
            esc(&b.src),
            b.width,
            b.height,
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    sb.a(r#"<nav class="crumbs" aria-label="Game">"#)
        .a(html::BACK)
        .a(brand::PLAYD_LOGO)
        .a(r#"<button id="share" aria-label="Share game">"#)
        .a(&*SHARE)
        .a(r#"<span>Share</span></button></nav><section class="band "#)
        .a(html::pcls(platform))
        .a(if bd.is_some() || logo.is_some() { " hasbd" } else { "" })
        .a(r#""><div class="poster">"#);
    html::tile(
        sb,
        &g.name,
        platform,
        true,
        art.and_then(|a| a.tile()),
        art.and_then(|a| a.attention),
    );
    if g.manual_perfect {
        sb.a(r##"<a class="seal perfect" href="#perfectctl" title="Marked by hand" aria-haspopup="dialog">"##)
            .a(brand::PLAYD_TROPHY)
            .a("100%</a>");
    } else if all.iter().any(|r| r.completed()) {
        sb.a(r#"<a class="seal perfect" href=""#)
            .a(if lists.iter().any(|r| r.completed()) {
                "#achievements"
            } else {
                "#goals"
            })
            .a("\">")
            .a(brand::PLAYD_TROPHY)
            .a("100%</a>");
    } else if let Some(s) = d.story.as_ref().filter(|s| s.result.state == StoryState::Finished) {
        sb.a(r#"<a class="seal" href=""#)
            .a(if d.goals.as_ref().is_none_or(|s| s.story().is_empty()) {
                "#story"
            } else {
                "#goals"
            })
            .a("\">")
            .a(if s.is_collection() {
                overview::COLLECTION
            } else {
                overview::FINISHED
            })
            .a("Completed</a>");
    }
    sb.a(r#"</div><div class="bt">"#);
    if let Some(l) = logo {
        let w = 280.min(l.width).min((l.width * 90 / l.height.max(1)).max(1));
        let h = ((w as f64 * l.height as f64 / l.width.max(1) as f64).round() as i32).max(1);
        sb.a(format!(
            r#"<h1 class="logoh"><img class="logo" src="{}" width="{w}" height="{h}"{} alt="{}"></h1>"#,
            esc(&l.src),
            html::img_attrs(html::ON_ERROR_LOGO),
            esc(&g.name)
        ));
    } else {
        sb.a("<h1>").a(esc(&g.name)).a("</h1>");
    }
    if let Some(i) = info {
        if !i.developers.is_empty() {
            sb.a("<p>Developed by <b>")
                .a(esc(&i.developers.join(", ")))
                .a("</b></p>");
        }
        let meta = i
            .release_date()
            .map(|d| d.year.to_string())
            .into_iter()
            .chain(i.genres.iter().take(2).cloned())
            .collect::<Vec<_>>();
        if !meta.is_empty() {
            sb.a("<p>").a(esc(&meta.join(" · "))).a("</p>");
        }
    }
    let trailer = info.and_then(|i| i.trailers.first());
    if let Some(h) = &d.historical {
        sb.a("<p>Played · Time unknown</p>");
        played_platforms::edit_button(
            sb,
            h,
            &info
                .into_iter()
                .flat_map(|i| i.releases.iter().map(|r| r.0))
                .collect::<Vec<_>>(),
        );
        // The same toolbar as a tracked game's: the story card stands in for Play history, and the menu holds what the
        // page can change about a game added by hand.
        sb.a(r##"<div class="tools"><a href="#story">"##)
            .a(&*CALENDAR_CHECK)
            .a(" Story completion</a>");
        play_again(sb, d);
        trailer_button(sb, trailer);
        sb.a(r##"<details class="more"><summary aria-label="More actions">•••</summary><div><a href="#art" aria-haspopup="dialog">Change artwork</a>"##)
            // Unmarks it as Discover's Played list does (game-header.ts). Asked in the menu, not with `confirm()`.
            .a(format!(
                r#"<button type="button" class="quiet" data-unplay="{}">Remove from played</button><span class="unplay-ask" role="group" aria-label="Remove from played" hidden>Remove? <button type="button" class="quiet" data-unplay-yes>Remove</button><button type="button" class="quiet" data-unplay-no>Cancel</button></span>"#,
                h.igdb_id
            ))
            .a("</div></details></div></div>");
    } else if d.planned_only() {
        let mut w = d.wanted.clone().unwrap();
        if info.and_then(|i| i.release_date()).is_none()
            && let Some(y) = w.year
        {
            sb.a(format!("<p>{y}</p>"));
        }
        sb.a(r#"<div class="tools saved-tools" role="group" aria-label="Start Playing">"#);
        if let Some(t) = trailer {
            sb.a(format!(r#"<a href="https://www.youtube.com/watch?v={}" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">{} Watch trailer</a>"#,esc(&t.video_id),*VIDEO));
        } else {
            sb.a("<span>In Start Playing</span>");
        }
        w.add = false;
        html::want_button(sb, &w, true);
        sb.a("</div></div>");
        igdb_view::summary(sb, info);
        sb.a("</section></div>");
        return;
    } else {
        if !platforms.is_empty() {
            played_platforms::tracked_header(sb, d, platforms);
        }
        sb.a(r#"<div class="metrics"><span><small>Playtime</small>"#)
            .a(&*CLOCK)
            .a(esc(time))
            .a("</span>");
        if let Some(day) = last {
            sb.a("<span><small>Last played</small>")
                .a(&*CALENDAR_ICON)
                .a(fmt::date_label(day))
                .a("</span>");
        }
        if !lists.is_empty() {
            let total = match lists.as_slice() {
                [r] => r.total.map(|n| format!(" / {n}")).unwrap_or_default(),
                _ => String::new(),
            };
            sb.a(r##"<a href="#achievements"><small>Achievements</small>"##)
                .a(&*CUP)
                .a(lists.iter().map(|r| r.earned).sum::<i32>().to_string())
                .a(total)
                .a("</a>");
        }
        if let Some(s) = &d.goals {
            sb.a(format!(
                r##"<a href="#goals"><small>Goals</small>{}{} / {}</a>"##,
                *CUP,
                s.done(),
                s.goals.len()
            ));
        }
        sb.a(r##"</div><div class="tools"><a href="#history">"##)
            .a(&*HISTORY)
            .a(" Play history</a>");
        play_again(sb, d);
        trailer_button(sb, trailer);
        sb.a(r#"<details class="more"><summary aria-label="More actions">•••</summary><div>"#);
        if !g.keys.is_empty() {
            sb.a(r##"<a href="#storyctl" aria-haspopup="dialog">Edit story completion</a><a href="#perfectctl" aria-haspopup="dialog">Edit 100% completion</a>"##)
                .a(r##"<a href="#goalsctl" aria-haspopup="dialog">"##)
                .a(if d.goals.is_none() { "Track goals" } else { "Edit goals" })
                .a("</a>");
        }
        sb.a(r##"<a href="#art" aria-haspopup="dialog">Change artwork</a><a href="#igdb" aria-haspopup="dialog">Manage game details</a>"##)
            .a(r##"<a href="#keys" aria-haspopup="dialog">Manage linked platforms</a>"##);
        if !g.keys.is_empty() {
            sb.a(r##"<a href="#merge" aria-haspopup="dialog">Merge with another game</a>"##);
        }
        sb.a(r##"<a href="#platform-facts">View source data</a>"##);
        sb.a("</div></details></div></div>");
    }
    sb.a(r#"<div class="rating" role="group" aria-label="Your rating and favourite">"#);
    for n in 1..=5 {
        preference(sb, Pref::Rating, &format!("Rate {n} out of 5"), &STAR, &d.prefs, n);
    }
    preference(sb, Pref::Favourite, "Favourite", &HEART, &d.prefs, 1);
    sb.a("</div>");
    igdb_view::summary(sb, info);
    sb.a(r#"</section></div><div class="toast" role="status" aria-live="polite"></div>"#);
}

/// Play again: puts a played game on Start Playing, or takes it off. game-header.ts shows the change at once and posts
/// `/v1/want`; a game already there sends its saved pick, so the drop matches it.
fn play_again(sb: &mut String, d: &GameDetail) {
    let on = d.wanted.is_some();
    let mut choice = d.wanted.clone().unwrap_or_else(|| WantToPlay {
        igdb_id: d.art.as_ref().and_then(|a| a.igdb_id),
        cover_id: d.historical.as_ref().and_then(|h| h.cover_id.clone()),
        year: d.info().and_then(|i| i.release_date()).map(|r| r.year),
        ..WantToPlay::new(&d.game.name)
    });
    choice.add = true;
    sb.a(format!(
        r#"<button id="playagain" data-choice="{}" aria-label="Play again" title="Play again · {}" aria-pressed="{on}">{}</button>"#,
        esc(&choice.payload_text()),
        if on { "On Start Playing" } else { "Add to Start Playing" },
        brand::PLAYD_REPLAY
    ));
}

fn trailer_button(sb: &mut String, trailer: Option<&crate::igdb::meta::IgdbTrailer>) {
    if let Some(t) = trailer {
        sb.a(format!(r#"<a aria-label="Watch trailer" title="Watch trailer" href="https://www.youtube.com/watch?v={}" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">{}</a>"#,esc(&t.video_id),*VIDEO));
    }
}

fn preference(sb: &mut String, p: Pref, label: &str, icon: &str, prefs: &GamePrefs, value: i32) {
    sb.a(format!(r#"<button data-pref="{}" value="{value}" aria-label="{label}" title="{label}" aria-pressed="{}">{icon}</button>"#,p.wire(),prefs.is_selected(p,value)));
}

pub const CSS: &str = r##"
.gamehead{position:relative;z-index:1;isolation:isolate;background:#16151a;color:#fff;--text:#fff;--muted:#c3bfcc;--accent:#b59cff;--btnfg:#18171e;border-radius:20px;margin-bottom:20px;padding:0 5% 28px}
.bdimg{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;border-radius:inherit;filter:blur(24px);clip-path:inset(0 round 20px);opacity:.32;z-index:-2}
.gamehead:before{content:"";position:absolute;inset:0;border-radius:inherit;z-index:-1;background:linear-gradient(#16151a44,#16151a)}
.crumbs{display:grid;grid-template-columns:1fr auto 1fr;align-items:center;padding:16px 0 24px}
.crumbs>svg{width:90px;height:auto}
.gamehead button,.gamehead .back,.tools a,.devices,.metrics a,.tools summary{border:0;background:none;color:inherit;text-decoration:none;display:inline-flex;align-items:center;justify-content:center;gap:7px;padding:0;min-height:38px}
.crumbs .back{justify-self:start}#share{justify-self:end}
@media(hover:hover){.crumbs button:hover,.tools button:hover,.gamehead a:hover,.tools summary:hover{color:var(--accent)}}
.band{display:grid;grid-template-columns:31% minmax(0,1fr);grid-template-rows:auto auto 1fr;column-gap:6%;background:none;border:0;padding:0;margin:0;box-shadow:none}
.poster{position:relative;grid-row:1/3;align-self:center}
.poster .tile.big{width:100%;height:auto;border-radius:20px;font-size:3rem;box-shadow:0 12px 36px #0005}
.poster .tile.art.big img{position:static;height:auto}
.poster .tile.big:not(.art),.poster .tile.art.na{aspect-ratio:2/3;margin:auto;background:linear-gradient(145deg,var(--pf),color-mix(in srgb,var(--pf),#151418 30%));font-size:clamp(3rem,12vw,5rem)}
.seal{position:absolute;left:50%;bottom:0;transform:translate(-50%,50%);display:flex;align-items:center;gap:5px;background:#85ecc0;color:#18171e;font-size:11px;text-transform:uppercase;font-weight:800;letter-spacing:.35px;padding:4px 10px;border-radius:22px;text-decoration:none;box-shadow:0 3px 12px #0003}
@media(hover:hover){.gamehead .seal:hover{color:#5135a4}}.seal.perfect{background:#ffce68}.seal svg{width:18px;height:16px}
.bt{align-self:center;grid-area:1/2}
.band h1{font-size:clamp(1.6rem,3vw,2.3rem);line-height:1.16;margin:0 0 12px}
.logo{display:block;max-width:100%;height:auto;object-fit:contain;filter:drop-shadow(0 1px 5px #0009)}
/* Steam fallback logos can be black on transparent: a thin light outline and soft glow keep them readable without washing out their colours. */
.logo[src*=".steamstatic.com/"]{filter:drop-shadow(0 0 .7px #fffd) drop-shadow(0 0 5px #fff4) drop-shadow(0 1px 4px #0006)}
.band p{color:var(--muted);margin:3px 0}.band .sumw{line-height:1.5}.band b{color:#fff}
.band .devices{max-width:100%;min-height:44px}
.metrics,.rating,.tools{display:flex;align-items:center}
.metrics{gap:12px 6%;margin:12px 0 22px;font-size:clamp(.94rem,2vw,1.28rem);font-weight:650;flex-wrap:wrap}
.metrics>*{display:inline-flex;gap:7px;align-items:center;position:relative;padding-top:21px}
.metrics a{padding-top:21px;min-width:6em;justify-content:flex-start}.metrics small{position:absolute;top:0;left:0;color:var(--muted);font-size:.76rem;font-weight:500}
.metrics svg,.tools svg,.rating svg,#share svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round;width:20px;height:20px;flex:none}
.metrics svg{color:var(--accent)}.metrics a svg{color:#ffce68}
.tools{max-width:368px;background:#ffffff12;border-radius:40px;padding:7px;justify-content:space-between}
.tools>a:first-child{background:#714dd6;border-radius:30px;width:48%;font-size:.86rem;font-weight:600;color:#fff}
@media(hover:hover){.tools>a:first-child:hover{background:#825dea}}
.tools>*{width:16%}.tools summary{width:100%;cursor:pointer;letter-spacing:2px}.tools summary::-webkit-details-marker{display:none}
.tools.saved-tools{margin-top:18px;font-size:.86rem}
.played-edit+.tools{margin-top:14px}
.tools.saved-tools>:first-child{width:60%;text-align:center}
.saved-tools>span{color:var(--muted)}
.tools .edit{margin:0;gap:0}.tools .msg:empty{display:none}
.saved-tools .edit{width:40%;justify-content:center}
.saved-tools button.quiet{width:100%;color:#fff;font-size:inherit}
@media(hover:hover){.saved-tools button.quiet:hover{color:var(--accent)}}
.more{position:relative}.more>div{position:absolute;right:0;top:100%;z-index:2;background:#292730;border:1px solid #ffffff30;border-radius:14px;padding:6px;box-shadow:0 6px 20px #0006;width:228px}
.more a,.more button.quiet{display:flex;justify-content:flex-start;padding:0 10px;font-size:.88rem}
.more [hidden]{display:none}.more .unplay-ask{display:flex;align-items:center;padding-left:10px;font-size:.88rem;color:var(--muted)}
.more .unplay-ask button.quiet{color:var(--text);font-weight:600}.more .unplay-ask [data-unplay-yes]{color:#ff8fa3}
.rating{grid-area:3/1;justify-content:center;margin-top:18px;align-self:start}
.rating button{position:relative;width:min(16%,38px)}
.gamehead [data-pref][aria-pressed=true] svg{fill:currentColor}
#playagain svg{width:22px;height:22px}#playagain path[stroke-width]{stroke-width:7}.gamehead #playagain[aria-pressed=true]{color:#b49cff}
[data-pref=favourite]{margin-left:4px}.gamehead [data-pref=favourite][aria-pressed=true]{color:#fc8198}
.band>.sum1,.band>.sumw{grid-area:2/2/4;margin:20px 0 0;align-self:start}
.gamehead [data-pref=rating][aria-pressed=true]{color:#ffce68}
/* The error note: a small pill at the bottom of the screen, shown only when a choice couldn't be saved. */
.toast{position:fixed;left:50%;bottom:calc(20px + env(safe-area-inset-bottom));z-index:50;width:max-content;max-width:calc(100vw - 32px);box-sizing:border-box;
 padding:10px 18px;border-radius:999px;background:#2b2934f2;border:1px solid #ff5d7880;box-shadow:0 8px 24px #0008;color:#fff;font-size:.9rem;font-weight:600;
 opacity:0;pointer-events:none;transform:translate(-50%,8px);transition:opacity .2s,transform .2s}
.toast.on{opacity:1;transform:translate(-50%,0)}
@media(prefers-reduced-motion:reduce){.toast{transition:opacity .2s;transform:translate(-50%,0)}}
@media(max-width:700px){
 .gamehead{padding:0 4% 20px}.band{display:flex;flex-direction:column;text-align:center}
 .crumbs{padding:8px 0 12px}.crumbs>svg{width:72px}.crumbs .back,#share{font-size:0;gap:0;min-width:38px}
 .crumbs .back svg{width:22px;height:22px}
 .poster{width:min(78%,300px);margin-bottom:14px}.poster:has(.seal){margin-bottom:22px}
 .bt{width:100%}.band h1{font-size:1.5rem}.logo,.tools{margin:auto}
 .band p{font-size:.87rem}.metrics{justify-content:center;gap:10px 4%;margin:6px 0 16px;font-size:.88rem}
 .metrics svg{width:16px;height:16px}.metrics>*{gap:4px}
 .metrics a{justify-content:center;min-width:5.3em}
 .metrics small{left:50%;transform:translateX(-50%);white-space:nowrap;font-size:.7rem}
 .rating{align-self:center;width:220px;margin-top:10px}
 .band>.sum1,.band>.sumw{text-align:left;margin-top:10px}
}
"##;
