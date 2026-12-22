//! `report/StoryView.kt`, the parts the main report uses: [`day`], the card's [`chip`] and the CSS. The game page's
//! Story section and controls are R3b's.

use std::sync::LazyLock;

use super::ach_icon;
use super::html::{Push, esc};
use super::overview;
use super::report_data::{StoryBrief, fmt};
use crate::ach::dlc::DlcProgress;
use crate::ach::story_results::StoryState;
use crate::zone::{Instant, LocalDate, Zone};

/// The local date of an ISO UTC time or a plain `YYYY-MM-DD` (a manual decision); None when it is neither.
pub fn day(at: Option<&str>, zone: &Zone) -> Option<LocalDate> {
    let at = at?;
    match Instant::parse(at) {
        Some(i) => Some(i.date(zone)),
        None if crate::json::utf16_len(at) >= 10 => fmt::parse_date(crate::kt::take_utf16(at, 10)),
        None => None,
    }
}

/// `✓ Completed` (the story) for a finished game's card, with the date in its tooltip; nothing for any other state.
pub fn chip(sb: &mut String, b: Option<&StoryBrief>, zone: &Zone) {
    let Some(b) = b else { return };
    if !b.campaigns.is_empty() {
        let done = b.campaigns.iter().filter(|c| c.earned).count();
        let icon = if b.state == StoryState::Finished {
            overview::COLLECTION
        } else {
            ""
        };
        let style = if icon.is_empty() { " pending" } else { "" };
        sb.a(format!(
            r#"<span class="sty{style}">{icon}{done}/{} campaigns</span>"#,
            b.campaigns.len()
        ));
    } else if b.state == StoryState::Finished {
        let d = day(b.finished_at.as_deref(), zone);
        let label = format!(
            "Finished the story{}{}",
            d.map(|d| format!(" on {}", fmt::date_label(d))).unwrap_or_default(),
            if b.manual { " (set by hand)" } else { "" }
        );
        sb.a("<span class=\"sty\" role=\"img\" aria-label=\"")
            .a(esc(&label))
            .a("\" title=\"")
            .a(esc(&label))
            .a("\">");
        sb.a(overview::FINISHED).a(" Completed</span>");
    }
    dlc_chip(sb, &b.dlc);
}

/// `2/3 DLC` beside the story chip; the DLC mark only once every tracked campaign is finished.
fn dlc_chip(sb: &mut String, dlc: &[DlcProgress]) {
    if dlc.is_empty() {
        return;
    }
    let done = dlc.iter().filter(|d| d.finished).count();
    let all = done == dlc.len();
    let label = esc(&format!("{done} of {} DLC campaigns finished", dlc.len()));
    sb.a(format!(
        r#"<span class="sty dlc{}" title="{label}" aria-label="{label}">{}{done}/{} DLC</span>"#,
        if all { "" } else { " pending" },
        if all { overview::DLC } else { "" },
        dlc.len()
    ));
}

pub static CSS: LazyLock<String> = LazyLock::new(|| {
    [r#"
.sty{display:inline-flex;align-items:center;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--ok);color:var(--ok);background:var(--ok-bg);white-space:nowrap;font-weight:500;vertical-align:middle}
.sty.pending{color:var(--muted);background:transparent;border-color:var(--border)}
#story h2 .sub svg{width:1.2em;height:1.2em;vertical-align:-.2em;margin-right:.35em;color:var(--ok)}
.campaigns small{display:block;margin-top:3px}.dlcrows{width:100%;max-width:520px}.dlcrows li{align-items:center;gap:10px}
#dlcname{width:100%;max-width:520px;flex:0 0 auto}.sty.dlc svg,#dlc h2 .sub svg{width:1.2em;height:1.2em;vertical-align:-.2em;margin-right:.35em}.sty.dlc svg{margin-right:.3em}
#dlc h2 .sub svg{color:var(--ok)}.campaigns li{gap:10px}.campaigns b{white-space:nowrap}.campaigns li.eps .an{align-items:flex-start}.campaigns li.eps b{align-self:flex-start}
.gbadge>*+*{margin-left:6px}
.storyc.done{border-color:var(--ok)}.storyc>p:first-child{margin-top:0}.storyc>p:last-child{margin-bottom:0}
.stend{border-top:0;padding-top:0;margin-top:0}.dlceps{display:block}
.ai.dcov{width:30px;height:40px;border-radius:4px}.nai .ai{width:16px;height:16px;border-radius:3px;margin-right:5px;vertical-align:-3px}.campaigns .an>.ai:not(.dcov){margin:0 1px}
.ai.dlcai{display:inline-flex;align-items:center;justify-content:center;background:transparent;color:var(--muted)}
.ai.dlcai svg{width:20px;height:18px}.achlatest .ai.dlcai svg{width:28px;height:24px}.ai.dlcai.ok{color:var(--ok)}.dtk svg{width:1.25em;height:1.25em;vertical-align:-.25em;margin-right:.35em;color:var(--ok)}.dtk.open{display:inline-block;width:1.25em;margin-right:.35em;text-align:center;color:var(--muted)}.vh{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);white-space:nowrap}
.sth{margin:10px 0 2px}.sth .chip{font-size:.78rem}.an{display:inline-flex;align-items:center;gap:8px}
.stm{margin-top:4px}.stm li{align-items:baseline}
.stctl{display:flex;flex-direction:column;align-items:flex-start;gap:6px}.stctl select{width:100%;max-width:520px}
#stcampaigns{max-width:520px;width:100%}#stcampaigns label{display:block;margin:6px 0}#stcampaigns input[type=text]{width:100%}
.stneed{display:flex;flex-wrap:wrap;gap:4px 16px;font-size:.88rem}.stneed label{display:inline-flex;gap:6px;align-items:center}
.finish-card{padding:12px 16px 16px}
.finish-card .stctl{margin:0;align-items:stretch;gap:0}
.finish-head,.finish-head h2,#finish-toggle span,.finish-actions,.finish-actions button{display:flex;align-items:center;gap:8px}
.finish-head{justify-content:space-between}
.finish-head h2{margin:0;font-size:1.05rem;line-height:1.25;flex-wrap:nowrap}
.finish-head svg{width:20px;height:20px;flex:none;color:var(--ok)}
.finish-card button{min-height:44px}
#finish-toggle,#finish-clear{background:none;color:var(--accent);border:0;font-weight:600;padding:0 4px}
#finish-toggle{flex:none}
#finish-toggle svg{width:17px;height:17px;stroke:currentColor;stroke-width:2;stroke-linecap:round;fill:none;color:inherit}
#finish-toggle[aria-expanded=false] span:last-child,#finish-toggle[aria-expanded=true] span:first-child,.finish-card .msg:empty{display:none}
.finish-card time{color:var(--muted);font-size:.88rem;margin:-5px 0 0 28px}
#finish-date{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:6px 0;align-items:center;margin:6px 0}
#finish-date label{grid-column:1/-1;font-weight:500}
#finish-date label span{color:var(--muted);font-weight:400}
#finish-date input{min-width:0;width:100%;height:44px;padding:0 12px;font:inherit;font-size:1rem;color:var(--text);border:1px solid var(--border);border-radius:10px;background:var(--raised)}
#finish-clear{margin-left:10px}
#finish-clear:disabled{display:none}
.finish-actions{flex-wrap:wrap;margin-top:8px}
.finish-actions button{flex:1 1 auto;justify-content:center;border-radius:24px}
.finish-actions [data-act=storyfin]:only-child:before{content:"";width:6px;height:11px;border:solid currentColor;border-width:0 2px 2px 0;transform:translateY(-2px) rotate(45deg)}
@media(min-width:680px){
 .finish-card{padding:16px 20px}
 .finish-card .stctl{display:grid;grid-template-columns:minmax(0,1fr) auto;column-gap:24px}
 .finish-head,.finish-card time{grid-column:1}
 .finish-actions{grid-column:2;grid-row:1/4;margin:0;align-self:end}
 .finish-actions button{padding-inline:22px}
 #finish-date{max-width:340px;grid-column:1;margin-bottom:0}
 .finish-card .msg{grid-column:1/-1}
}
.stbtns{display:flex;flex-wrap:wrap;gap:6px 8px;align-items:center}
"#, ach_icon::CSS].concat()
});
