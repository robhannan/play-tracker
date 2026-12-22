//! `report/Overview.kt`: the overview's shared marks (the brand symbols once per page), the Completed tile, the week
//! switch and the bottom dock.

use std::sync::LazyLock;

use super::ach_view;
use super::brand;
use super::html::Push;
use super::report_data::ReportData;
use super::want_to_play;
use super::web_scripts;
use crate::ach::story_results::StoryState;

/// Each SVG path appears just once even when the library holds hundreds of completed games.
fn symbol(id: &str, svg: &str) -> String {
    svg.replacen("<svg ", &format!(r#"<symbol id="{id}" "#), 1)
        .replace("</svg>", "</symbol>")
}

/// The dialog owns the single inline animation. Widgets reference its artwork with `<use>`.
pub const LOADER: &str = r##"<svg class="widget-loader" viewBox="0 0 100 100" role="img" aria-label="Loading"><use href="#playd-loading"/></svg>"##;

pub static RELOAD: LazyLock<String> = LazyLock::new(|| {
    [
        r#"<dialog id="reload" aria-label="Reloading Playd">"#,
        brand::PLAYD_LOADING,
        r#"</dialog>"#,
    ]
    .concat()
});

pub static MARKS: LazyLock<String> = LazyLock::new(|| {
    let finished = symbol("finished", brand::PLAYD_COMPLETED);
    let collection = symbol("collection-complete", brand::PLAYD_COLLECTION);
    let perfect = symbol("perfect", brand::PLAYD_TROPHY);
    let dlc = symbol("dlc-mark", brand::PLAYD_DLC);
    [
        r#"<svg width="0" height="0" aria-hidden="true" style="position:absolute"><defs>
        "#,
        &finished,
        &collection,
        &perfect,
        &dlc,
        r#"
        </defs></svg>"#,
    ]
    .concat()
});

pub const COLLECTION: &str = r##"<svg aria-hidden="true"><use href="#collection-complete"/></svg>"##;
pub const FINISHED: &str = r##"<svg aria-hidden="true"><use href="#finished"/></svg>"##;
pub const DLC: &str = r##"<svg aria-hidden="true"><use href="#dlc-mark"/></svg>"##;
pub const PERFECT: &str = r##"<svg aria-hidden="true"><use href="#perfect"/></svg>"##;

fn finished(data: &ReportData, id: i32) -> bool {
    data.story.get(&id).is_some_and(|s| s.state == StoryState::Finished)
}

pub fn completed_count(data: &ReportData, historical_completed: usize) -> usize {
    data.games.iter().filter(|g| finished(data, g.id)).count() + historical_completed
}

pub fn completion(sb: &mut String, data: &ReportData, completed: usize) {
    let perfect = data
        .games
        .iter()
        .filter(|g| g.manual_perfect || ach_view::perfect(data.ach.get(&g.id).map(Vec::as_slice)))
        .count();
    let completed = completed.to_string();
    let perfect = perfect.to_string();
    sb.a([
        r##"<div class="stat completed"><a href="#games" data-filter="w=f"><span class="muted">"##,
        FINISHED,
        r#"Completed</span>
            <strong>"#,
        &completed,
        r##"</strong></a><a href="#games" data-filter="c=done" class="perfect">"##,
        PERFECT,
        &perfect,
        r#" at 100%</a></div>"#,
    ]
    .concat());
}

pub const WEEK_SWITCH: &str = r#"<div class="week-toggle" role="group" aria-label="Week" hidden>
        <button type="button" aria-controls="this-week">This week</button>
        <button type="button" aria-controls="last-week">Last week</button></div>"#;

pub const JS: &str = web_scripts::OVERVIEW;

pub fn toolbar() -> String {
    fn icon(paths: &str) -> String {
        format!(
            r#"<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">{paths}</svg>"#
        )
    }
    fn link(id: &str, name: &str, svg: &str) -> String {
        format!(r##"<a href="#{id}" aria-label="{name}" title="{name}">{svg}</a>"##)
    }
    let home = icon(r#"<path d="M3 10 12 3l9 7v10H3Z"/><path d="M10 20v-7h4v7"/>"#);
    let discover = icon(r#"<circle cx="12" cy="12" r="10"/><path d="m16.5 7.5-2.8 6.2-6.2 2.8 2.8-6.2Z"/>"#);
    let settings = icon(
        r#"<path d="M10 2h4l.5 2.3 1.6.7 2-1.3 2.2 2.2-1.3 2 .7 1.6L22 10v4l-2.3.5-.7 1.6 1.3 2-2.2 2.2-2-1.3-1.6.7L14 22h-4l-.5-2.3-1.6-.7-2 1.3-2.2-2.2 1.3-2-.7-1.6L2 14v-4l2.3-.5.7-1.6-1.3-2 2.2-2.2 2 1.3 1.6-.7Z"/><circle cx="12" cy="12" r="3.5"/>"#,
    );
    let search = icon(r#"<circle cx="10.5" cy="10.5" r="7.5"/><path d="m16 16 5 5"/>"#);
    let links = [
        link("overview", "Home", &home),
        link("discover", "Discover", &discover),
        link("games", "Library", brand::PLAYD_GAMES),
        link("settings", "Settings", &settings),
    ]
    .concat();
    let close = icon(r#"<path d="M6 6l12 12M18 6 6 18"/>"#);
    let max = want_to_play::MAX_TITLE.to_string();
    format!(
        r#"<nav class="dock" aria-label="Report">
            <div>{links}</div>
            <button id="search-toggle" aria-label="Search IGDB" title="Search IGDB" aria-expanded="false" aria-controls="dock-search" hidden>{search}</button>
            <form id="dock-search" role="search" hidden>
              <input type="search" aria-label="Search IGDB" placeholder="Search IGDB" autocomplete="off" enterkeyhint="search" maxlength="{max}" required>
              <button type="submit" aria-label="Search">{search}</button>
              <button type="button" aria-label="Close search">{close}</button>
              <section aria-label="IGDB results" hidden><p role="status"></p><div id="search-hits"></div></section>
            </form>
            </nav>"#
    )
}

pub const CSS: &str = r##"
@media screen{
 html{scroll-padding-bottom:calc(96px + env(safe-area-inset-bottom))}
 main.report{padding-bottom:calc(108px + env(safe-area-inset-bottom))}
 /* A short loading view cannot scroll away the default section margin on fragment navigation. */
 .report>:is(#discover,#games){margin-top:0}
 .report[data-view=home]>:is(#discover,#games,#settings),
 .report[data-view=discover]>:not(#discover):not(footer),
 .report[data-view=games]>:not(#games):not(footer),
 .report[data-view=settings]>:not(#settings):not(footer){display:none}
 .dock{position:fixed;z-index:20;bottom:calc(16px + env(safe-area-inset-bottom));left:50%;transform:translateX(-50%);width:min(92%,420px);gap:8px;flex-wrap:nowrap}
 .dock>div,.dock>button,#dock-search,#dock-search section{background:var(--raised);border:1px solid var(--border);border-radius:999px;box-shadow:0 5px 20px #0003}
 .dock>div{display:flex;flex:1;padding:3px}
 .dock>div a,.dock>button{display:grid;place-items:center;color:var(--text);padding:0}
 .dock>div a{flex:1;height:48px;border:0;background:none}
 .dock>button{width:56px;height:56px}
 #dock-search{display:flex;align-items:center;width:100%;padding:4px 6px 4px 14px;transform-origin:right}
 #dock-search input,#dock-search button,.dock .search-hit{background:none;color:var(--text);border:0;box-shadow:none}
 #dock-search input{font-size:16px;padding:8px 4px}
 #dock-search button{display:grid;place-items:center;padding:0;width:46px;height:46px;flex:none}
 #dock-search section{position:absolute;inset:auto 0 calc(100% + 8px);max-height:min(58dvh,520px);overflow:auto;overscroll-behavior:contain;border-radius:20px;padding:6px;margin:0}
 #dock-search p{margin:10px;text-align:center}
 #dock-search p:empty{display:none}
 #dock-search .search-hit{display:flex;align-items:center;gap:12px;text-align:left;font-size:.95rem;width:100%;height:auto;padding:8px 10px;border-radius:14px}
 #dock-search .search-hit:is(:hover,:focus-visible){background:var(--accent-bg)}
 .search-hit .pick-cover{width:36px;height:48px;flex:none;border-radius:6px;font-size:.85rem}
 .search-hit b{overflow-wrap:anywhere}
 .search-hit small{margin-left:auto;color:var(--muted)}
 @media(prefers-reduced-motion:no-preference){#dock-search{animation:expand-search .2s ease-out}}
 @keyframes expand-search{from{clip-path:inset(0 0 0 calc(100% - 56px) round 28px)}to{clip-path:inset(0 round 28px)}}
 .dock svg{width:24px;height:24px}
 .dock a[href="#games"] svg{width:28px}
 .dock a[aria-current],.dock a:focus-visible{color:var(--accent);background:var(--accent-bg)}
 @media(hover:hover){.dock a:hover{color:var(--accent)}}
}
.report{padding:0 0 40px;--pad:4%}
.report>section,.report>.breakdown,.report>footer,.report>.banner,.report>.hero{margin-left:var(--pad);margin-right:var(--pad)}
.report>.hero{grid-template-columns:1.1fr 1.3fr 1fr 1fr;gap:0;margin-top:8px;margin-bottom:0;padding:14px 0 26px}
.report>.hero .stat,#heat,.report>section:not(#resolve):not(#sources),.breakdown section,.report .gc{border:0;border-radius:0;box-shadow:none;background:none;padding:0}
.report>.hero .stat{gap:6px;padding:0 12px 0 clamp(14px,2.4vw,30px);border-left:1px solid var(--border)}
.report>.hero .stat:first-child{padding-left:0;grid-column:auto;border:0}
.report>.hero .stat:last-child{padding-right:0}
.report>.hero .stat strong{font-size:clamp(1.24rem,2.6vw,1.87rem);letter-spacing:-.6px;font-weight:700}
.report>.hero .stat span{font-size:.76rem}
.trend{white-space:nowrap;font-weight:600}
.trend.up{color:var(--ok)}.trend.down{color:var(--bad)}
@media(prefers-color-scheme:dark){.trend.up{color:#7eddb6}.trend.down{color:#ff94a1}}
.report>.hero .stat .metric-icon,.stat.plat a>.muted,.completed .muted,.completed .perfect,.seal{display:flex;align-items:center;gap:6px}
.report>.hero .stat>span:first-child{font-weight:500;font-size:.83rem}
.report>.hero .stat svg,.seal svg{width:17px;height:16px;flex:none;color:var(--accent)}
.report>.hero .stat .perfect svg{color:var(--gold)}
.report .hero .stat a{display:flex;flex-direction:column;gap:6px;text-decoration:none;color:inherit}
@media(hover:hover){.report .hero .stat a:hover strong{color:var(--accent)}}
.report .hero .completed a.perfect{flex-direction:row;font-size:.77rem;color:var(--gold);align-items:center}
@media(hover:hover){.report .hero .completed a.perfect:hover{text-decoration:underline}}
.report .hero .completed .muted{font-size:.83rem}
.metric-icon svg,.play-week svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.report .stat.plat .bar{height:5px;margin-top:4px}
.report>#activity{border-top:1px solid var(--border)!important;padding:24px 0!important;margin-top:0;margin-bottom:0}
.report h2{font-size:clamp(1.2rem,2.5vw,1.52rem);letter-spacing:-.5px;font-weight:700}
.week-toggle{display:inline-flex;gap:3px;border-radius:32px;background:var(--raised);padding:4px}
.week-toggle button{border:0;border-radius:24px;background:none;color:var(--muted);font-size:.77rem;padding:8px 14px}
.week-toggle button[aria-pressed=true]{background:#714dd6;color:white}
.breakdown section{margin:0}
.breakdown section h2{font-size:.88rem;letter-spacing:0;margin:8px 0 14px}
.breakdown:has(.week-toggle:not([hidden])) section h2{font-size:0;gap:0;color:var(--muted)}
.breakdown section h2 .sub,.breakdown section h2 .total{font-size:.8rem;font-weight:400;margin:0}
.breakdown section h2 .total:before{content:" · ";white-space:pre}
.fx [data-shortcut=finished] svg{color:var(--ok)}
.gbadge svg{width:15px;height:13px;color:inherit}
.breakdown{margin-top:16px;padding-bottom:24px;border-bottom:1px solid var(--border)}.breakdown summary{font-weight:600}.breakdown[open] summary{margin-bottom:16px}
#heat{position:relative;gap:10px}
#heat>.muted:first-child{font-size:.84rem}
.hm-y i{border-radius:3px}.hm-y,.hm-m{gap:clamp(1px,.32vw,4px)}
.report .glist{display:block}
.report .gc{border-top:1px solid var(--border);padding:13px 0;align-items:center}
.report .gc .tile{width:42px;height:62px;border-radius:7px}
.report .gb{display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:center;gap:5px 10px}
.report .gh{display:contents}.report .gt{grid-area:1/2/3/3}
.report .gbadge,.report .gm{grid-column:1;margin:0}
.report .gb>.bar{grid-column:1/-1;height:5px;margin:2px 0}
.report .gm:not([open])+.bar{display:none}
.report .gc .gbadge{display:flex;align-items:center;flex-wrap:wrap;gap:5px}
.report .gc .gbadge .sty{margin:0}
@media(min-width:661px){
 .report .gb{grid-template-columns:minmax(0,1fr) auto auto}
 .report .gt{grid-area:1/3/3/4;min-width:84px}
 .report .gbadge{grid-area:1/2/3/3}
 .report .gm[open]{grid-column:1/-1;grid-row:3}
}
.report .gname{font-size:.96rem}
.report .manual-platforms,.report .gm summary{display:flex;align-items:center;flex-wrap:wrap;list-style:none;color:var(--muted);font-size:.8rem}
.report .gm summary::-webkit-details-marker{display:none}
.report .gm summary:after{content:"›";transform:rotate(90deg);margin-left:7px}
.report .gm[open] summary:after{transform:rotate(-90deg)}
.report .gm .ci{width:15px;height:15px;vertical-align:-3px;fill:currentColor}
.report .gm .pw{width:25px}
/* Games and Discover share the page heading, disclosure rows and cover proportions. */
:is(#discover,#games){--poster-ratio:calc(264 / 374);--poster-radius:10px;--poster-gap:14px;--thumb-width:48px;--thumb-radius:6px;--row-gap:12px;--row-pad:10px}
:is(#discover,#games,#settings)>h2{font-size:var(--page-title)}
#settings>h3{margin:24px 0 8px;font-size:1.16rem;letter-spacing:-.3px}
#settings .cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,375px),1fr));gap:14px;align-items:start}
#settings .card{background:var(--surface);border:0;border-radius:var(--panel);padding:18px}
#settings .card h3{flex-wrap:wrap;align-items:center;font-size:1rem}
#settings .pill{margin-left:auto}
#settings .card p{color:var(--muted);line-height:1.55}
#settings .card .err{color:var(--bad)}
#settings .signin-btn{margin:10px 0}
#settings .source-icon{float:left;display:grid;place-items:center;width:24px;height:24px;margin-right:8px}
.source-icon svg{width:20px;height:20px;fill:var(--pf)}
#sources{margin:0}
#sources>.cards{gap:0;display:block;background:var(--surface);border-radius:var(--panel);padding:0 18px}
#sources .cards>.card{border-radius:0;padding:16px 0;background:none}
#sources .cards>.card+.card{border-top:1px solid var(--border)}
#sources .cards>.card>p{font-size:.82rem}
#settings .diagnostic summary{color:var(--bad);font-size:.86rem}
#settings .diagnostic{margin-bottom:-8px}
#settings .diagnostic[open]{margin-bottom:6px}
.dismissed summary span{background:var(--raised);color:var(--muted);font-size:.8rem;font-weight:600;padding:2px 8px;border-radius:20px;letter-spacing:0;font-variant-numeric:tabular-nums}
.dismissed,#games>:is(.guide,.merge){margin:24px 0 16px;border-block:1px solid var(--border)}
.dismissed summary,#games>:is(.guide,.merge)>summary{display:flex;align-items:center;gap:10px;list-style:none;color:var(--text);font-size:1rem;font-weight:600;min-height:56px}
.dismissed summary::-webkit-details-marker,#games>:is(.guide,.merge)>summary::-webkit-details-marker{display:none}
#games>:is(.guide,.merge)>summary:after{content:"";width:7px;height:7px;margin:0 5px 4px auto;border:solid var(--muted);border-width:0 2px 2px 0;transform:rotate(45deg)}
#games>:is(.guide,.merge)[open]>summary:after{transform:rotate(225deg);margin-bottom:-4px}
#totals .gc{position:relative;gap:var(--row-gap);padding:var(--row-pad) 0;align-items:flex-start}
#totals:not(.covers) .gb{min-height:calc(var(--thumb-width) / var(--poster-ratio));align-content:center}
#totals .tile,#totals .gl:before{width:var(--thumb-width);height:auto;aspect-ratio:var(--poster-ratio);border-radius:var(--thumb-radius)}
#totals .gname,#discover :is(.discover-strip,.discover-chart) b{font-size:.88rem;font-weight:900}
#totals .gt:not(.unk){letter-spacing:-.02em}
#totals .manual-platforms,#totals .gm summary{min-height:26px}
.report .gm [role=img]{display:inline-flex;align-items:center;color:var(--pf);font-size:12px;font-weight:800;letter-spacing:-.3px;margin-right:7px;line-height:15px}
#totals .gm[open] summary{margin-bottom:6px;color:var(--accent)}
#totals .gbadge :is(.sty,.ach){padding:3px 8px;gap:4px;white-space:normal}
#totals .gbadge svg{flex:none}
#totals .gbadge :is(.ach.done,.sty:not(.pending)){border-color:transparent;font-weight:650}
#totals .gl:before{content:"";position:absolute;top:var(--row-pad);left:0}
#totals .gl:focus-visible:before{outline:2px solid var(--accent);outline-offset:2px}
@media(hover:hover){#totals .gc:has(.gl:hover) .tile{box-shadow:0 0 0 2px var(--accent)}}
#games:has(.library-stats)>h2{margin-bottom:3px}
.library-stats{display:flex;align-items:center;gap:6px 10px;flex-wrap:wrap;font-size:.85rem;margin:0 0 16px;font-variant-numeric:tabular-nums}
.library-stats span+span:before{content:"·";margin-right:10px}
#spotlights{position:relative;overflow:hidden;border-radius:18px;margin-bottom:20px}
#spotlights .library-spotlight{margin:0;touch-action:pan-y pinch-zoom;user-select:none;-webkit-user-select:none}
#spotlights .spotlight-copy strong{padding-right:104px}
.spotlight-dots{display:flex;position:absolute;right:8px;top:10px;border-radius:24px;background:#0c091880}
.spotlight-dots button{display:grid;place-items:center;background:none;border:0;padding:0;width:26px;height:34px;border-radius:22px}
.spotlight-dots button:before{content:"";width:7px;height:7px;border-radius:8px;background:#ffffff9e}
.spotlight-dots [aria-pressed=true]:before{width:17px;background:white}
.spotlight-dots button:focus-visible{outline-color:white;outline-offset:-2px}
.library-spotlight{position:relative;isolation:isolate;overflow:hidden;border-radius:18px;background:linear-gradient(120deg,#17132b,#594588);color:white;margin:0 0 20px}
.library-spotlight>img,.library-spotlight:before{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;object-position:42% center;z-index:-2}
.library-spotlight>.blurred{filter:blur(16px);transform:scale(1.15)}
.library-spotlight:before{content:"";background:linear-gradient(90deg,#0c0918ed,#0c091855 48%,#0c091811),linear-gradient(0deg,#090715ae,transparent 55%);z-index:-1}
.library-spotlight a{display:block;color:inherit;text-decoration:none}
.library-spotlight a:focus-visible{outline-offset:-4px}
.spotlight-copy{display:flex;flex-direction:column;align-items:start;justify-content:space-between;gap:14px;padding:clamp(18px,3.5vw,36px);min-height:clamp(190px,30vw,290px)}
.spotlight-copy strong{text-transform:uppercase;letter-spacing:1.6px;font-size:.75rem;color:#d4caff}
.spotlight-copy>span{font-size:clamp(1.65rem,4vw,3rem);font-weight:750;letter-spacing:-.04em;line-height:1.08;max-width:75%}
.spotlight-copy .hblogo{display:block;width:auto;height:auto;max-width:min(50vw,340px);max-height:clamp(80px,13vw,140px);filter:drop-shadow(0 2px 6px #0007)}
.spotlight-meta{display:flex;align-items:center;gap:6px;flex-wrap:wrap;font-size:.84rem;font-weight:600;text-shadow:0 1px 4px #000}
.spotlight-meta svg{width:18px;height:16px;fill:currentColor}
.spotlight-meta .ach,#totals.covers .ach{color:white;background:#161321eb;border:0;padding:3px 8px;text-shadow:none}
.spotlight-meta .ach.done,#totals.covers .ach.done{color:#ffdb83}
.spotlight-meta .ach i,#totals.covers .ach i{--accent:#bbaaff;--border:#585567}
@media screen{
 #totals.covers{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(145px,100%),1fr));gap:24px var(--poster-gap);align-items:start}
 #totals.covers .gc{display:block;border:0;padding:0}
 #totals.covers .tile,#totals.covers .gl:before{width:100%;top:0;border-radius:var(--poster-radius)}
 #totals.covers .gbadge{position:absolute;inset:0 0 auto;aspect-ratio:var(--poster-ratio);padding:8px;pointer-events:none;flex-flow:column nowrap;align-items:flex-start;justify-content:flex-end}
 #totals.covers .ach{margin-bottom:auto}
 #totals.covers .sty{background:#161321eb;color:#80edbd;border:0}
 #totals.covers .sty.pending{color:white}
 #totals.covers .tile{box-shadow:0 3px 9px #0002;font-size:1.8rem;background-image:linear-gradient(145deg,#ffffff12,#0003)}
 #totals.covers .tile i.warn{--wb:24px;right:8px;top:8px}
 #totals.covers .gb{display:flex;align-items:flex-start;gap:4px;margin-top:8px}
 #totals.covers .gt{font-size:.8rem;font-weight:400;color:var(--muted);max-width:none;min-width:0;text-align:left}
 #totals.covers .gm{width:100%;order:1}
 #totals.covers .bar{width:100%;order:2}
}
@media(max-width:360px){
 #totals.covers{grid-template-columns:repeat(2,minmax(0,1fr));column-gap:12px}
}
@media(max-width:660px){
 .report>.hero{grid-template-columns:1fr 1fr;row-gap:18px;padding-top:0}
 .report>.hero .stat:nth-child(3){padding-left:0;border:0}
 .report>.hero .stat span{font-size:.71rem}
 .report>.hero .stat>span:first-child{font-size:.79rem}
 .week-toggle button{padding:8px 10px;font-size:.72rem}
 .hm-y i{border-radius:1px}
 #totals:not(.covers) .gbadge{grid-column:1/-1;grid-row:2}
 #totals:not(.covers) .gm{grid-column:1/-1}
 #totals:not(.covers) .gbadge+.gm{grid-row:3}
 #totals:not(.covers) .gt{grid-row:1;align-self:start}
 .report .gt{white-space:normal;max-width:100px;font-size:.86rem}
 .report .gm[open]{grid-column:1/-1;grid-row:3}
}
@media print{.week-toggle{display:none}.breakdown section[hidden]{display:block!important}}
"##;
