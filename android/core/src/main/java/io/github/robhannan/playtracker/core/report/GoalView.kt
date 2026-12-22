package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.goals.GoalGroup
import io.github.robhannan.playtracker.core.goals.GoalIcons
import io.github.robhannan.playtracker.core.goals.GoalSheet
import io.github.robhannan.playtracker.core.goals.GoalStatus
import io.github.robhannan.playtracker.core.goals.GoalTemplates
import io.github.robhannan.playtracker.core.goals.GoalText
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.ZoneId

/**
 * A game's custom goals on its page: the Goals section (story and 100% lists with icons, counts and completion times, each goal editable in place) and the
 * Advanced block that sets the list (from a template or typed). Both post `POST /v1/goals`.
 */
object GoalView {
    /** "17 Dec 2026, 15:55" in [zone]; null for an unreadable time. */
    fun doneLabel(at: String?, zone: ZoneId): String? {
        val i = at?.let(Html::parseInstant) ?: return null
        return Fmt.dateLabel(i.atZone(zone).toLocalDate()) + ", " + Fmt.clock(i, zone)
    }

    /** The value of a `datetime-local` field for [at] in [zone] (`2026-12-17T15:55`), or empty. */
    private fun local(at: String?, zone: ZoneId): String {
        val i = at?.let(Html::parseInstant) ?: return ""
        return i.atZone(zone).toLocalDateTime().withSecond(0).withNano(0).toString().take(16)
    }

    fun section(sb: StringBuilder, s: GoalSheet?, key: KeyRef?, zone: ZoneId) {
        if (s == null || key == null) return
        val pct = if (s.goals.isEmpty()) 0 else s.done * 100 / s.goals.size
        sb.append("<section id=\"goals\"><h2>Goals <span class=\"sub\">").append(s.done).append(" of ").append(s.goals.size).append(" done</span>")
        if (s.complete) sb.append(" <span class=\"pill gold\">").append(Overview.PERFECT).append("100%</span>")
        sb.append("</h2><div class=\"meter").append(if (s.complete) " done" else "").append("\" role=\"progressbar\" aria-label=\"Goals done\" aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"")
            .append(pct).append("\"><i style=\"width:").append(pct).append("%\"></i></div>")
        for ((title, list) in listOf("Story" to s.story, "100%" to s.full)) {
            if (list.isEmpty()) continue
            sb.append("<p class=\"gsh\">").append(title).append("</p><ul class=\"goals\">")
            list.forEach { goal(sb, it, key, zone) }
            sb.append("</ul>")
        }
        sb.append("<p class=\"muted small\">Tap a goal to update it. Change the list under Advanced.</p></section>")
    }

    private fun goal(sb: StringBuilder, g: GoalStatus, key: KeyRef, zone: ZoneId) {
        val d = g.def
        sb.append("<li class=\"goal").append(if (g.done) " done" else "").append("\"><details><summary>").append(GoalIcons.svg(d.icon))
            .append("<span class=\"gn\">").append(esc(d.name)).append("</span><b class=\"gv\">")
        val when_ = doneLabel(g.at, zone)
        when {
            g.done -> sb.append("<span class=\"ok\">&#10003;</span> <span class=\"gt\">").append(if (when_ != null) esc(when_) else "done, date not known").append("</span>")
            g.count != null && g.total != null -> sb.append(g.count).append('/').append(g.total)
            g.count != null -> sb.append(g.count)
            g.total != null -> sb.append("0/").append(g.total)
            else -> sb.append("<span class=\"muted\">to do</span>")
        }
        sb.append("</b></summary><div class=\"edit gform\" data-game=\"").append(esc(Html.keyStr(key))).append("\" data-goal=\"").append(esc(d.id)).append("\">")
        sb.append("<div class=\"gfr\"><span class=\"gfk\">Found</span><input type=\"number\" name=\"count\" aria-label=\"Found\" min=\"0\" max=\"100000\" inputmode=\"numeric\" value=\"").append(g.count?.toString() ?: "")
            .append("\"><span>of</span><input type=\"number\" name=\"total\" aria-label=\"Total\" min=\"1\" max=\"100000\" inputmode=\"numeric\" value=\"").append(g.total?.toString() ?: "").append("\"></div>")
        sb.append("<div class=\"gfr\"><label class=\"gck\"><input type=\"checkbox\" name=\"done\"").append(if (g.done) " checked" else "").append("> Done</label>")
        sb.append("<label class=\"gck\"><input type=\"checkbox\" name=\"unk\"").append(if (g.done && g.at == null) " checked" else "").append("> Time not known</label></div>")
        sb.append("<div class=\"gfr\"><span class=\"gfk\">Done at</span><input type=\"datetime-local\" name=\"at\" value=\"").append(local(g.at, zone)).append("\" aria-label=\"Done at\"></div>")
        sb.append("<div class=\"gfr\"><button type=\"button\" data-act=\"goalsave\">Save</button><span class=\"msg\" role=\"status\"></span></div>")
        if (d.group == GoalGroup.STORY) sb.append("<p class=\"muted small\">Done here also marks the story finished.</p>")
        sb.append("</div></details></li>")
    }

    /** The Advanced block: the list as text (prefilled with the current list, else a matching template), templates to start from, save and remove. */
    fun controls(sb: StringBuilder, g: ReportGame, s: GoalSheet?) {
        val key = g.keys.firstOrNull() ?: return
        val suggested = GoalTemplates.suggest(g.name)
        val text = if (s != null) GoalText.format(s.goals.map { it.def }) else suggested?.text.orEmpty()
        sb.append("<section id=\"goalsctl\"><h2>Goals</h2><div class=\"edit glctl\" data-game=\"").append(esc(Html.keyStr(key.ref))).append("\">")
        sb.append("<label for=\"gltpl\" class=\"small\">Start from</label><select id=\"gltpl\"><option value=\"\">").append(if (s != null) "The current list" else "This list").append("</option>")
        for (t in GoalTemplates.ALL) sb.append("<option data-text=\"").append(esc(t.text)).append("\">").append(esc(t.title)).append("</option>")
        sb.append("</select><label for=\"gltext\" class=\"small\">One goal per line</label><textarea id=\"gltext\" rows=\"11\" maxlength=\"6000\" spellcheck=\"false\" placeholder=\"Story: Finish the game&#10;Find all collectibles / 100\">")
            .append(esc(text)).append("</textarea>")
        sb.append("<p class=\"muted small\">Start a line with <code>Story:</code> for a story goal (done marks the story finished). End it with <code>/ 100</code> to give a total. ")
            .append("Icons follow the words; pick one with <code>[name]</code> at the start: ").append(GoalIcons.NAMES.joinToString(", ")).append(". Progress stays with a goal while its name stays.</p>")
        sb.append("<div class=\"stbtns\"><button type=\"button\" data-act=\"goallist\">").append(if (s != null) "Save goals" else "Track these goals").append("</button>")
        if (s != null) sb.append("<button type=\"button\" class=\"quiet\" data-act=\"goalclear\">Remove goals</button>")
        sb.append("</div><span class=\"msg\" role=\"status\"></span></div></section>")
    }

    /** The page script: `src/main/ts/goal-view.ts`, compiled by `tsc` at build time. */
    internal val JS: String get() = WebScripts.GOAL_VIEW

    const val CSS = """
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
.edit.gform{display:grid;gap:10px;margin:2px 0 0;padding:0 0 14px 36px}
.gfr{display:flex;flex-wrap:wrap;align-items:center;gap:8px 12px;font-size:.88rem}
.gfk{flex:none;min-width:4.6em;color:var(--muted)}
.gform input[type=number]{flex:0 0 5.5em;width:5.5em}
.gform input[type=datetime-local]{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--border);border-radius:var(--r);height:var(--control);padding:8px 12px;min-width:0;max-width:100%;flex:0 1 15em}
.edit.gform .gck{display:inline-flex;align-items:center;gap:8px;padding:0;min-height:32px;font-size:.88rem}
.gform input[type=checkbox]{width:20px;height:20px;margin:0;accent-color:var(--btn)}
.gform button{min-height:40px}.gform .msg:empty{display:none}.gform p{margin:0}
.glctl{display:flex;flex-direction:column;align-items:flex-start;gap:6px}.glctl textarea{width:100%;max-width:560px;font:.88rem ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;padding:8px}
"""
}
