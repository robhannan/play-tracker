//! `report/StoryView.kt`: Story and DLC progress, ending choices and manual controls.

use super::ach_icon;
use super::html::{Push, esc};
use super::overview;
use super::report_data::{StoryBrief, fmt};
use super::{
    game_header, html, platform_icons,
    report_data::{KeyRef, ReportGame},
};
use crate::ach::dlc::DlcProgress;
use crate::ach::story_results::StoryMemberRow;
use crate::ach::story_results::StoryState;
use crate::ach::{items::AchItem, story_results::StoryResult};
use crate::zone::{Instant, LocalDate, Zone};
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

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

#[derive(Clone, Debug)]
pub struct StoryDetail {
    pub result: StoryResult,
    pub choices: Vec<StoryChoiceKey>,
}

#[derive(Clone, Debug)]
pub struct StoryChoiceKey {
    pub key: crate::model::GameKey,
    pub items: Vec<StoryChoice>,
}

#[derive(Clone, Debug)]
pub struct StoryChoice {
    pub ach_id: String,
    pub name: String,
    pub earned: bool,
    pub icon: Option<String>,
    pub icon_locked: Option<String>,
    pub additional: bool,
}

impl StoryDetail {
    pub fn new(result: StoryResult, items: &[AchItem]) -> Self {
        let mut choices: Vec<StoryChoiceKey> = vec![];
        for i in items {
            let key = crate::model::GameKey::new(&i.source, &i.source_game_id);
            let group = if let Some(g) = choices.iter_mut().find(|g| g.key == key) {
                g
            } else {
                choices.push(StoryChoiceKey { key, items: vec![] });
                choices.last_mut().unwrap()
            };
            group.items.push(StoryChoice {
                ach_id: i.ach_id.clone(),
                name: i.name.clone(),
                earned: i.earned,
                icon: i.icon.clone(),
                icon_locked: i.icon_locked.clone(),
                additional: crate::ach::story::is_additional(i.group.as_deref(), &i.name, i.description.as_deref()),
            });
        }
        Self { result, choices }
    }

    pub fn is_collection(&self) -> bool {
        self.result.all_of
            && !self.result.members.is_empty()
            && self.result.members.iter().all(|m| m.campaign.is_some())
    }
}

pub fn played_controls(sb: &mut String, key: &KeyRef, story: Option<&StoryDetail>, zone: &Zone) {
    let date = day(story.and_then(|s| s.result.finished_at.as_deref()), zone);
    let done = story.is_some();
    sb.a(format!(
        r#"<section id="story" class="finish-card"><div class="edit stctl" data-game="{}">
            <div class="finish-head"><h2>"#,
        esc(&html::key_str(key))
    ));
    if done {
        sb.a(overview::FINISHED).a("Story completed");
    } else {
        sb.a("Story completion");
    }
    sb.a(
        r#"</h2><button type="button" id="finish-toggle" aria-expanded="false" aria-controls="finish-date">
            <span>"#,
    );
    if done {
        sb.a("Edit");
    } else {
        sb.a(&*game_header::CALENDAR_ICON).a("Add date");
    }
    sb.a("</span><span>Cancel</span></button></div>");
    if let Some(d) = date {
        sb.a(format!(r#"<time datetime="{d}">{}</time>"#, fmt::date_label(d)));
    }
    sb.a(format!(r#"<div id="finish-date" hidden><label for="stdate">Finished on <span>(optional)</span></label>
            <input type="date" id="stdate" value="{}"><button type="button" class="quiet" id="finish-clear">Clear</button></div>
            <div class="finish-actions"{}>
            <button type="button" data-act="storyfin">{}</button>"#,date.map(|d|d.to_string()).unwrap_or_default(),if done{" hidden"}else{""},if done{"Save changes"}else{"Mark as completed"}));
    if done {
        sb.a(r#"<button type="button" class="quiet" data-act="storyreset">Undo completion</button>"#);
    }
    sb.a(r#"</div><span class="msg" role="status"></span></div></section>"#);
}

/// The Story dialog's body (game_page.rs): the ending picker and the story buttons, then DLC campaigns, which pick their endings in
/// the same picker.
pub fn controls(sb: &mut String, g: &ReportGame, s: Option<&StoryDetail>, addons: &[String]) {
    let Some(first) = g.keys.first() else { return };
    let key = esc(&html::key_str(&first.key_ref()));
    sb.a(format!(
        r#"<section id="storyctl"><h2>Story</h2><div class="edit stctl" data-game="{key}">"#
    ));
    let choices = s.map_or(&[][..], |s| s.choices.as_slice());
    let any = choices.iter().any(|k| !k.items.is_empty());
    if any {
        if choices.iter().any(|k| k.items.iter().any(|i| i.additional)) {
            sb.a(r##"<label class="small"><input type="checkbox" id="stextra"> Include add-ons and extra trophy groups</label>"##);
        }
        sb.a(r##"<label for="stach" class="small">Ending achievement</label>"##)
            .a(r##"<select id="stach" multiple size="8" aria-describedby="sthint">"##);
        for k in choices {
            let src = &k.key.source;
            let id = &k.key.source_game_id;
            sb.a(format!(
                r#"<optgroup label="{} {}">"#,
                esc(&fmt::ach_source(src)),
                esc(id)
            ));
            for i in &k.items {
                sb.a(if i.additional {
                    "<option data-extra hidden disabled"
                } else {
                    "<option"
                })
                .a(format!(
                    r#" data-s="{}" data-g="{}" data-a="{}">"#,
                    esc(src),
                    esc(id),
                    esc(&i.ach_id)
                ))
                .a(if i.earned { "&#10003; " } else { "" })
                .a(esc(&i.name))
                .a(if i.additional { " (extra group)" } else { "" })
                .a("</option>");
            }
            sb.a("</optgroup>");
        }
        sb.a(r##"</select><p class="muted small" id="sthint">Pick one, or hold Ctrl or Cmd to pick several endings.</p>"##)
        .a(r##"<div class="stneed" role="group" aria-label="When several are picked"><label>"##)
        .a(r##"<input type="radio" name="stneed" value="any" checked> Any one finishes the story</label><label>"##)
        .a(r##"<input type="radio" name="stneed" value="all"> All are required (collections)</label></div>"##)
        .a(r##"<div id="stcampaigns" hidden><p class="small muted">Name each campaign to track a collection. Leave all names blank for a plain list of required achievements."##)
        .a(r##"</p><div></div></div><button type="button" data-act="storyach">Use as the ending</button> "##);
    } else {
        sb.a(r##"<p class="muted small">No achievements are stored for this game yet, so there is nothing to pick from.</p>"##);
    }
    sb.a(r##"<div class="stbtns"><button type="button" class="quiet" data-act="storyno">No story</button>"##)
        .a(r##"<button type="button" class="quiet" data-act="storynot">Not completed</button>"##);
    if s.is_some_and(|s| s.result.manual) {
        sb.a(r##"<button type="button" class="quiet" data-act="storyreset">Reset to automatic</button>"##);
    }
    sb.a(r##"</div><div class="stbtns stdone"><label class="small" for="stdate">Completed on <span>(optional)</span></label>"##)
        .a(r##"<input type="date" id="stdate"><button type="button" data-act="storyfin">Mark as completed</button></div>"##)
        .a(r##"<span class="msg" role="status"></span><p class="muted small">Your choice stays until you reset it.</p></div></section>"##);
    sb.a(format!(
        r#"<section id="dlcctl"><h2>DLC campaigns</h2><div class="edit stctl" data-game="{key}">"#
    ));
    sb.a(r##"<p class="small muted">Tracked separately from the story and from 100%. A DLC counts only when an ending is earned or you mark it as completed."##).a(r##"</p>"##);
    if let Some(rows) = s.map(|s| &s.result.dlc).filter(|r| !r.is_empty()) {
        sb.a(r##"<ul class="kvs stm dlcrows">"##);
        for r in rows {
            let n = esc(&r.name);
            sb.a(format!(r#"<li data-dlc="{n}"><span>{n}</span><span class="stbtns">"#));
            if !r.manual || !r.finished {
                sb.a(r##"<button type="button" class="quiet" data-act="dlcfin">Mark as completed</button>"##);
            }
            if !r.manual || r.finished {
                sb.a(r##"<button type="button" class="quiet" data-act="dlcnot">Not completed</button>"##);
            }
            if r.manual {
                sb.a(r##"<button type="button" class="quiet" data-act="dlcreset">Reset</button>"##);
            }
            sb.a(r##"<button type="button" class="quiet" data-act="dlcremove">Remove</button></span></li>"##);
        }
        sb.a("</ul>");
    }
    sb.a(r##"<label for="dlcname" class="small">Campaign name</label>"##)
        .a(r##"<input type="text" id="dlcname" maxlength="120" list="dlcnames" autocomplete="off">"##);
    if !addons.is_empty() {
        sb.a(r##"<datalist id="dlcnames">"##);
        let mut seen = HashSet::new();
        for a in addons.iter().filter(|a| seen.insert(*a)) {
            sb.a(format!(r#"<option value="{}">"#, esc(a)));
        }
        sb.a("</datalist>");
    }
    sb.a(r##"<div class="stbtns">"##);
    if any {
        sb.a(r##"<button type="button" data-act="dlctrack">Track with the picked ending</button>"##);
    }
    sb.a(r##"<button type="button" class="quiet" data-act="dlcfin">Mark as completed</button>"##)
        .a(r##"<button type="button" class="quiet" data-act="dlcnot">Not completed</button></div>"##)
        .a(r##"<label for="dlcdate" class="small">Completed on <span>(optional)</span></label><input type="date" id="dlcdate">"##)
        .a(r##"<p class="muted small">Pick the DLC's ending in the Story picker above (several with "All are required" when each must be earned). "##)
        .a(r##"Mark as completed uses the date above, for a new campaign or one in the list."##)
        .a(r##"</p><span class="msg" role="status"></span></div></section>"##);
}

/// The 100% dialog's body (game_page.rs).
pub fn perfect_controls(sb: &mut String, g: &ReportGame) {
    let Some(first) = g.keys.first() else { return };
    let key = esc(&html::key_str(&first.key_ref()));
    let (action, label) = if g.manual_perfect {
        ("reset_perfect", "Remove manual 100%")
    } else {
        ("perfect", "Mark as 100%")
    };
    sb.a(format!(
        r#"<section id="perfectctl"><h2>100% completion</h2><div class="edit stctl" data-game="{key}">"#
    ));
    sb.a(r##"<p class="small muted">This trophy is separate from story completion and platform achievements.</p>"##);
    sb.a(format!(r#"<button type="button" data-act="{action}">{label}</button><span class="msg" role="status"></span></div></section>"#));
}

impl StoryDetail {
    // Single endings and DLC only store a name. Prefer an earned copy within the first matching key.
    fn by_name(&self, name: &str) -> Option<&StoryChoice> {
        self.choices
            .iter()
            .find_map(|g| g.items.iter().filter(|i| i.name == name).min_by_key(|i| !i.earned))
    }
    fn icon(&self, m: &StoryMemberRow) -> Option<&StoryChoice> {
        self.choices
            .iter()
            .filter(|k| k.key.source == m.source)
            .flat_map(|k| &k.items)
            .find(|i| i.name == m.name && (i.icon.is_some() || i.icon_locked.is_some()))
    }
}

fn image(sb: &mut String, c: Option<&StoryChoice>, earned: bool) {
    ach_icon::img(
        sb,
        c.and_then(|i| i.icon.as_deref()),
        c.and_then(|i| i.icon_locked.as_deref()),
        earned,
    );
}

fn campaign_status(missing: bool, finished: bool, at: Option<&str>, zone: &Zone) -> String {
    if missing {
        "Awaiting data".into()
    } else if !finished {
        "Not finished".into()
    } else {
        day(at, zone).map(fmt::date_label).unwrap_or_else(|| "Finished".into())
    }
}

pub fn dlc_section(sb: &mut String, s: Option<&StoryDetail>, zone: &Zone, covers: &[(String, String)]) {
    let Some(s) = s.filter(|s| !s.result.dlc.is_empty()) else {
        return;
    };
    let rows = &s.result.dlc;
    let done = rows.iter().filter(|r| r.finished).count();
    let all = done == rows.len();
    sb.a(format!(r#"<section id="dlc"><h2>DLC <span class="sub">{}{done} of {} finished</span></h2><div class="card storyc{}"><ul class="kvs stm campaigns">"#,if all{overview::DLC}else{""},rows.len(),if all{" done"}else{""}));
    for r in rows {
        let endings: Vec<_> = r.endings.iter().filter_map(|n| s.by_name(n)).collect();
        let one = match endings.as_slice() {
            [i] => Some(*i),
            _ => None,
        };
        let cover = covers.iter().find(|(n, _)| n == &r.name);
        sb.a(if endings.len() > 1 {
            r#"<li class="eps"><span class="an">"#
        } else {
            r#"<li><span class="an">"#
        });
        if let Some((_, id)) = cover {
            sb.a(format!(r#"<img class="ai dcov{}" src="https://images.igdb.com/igdb/image/upload/t_cover_small/{}.jpg" width="30" height="40" alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror="{}">"#,if r.finished{""}else{" lk"},esc(id),ach_icon::ON_ERROR));
        } else if let Some(i) = one {
            image(sb, one, i.earned);
        } else {
            sb.a(format!(
                r#"<span class="ai dlcai{}" aria-hidden="true">{}</span>"#,
                if r.finished { " ok" } else { "" },
                overview::DLC
            ));
        }
        sb.a("<span>");
        if r.finished {
            sb.a(r#"<span class="dtk">"#)
                .a(overview::FINISHED)
                .a(r#"<span class="vh">Finished: </span></span>"#);
        } else {
            sb.a(r#"<span class="dtk open" aria-hidden="true">&#9675;</span>"#);
        }
        sb.a(esc(&r.name)).a(r#"<small class="muted">"#);
        if cover.is_some()
            && !r.manual
            && let Some(i) = one
        {
            sb.a(r#"<span class="nai">"#);
            image(sb, one, i.earned);
            sb.a("</span>");
        }
        sb.a(esc(if r.manual {
            "-"
        } else {
            r.evidence.as_deref().unwrap_or("-")
        }))
        .a("</small>");
        if endings.len() > 1 {
            sb.a(r#"<span class="dlceps">"#);
            for i in endings {
                sb.a(r#"<small class="muted"><span class="nai">"#);
                image(sb, Some(i), i.earned);
                sb.a("</span>").a(esc(&i.name)).a("</small>");
            }
            sb.a("</span>");
        }
        sb.a("</span></span><b>")
            .a(campaign_status(r.missing, r.finished, r.date.as_deref(), zone))
            .a("</b></li>");
    }
    sb.a("</ul></div></section>");
}

pub fn status(state: StoryState, d: Option<LocalDate>) -> String {
    match state {
        StoryState::Finished => d.map_or_else(|| "finished".into(), |d| format!("finished on {}", fmt::date_label(d))),
        StoryState::NotFinished => "not finished yet".into(),
        StoryState::NoStory => "no story".into(),
        StoryState::Unknown => "not known".into(),
    }
}

fn collection(sb: &mut String, s: &StoryDetail, zone: &Zone) {
    let r = &s.result;
    let done = r.members.iter().filter(|m| m.earned).count();
    let complete = r.state == StoryState::Finished;
    sb.a(r#"<section id="story"><h2>Collection <span class="sub">"#);
    if complete {
        sb.a(overview::COLLECTION).a("Completed");
        if let Some(d) = day(r.finished_at.as_deref(), zone) {
            sb.a(" on ").a(fmt::date_label(d));
        }
    } else {
        sb.a("In progress");
    }
    sb.a(format!(r#"</span></h2><div class="card storyc{}"><strong>{done} of {} campaigns finished</strong><ul class="kvs stm campaigns">"#,if complete{" done"}else{""},r.members.len()));
    for m in &r.members {
        sb.a(r#"<li><span class="an">"#);
        image(sb, s.icon(m), m.earned);
        sb.a("<span>")
            .a(if m.earned { "&#10003; " } else { "&#9675; " })
            .a(html::esc_opt(m.campaign.as_deref()));
        if !m.missing {
            sb.a(r#"<small class="muted">"#)
                .a(esc(&m.name))
                .a(" · ")
                .a(esc(&fmt::ach_source(&m.source)))
                .a("</small>");
        }
        sb.a("</span></span><b>")
            .a(campaign_status(m.missing, m.earned, m.at.as_deref(), zone))
            .a("</b></li>");
    }
    sb.a("</ul></div></section>");
}

pub fn distinct(members: &[StoryMemberRow]) -> Vec<StoryMemberRow> {
    let mut seen = HashSet::new();
    members
        .iter()
        .filter(|m| seen.insert((&m.source, &m.name, m.earned, &m.at)))
        .cloned()
        .collect()
}

/// Earned groups first, by earliest unlock. Undated unlocks follow dated ones.
pub fn groups(members: &[StoryMemberRow]) -> Vec<(&str, Vec<&StoryMemberRow>)> {
    let mut map: HashMap<&str, Vec<_>> = HashMap::new();
    for m in members {
        map.entry(&m.source).or_default().push(m);
    }
    let mut groups: Vec<_> = map.into_iter().collect();
    for (_, ms) in &mut groups {
        ms.sort_by_cached_key(|m| crate::text::lowercase(&m.name).encode_utf16().collect::<Vec<_>>());
    }
    groups.sort_by_key(|(src, ms)| {
        let first = ms
            .iter()
            .filter(|m| m.earned)
            .map(|m| m.at.as_deref().unwrap_or("\u{ffff}"))
            .min();
        let rank = match *src {
            "steam" => 0,
            "psn" => 1,
            "xbox" => 2,
            "android" => 3,
            "nintendo" => 4,
            _ => 9,
        };
        (first.is_none(), first, rank, *src)
    });
    groups
}

fn ending_list(sb: &mut String, s: &StoryDetail, members: &[StoryMemberRow], zone: &Zone) {
    sb.a(r#"<p class="small muted">"#);
    if s.result.all_of {
        sb.a(format!(
            "{} of {} required endings earned",
            members.iter().filter(|m| m.earned).count(),
            members.len()
        ));
    } else {
        sb.a("Finished when any one of these is earned:");
    }
    sb.a("</p>");
    let groups = groups(members);
    let many = groups.len() > 1;
    for (src, ms) in groups {
        let source = esc(&fmt::ach_source(src));
        if many {
            let id = match src {
                "steam" | "xbox" | "android" => src,
                "psn" => "ps5",
                _ => "",
            };
            sb.a(r#"<p class="sth small"><span class="chip "#)
                .a(if id.is_empty() { "px" } else { html::pcls(id) })
                .a("\">");
            if !id.is_empty() {
                sb.a(platform_icons::use_icon(id));
            }
            sb.a(&source).a("</span></p>");
        }
        sb.a(r#"<ul class="kvs stm">"#);
        for m in ms {
            sb.a(r#"<li><span class="an">"#);
            image(sb, s.icon(m), m.earned);
            sb.a("<span>")
                .a(if m.earned { "&#10003; " } else { "&#9675; " })
                .a(esc(&m.name));
            if !many {
                sb.a(r#" <span class="muted">"#).a(&source).a("</span>");
            }
            sb.a("</span></span><b>")
                .a(if m.earned {
                    day(m.at.as_deref(), zone)
                        .map(fmt::date_label)
                        .unwrap_or_else(|| "earned".into())
                } else {
                    "not earned".into()
                })
                .a("</b></li>");
        }
        sb.a("</ul>");
    }
}

pub fn section(sb: &mut String, s: Option<&StoryDetail>, zone: &Zone) {
    let Some(s) = s else { return };
    if s.is_collection() {
        return collection(sb, s, zone);
    }
    let r = &s.result;
    let d = day(r.finished_at.as_deref(), zone);
    sb.a(r#"<section id="story"><h2>Story <span class="sub">"#)
        .a(status(r.state, d))
        .a("</span></h2>");
    let mut body = String::new();
    let members = if r.all_of {
        r.members.clone()
    } else {
        distinct(&r.members)
    };
    let finished = r.state == StoryState::Finished;
    if finished || r.state == StoryState::NotFinished {
        if members.len() > 1 {
            ending_list(&mut body, s, &members, zone);
        } else if let Some(name) = &r.ach_name {
            let one = members.first();
            let ic = one.and_then(|m| s.icon(m)).or_else(|| s.by_name(name));
            let earned = one
                .map(|m| m.earned)
                .or_else(|| ic.map(|i| i.earned))
                .unwrap_or(finished);
            body.a(r#"<div class="achlatest stend">"#);
            image(&mut body, ic, earned);
            body.a(r#"<div><div class="muted small">Ending achievement"#);
            if let Some(m) = one {
                body.a(" · ").a(esc(&fmt::ach_source(&m.source)));
            }
            if !earned {
                body.a(" · not earned yet");
            }
            body.a("</div><strong>").a(esc(name)).a("</strong></div></div>");
        } else if r.manual && finished {
            body.a(r#"<div class="achlatest stend"><span class="ai dlcai ok" aria-hidden="true">"#)
                .a(overview::FINISHED)
                .a(r#"</span><div><div class="muted small">Ending achievement</div><strong>-</strong></div></div>"#);
        }
        if finished && d.is_none() && !r.manual {
            body.a(r#"<p class="small muted">The date of the unlock is not known.</p>"#);
        }
    } else if r.suggestion() {
        body.a(r#"<p class="small muted">A low-confidence guess, not counted: "#)
            .a(members
                .iter()
                .map(|m| {
                    format!(
                        "&ldquo;{}&rdquo;{}",
                        esc(&m.name),
                        if m.earned { " (earned)" } else { "" }
                    )
                })
                .collect::<Vec<_>>()
                .join(" or "))
            .a(". <a href=\"#storyctl\" aria-haspopup=\"dialog\">Set it as the ending</a> if it is right.</p>");
    } else if !r.why.is_empty() {
        body.a(r#"<p class="small muted">"#)
            .a(esc(&html::upper_first(&r.why)))
            .a(".</p>");
    }
    if !body.is_empty() {
        sb.a(r#"<div class="card storyc"#)
            .a(if finished { " done" } else { "" })
            .a("\">")
            .a(body)
            .a("</div>");
    }
    sb.a("</section>");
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
