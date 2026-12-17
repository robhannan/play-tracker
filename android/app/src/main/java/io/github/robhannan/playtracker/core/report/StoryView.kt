package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.StoryMemberRow
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.LocalDate
import java.time.ZoneId

/** A game's stored story answer as the Games list needs it (one row of `story_result`, no JSON parsed). [finishedAt] is ISO UTC, `YYYY-MM-DD`, or null. */
data class StoryBrief(val state: StoryState, val finishedAt: String?, val manual: Boolean = false)

/** One achievement offered in the "set the ending" picker. */
data class StoryChoice(val achId: String, val name: String, val earned: Boolean, val icon: String? = null, val iconLocked: String? = null)

/** The achievements of one source key, for the picker (grouped by key). */
data class StoryChoiceKey(val source: String, val sourceGameId: String, val items: List<StoryChoice>)

/** One game's detail-page data: its stored result and the achievements it can be pointed at. */
class StoryDetail(val result: StoryResult, val choices: List<StoryChoiceKey>) {
    /** Icons of the keys' achievements by `source`, NUL, name (what a stored member row carries): used to draw the ending lists. */
    val icons: Map<String, StoryChoice> by lazy {
        val m = HashMap<String, StoryChoice>()
        for (k in choices) for (i in k.items) if (i.icon != null || i.iconLocked != null) m.putIfAbsent(k.source + "\u0000" + i.name, i)
        m
    }
}

/** One platform's share of an ending list: its source id and its achievements, alphabetical. */
class StoryGroup(val source: String, val members: List<StoryMemberRow>)

/**
 * Story completion in the report (stage 2): a small "Story" chip on finished games' cards, the game page's Story section, and the Advanced controls that post
 * `POST /v1/story`. Everything that came from outside (achievement names, why-texts) goes through [esc].
 */
object StoryView {
    /** The local date of an ISO UTC time or a plain `YYYY-MM-DD` (a manual decision); null when it is neither. */
    fun day(at: String?, zone: ZoneId): LocalDate? {
        if (at == null) return null
        val i = Html.parseInstant(at)
        return if (i != null) i.atZone(zone).toLocalDate() else if (at.length >= 10) Fmt.parseDate(at.substring(0, 10)) else null
    }

    /** `✓ Completed` (the story) for a finished game's card, with the date in its tooltip and accessible name; nothing for any other state. */
    fun chip(sb: StringBuilder, b: StoryBrief?, zone: ZoneId) {
        if (b == null || b.state != StoryState.FINISHED) return
        val d = day(b.finishedAt, zone)
        val label = "Finished the story" + (if (d != null) " on " + Fmt.dateLabel(d) else "") + (if (b.manual) " (set by hand)" else "")
        sb.append("<span class=\"sty\" role=\"img\" aria-label=\"").append(esc(label)).append("\" title=\"").append(esc(label)).append("\">${Overview.FINISHED} Completed</span>")
    }

    private fun sourceRank(s: String) = when (s) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "android" -> 3; "nintendo" -> 4; else -> 9 }

    /**
     * An ending list by platform: groups with an earned member first (the one earned earliest first; an earned member of unknown time sorts after dated ones), then
     * the rest in the usual source order (Steam, PlayStation, Xbox); alphabetical inside a group.
     */
    fun groups(members: List<StoryMemberRow>): List<StoryGroup> {
        val bySource = members.groupBy { it.source }
        fun first(g: List<StoryMemberRow>): String? = g.filter { it.earned }.let { e -> if (e.isEmpty()) null else e.mapNotNull { it.at }.minOrNull() ?: "\uFFFF" }
        return bySource.map { (src, g) -> StoryGroup(src, g.sortedBy { it.name.lowercase() }) }
            .sortedWith(compareBy<StoryGroup>({ first(it.members) == null }, { first(it.members) ?: "" }, { sourceRank(it.source) }, { it.source }))
    }

    /** One row per achievement: the same source, name, state and unlock time is the same achievement on another edition's key. */
    fun distinct(members: List<StoryMemberRow>): List<StoryMemberRow> = members.distinctBy { listOf(it.source, it.name, it.earned, it.at) }

    /** A platform's label with its icon (PlayStation's list is not told apart as PS4 or PS5 here: the stored row has the source only). */
    private fun heading(sb: StringBuilder, source: String) {
        val id = when (source) { "steam" -> "steam"; "xbox" -> "xbox"; "psn" -> "ps5"; "android" -> "android"; else -> "" }
        sb.append("<p class=\"sth small\"><span class=\"chip ").append(if (id.isEmpty()) "px" else Html.pcls(id)).append("\">").append(if (id.isEmpty()) "" else PlatformIcons.use(id)).append(esc(Fmt.achSource(source))).append("</span></p>")
    }

    private fun member(sb: StringBuilder, m: StoryMemberRow, zone: ZoneId, icons: Map<String, StoryChoice>, showSource: Boolean) {
        val ic = icons[m.source + "\u0000" + m.name]
        sb.append("<li><span class=\"an\">"); AchIcon.img(sb, ic?.icon, ic?.iconLocked, m.earned)
        sb.append("<span>").append(if (m.earned) "&#10003; " else "&#9675; ").append(esc(m.name))
        if (showSource) sb.append(" <span class=\"muted\">").append(esc(Fmt.achSource(m.source))).append("</span>")
        sb.append("</span></span><b>")
        val d = if (m.earned) day(m.at, zone) else null
        sb.append(if (m.earned) (if (d != null) esc(Fmt.dateLabel(d)) else "earned") else "not earned").append("</b></li>")
    }

    /** The game page's Story section; nothing when there is no stored result yet. */
    fun section(sb: StringBuilder, s: StoryDetail?, zone: ZoneId) {
        val r = s?.result ?: return
        val d = day(r.finishedAt, zone)
        val head = when (r.state) {
            StoryState.FINISHED -> "Finished the story" + (if (d != null) " on " + Fmt.dateLabel(d) else "")
            StoryState.NOT_FINISHED -> "Not finished yet"
            StoryState.NO_STORY -> "No story"
            StoryState.UNKNOWN -> "Not known"
        }
        sb.append("<section id=\"story\"><h2>Story <span class=\"sub\">").append(when (r.state) { StoryState.FINISHED -> "finished"; StoryState.NOT_FINISHED -> "not finished"; StoryState.NO_STORY -> "none"; StoryState.UNKNOWN -> "not known" }).append("</span></h2><div class=\"card storyc")
            .append(if (r.state == StoryState.FINISHED) " done" else "").append("\"><p class=\"sthead\"><strong>").append(esc(head)).append("</strong> ")
        sb.append(if (r.manual) "<span class=\"pill name\">set by hand</span>" else if (r.state == StoryState.UNKNOWN) "" else "<span class=\"pill\">from the achievements</span>").append("</p>")
        // Editions of one game can share a trophy list (Horizon Zero Dawn and its Complete Edition): the same achievement then appears once per key.
        val members = distinct(r.members)
        val list = members.size > 1
        if (r.state == StoryState.FINISHED || r.state == StoryState.NOT_FINISHED) {
            if (list) {
                sb.append("<p class=\"small muted\">").append(if (r.allOf) "Finished once all of these are earned:" else "Finished when any one of these is earned:").append("</p>")
                val gs = groups(members)
                val many = gs.size > 1
                if (!many) sb.append("<ul class=\"kvs stm\">")
                for (g in gs) {
                    if (many) { heading(sb, g.source); sb.append("<ul class=\"kvs stm\">") }
                    g.members.forEach { member(sb, it, zone, s.icons, !many) }
                    if (many) sb.append("</ul>")
                }
                if (!many) sb.append("</ul>")
            } else if (r.achName != null) {
                val one = members.singleOrNull()
                sb.append("<p class=\"small\">Ending achievement: ")
                if (one != null) { val ic = s.icons[one.source + "\u0000" + one.name]; AchIcon.img(sb, ic?.icon, ic?.iconLocked, one.earned); sb.append(" ") }
                sb.append("&ldquo;").append(esc(r.achName)).append("&rdquo;")
                if (one != null) sb.append(" <span class=\"muted\">").append(esc(Fmt.achSource(one.source))).append("</span>")
                sb.append("</p>")
            } else if (r.manual && r.state == StoryState.FINISHED) {
                sb.append("<p class=\"small muted\">Marked finished by hand").append(if (d == null) " (no date)" else "").append(".</p>")
            }
            if (r.state == StoryState.FINISHED && d == null && !r.manual) sb.append("<p class=\"small muted\">The date of the unlock is not known.</p>")
        } else if (r.suggestion) {
            sb.append("<p class=\"small muted\">A low-confidence guess, not counted: ")
            sb.append(r.members.joinToString(" or ") { "&ldquo;" + esc(it.name) + "&rdquo;" + (if (it.earned) " (earned)" else "") }).append(". Set the ending under Advanced if it is right.</p>")
        } else if (r.state == StoryState.UNKNOWN) {
            sb.append("<p class=\"small muted\">").append(esc(r.why.replaceFirstChar { it.uppercase() })).append(".</p>")
        } else if (r.state == StoryState.NO_STORY && r.why.isNotEmpty()) {
            sb.append("<p class=\"small muted\">").append(esc(r.why.replaceFirstChar { it.uppercase() })).append(".</p>")
        }
        sb.append("</div></section>")
    }

    /** The Advanced controls: pick the ending achievement(s), or say no story / finished / not finished by hand, or go back to the automatic answer. */
    fun controls(sb: StringBuilder, g: ReportGame, s: StoryDetail?) {
        val key = g.keys.firstOrNull() ?: return
        sb.append("<section id=\"storyctl\"><h2>Story</h2><div class=\"edit stctl\" data-game=\"").append(esc(Html.keyStr(key.ref))).append("\">")
        val n = s?.choices?.sumOf { it.items.size } ?: 0
        if (n > 0) {
            sb.append("<label for=\"stach\" class=\"small\">Ending achievement</label><select id=\"stach\" multiple size=\"8\" aria-describedby=\"sthint\">")
            for (k in s!!.choices) {
                sb.append("<optgroup label=\"").append(esc(Fmt.achSource(k.source) + " " + k.sourceGameId)).append("\">")
                for (i in k.items) sb.append("<option data-s=\"").append(esc(k.source)).append("\" data-g=\"").append(esc(k.sourceGameId)).append("\" data-a=\"").append(esc(i.achId)).append("\">")
                    .append(if (i.earned) "&#10003; " else "").append(esc(i.name)).append("</option>")
                sb.append("</optgroup>")
            }
            sb.append("</select><p class=\"muted small\" id=\"sthint\">Pick one, or hold Ctrl or Cmd to pick several endings.</p>")
            sb.append("<div class=\"stneed\" role=\"group\" aria-label=\"When several are picked\"><label><input type=\"radio\" name=\"stneed\" value=\"any\" checked> Any one finishes the story</label>")
                .append("<label><input type=\"radio\" name=\"stneed\" value=\"all\"> All of them are needed</label></div>")
            sb.append("<button type=\"button\" data-act=\"storyach\">Use as the ending</button> ")
        } else {
            sb.append("<p class=\"muted small\">No achievements are stored for this game yet, so there is nothing to pick from.</p>")
        }
        sb.append("<div class=\"stbtns\"><button type=\"button\" class=\"quiet\" data-act=\"storyno\">No story</button><button type=\"button\" class=\"quiet\" data-act=\"storynot\">Not finished</button>")
            .append("<label class=\"small\" for=\"stdate\">Finished on</label><input type=\"date\" id=\"stdate\"><button type=\"button\" class=\"quiet\" data-act=\"storyfin\">Finished by hand</button>")
        if (s?.result?.manual == true) sb.append("<button type=\"button\" class=\"quiet\" data-act=\"storyreset\">Reset to automatic</button>")
        sb.append("</div><span class=\"msg\" role=\"status\"></span>")
        sb.append("<p class=\"muted small\">Finished by hand takes the date field above (optional). Your choice stays until you reset it.</p></div></section>")
    }

    const val CSS = """
.sty{display:inline-flex;align-items:center;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--ok);color:var(--ok);background:var(--ok-bg);white-space:nowrap;font-weight:500;vertical-align:middle}
.gbadge>*+*{margin-left:6px}
.storyc.done{border-color:var(--ok)}.sthead{margin:0 0 4px}.sthead strong{font-size:1.05rem}
.sth{margin:10px 0 2px}.sth .chip{font-size:.78rem}.an{display:inline-flex;align-items:center;gap:8px}
.stm{margin-top:4px}.stm li{align-items:baseline}
.stctl{display:flex;flex-direction:column;align-items:flex-start;gap:6px}.stctl select{width:100%;max-width:520px}
.stneed{display:flex;flex-wrap:wrap;gap:4px 16px;font-size:.88rem}.stneed label{display:inline-flex;gap:6px;align-items:center}
.stbtns{display:flex;flex-wrap:wrap;gap:6px 8px;align-items:center}
""" + AchIcon.CSS
}
