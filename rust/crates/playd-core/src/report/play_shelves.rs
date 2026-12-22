//! `report/PlayShelves.kt`: the shelves' action menu, the week summary in the play-week bar, and the shelves' CSS.

use std::collections::HashMap;

use super::html::{Push, esc};
use super::report_data::{ReportDay, fmt};
use crate::zone::LocalDate;

pub fn menu(title: &str) -> String {
    format!(
        r#"<details class="play-actions"><summary aria-label="Actions for {}"><svg viewBox="0 0 16 24" width="16" height="22" aria-hidden="true"><circle cx="8" cy="5" r="2"/><circle cx="8" cy="12" r="2"/><circle cx="8" cy="19" r="2"/></svg></summary>"#,
        esc(title)
    )
}

pub fn week_summary(sb: &mut String, monday: LocalDate, today: LocalDate, by_date: &HashMap<String, Vec<&ReportDay>>) {
    let week: Vec<LocalDate> = (0..7).map(|i| monday.plus_days(i)).collect();
    let played = |day: LocalDate| day <= today && by_date.get(&day.to_string()).is_some_and(|l| !l.is_empty());
    let last = week[6] < today;
    let label = format!(
        "Played {} of 7 days{}",
        week.iter().filter(|d| played(**d)).count(),
        if last { " last week" } else { "" }
    );
    sb.a(format!(
        r#"<span class="week-count" data-week="{}"{}>{label}<span class="week-days" aria-hidden="true">"#,
        if last { "last-week" } else { "this-week" },
        if last { " hidden" } else { "" }
    ));
    for day in week {
        let (style, state) = if day > today {
            ("upcoming", "Upcoming")
        } else if played(day) {
            ("played", "Played")
        } else {
            ("idle", "No play")
        };
        let current = if day == today { " aria-current=\"date\"" } else { "" };
        sb.a(format!(
            r#"<i class="{style}"{current} title="{} · {state}"></i>"#,
            fmt::day_label(day)
        ));
    }
    sb.a("</span></span>");
}

pub const CSS: &str = r##"
.report>#continue{margin-top:22px;margin-bottom:0}
.report #continue h2,.report #want h2{align-items:center;min-height:34px;gap:9px;margin-bottom:10px}
#continue .sub,#want .sub{font-size:.76rem;background:var(--raised);border-radius:20px;padding:2px 8px;font-weight:600;letter-spacing:0}
#want-reorder{margin-left:auto;display:inline-flex;align-items:center;gap:7px;border:0;background:none;color:var(--muted);padding:4px 2px;font-size:.82rem;font-weight:500;letter-spacing:0}
#want-reorder[hidden],#want:has(.posters>.gc:only-child) #want-reorder{display:none}
#want-reorder .knob{position:relative;width:32px;height:20px;border-radius:10px;background:var(--raised);border:1px solid var(--border);transition:background-color .15s,border-color .15s}
#want-reorder .knob:after{content:"";position:absolute;top:2px;left:2px;width:14px;height:14px;border-radius:50%;background:var(--muted);transition:transform .15s}
#want-reorder[aria-checked=true]{color:var(--text)}
#want-reorder[aria-checked=true] .knob{background:#7048d8;border-color:#7048d8}
#want-reorder[aria-checked=true] .knob:after{transform:translateX(12px);background:white}
@media (prefers-reduced-motion:reduce){#want-reorder .knob,#want-reorder .knob:after{transition:none}}
#want-reorder+#want-toggle{margin-left:0}
#want-toggle{margin-left:auto;border:0;background:#7048d8;color:white;border-radius:22px;padding:7px 15px;font-size:.82rem}
.play-arrows:not([hidden]){display:inline-flex;gap:5px;margin-left:auto}
#want-toggle+.play-arrows{margin-left:0}
.play-arrows button{border-radius:50%;width:32px;height:32px;display:grid;place-items:center;background:var(--raised);color:var(--text);border:1px solid var(--border);padding:0;font:23px/1 system-ui}
.play-arrows button:disabled{opacity:.35}
.play-strip{display:flex;gap:var(--gap);--gap:clamp(9px,1.45vw,16px);overflow-x:auto;scroll-snap-type:x proximity;scrollbar-width:none;padding:2px 0 5px}
.play-strip::-webkit-scrollbar{display:none}
.play-strip.landscape{--width:calc((100% - 3 * var(--gap))/4);--ratio:920/430}
.play-strip.posters{--width:calc((100% - 5 * var(--gap))/6);--ratio:2/3}
.report .play-strip .gc{position:relative;display:block;flex:none;width:var(--width);padding:0;border:0;scroll-snap-align:start;container-type:inline-size}
.play-strip .gc>.tile{width:100%;height:auto;aspect-ratio:var(--ratio);border-radius:14px;overflow:hidden;font-size:1.5rem;background:linear-gradient(135deg,var(--pf,#69549a),#302345);color:white}
.play-strip .tile img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.play-strip .play-cover img.play-blur{object-fit:cover;filter:blur(12px) brightness(.65);transform:scale(1.3)}
.play-strip .play-cover img:not(.play-blur){object-fit:contain}
.play-strip .tile .warn{display:none}
.play-strip .tile .widget-loader{position:absolute;inset:0;margin:auto;width:min(44px,60%);height:auto}
.play-strip .tile:has(.widget-loader)~:is(.play-time,.play-prefs){opacity:0;transition:opacity 0s 200ms}
.report .play-strip .gb{display:block;margin-top:7px}
.play-strip .gname,.play-strip .small{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;line-height:1.4}
.play-strip .gname{font-size:.91rem;font-weight:600}
.play-strip .small{font-size:.8rem}
.play-strip .gl:after{content:"";position:absolute;inset:0;z-index:1}
.play-strip .gl:focus-visible{outline:none}
.play-strip .gc:has(.gl:focus-visible)>.tile:after{content:"";position:absolute;inset:0;border-radius:inherit;box-shadow:inset 0 0 0 2px var(--accent)}
.posters:not(.reordering) .want-grip,.posters .gc:only-child .want-grip{display:none}
.posters .want-grip{position:absolute;top:0;left:0;z-index:2;border:0;padding:0;display:grid;place-items:center;width:38px;height:38px;color:white;background:radial-gradient(at left top,#0009,transparent 72%);border-radius:14px 0 100%;touch-action:none;cursor:grab}
.want-grip svg{filter:drop-shadow(0 1px 2px #000)}
.posters.reordering{user-select:none;-webkit-user-select:none}
.posters.sorting{scroll-snap-type:none}
.posters .moving{z-index:3;opacity:.85;pointer-events:none}
.posters.sorting,.posters.sorting *{cursor:grabbing}
.posters .want-soon{top:calc(100cqw * 1.5 - 30px);display:block;line-height:22px;max-width:calc(100% - 16px);overflow:hidden;text-overflow:ellipsis;background:#7048d8;font-weight:600}
.posters .upcoming>.tile img{filter:saturate(.55)}
#want-status{color:var(--muted);font-size:.85rem}
.play-actions{position:absolute;right:0;top:0;z-index:2}
.play-actions summary{display:grid;place-items:center;list-style:none;cursor:pointer;width:38px;height:38px;border-radius:0 14px 0 100%;background:radial-gradient(at right top,#0009,transparent 72%);color:white}
.play-actions summary::-webkit-details-marker{display:none}
.play-actions svg{fill:currentColor;filter:drop-shadow(0 1px 2px #000)}
.play-actions .edit{position:absolute;right:6px;top:34px;display:block;margin:0;background:var(--raised);border:1px solid var(--border);padding:4px;border-radius:12px;box-shadow:0 4px 18px #0005}
.play-actions .edit button{min-height:36px;border:0;color:var(--text);background:transparent;min-width:76px;padding:9px}
.play-actions .edit button:hover{background:var(--accent-bg);color:var(--accent)}
.play-actions .msg:not(:empty){display:block;max-width:100px}
.play-prefs:not([hidden]),.play-time{position:absolute;left:8px;display:flex;align-items:center;height:22px;padding:0 8px;background:#121016d9;color:white;border-radius:16px;font-size:.75rem;font-weight:650;line-height:1;pointer-events:none}
.play-time{top:calc(100cqw * 430 / 920 - 30px);gap:5px;max-width:calc(100% - 16px);white-space:nowrap}
.play-time [role=img]{min-width:0;overflow:hidden;text-overflow:ellipsis}
.play-time .ci{display:block;fill:var(--pf,#cbbdff);width:16px;max-width:100%;height:16px}
.play-time .pw{width:26px}
.play-time span:last-child{flex:none}
.play-prefs:not([hidden]){top:8px;gap:6px}
.play-prefs span:not([hidden]){display:flex;align-items:center;gap:3px}
.play-prefs svg{width:14px;height:14px;fill:currentColor;stroke:currentColor;stroke-linejoin:round}
.play-rating b{font-weight:inherit;font-variant-numeric:tabular-nums;text-box:trim-both cap alphabetic}
@supports not (text-box:trim-both cap alphabetic){.play-rating b{transform:translateY(.5px)}}
.play-heart svg{color:#fc8198}.play-rating svg{color:#ffce72}
.play-week{display:flex;align-items:center;gap:10px;list-style:none;border-radius:22px;background:var(--raised);box-shadow:var(--shadow);padding:15px 18px;text-decoration:none;font-size:1rem;font-weight:700;color:var(--text)}
.play-week svg{width:24px;height:24px;flex:none;color:var(--accent)}
.week-count{display:flex;align-items:center;flex:1;gap:8px}
.week-days{margin-left:auto;display:flex;gap:5px}
.play-week i{width:6px;height:19px;border-radius:6px;border:1px solid var(--border)}
.play-week .played{background:#8659ee;border-color:#8659ee}
.play-week .upcoming{opacity:.45}
.play-week i[aria-current]{outline:1px solid var(--muted);outline-offset:2px}
.play-week::-webkit-details-marker{display:none}
.play-week:after{content:"";width:7px;height:7px;flex:none;border:solid var(--muted);border-width:0 2px 2px 0;transform:rotate(45deg);margin:0 3px 4px 4px}
.breakdown[open] .play-week:after{transform:rotate(225deg);margin-bottom:-4px}
.report>#want{margin-top:24px;margin-bottom:22px}
.report>.hero{padding-bottom:0}
@media(max-width:850px){
 .report nav a[href="#continue"],.report nav a[href="#want"]{display:none}
 .play-strip.landscape{--width:calc((100% - 2 * var(--gap))/3)}
 .play-strip.posters{--width:calc((100% - 3 * var(--gap))/4)}
}
@media(max-width:600px){
 .report .hbcap{padding:6px 4% 16px;gap:5px}.report .hbn{font-size:1.25rem}.report .hblogo{max-height:52px}
 .report .game-link{display:none}
 .play-strip.landscape{--width:calc(50% - 9px)}
 .play-strip.posters{--width:calc(33.333% - 9px)}
 .play-strip{margin-right:-4.34%;padding-right:4%}
 .play-strip .gname{font-size:.8rem}.play-strip .small{font-size:.73rem}
 .report>#continue{margin-top:14px}
 .play-week{padding:13px;gap:6px}
 .week-days{gap:4px}
 .play-arrows button{width:28px;height:28px;font-size:20px}
}
@media(max-width:600px) and (pointer:coarse){.play-arrows:not([hidden]){display:none}}
"##;
