// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.DlcProgress
import io.github.robhannan.playtracker.core.ach.StoryMemberRow
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.LocalDate
import java.time.ZoneId

/** A game's stored story answer as the Games list needs it (one row of `story_result`, no JSON parsed). [finishedAt] is ISO UTC, `YYYY-MM-DD`, or null. */
data class StoryBrief(val state: StoryState, val finishedAt: String?, val manual: Boolean = false, val campaigns: List<StoryMemberRow> = emptyList(), val dlc: List<DlcProgress> = emptyList())

/** One achievement offered in the "set the ending" picker. */
data class StoryChoice(val achId: String, val name: String, val earned: Boolean, val icon: String? = null, val iconLocked: String? = null, val additional: Boolean = false)

/** The achievements of one source key, for the picker (grouped by key). */
data class StoryChoiceKey(val source: String, val sourceGameId: String, val items: List<StoryChoice>)

/** One game's detail-page data: its stored result and the achievements it can be pointed at. */
class StoryDetail(val result: StoryResult, val choices: List<StoryChoiceKey>) {
    val isCollection = result.allOf && result.members.isNotEmpty() && result.members.all { it.campaign != null }

    /** Icons of the keys' achievements by `source`, NUL, name (what a stored member row carries): used to draw the ending lists. */
    val icons: Map<String, StoryChoice> by lazy {
        val m = HashMap<String, StoryChoice>()
        for (k in choices) for (i in k.items) if (i.icon != null || i.iconLocked != null) m.putIfAbsent(k.source + "\u0000" + i.name, i)
        m
    }

    /** The same by name alone, an earned copy first: a single ending and the DLC rows store only the achievement's name. */
    val byName: Map<String, StoryChoice> by lazy {
        val m = HashMap<String, StoryChoice>()
        for (k in choices) for (i in k.items.sortedBy { !it.earned }) m.putIfAbsent(i.name, i)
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
        if (b == null) return
        if (b.campaigns.isNotEmpty()) {
            val done = b.campaigns.count { it.earned }
            val icon = if (b.state == StoryState.FINISHED) Overview.COLLECTION else ""
            val style = if (icon.isEmpty()) " pending" else ""
            sb.append("""<span class="sty$style">$icon$done/${b.campaigns.size} campaigns</span>""")
        } else if (b.state == StoryState.FINISHED) {
            val d = day(b.finishedAt, zone)
            val label = "Finished the story" + (if (d != null) " on " + Fmt.dateLabel(d) else "") + (if (b.manual) " (set by hand)" else "")
            sb.append("<span class=\"sty\" role=\"img\" aria-label=\"").append(esc(label)).append("\" title=\"").append(esc(label)).append("\">${Overview.FINISHED} Completed</span>")
        }
        dlcChip(sb, b.dlc)
    }

    /** `2/3 DLC` beside the story chip, independent of it: the DLC mark only once every tracked campaign is finished. */
    private fun dlcChip(sb: StringBuilder, dlc: List<DlcProgress>) {
        if (dlc.isEmpty()) return
        val done = dlc.count { it.finished }
        val all = done == dlc.size
        val label = "$done of ${dlc.size} DLC campaigns finished"
        sb.append("""<span class="sty dlc${if (all) "" else " pending"}" title="${esc(label)}" aria-label="${esc(label)}">${if (all) Overview.DLC else ""}$done/${dlc.size} DLC</span>""")
    }

    /**
     * The game page's DLC section: one row per tracked campaign with its date; nothing when none is tracked. [covers]: IGDB box art by DLC name
     * ([io.github.robhannan.playtracker.core.ach.Dlc.covers]): a DLC's cover is its row's picture, with its ending achievement's icon moved beside the name in the note.
     */
    fun dlcSection(sb: StringBuilder, s: StoryDetail?, zone: ZoneId, covers: Map<String, String> = emptyMap()) {
        val rows = s?.result?.dlc.orEmpty()
        if (rows.isEmpty()) return
        val done = rows.count { it.finished }
        val all = done == rows.size
        sb.append("""<section id="dlc"><h2>DLC <span class="sub">${if (all) Overview.DLC else ""}$done of ${rows.size} finished</span></h2>""")
        sb.append("""<div class="card storyc${if (all) " done" else ""}"><ul class="kvs stm campaigns">""")
        for (r in rows) {
            // The ending's icon beside the name; several (a DLC's episodes) go in a strip under it, each named in its tooltip.
            val endings = r.endings.mapNotNull { n -> s?.byName?.get(n)?.let { n to it } }
            val one = endings.singleOrNull()
            val cover = covers[r.name]
            // An anthology's row runs as tall as its episode list: its picture and status stay at the top, level with its name
            sb.append(if (endings.size > 1) """<li class="eps"><span class="an">""" else """<li><span class="an">""")
            // The DLC's box art, whole at 3:4 and greyed until finished; with none, the ending's icon, or else the Playd DLC mark (green once finished)
            if (cover != null) sb.append("""<img class="ai dcov${if (r.finished) "" else " lk"}" src="${esc(coverUrl(cover))}" width="30" height="40" alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror="${AchIcon.ON_ERROR}">""")
            else if (one != null) AchIcon.img(sb, one.second.icon, one.second.iconLocked, one.second.earned)
            else sb.append("""<span class="ai dlcai${if (r.finished) " ok" else ""}" aria-hidden="true">${Overview.DLC}</span>""")
            // The open circle takes the Playd tick's width, so the names line up
            sb.append("<span>").append(if (r.finished) """<span class="dtk">${Overview.FINISHED}<span class="vh">Finished: </span></span>""" else """<span class="dtk open" aria-hidden="true">&#9675;</span>""").append(esc(r.name))
            val note = if (r.manual) "-" else r.evidence ?: "-"
            sb.append("""<small class="muted">""")
            // Under a cover, the ending achievement's icon sits beside its name
            if (cover != null && one != null && !r.manual) { sb.append("""<span class="nai">"""); AchIcon.img(sb, one.second.icon, one.second.iconLocked, one.second.earned); sb.append("</span>") }
            sb.append(esc(note)).append("</small>")
            // An anthology's episodes: a line each under the count, its icon beside its name like a single ending's
            if (endings.size > 1) {
                sb.append("""<span class="dlceps">""")
                for ((n, c) in endings) {
                    sb.append("""<small class="muted"><span class="nai">"""); AchIcon.img(sb, c.icon, c.iconLocked, c.earned); sb.append("</span>").append(esc(n)).append("</small>")
                }
                sb.append("</span>")
            }
            sb.append("</span>")
            val status = when {
                r.missing -> "Awaiting data"
                !r.finished -> "Not finished"
                else -> day(r.date, zone)?.let { Fmt.dateLabel(it) } ?: "Finished"
            }
            sb.append("</span><b>").append(esc(status)).append("</b></li>")
        }
        sb.append("</ul></div></section>")
    }

    /** IGDB's 90x128 cover size: sharp at 30x40 on a 3x screen. */
    private fun coverUrl(id: String) = "https://images.igdb.com/igdb/image/upload/t_cover_small/$id.jpg"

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

    /** The Story section's one header line, after "Story": "finished on 5 Sep 2018", "finished" (no date), "not finished yet", "no story" or "not known". */
    fun status(state: StoryState, d: LocalDate?): String = when (state) {
        StoryState.FINISHED -> "finished" + (if (d != null) " on " + Fmt.dateLabel(d) else "")
        StoryState.NOT_FINISHED -> "not finished yet"
        StoryState.NO_STORY -> "no story"
        StoryState.UNKNOWN -> "not known"
    }

    private fun collection(sb: StringBuilder, s: StoryDetail, zone: ZoneId) {
        val r = s.result
        val done = r.members.count { it.earned }
        val date = day(r.finishedAt, zone)
        val complete = r.state == StoryState.FINISHED
        val label = if (complete) "Completed" + (date?.let { " on " + esc(Fmt.dateLabel(it)) } ?: "") else "In progress"
        val icon = if (complete) Overview.COLLECTION else ""
        sb.append("""<section id="story"><h2>Collection <span class="sub">$icon$label</span></h2>""")
        sb.append("""<div class="card storyc${if (complete) " done" else ""}"><strong>$done of ${r.members.size} campaigns finished</strong>""")
        sb.append("""<ul class="kvs stm campaigns">""")
        for (m in r.members) {
            val ic = s.icons[m.source + "\u0000" + m.name]
            sb.append("""<li><span class="an">""")
            AchIcon.img(sb, ic?.icon, ic?.iconLocked, m.earned)
            sb.append("<span>").append(if (m.earned) "&#10003; " else "&#9675; ").append(esc(m.campaign.orEmpty()))
            if (!m.missing) sb.append("""<small class="muted">${esc(m.name)} · ${esc(Fmt.achSource(m.source))}</small>""")
            val status = when {
                m.missing -> "Awaiting data"
                !m.earned -> "Not finished"
                else -> day(m.at, zone)?.let { Fmt.dateLabel(it) } ?: "Finished"
            }
            sb.append("</span></span><b>").append(esc(status)).append("</b></li>")
        }
        sb.append("</ul></div></section>")
    }

    /** The game page's Story section (one header, then a card with the details when there are any); nothing when there is no stored result yet. */
    fun section(sb: StringBuilder, s: StoryDetail?, zone: ZoneId) {
        val r = s?.result ?: return
        if (s.isCollection) return collection(sb, s, zone)
        val d = day(r.finishedAt, zone)
        sb.append("<section id=\"story\"><h2>Story <span class=\"sub\">").append(esc(status(r.state, d))).append("</span></h2>")
        val body = StringBuilder()
        // Editions of one game can share a trophy list (Horizon Zero Dawn and its Complete Edition): the same achievement then appears once per key.
        val members = if (r.allOf) r.members else distinct(r.members)
        val list = members.size > 1
        if (r.state == StoryState.FINISHED || r.state == StoryState.NOT_FINISHED) {
            if (list) {
                body.append("<p class=\"small muted\">").append(if (r.allOf) "${members.count { it.earned }} of ${members.size} required endings earned" else "Finished when any one of these is earned:").append("</p>")
                val gs = groups(members)
                val many = gs.size > 1
                if (!many) body.append("<ul class=\"kvs stm\">")
                for (g in gs) {
                    if (many) { heading(body, g.source); body.append("<ul class=\"kvs stm\">") }
                    g.members.forEach { member(body, it, zone, s.icons, !many) }
                    if (many) body.append("</ul>")
                }
                if (!many) body.append("</ul>")
            } else if (r.achName != null) {
                // Drawn like the Achievements card's latest unlock: icon, a small label line, the name
                val one = members.singleOrNull()
                val ic = one?.let { s.icons[it.source + "\u0000" + it.name] } ?: s.byName[r.achName]
                val earned = one?.earned ?: ic?.earned ?: (r.state == StoryState.FINISHED)
                body.append("""<div class="achlatest stend">""")
                AchIcon.img(body, ic?.icon, ic?.iconLocked, earned)
                body.append("""<div><div class="muted small">Ending achievement""")
                if (one != null) body.append(" · ").append(esc(Fmt.achSource(one.source)))
                if (!earned) body.append(" · not earned yet")
                body.append("</div><strong>").append(esc(r.achName)).append("</strong></div></div>")
            } else if (r.manual && r.state == StoryState.FINISHED) {
                // Like a DLC set by hand: the Playd completed mark where the ending's icon would be, "-" for its name
                body.append("""<div class="achlatest stend"><span class="ai dlcai ok" aria-hidden="true">${Overview.FINISHED}</span>""")
                body.append("""<div><div class="muted small">Ending achievement</div><strong>-</strong></div></div>""")
            }
            if (r.state == StoryState.FINISHED && d == null && !r.manual) body.append("<p class=\"small muted\">The date of the unlock is not known.</p>")
        } else if (r.suggestion) {
            body.append("<p class=\"small muted\">A low-confidence guess, not counted: ")
            body.append(r.members.joinToString(" or ") { "&ldquo;" + esc(it.name) + "&rdquo;" + (if (it.earned) " (earned)" else "") }).append(". Set the ending under Advanced if it is right.</p>")
        } else if (r.why.isNotEmpty() && (r.state == StoryState.UNKNOWN || r.state == StoryState.NO_STORY)) {
            body.append("<p class=\"small muted\">").append(esc(r.why.replaceFirstChar { it.uppercase() })).append(".</p>")
        }
        if (body.isNotEmpty()) sb.append("<div class=\"card storyc").append(if (r.state == StoryState.FINISHED) " done" else "").append("\">").append(body).append("</div>")
        sb.append("</section>")
    }

    fun playedControls(sb: StringBuilder, key: KeyRef, story: StoryDetail?, zone: ZoneId) {
        val date = day(story?.result?.finishedAt, zone)
        val done = story != null
        val title = if (done) "Story completed" else "Story completion"
        val action = if (done) "Save changes" else "Mark as completed"
        sb.append("""<section id="story" class="finish-card"><div class="edit stctl" data-game="${esc(Html.keyStr(key))}">
            <div class="finish-head"><h2>""")
        if (done) sb.append(Overview.FINISHED)
        sb.append(title).append("""</h2><button type="button" id="finish-toggle" aria-expanded="false" aria-controls="finish-date">
            <span>${if (done) "Edit" else GameHeader.calendar + "Add date"}</span><span>Cancel</span></button></div>""")
        if (date != null) sb.append("""<time datetime="$date">${esc(Fmt.dateLabel(date))}</time>""")
        sb.append("""<div id="finish-date" hidden><label for="stdate">Finished on <span>(optional)</span></label>
            <input type="date" id="stdate" value="${date ?: ""}"><button type="button" class="quiet" id="finish-clear">Clear</button></div>
            <div class="finish-actions"${if (done) " hidden" else ""}>
            <button type="button" data-act="storyfin">$action</button>""")
        if (done) sb.append("""<button type="button" class="quiet" data-act="storyreset">Undo completion</button>""")
        sb.append("""</div><span class="msg" role="status"></span></div></section>""")
    }

    /** The Advanced controls: pick the ending achievement(s), or say no story / finished / not finished by hand, or go back to the automatic answer. */
    fun controls(sb: StringBuilder, g: ReportGame, s: StoryDetail?, addons: List<String> = emptyList()) {
        val key = g.keys.firstOrNull() ?: return
        sb.append("<section id=\"storyctl\"><h2>Story</h2><div class=\"edit stctl\" data-game=\"").append(esc(Html.keyStr(key.ref))).append("\">")
        val n = s?.choices?.sumOf { it.items.size } ?: 0
        if (n > 0) {
            if (s!!.choices.any { k -> k.items.any { it.additional } }) {
                sb.append("""<label class="small"><input type="checkbox" id="stextra"> Include add-ons and extra trophy groups</label>""")
            }
            sb.append("<label for=\"stach\" class=\"small\">Ending achievement</label><select id=\"stach\" multiple size=\"8\" aria-describedby=\"sthint\">")
            for (k in s.choices) {
                sb.append("<optgroup label=\"").append(esc(Fmt.achSource(k.source) + " " + k.sourceGameId)).append("\">")
                for (i in k.items) {
                    sb.append(if (i.additional) "<option data-extra hidden disabled" else "<option")
                        .append(""" data-s="${esc(k.source)}" data-g="${esc(k.sourceGameId)}" data-a="${esc(i.achId)}">""")
                        .append(if (i.earned) "&#10003; " else "").append(esc(i.name))
                        .append(if (i.additional) " (extra group)" else "").append("</option>")
                }
                sb.append("</optgroup>")
            }
            sb.append("</select><p class=\"muted small\" id=\"sthint\">Pick one, or hold Ctrl or Cmd to pick several endings.</p>")
            sb.append("<div class=\"stneed\" role=\"group\" aria-label=\"When several are picked\"><label><input type=\"radio\" name=\"stneed\" value=\"any\" checked> Any one finishes the story</label>")
                .append("<label><input type=\"radio\" name=\"stneed\" value=\"all\"> All are required (collections)</label></div>")
            sb.append("""<div id="stcampaigns" hidden><p class="small muted">Name each campaign to track a collection. Leave all names blank for a plain list of required achievements.</p><div></div></div>""")
            sb.append("<button type=\"button\" data-act=\"storyach\">Use as the ending</button> ")
        } else {
            sb.append("<p class=\"muted small\">No achievements are stored for this game yet, so there is nothing to pick from.</p>")
        }
        sb.append("<div class=\"stbtns\"><button type=\"button\" class=\"quiet\" data-act=\"storyno\">No story</button><button type=\"button\" class=\"quiet\" data-act=\"storynot\">Not finished</button>")
            .append("<label class=\"small\" for=\"stdate\">Finished on</label><input type=\"date\" id=\"stdate\"><button type=\"button\" class=\"quiet\" data-act=\"storyfin\">Finished by hand</button>")
        if (s?.result?.manual == true) sb.append("<button type=\"button\" class=\"quiet\" data-act=\"storyreset\">Reset to automatic</button>")
        sb.append("</div><span class=\"msg\" role=\"status\"></span>")
        sb.append("<p class=\"muted small\">Finished by hand takes the date field above (optional). Your choice stays until you reset it.</p></div></section>")
        val action = if (g.manualPerfect) "reset_perfect" else "perfect"
        val label = if (g.manualPerfect) "Remove manual 100%" else "Mark as 100%"
        sb.append("""<section id="perfectctl"><h2>100% completion</h2><div class="edit stctl" data-game="${esc(Html.keyStr(key.ref))}">""")
            .append("""<p class="small muted">This trophy is separate from story completion and platform achievements.</p>""")
            .append("""<button type="button" data-act="$action">$label</button><span class="msg" role="status"></span></div></section>""")
        dlcControls(sb, key.ref, s, addons)
    }

    /**
     * DLC campaigns: each tracked one can be marked finished or not by hand, removed, or returned to detection; a new one is tracked from the endings picked in the
     * Story picker above, or set by hand. IGDB's add-on names are only suggestions for the name field: being listed never counts.
     */
    private fun dlcControls(sb: StringBuilder, key: KeyRef, s: StoryDetail?, addons: List<String>) {
        val rows = s?.result?.dlc.orEmpty()
        sb.append("""<section id="dlcctl"><h2>DLC campaigns</h2><div class="edit stctl" data-game="${esc(Html.keyStr(key))}">""")
        sb.append("""<p class="small muted">Tracked separately from the story and from 100%. A DLC counts only when an ending is earned or you mark it by hand.</p>""")
        if (rows.isNotEmpty()) {
            sb.append("""<ul class="kvs stm dlcrows">""")
            for (r in rows) {
                val n = esc(r.name)
                sb.append("""<li data-dlc="$n"><span>$n</span><span class="stbtns">""")
                if (!(r.manual && r.finished)) sb.append("""<button type="button" class="quiet" data-act="dlcfin">Finished</button>""")
                if (!(r.manual && !r.finished)) sb.append("""<button type="button" class="quiet" data-act="dlcnot">Not finished</button>""")
                if (r.manual) sb.append("""<button type="button" class="quiet" data-act="dlcreset">Reset</button>""")
                sb.append("""<button type="button" class="quiet" data-act="dlcremove">Remove</button></span></li>""")
            }
            sb.append("</ul>")
        }
        sb.append("""<label for="dlcname" class="small">Campaign name</label><input type="text" id="dlcname" maxlength="120" list="dlcnames" autocomplete="off">""")
        if (addons.isNotEmpty()) {
            sb.append("""<datalist id="dlcnames">""")
            for (a in addons.distinct()) sb.append("""<option value="${esc(a)}">""")
            sb.append("</datalist>")
        }
        sb.append("""<div class="stbtns">""")
        if ((s?.choices?.sumOf { it.items.size } ?: 0) > 0) sb.append("""<button type="button" data-act="dlctrack">Track with the picked ending</button>""")
        sb.append("""<button type="button" class="quiet" data-act="dlcfin">Finished by hand</button><button type="button" class="quiet" data-act="dlcnot">Not finished</button></div>""")
        sb.append("""<p class="muted small">Pick the DLC's ending in the Story picker above (several with "All are required" when each must be earned). Finished by hand takes the Story date field.</p>""")
        sb.append("""<span class="msg" role="status"></span></div></section>""")
    }

    const val CSS = """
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
""" + AchIcon.CSS
}
