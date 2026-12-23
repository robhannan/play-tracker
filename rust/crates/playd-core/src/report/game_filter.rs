//! `report/GameFilter.kt`: the Library's filter controls and each card's `data-*` attributes the filter script reads.

use super::art_view::GameArt;
use super::html::{self, Push, esc};
use super::report_data::{ReportTotal, StoryBrief, fmt};
use super::{ach_view, bulk_played_view, igdb_view, overview, played_platforms, story_view, web_scripts};
use crate::ach::row::AchRow;
use crate::ach::story_results::StoryState;
use crate::igdb::meta::IgdbBrief;
use crate::text::{cmp_utf16, lowercase};
use crate::zone::{LocalDate, Zone};

/// The platform order everywhere: by family (PlayStation, Nintendo, Xbox, Sega, computers, mobile), newest first, the
/// tracked platforms among them. `igdb-N` keys are played-only platforms (`played_platforms::filters`); any key not
/// listed follows, by name.
pub const ORDER: [&str; 39] = [
    // PlayStation: PS5, PS4, Vita, PS3, PSP, PS2, PlayStation.
    "ps5",
    "ps4",
    "igdb-46",
    "igdb-9",
    "igdb-38",
    "igdb-8",
    "igdb-7",
    // Nintendo: Switch 2, Switch, New 3DS, Wii U, 3DS, Wii, DS, GameCube, GBA, GBC, N64, SNES, Game Boy, NES.
    "switch2",
    "switch",
    "igdb-137",
    "igdb-41",
    "nintendo3ds",
    "igdb-5",
    "igdb-20",
    "igdb-21",
    "igdb-24",
    "igdb-22",
    "igdb-4",
    "igdb-19",
    "igdb-33",
    "igdb-18",
    // Xbox (every Xbox), then Series X|S, One, 360, original.
    "xbox",
    "igdb-169",
    "igdb-49",
    "igdb-12",
    "igdb-11",
    // Sega: Dreamcast, Game Gear, Mega Drive.
    "igdb-23",
    "igdb-35",
    "igdb-29",
    // Computers: the tracked stores first, then Windows, Linux, DOS.
    "steam",
    "ea",
    "pc",
    "deck",
    "mac",
    "igdb-6",
    "igdb-3",
    "igdb-13",
    // Mobile: Android, iOS.
    "android",
    "igdb-39",
];

/// `attrs`: a card's filter attributes. `platforms` is the card's platform filter keys (the totals' platforms when
/// the Kotlin caller leaves it out).
#[allow(clippy::too_many_arguments)]
pub fn attrs(
    sb: &mut String,
    totals: &[ReportTotal],
    last: Option<&str>,
    ach: Option<&[AchRow]>,
    igdb: Option<&IgdbBrief>,
    story: Option<&StoryBrief>,
    zone: &Zone,
    platforms: &[String],
) {
    if let Some(story) = story
        && story.state != StoryState::Unknown
    {
        let w = match story.state {
            StoryState::Finished => "f",
            StoryState::NotFinished => "n",
            _ => "x",
        };
        sb.a(" data-w=\"").a(w).a("\"");
        if story.state == StoryState::Finished
            && let Some(d) = story_view::day(story.finished_at.as_deref(), zone)
        {
            sb.a(" data-e=\"").a(d.to_string()).a("\"");
        }
    }
    if let Some(igdb) = igdb {
        let mut g: Vec<String> = Vec::new();
        for s in igdb.genres.iter().map(|x| igdb_view::slug(x)) {
            if !s.is_empty() && !g.contains(&s) {
                g.push(s);
            }
        }
        if !g.is_empty() {
            sb.a(" data-g=\"").a(esc(&g.join(" "))).a("\"");
        }
        if let Some(r) = &igdb.released {
            sb.a(" data-r=\"").a(esc(r)).a("\"");
        }
    }
    if !platforms.is_empty() {
        sb.a(" data-p=\"").a(esc(&platforms.join(" "))).a("\"");
    }
    let tracked: i32 = totals.iter().map(|t| t.tracked_minutes).sum();
    let total: i32 = totals.iter().map(|t| t.lifetime_minutes.unwrap_or(0)).sum::<i32>() + tracked;
    if total > 0 {
        sb.a(" data-t=\"").a(total.to_string()).a("\"");
    }
    if tracked > 0 {
        sb.a(" data-k=\"").a(tracked.to_string()).a("\"");
    }
    if let Some(l) = last {
        sb.a(" data-l=\"").a(esc(l)).a("\"");
    }
    let first = totals
        .iter()
        .flat_map(|t| [t.first_played.as_deref(), t.tracked_since.as_deref()])
        .flatten()
        .map(|s| crate::kt::take_utf16(s, 10))
        .filter(|s| crate::json::utf16_len(s) == 10)
        .min_by(|a, b| cmp_utf16(a, b));
    match first {
        Some(f) => {
            sb.a(" data-f=\"").a(esc(f)).a("\"");
        }
        None => {
            if let Some(sp) = ach_view::span(ach, zone) {
                sb.a(" data-f=\"").a(sp.first.to_string()).a("\"");
            }
        }
    }
    let span = if last.is_none() {
        ach_view::span(ach, zone)
    } else {
        None
    };
    if fmt::all_unknown(totals) {
        sb.a(" data-u=\"1\"");
    }
    if let Some(span) = span {
        sb.a(" data-l=\"").a(span.last.to_string()).a("\" data-x=\"1\"");
    }
    let days: i32 = totals.iter().map(|t| t.tracked_days).sum();
    if days > 0 {
        sb.a(" data-d=\"").a(days.to_string()).a("\"");
    }
    if let Some(ach) = ach
        && !ach.is_empty()
    {
        let lists = ach_view::distinct_lists(ach);
        if lists.iter().all(AchRow::completed) {
            sb.a(" data-z=\"1\"");
        }
        let a = lists
            .iter()
            .map(|l| if l.completed() { 100 } else { l.percent() })
            .max()
            .unwrap_or(0);
        sb.a(" data-a=\"")
            .a(a.to_string())
            .a("\" data-c=\"")
            .a(if lists.iter().any(AchRow::completed) { "1" } else { "0" })
            .a("\"");
    }
}

/// `missing`: the metadata a game lacks (`s` SteamGridDB, `i` IGDB, `a` a pick needed), for the Metadata filter.
pub fn missing(art: Option<&GameArt>) -> Vec<String> {
    let mut out = Vec::new();
    if art.is_none_or(|a| a.sgdb.is_none()) {
        out.push("s".to_string());
    }
    if art.is_none_or(|a| !a.igdb) {
        out.push("i".to_string());
    }
    if art.is_some_and(|a| a.attention.is_some()) {
        out.push("a".to_string());
    }
    out
}

const LINKS: [(&str, &str); 3] = [("s", "No SteamGridDB"), ("i", "No IGDB"), ("a", "Needs a pick")];

pub fn list_attrs(sb: &mut String, today: LocalDate) {
    sb.a(" data-y=\"")
        .a(today.year.to_string())
        .a("-01-01\" data-m=\"")
        .a(today.plus_days(-30).to_string())
        .a("\"");
}

fn ordered(platforms: &[String]) -> Vec<String> {
    let mut out: Vec<String> = ORDER
        .iter()
        .filter(|p| platforms.iter().any(|x| x == *p))
        .map(|p| p.to_string())
        .collect();
    let mut rest: Vec<&String> = platforms.iter().filter(|p| !ORDER.contains(&p.as_str())).collect();
    rest.sort_by(|a, b| {
        cmp_utf16(
            &lowercase(&played_platforms::filter_name(a, false)),
            &lowercase(&played_platforms::filter_name(b, false)),
        )
    });
    out.extend(rest.into_iter().cloned());
    out
}

fn chips(sb: &mut String, present: &[String]) {
    let both = fmt::pc_both(present.iter().map(String::as_str));
    sb.a("<div class=\"pfs\" role=\"group\" aria-label=\"Platforms\">");
    for p in ordered(present) {
        sb.a("<button type=\"button\" class=\"pf\" aria-pressed=\"false\" data-p=\"")
            .a(esc(&p))
            .a("\"><i class=\"d ")
            .a(html::pcls(&p))
            .a("\"></i>");
        sb.a(esc(&played_platforms::filter_name(&p, both))).a("</button>");
    }
    sb.a("</div>");
}

fn select(sb: &mut String, id: &str, label: &str, opts: &[(String, String)]) {
    sb.a("<label class=\"fl\"><span>")
        .a(label)
        .a("</span><select id=\"")
        .a(id)
        .a("\">");
    for (v, t) in opts {
        sb.a("<option value=\"").a(v).a("\">").a(t).a("</option>");
    }
    sb.a("</select></label>");
}

fn pairs(list: &[(&str, &str)]) -> Vec<(String, String)> {
    list.iter().map(|(a, b)| (a.to_string(), b.to_string())).collect()
}

/// `controls`. `platforms` is a set (each key once), in the order the Kotlin set iterates.
pub fn controls(
    sb: &mut String,
    platforms: &[String],
    genres: &[(String, String)],
    release: bool,
    story: bool,
    links: &[String],
) {
    let disabled = if story { "" } else { " disabled" };
    sb.a([r#"<div class="fx" id="gfx" hidden><div class="search-row">
            <label class="search"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="M15 15L21 21"/></svg>
            <input id="q" type="search" placeholder="Search games" aria-label="Search games" autocomplete="off"></label>
            <div class="layouts" role="group" aria-label="Games layout">
            <button type="button" data-layout="list" aria-label="List view" title="List view" aria-pressed="false"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 6h1m4 0h11M4 12h1m4 0h11M4 18h1m4 0h11"/></svg></button>
            <button type="button" data-layout="grid" aria-label="Cover grid" title="Cover grid" aria-pressed="true"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z"/></svg></button>
            </div>"#, bulk_played_view::ENTRY, r#"</div>
            <div class="shortcuts" role="group" aria-label="Quick filters">
            <button type="button" data-shortcut="fav" aria-pressed="false"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 21 3.7 12.7C-2 7 5.8-.5 11 5l1 1 1-1c5.2-5.5 13 2 7.3 7.7Z"/></svg>Favourites</button>
            <button type="button" data-shortcut="finished" aria-pressed="false" title="Completed story""#, disabled, r#">"#, overview::FINISHED, r#"Completed</button>
            <button type="button" data-shortcut="prog" aria-pressed="false" title="Achievements in progress"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9" opacity=".3"/><path d="M12 3a9 9 0 1 1-9 9"/></svg>In progress</button>
            <button type="button" data-shortcut="done" aria-pressed="false" title="100% on any list or by hand">"#, overview::PERFECT, r#"100%</button>
            </div><div class="quick">"#].concat());
    sb.a(r#"<div class="sort-pair">"#);
    let mut sorts = pairs(&[
        ("last", "Last played"),
        ("total", "Total playtime"),
        ("tracked", "Tracked playtime"),
        ("name", "Name A–Z"),
        ("ach", "Achievement progress"),
        ("first", "First played"),
        ("days", "Days played"),
    ]);
    if release {
        sorts.extend(pairs(&[("release", "Release date")]));
    }
    if story {
        sorts.extend(pairs(&[("story", "Completed (story)")]));
    }
    select(sb, "gs", "Sort", &sorts);
    sb.a(r#"<button type="button" id="gd" class="quiet"></button></div>"#);
    let choices = ordered(platforms);
    let both = fmt::pc_both(platforms.iter().map(String::as_str));
    let mut device = pairs(&[("", "All platforms")]);
    device.extend(
        choices
            .iter()
            .map(|c| (esc(c), esc(&played_platforms::filter_name(c, both)))),
    );
    select(sb, "device", "Platform", &device);
    if story {
        select(
            sb,
            "gw",
            "Story",
            &pairs(&[
                ("", "Story status"),
                ("f", "Completed"),
                ("n", "Not completed"),
                ("x", "No story"),
                ("u", "Not known"),
            ]),
        );
    }
    sb.a(r#"</div>
            <details id="gfd"><summary title="More filters"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 7h4m4 0h10M3 17h10m4 0h4"/><circle cx="9" cy="7" r="2"/><circle cx="15" cy="17" r="2"/></svg>More filters<span id="gfn"></span></summary><div class="frow">"#);
    select(
        sb,
        "gc",
        "Achievements",
        &pairs(&[
            ("", "All"),
            ("perfect", "100% on all lists"),
            ("done", "100% on any list or by hand"),
            ("prog", "In progress"),
            ("has", "Has achievements"),
            ("none", "No achievement data"),
        ]),
    );
    select(
        sb,
        "gt",
        "Playtime",
        &pairs(&[
            ("", "Any"),
            ("0-1", "&lt; 1 h"),
            ("1-10", "1–10 h"),
            ("10-50", "10–50 h"),
            ("50-100", "50–100 h"),
            ("100-", "100 h+"),
            ("unk", "Unknown"),
        ]),
    );
    select(
        sb,
        "gp",
        "Played",
        &pairs(&[
            ("", "Any time"),
            ("year", "This year"),
            ("30d", "Last 30 days"),
            ("never", "Never tracked"),
        ]),
    );
    if !genres.is_empty() {
        let mut g = pairs(&[("", "All")]);
        g.extend(genres.iter().map(|(a, b)| (a.clone(), esc(b))));
        select(sb, "gg", "Genre", &g);
    }
    if !links.is_empty() {
        let mut l = pairs(&[("", "All"), ("any", "Missing any")]);
        l.extend(pairs(
            &LINKS
                .iter()
                .filter(|(k, _)| links.iter().any(|x| x == k))
                .copied()
                .collect::<Vec<_>>(),
        ));
        select(sb, "gl", "Metadata error", &l);
    }
    sb.a("</div>");
    if !platforms.is_empty() {
        chips(sb, platforms);
    }
    sb.a("</details>");
    sb.a(
        r#"<div class="fstat small muted"><span id="gcount" role="status" aria-live="polite"></span>
            <button type="button" id="grs" class="quiet link" hidden>Reset</button></div>
            </div>"#,
    );
}

pub const EMPTY: &str = concat!(
    r#"<p class="muted" id="gempty" hidden>No games match. <button type="button" class="quiet link" data-gr="1">Reset filters</button>"#,
    r#"<button type="button" id="bulk-find" aria-haspopup="dialog" hidden></button>"#,
    "</p>"
);

pub const CSS: &str = r#"
.fx{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:10px;align-items:center;margin:0 0 18px}
.search-row{grid-column:1/-1;display:flex;gap:10px;align-items:center}
.shortcuts{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:8px}
.shortcuts button{display:inline-flex;align-items:center;justify-content:center;gap:6px;min-height:38px;padding:6px 13px;border-radius:24px;font-size:.82rem;font-weight:550;color:var(--text);border-color:var(--border);background:transparent}
.shortcuts button[aria-pressed=true]{background:var(--accent-bg);color:var(--accent);border-color:currentColor}
.fx .shortcuts svg{width:16px;height:16px;color:var(--accent)}
.fx .shortcuts use{stroke:none;fill:currentColor}
.fx [data-shortcut=done] svg{color:var(--gold)}
.fx [data-shortcut=fav] svg{color:var(--bad)}
.fx [data-shortcut=fav][aria-pressed=true] svg{fill:currentColor}
@media(hover:hover){.shortcuts button:enabled:hover{border-color:var(--accent)}}
.fx .search{position:relative;min-width:0;flex:1}
.quick{display:flex;align-items:center;gap:8px;min-width:0;overflow-x:auto;padding:4px;margin:-4px;scrollbar-width:thin}
.quick>.fl,.sort-pair{flex:none}
.frow{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,155px),1fr));gap:10px}
.fx svg{width:18px;height:18px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.search svg{position:absolute;left:14px;top:13px;color:var(--muted);pointer-events:none}
#q,.fl select,#gd{border:1px solid var(--border);border-radius:12px;background-color:var(--raised);height:44px;font-size:.87rem;width:100%;color:var(--text)}
#q{padding-left:40px;background:var(--surface);font-size:1rem}
#q::placeholder{color:var(--muted)}
.fl{min-width:0;position:relative;display:flex;flex-direction:column;gap:5px;color:var(--muted);font-size:.77rem}
.fl select{appearance:none;-webkit-appearance:none;padding:0 30px 0 12px;flex:none;text-overflow:ellipsis}
.fl:after{content:"";position:absolute;right:14px;bottom:20px;width:6px;height:6px;border:solid currentColor;border-width:0 1.7px 1.7px 0;transform:rotate(45deg);pointer-events:none}
.quick .fl span{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
.quick select,#gd{height:38px;font-size:.82rem;border-radius:24px}
.quick .fl:after{bottom:17px}
.quick select{width:145px;field-sizing:content;min-width:110px;max-width:210px}
@supports(field-sizing:content){.quick select{width:auto}}
.sort-pair{display:flex}
.sort-pair .fl{flex:1}
.sort-pair select{border-radius:24px 0 0 24px}
#gd{width:auto;border-radius:0 24px 24px 0;border-left:0;padding:0 11px;font-size:.8rem;color:var(--accent)}
#gfd{grid-area:3/2;justify-self:end}
#gfd>summary{display:flex;max-width:100%;align-items:center;gap:6px;width:fit-content;min-height:40px;list-style:none;font-weight:600}
#gfd>summary:after{content:"";width:6px;height:6px;border:solid currentColor;border-width:0 1.5px 1.5px 0;transform:rotate(45deg);margin-bottom:3px}
#gfd[open]>summary:after{transform:rotate(225deg);margin-bottom:-3px}
#gfn:empty{display:none}
#gfd>summary::-webkit-details-marker{display:none}
.fx:has(#gfd[open]) .quick{grid-column:1/-1}
#gfd[open]{grid-area:4/1/5/-1;justify-self:stretch;padding-bottom:12px;border-bottom:1px solid var(--border)}
#gfd[open] summary{margin-bottom:6px}
.fstat:has(#grs[hidden]){display:none}
.fstat{grid-column:1/-1;display:flex;align-items:center;justify-self:end;flex-wrap:wrap;gap:6px;font-variant-numeric:tabular-nums}
.layouts{display:flex;padding:3px;border-radius:12px;background:var(--raised)}
.layouts button{display:grid;place-items:center;background:none;border:0;color:var(--muted);width:40px;height:36px;padding:0;border-radius:9px}
.layouts [aria-pressed=true]{color:var(--btnfg);background:var(--btn)}
#gempty{text-align:center;padding:36px 12px;background:var(--raised);border-radius:var(--r)}
@media(max-width:660px){
 .frow{grid-template-columns:repeat(2,minmax(0,1fr))}
 .fl select{font-size:.8rem}
 .fx{gap:8px}
 .layouts button{width:36px}
 .shortcuts{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px}
 .shortcuts button{padding:5px;font-size:.8rem}
 #gfd:not([open])>summary{font-size:0;gap:0;width:38px;min-height:38px;justify-content:center;border-radius:50%;background:var(--accent-bg)}
 #gfd:not([open])>summary:after{display:none}
 #gfd:not([open]) #gfn:not(:empty):before{content:"";display:block;width:6px;height:6px;border-radius:50%;background:var(--accent);margin:-16px -6px 0 0}
}
@media(max-width:660px){
 .quick{grid-area:3/1/4/-1;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));overflow:visible}
 .sort-pair{grid-column:1/-1;margin-right:46px}
 .quick .fl,.quick select{min-width:0;width:100%;max-width:none}
 .quick>.fl:only-of-type{grid-column:1/-1}
 #gfd:not([open]){align-self:start;grid-row:3}
 .fx:has(#gfd[open]) .sort-pair{margin:0}
}
@media(max-width:380px){
 .search-row{flex-wrap:wrap;justify-content:space-between}
 .fx .search{flex-basis:100%}
}
@media(forced-colors:active){.fl:after{display:none}.fl select{appearance:auto}}
.pfs{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0 2px}
button.pf{display:inline-flex;align-items:center;gap:6px;font-size:.8rem;font-weight:500;padding:7px 12px;border-radius:999px;background:transparent;color:var(--text);border:1px solid var(--border)}
button.pf[aria-pressed=true]{border-color:var(--accent);background:var(--accent-bg);color:var(--accent)}
button.link{border:0;padding:0 2px;font-weight:500;text-decoration:underline}

@media print{.fx{display:none}}
"#;

pub const JS: &str = web_scripts::GAME_FILTER;
