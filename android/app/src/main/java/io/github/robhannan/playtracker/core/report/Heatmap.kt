package io.github.robhannan.playtracker.core.report

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The year heatmap (docs/PLAN.md, "Report: heatmap"): one cell per local day (Europe/London, the derive day boundary) for the last 12 months, Monday to
 * Sunday rows and a column per week, coloured by the day's minutes on any platform. An *active day* has a `play_days` row; dated imports (Sony's data report)
 * only fill a day with no tracked play, in one lighter hatched "approx." shade ([IMPORT_SOURCE]), so days before tracking that the import knows are not "no data". A day with a row but unknown minutes is active (level 1). The levels are fixed ([level]) so colours stay comparable
 * over time. Server-rendered (no script needed to see it). No `android.*`, no I/O.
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

    /** What a day says about itself (the cell's title, and the line under the grid when a cell is tapped). */
    fun dayText(d: LocalDate, kind: Char, minutes: Int): String = Fmt.dayLabel(d) + ": " + when (kind) {
        'a' -> Fmt.minutes(minutes) + " ($IMPORT_SOURCE, approx.)"
        'n' -> "no data (before tracking began)"
        '0' -> "no play"
        else -> if (minutes > 0) Fmt.minutes(minutes) else "played, time unknown"
    }

    /** One day: 'n' before tracking, else the level digit. */
    private fun kind(d: LocalDate, since: LocalDate?, daily: Map<LocalDate, Int>, imported: Map<LocalDate, Int>): Char = when {
        d in daily && (since == null || !d.isBefore(since)) -> '0' + level(daily[d] ?: 0, true)
        (imported[d] ?: 0) > 0 && d !in daily -> 'a'                  // imported play only: approximate, and also the answer for days before tracking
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
        val summary = (if (total == 1) "1 day played" else "$total days played") + " in the last 12 months" +
            (if (imported.isEmpty()) "" else " (${imported.size} from Sony data, approx.)")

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
            val k = kind(d, since, daily, data.importedDaily)
            val text = Html.esc(dayText(d, k, if (k == 'a') data.importedDaily[d] ?: 0 else daily[d] ?: 0))
            sb.append("<i").append(if (k == '0' && d != today) "" else " class=\"" + (if (k == 'n') "n" else if (k == 'a') "a" else "l$k") + (if (d == today) " tod" else "") + "\"")
                .append(" title=\"").append(text).append("\"></i>")
        }
        sb.append("</div></div><div class=\"hm-f\"><span class=\"muted\" id=\"hmd\" aria-live=\"polite\">").append(summary).append("</span>")
        sb.append("<span class=\"hm-leg muted\" aria-hidden=\"true\">Less <i></i><i class=\"l1\"></i><i class=\"l2\"></i><i class=\"l3\"></i><i class=\"l4\"></i> More")
        if (since != null && since.isAfter(first)) sb.append(" <i class=\"n\"></i> no data")
        if (imported.isNotEmpty()) sb.append(" <i class=\"a\"></i> Sony data, approx.")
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
.hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient(45deg,var(--l2) 0 1.5px,var(--l0) 1.5px 3px);opacity:.75}
.hm-y i.n,.hm-leg i.n{background:transparent;box-shadow:inset 0 0 0 1px var(--border)}
.hm-y i.f{visibility:hidden}.hm-y i.tod{outline:1.5px solid var(--accent);outline-offset:0}
.hm-f{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:4px 16px;font-size:.8rem}
.hm-leg{display:inline-flex;align-items:center;gap:3px}.hm-leg i{width:10px;height:10px;border-radius:2px}
@media (min-width:760px){.hm-m,.hm-y{gap:3px}.hm-y i{border-radius:3px}}
"""

    /** Tap (or click) a day to read its time under the grid, as there is no hover on a phone. */
    internal const val JS = """
var hm=document.getElementById('hm'),hd=document.getElementById('hmd');
if(hm&&hd)hm.addEventListener('click',function(e){var t=e.target.title;if(t)hd.textContent=t;});
"""
}
