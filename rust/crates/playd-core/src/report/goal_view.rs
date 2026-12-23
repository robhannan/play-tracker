//! `report/GoalView.kt`: Custom goal progress, completion times and list editor.

use super::{
    html::{self, Push, esc},
    overview,
    report_data::{KeyRef, ReportGame, fmt},
};
use crate::{
    goals::{GoalDef, GoalGroup, GoalSheet, GoalStatus, icons, text},
    zone::Zone,
};

pub fn done_label(at: Option<&str>, zone: &Zone) -> Option<String> {
    let i = html::parse_instant(at?)?;
    Some(format!("{}, {}", fmt::date_label(i.date(zone)), fmt::clock(i, zone)))
}

pub fn section(sb: &mut String, s: Option<&GoalSheet>, key: Option<&KeyRef>, zone: &Zone) {
    let (Some(s), Some(key)) = (s, key) else { return };
    let pct = (s.done() * 100).checked_div(s.goals.len()).unwrap_or(0);
    sb.a(format!(
        r#"<section id="goals"><h2>Goals <span class="sub">{} of {} done</span>"#,
        s.done(),
        s.goals.len()
    ));
    if s.complete() {
        sb.a(r#" <span class="pill gold">"#)
            .a(overview::PERFECT)
            .a("100%</span>");
    }
    sb.a(format!(r#"</h2><div class="meter{}" role="progressbar" aria-label="Goals done" aria-valuemin="0" aria-valuemax="100" aria-valuenow="{pct}"><i style="width:{pct}%"></i></div>"#,if s.complete(){" done"}else{""}));
    for (title, list) in [("Story", s.story()), ("100%", s.full())] {
        if list.is_empty() {
            continue;
        }
        sb.a(r#"<p class="gsh">"#).a(title).a(r#"</p><ul class="goals">"#);
        for g in list {
            goal(sb, g, key, zone);
        }
        sb.a("</ul>");
    }
    sb.a(r##"<p class="muted small">Tap a goal to update it. <a href="#goalsctl" aria-haspopup="dialog">Change the list</a>.</p></section>"##);
}

fn goal(sb: &mut String, g: &GoalStatus, key: &KeyRef, zone: &Zone) {
    let d = &g.def;
    sb.a(r#"<li class="goal"#)
        .a(if g.done { " done" } else { "" })
        .a("\"><details><summary>")
        .a(icons::svg(&d.icon))
        .a(r#"<span class="gn">"#)
        .a(esc(&d.name))
        .a(r#"</span><b class="gv">"#);
    if g.done {
        sb.a(r#"<span class="ok">&#10003;</span> <span class="gt">"#)
            .a(done_label(g.at.as_deref(), zone)
                .as_deref()
                .unwrap_or("done, date not known"))
            .a("</span>");
    } else if let Some(total) = g.total {
        sb.a(format!("{}/{total}", g.count.unwrap_or(0)));
    } else if let Some(count) = g.count {
        sb.a(count.to_string());
    } else {
        sb.a(r#"<span class="muted">to do</span>"#);
    }
    sb.a(r#"</b></summary><div class="edit gform" data-game=""#)
        .a(esc(&html::key_str(key)))
        .a(r#"" data-goal=""#)
        .a(esc(&d.id))
        .a("\">");
    if d.group != GoalGroup::Story || d.total.is_some() || g.count.is_some() {
        sb.a(r#"<div class="gff"><span class="gfl" aria-hidden="true">Found</span><div class="gfr">"#)
            .a(r#"<input type="number" name="count" aria-label="Found" min="0" max="100000" inputmode="numeric" value=""#)
            .a(g.count.map(|v| v.to_string()).unwrap_or_default())
            .a(r#""><span>of</span>"#)
            .a(r#"<input type="number" name="total" aria-label="Total" min="1" max="100000" inputmode="numeric" value=""#)
            .a(g.total.map(|v| v.to_string()).unwrap_or_default()).a(r#""></div></div>"#);
    }
    let local =
        g.at.as_deref()
            .and_then(html::parse_instant)
            .map(|i| format!("{}T{}", i.date(zone), fmt::clock(i, zone)))
            .unwrap_or_default();
    let checked = |yes| if yes { " checked" } else { "" };
    sb.a(r#"<div class="gff"><span class="gfl" aria-hidden="true">Done</span><div class="gfr">"#)
        .a(r#"<label class="gdn"><input type="checkbox" name="done" aria-label="Done""#)
        .a(checked(g.done)).a("></label>")
        .a(r#"<span class="gat"><input type="datetime-local" name="at" value=""#).a(local)
        .a(r#"" aria-label="Done at" required><span class="gph" aria-hidden="true">Done at&hellip;</span></span></div>"#)
        .a(r#"<label class="gck"><input type="checkbox" name="unk""#)
        .a(checked(g.done && g.at.is_none())).a("> Time not known</label></div>");
    sb.a(r#"<div class="gfr"><button type="button" data-act="goalsave">Save</button><span class="msg" role="status"></span></div>"#);
    if d.group == GoalGroup::Story {
        sb.a(r#"<p class="muted small">Done here also marks the story finished.</p>"#);
    }
    sb.a("</div></details></li>");
}

/// The Goals dialog's body (game_page.rs): one row per goal (name, optional total, icon, Story), Add goal, and a template
/// picker. `goal-view.ts` adds, removes and fills rows; `report.ts` sends them as `goals` (rows keep their id, so a renamed
/// goal keeps its progress; a new row's id is made from its name).
pub fn controls(sb: &mut String, g: &ReportGame, s: Option<&GoalSheet>) {
    let Some(key) = g.keys.first() else { return };
    let suggested = || text::suggest(&g.name).and_then(|t| text::parse(t.text).ok());
    let goals: Vec<GoalDef> = match s {
        Some(sheet) => sheet.goals.iter().map(|g| g.def.clone()).collect(),
        // A suggested list has no progress yet, so its rows carry no ids.
        None => suggested()
            .unwrap_or_default()
            .into_iter()
            .map(|d| GoalDef { id: String::new(), ..d })
            .collect(),
    };
    sb.a(r#"<section id="goalsctl"><h2>Goals</h2><div class="edit glctl" data-game=""#)
        .a(esc(&html::key_str(&key.key_ref())))
        .a("\">");
    sb.a(r#"<label for="gltpl" class="small">Start from</label><select id="gltpl"><option value="">"#)
        .a(if s.is_some() { "The current list" } else { "This list" })
        .a("</option>");
    for t in text::TEMPLATES {
        let rows = text::parse(t.text).unwrap_or_default();
        sb.a(r#"<option data-goals=""#)
            .a(esc(&rows_json(&rows)))
            .a("\">")
            .a(esc(t.title))
            .a("</option>");
    }
    sb.a(r#"</select><ol class="glrows" aria-label="Goals">"#);
    if goals.is_empty() {
        row(sb, None);
    }
    for d in &goals {
        row(sb, Some(d));
    }
    sb.a(r#"</ol><template id="glrow">"#);
    row(sb, None);
    sb.a(r#"</template><button type="button" class="quiet" data-act="goaladd">Add goal</button>"#)
        .a(r#"<p class="muted small">Tick Story for the goals that finish the story; when they are all done, the story counts as completed. "#)
        .a(r#"Give a total for things you count, such as 100 Gold Skulltulas. A goal keeps its progress when you rename it.</p>"#);
    sb.a(r#"<div class="stbtns"><button type="button" data-act="goallist">"#)
        .a(if s.is_some() { "Save goals" } else { "Track these goals" })
        .a("</button>");
    if s.is_some() {
        sb.a(r#"<button type="button" class="quiet" data-act="goalclear">Remove goals</button>"#);
    }
    sb.a(r#"</div><span class="msg" role="status"></span></div></section>"#);
}

/// The icon a row shows as chosen: empty (Automatic) when it is the one the words suggest.
fn chosen_icon(d: &GoalDef) -> &str {
    if d.icon == icons::guess(&d.name, d.group) {
        ""
    } else {
        &d.icon
    }
}

fn row(sb: &mut String, d: Option<&GoalDef>) {
    sb.a(r#"<li class="glrow""#);
    if let Some(d) = d.filter(|d| !d.id.is_empty()) {
        sb.a(r#" data-id=""#).a(esc(&d.id)).a("\"");
    }
    sb.a(format!(
        r#"><input type="text" name="name" aria-label="Goal" placeholder="Goal" maxlength="{}" value="{}">"#,
        crate::goals::MAX_NAME,
        esc(d.map_or("", |d| &d.name))
    ));
    sb.a(format!(
        r#"<input type="number" name="total" aria-label="Total (optional)" placeholder="Total" min="1" max="{}" inputmode="numeric" value="{}">"#,
        crate::goals::MAX_COUNT,
        d.and_then(|d| d.total).map(|t| t.to_string()).unwrap_or_default()
    ));
    let icon = d.map_or("", chosen_icon);
    sb.a(r#"<select name="icon" aria-label="Icon"><option value="">Automatic icon</option>"#);
    for n in icons::names() {
        sb.a(format!(
            r#"<option value="{n}"{}>{}</option>"#,
            if n == icon { " selected" } else { "" },
            html::upper_first(n)
        ));
    }
    sb.a(r#"</select><label class="glstory"><input type="checkbox" name="story""#)
        .a(if d.is_some_and(|d| d.group == GoalGroup::Story) { " checked" } else { "" })
        .a(r#"> Story</label><button type="button" class="quiet glrm" data-act="goalrm" aria-label="Remove goal" title="Remove goal">"#)
        .a(r#"<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M6 18L18 6"/></svg></button></li>"#);
}

/// A template's goals for `data-goals` (no ids: applying one keeps progress only where the names match, as before).
fn rows_json(rows: &[GoalDef]) -> String {
    let a: Vec<serde_json::Value> = rows
        .iter()
        .map(|d| {
            serde_json::json!({
                "name": d.name,
                "story": d.group == GoalGroup::Story,
                "total": d.total,
                "icon": chosen_icon(d),
            })
        })
        .collect();
    serde_json::Value::Array(a).to_string()
}

pub const CSS: &str = r##"
#goals h2 .pill.gold{display:inline-flex;align-items:center;gap:4px}#goals h2 .pill.gold svg{width:15px;height:14px}
#goals .meter.done i{background:var(--ok)}
.gsh{margin:12px 0 2px;font-size:.78rem;font-weight:650;letter-spacing:.04em;text-transform:uppercase;color:var(--muted)}
.goals{list-style:none;margin:0;padding:0}
.goal{border-top:1px solid var(--border)}.goal:first-child{border-top:0}
.goal summary{display:flex;align-items:center;gap:10px;padding:7px 0;color:var(--text);font-size:.92rem;list-style:none}
.goal summary::-webkit-details-marker{display:none}
.gi{width:26px;height:26px;flex:none}
.gn{flex:1;min-width:0;font-weight:600}
.gv{font-variant-numeric:tabular-nums;white-space:nowrap;text-align:right;font-weight:650}
.gv .ok{color:var(--ok)}.gv .gt{font-size:.78rem;font-weight:500;color:var(--muted)}
.goal.done .gn{color:var(--text)}
.edit.gform{display:grid;justify-items:start;gap:12px;margin:2px 0 0;padding:0 0 14px 36px}
.gff{display:grid;gap:6px;width:100%;max-width:320px}
.edit.gform .gfl{display:grid;gap:4px;padding:0;font-size:.85rem;color:var(--text)}
.gfr{display:flex;align-items:center;gap:10px;font-size:.88rem}
.gform input:not([type=checkbox]){font-size:1rem}
.gform input[type=number]{flex:0 0 6.5em;width:6.5em}
.edit.gform .gdn{display:grid;place-items:center;flex:none;width:var(--control);height:var(--control);margin:0 -10px 0 -12px;padding:0;cursor:pointer}
.gform input[type=datetime-local]{font-family:inherit;color:var(--text);background:var(--surface);border:1px solid var(--border);border-radius:var(--r);height:var(--control);padding:8px 12px;min-width:0;flex:1}
.gat{position:relative;display:flex;flex:1;min-width:0}
.gph{display:none;position:absolute;left:13px;top:50%;transform:translateY(-50%);font-size:1rem;color:var(--muted);pointer-events:none}
.gat input:invalid:not(:focus){color:transparent}.gat input:invalid:not(:focus)::-webkit-datetime-edit{color:transparent}.gat input:invalid:not(:focus)+.gph{display:block}
.edit.gform .gck{display:inline-flex;align-items:center;gap:6px;padding:0;font-size:.88rem}
.gform button{min-height:var(--control)}.gform .msg:empty{display:none}.gform p{margin:0}
.glctl{display:flex;flex-direction:column;align-items:flex-start;gap:6px}
/* In a column the shared flex:1 1 200px would be a height: controls placed straight in one keep their own size. */
:is(.glctl,.stctl)>:is(input,select){flex:none;width:100%;max-width:560px}:is(.glctl,.stctl)>select[multiple]{height:auto}
.glrows{list-style:none;margin:6px 0 0;padding:0;width:100%;display:flex;flex-direction:column;gap:10px}
.glrow{display:grid;grid-template-columns:minmax(0,1fr) 6.5em minmax(0,9.5em) auto var(--control);gap:8px;align-items:center}
.glrow input[type=text],.glrow select{min-width:0;width:100%}
.glrow input[type=number]{width:100%;flex:none}
.glstory{display:inline-flex;align-items:center;gap:6px;font-size:.88rem;white-space:nowrap}
.glrm{width:var(--control);height:var(--control);padding:0;display:grid;place-items:center;border-radius:50%}
.glrm svg{width:16px;height:16px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round}
@media(max-width:600px){.glrow{grid-template-columns:minmax(0,1fr) 5.5em auto;padding-bottom:10px;border-bottom:1px solid var(--border)}
 .glrow input[type=text]{grid-column:1/3}.glrow .glrm{grid-area:1/3;justify-self:center}.glrow input[type=number]{grid-area:2/2}.glrow select{grid-area:2/1}.glstory{grid-area:2/3;justify-self:center}}
"##;
