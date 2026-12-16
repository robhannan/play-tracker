package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The year heatmap (docs/PLAN.md, "Report: heatmap"): one cell per local day (Europe/London, the derive day boundary) for the last 12 months, Monday to
 * Sunday rows and a column per week, coloured by the day's minutes on any platform. An *active day* has a `play_days` row; dated imports (Sony's data report)
 * only fill a day with no tracked play, coloured by their minutes like tracked play (the user treats the export as authoritative here), so days before tracking that the import knows are not "no data". A day with a row but unknown minutes is active (level 1). The levels are fixed ([level]) so colours stay comparable
 * over time. A day with no play at all but evidence that a game was played (achievements or trophies earned that day, `ach_items`; a platform's reported last-played time) is hatched ('a', "played, time unknown"). Each cell's text
 * breaks the day down by game. Server-rendered (no script needed to see it). No `android.*`, no I/O.
 */
object Heatmap {
    /** How many days (ending today) the page holds: the SQL window; enough for the 53 week columns (at most 371 days). */
    const val WINDOW_DAYS = 371

    /** Lower bounds, in minutes, of levels 2, 3 and 4 (level 1 is anything below the first, including unknown minutes). */
    val THRESHOLDS = intArrayOf(30, 90, 180)

    /** 0 = no play; 1 = under 30 m (or minutes unknown); 2 = 30 to 89 m; 3 = 90 to 179 m; 4 = 180 m and more. */
    fun level(minutes: Int, active: Boolean): Int = when {
        !active -> 0
        minutes >= THRESHOLDS[2] -> 4
        minutes >= THRESHOLDS[1] -> 3
        minutes >= THRESHOLDS[0] -> 2
        else -> 1
    }

    /** Minutes per active local day (key present = active) from the report's data: the window aggregate, else the days it holds. */
    fun daily(data: ReportData): Map<LocalDate, Int> {
        data.daily?.let { return it }
        val out = HashMap<LocalDate, Int>()
        for (d in data.days) { val date = Fmt.parseDate(d.date) ?: continue; out.merge(date, d.minutes, Int::plus) }
        return out
    }

    /** What the page calls the source of imported days in a cell's text and the legend (`play_days.basis = 'import'` is the Sony data report today). */
    const val IMPORT_SOURCE = "Sony data report"

    /** The first day with data: the earlier of the first run of anything and the first play day; null when there is neither. */
    fun trackedSince(data: ReportData, daily: Map<LocalDate, Int>): LocalDate? =
        listOfNotNull(data.trackedSince?.let(Fmt::parseDate), daily.keys.minOrNull()).minOrNull()

    /** The most games a day's text names; the rest are "+N more" (keeps a busy day's text, and the page, small). */
    const val MAX_LISTED = 6

    /** Per game play of each day: the report's window aggregate, else the days it holds (tracked only). */
    fun dayGames(data: ReportData): Map<LocalDate, List<HeatPlay>> {
        data.dayGames?.let { return it }
        val out = HashMap<LocalDate, MutableList<HeatPlay>>()
        for (d in data.days) {
            val date = Fmt.parseDate(d.date) ?: continue
            val l = out.getOrPut(date) { ArrayList() }
            val i = l.indexOfFirst { it.gameId == d.gameId }
            if (i < 0) l.add(HeatPlay(d.gameId, d.minutes, d.known)) else l[i] = HeatPlay(d.gameId, l[i].minutes + d.minutes, l[i].known || d.known)
        }
        return out
    }

    /** One hour (`yyyy-MM-ddTHH`, ISO UTC) of one game's evidence, as the aggregate queries give it: [count] unlocks in that hour (unused for last played). */
    class HourRow(val gameId: Int, val hour: String, val count: Int = 1)

    private fun londonDay(hour: String): LocalDate? =
        try { Instant.parse("$hour:00:00Z").atZone(Totals.LONDON).toLocalDate() } catch (e: java.time.format.DateTimeParseException) { null }

    /**
     * Hourly UTC evidence to local days: each hour bucket is converted on its own, so the day boundary is right across the clock changes (a clock change
     * happens on a whole hour); an unreadable hour is skipped. [ach] are unlock counts, [lastPlayed] the hours of platforms' reported last-played times (any
     * number per game: every distinct one the stored snapshots hold). One entry per game and day.
     */
    fun unknownDays(ach: List<HourRow>, lastPlayed: List<HourRow>): Map<LocalDate, List<HeatUnk>> {
        val sums = HashMap<LocalDate, HashMap<Int, HeatUnk>>()
        for (r in ach) { val day = londonDay(r.hour) ?: continue; sums.getOrPut(day) { HashMap() }.merge(r.gameId, HeatUnk(r.gameId, r.count)) { a, b -> a.copy(achievements = a.achievements + b.achievements) } }
        for (r in lastPlayed) { val day = londonDay(r.hour) ?: continue; sums.getOrPut(day) { HashMap() }.merge(r.gameId, HeatUnk(r.gameId, 0, true)) { a, _ -> a.copy(lastPlayed = true) } }
        return sums.mapValues { e -> e.value.values.toList() }
    }

    /** "3 achievements", "last played", or both. */
    private fun evidence(u: HeatUnk): String = listOfNotNull(
        if (u.achievements > 0) (if (u.achievements == 1) "1 achievement" else "${u.achievements} achievements") else null,
        if (u.lastPlayed) "last played" else null,
    ).joinToString(", ")

    /**
     * What a day says about itself (the cell's title, and the line under the grid when a cell is tapped): the day's total, then its games, busiest first
     * (unknown minutes last), then games with evidence of play but no time ([unk], not among [play]). A day with no play but such games ('a') says "played, time
     * unknown" and lists them with their evidence. [names] maps game ids to names.
     */
    fun dayText(d: LocalDate, kind: Char, minutes: Int, play: List<HeatPlay> = emptyList(), unk: List<HeatUnk> = emptyList(), names: Map<Int, String> = emptyMap()): String {
        fun name(id: Int) = names[id] ?: "Unknown game"
        val head = Fmt.dayLabel(d) + ": " + when (kind) {
            'n' -> "no data (before tracking began)"
            '0' -> "no play"
            'a' -> "played, time unknown"
            else -> if (minutes > 0) Fmt.minutes(minutes) else "played, time unknown"
        }
        if (kind == 'n' || kind == '0') return head
        val parts = play.sortedWith(compareBy({ -it.minutes }, { name(it.gameId) }))
            .map { name(it.gameId) + " (" + (if (it.minutes > 0) Fmt.minutes(it.minutes) else "time unknown") + ")" } +
            unk.sortedWith(compareBy({ -it.achievements }, { name(it.gameId) }))
                .map { name(it.gameId) + " (" + (if (kind == 'a') evidence(it) else "time unknown, " + evidence(it)) + ")" }
        if (parts.isEmpty()) return head
        return "$head \u2014 ${parts.take(MAX_LISTED).joinToString(", ")}" + if (parts.size > MAX_LISTED) ", +${parts.size - MAX_LISTED} more" else ""
    }

    /** One day: 'n' before tracking, 'a' for evidence of play without any play or time, else the level digit. */
    private fun kind(d: LocalDate, since: LocalDate?, daily: Map<LocalDate, Int>, imported: Map<LocalDate, Int>, hasUnk: Boolean): Char = when {
        d in daily && (since == null || !d.isBefore(since)) -> '0' + level(daily[d] ?: 0, true)
        (imported[d] ?: 0) > 0 && d !in daily -> '0' + level(imported[d] ?: 0, true)   // imported play only (Sony's data report): shown like tracked play, by the user's choice
        hasUnk -> 'a'   // no play at all, but evidence of play (achievements, last played): over "no data" and "no play"
        since == null || d.isBefore(since) -> 'n'
        else -> '0' + level(0, false)
    }

    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /**
     * The heatmap tile: label, month names above the grid, the cells (Monday first, the week of today last; days after today are invisible spacers),
     * and a caption (the count of days played, replaced by a tapped day's text) with the legend.
     */
    fun render(sb: StringBuilder, data: ReportData, today: LocalDate) {
        val daily = daily(data)
        val since = trackedSince(data, daily)
        val first = today.minusDays(364).let { it.minusDays((it.dayOfWeek.value - 1).toLong()) }   // the Monday on or before a year ago
        val weeks = (ChronoUnit.DAYS.between(first, today) / 7).toInt() + 1
        val played = daily.keys.count { !it.isBefore(first) && !it.isAfter(today) }
        val imported = data.importedDaily.filter { (d, m) -> m > 0 && d !in daily && !d.isBefore(first) && !d.isAfter(today) }
        val total = played + imported.size
        val plays = dayGames(data)
        val names = data.games.associate { it.id to it.name }
        /** The tracked or imported play of a day (tracked wins, as in the colour), and the games with only evidence of play that day. */
        fun dayPlay(d: LocalDate) = plays[d]?.let { l -> l.filter { !it.imported }.ifEmpty { l } }.orEmpty()
        fun dayUnk(d: LocalDate): List<HeatUnk> { val ids = dayPlay(d).map { it.gameId }.toSet(); return data.unknownDays[d].orEmpty().filter { it.gameId !in ids } }
        val unkOnly = (0 until weeks * 7).count { i -> val d = first.plusDays(i.toLong()); !d.isAfter(today) && kind(d, since, daily, data.importedDaily, dayUnk(d).isNotEmpty()) == 'a' }
        val summary = (if (total == 1) "1 day played" else "$total days played") + " in the last 12 months" + if (unkOnly > 0) ", $unkOnly more with time unknown" else ""

        sb.append("<div class=\"stat heat\" id=\"heat\" role=\"group\" aria-label=\"Daily play, last 12 months. ").append(summary).append(".\"><span class=\"muted\">Last 12 months</span>")
        sb.append("<div class=\"hm\" style=\"--w:").append(weeks).append("\"><div class=\"hm-m\" aria-hidden=\"true\">")
        // A label where a month begins, and at the first column for the month already running; none that would crowd the one before or run off the right.
        val labels = ArrayList<Pair<Int, Int>>()
        for (w in 0 until weeks) {
            val monday = first.plusDays(w * 7L)
            val start = (0..6).map { monday.plusDays(it.toLong()) }.firstOrNull { it.dayOfMonth == 1 } ?: (if (w == 0) monday else null) ?: continue
            if (w > weeks - 3 || (labels.isNotEmpty() && w - labels.last().first < 4)) continue
            if (labels.size == 1 && labels[0].first == 0 && w < 4 && start.dayOfMonth == 1) labels.clear()   // the partial first month gives way to the next
            labels.add(w to start.monthValue)
        }
        for ((w, m) in labels) sb.append("<em style=\"grid-column:").append(w + 1).append("\">").append(MONTHS[m - 1]).append("</em>")
        sb.append("</div><div class=\"hm-y\" id=\"hm\">")
        for (w in 0 until weeks) for (r in 0..6) {
            val d = first.plusDays(w * 7L + r)
            if (d.isAfter(today)) { sb.append("<i class=\"f\"></i>"); continue }
            val unk = dayUnk(d)
            val k = kind(d, since, daily, data.importedDaily, unk.isNotEmpty())
            val text = Html.esc(dayText(d, k, daily[d] ?: data.importedDaily[d] ?: 0, dayPlay(d), unk, names))
            sb.append("<i").append(if (k == '0' && d != today) "" else " class=\"" + (when (k) { 'n' -> "n"; 'a' -> "a"; else -> "l$k" }) + (if (d == today) " tod" else "") + "\"")
                .append(" title=\"").append(text).append("\"></i>")
        }
        sb.append("</div></div><div class=\"hm-f\"><span class=\"muted\" id=\"hmd\" aria-live=\"polite\">").append(summary).append("</span>")
        sb.append("<span class=\"hm-leg muted\" aria-hidden=\"true\">Less <i></i><i class=\"l1\"></i><i class=\"l2\"></i><i class=\"l3\"></i><i class=\"l4\"></i> More")
        if (since != null && since.isAfter(first)) sb.append(" <i class=\"n\"></i> no data")
        if (unkOnly > 0) sb.append(" <i class=\"a\"></i> played, time unknown")
        sb.append("</span></div></div>")
    }

    internal const val CSS = """
:root{--l0:#e8e5ef;--l1:#d9d0f7;--l2:#b2a0ee;--l3:#8566de;--l4:#5135a4}
@media (prefers-color-scheme:dark){:root{--l0:#26242b;--l1:#2c2358;--l2:#4a3a99;--l3:#7561d6;--l4:#b5a8ff}}
.hero .heat{grid-column:1/-1;gap:8px}
.hm{width:100%}
.hm-m,.hm-y{display:grid;grid-template-columns:repeat(var(--w),minmax(0,1fr));gap:2px}
.hm-m{margin-bottom:3px;height:.9rem}
.hm-m em{font-style:normal;font-size:.7rem;line-height:.9rem;color:var(--muted);white-space:nowrap}
.hm-y{grid-template-rows:repeat(7,auto);grid-auto-flow:column}
.hm-y i,.hm-leg i{display:block;aspect-ratio:1;border-radius:1px;background:var(--l0)}
.hm-y i.l1,.hm-leg i.l1{background:var(--l1)}.hm-y i.l2,.hm-leg i.l2{background:var(--l2)}.hm-y i.l3,.hm-leg i.l3{background:var(--l3)}.hm-y i.l4,.hm-leg i.l4{background:var(--l4)}
.hm-y i.n,.hm-leg i.n{background:transparent;box-shadow:inset 0 0 0 1px var(--border)}
.hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient(135deg,var(--l3) 0 1px,var(--l0) 1px 3px)}
.hm-y i[title]{cursor:pointer}
.hm-y i.f{visibility:hidden}.hm-y i.tod{outline:1.5px solid var(--accent);outline-offset:0}
.hm-f{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:4px 16px;font-size:.8rem}
.hm-leg{display:inline-flex;align-items:center;gap:3px}.hm-leg i{width:10px;height:10px;border-radius:2px}
@media (min-width:760px){.hm-m,.hm-y{gap:3px}.hm-y i{border-radius:3px}}
"""

    /** Tap (or click) a day to read it under the grid and keep it there, as there is no hover on a phone; hovering shows a day until the pointer leaves the grid. */
    internal const val JS = """
var hm=document.getElementById('hm'),hd=document.getElementById('hmd');
if(hm&&hd){var pin=hd.textContent;
hm.addEventListener('click',function(e){var t=e.target.title;if(t){pin=t;hd.textContent=t;}});
hm.addEventListener('mouseover',function(e){var t=e.target.title;if(t)hd.textContent=t;});
hm.addEventListener('mouseleave',function(){hd.textContent=pin;});}
"""
}
