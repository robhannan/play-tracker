package io.github.robhannan.playtracker.core.report

import java.time.LocalDate

/**
 * Two small platform charts on the report: the "Games tracked" tile's stacked platform bar (games per platform) and the daily playtime bars
 * (This week / Last week), stacked in platform colours. Pure markup and CSS (colours are the existing platform classes; segment `title` and
 * `aria-label` carry the exact figures; a tap on a day bar focuses it, which shows the same text as a caption). No script.
 */
internal object PlatformCharts {
    private fun order(present: Collection<String>): List<String> =
        GameFilter.ORDER.filter { it in present } + present.filter { it !in GameFilter.ORDER }.distinct().sorted()

    private fun games(n: Int) = if (n == 1) "1 game" else "$n games"

    /** Games per platform: a game counts once for each platform it has (a total or a play day). */
    fun gamesPerPlatform(data: ReportData): Map<String, Int> {
        val pairs = HashSet<Pair<Int, String>>()
        for (t in data.totals) pairs.add(t.gameId to t.platform)
        for (d in data.days) pairs.add(d.gameId to d.platform)
        val m = HashMap<String, Int>()
        for ((_, p) in pairs) m[p] = (m[p] ?: 0) + 1
        return m
    }

    /** The "Games tracked" tile: the number, a thin bar (segment widths by games per platform) and a legend of dots and names only, folded away until tapped. */
    fun gamesTile(sb: StringBuilder, data: ReportData) {
        val per = gamesPerPlatform(data)
        sb.append("<div class=\"stat plat\"><span class=\"muted\">Games tracked</span><strong>").append(data.games.size).append("</strong>")
        if (per.isNotEmpty()) {
            val both = Fmt.pcBoth(per.keys)
            val ps = order(per.keys)
            val note = "Games per platform. A game on two platforms counts once for each, so the segments can add up to more than ${data.games.size}."
            sb.append("<div class=\"bar\" role=\"group\" title=\"").append(Html.esc(note)).append("\" aria-label=\"").append(Html.esc(note)).append("\">")
            for (p in ps) {
                val t = Fmt.platform(p, both) + ": " + games(per.getValue(p))
                sb.append("<i class=\"").append(Html.pcls(p)).append("\" style=\"flex:").append(per.getValue(p)).append("\" role=\"img\" title=\"").append(Html.esc(t))
                    .append("\" aria-label=\"").append(Html.esc(t)).append("\"></i>")
            }
            sb.append("</div><details class=\"pkey\"><summary>Platforms</summary><div class=\"plats\" aria-hidden=\"true\">")
            for (p in ps) sb.append("<span class=\"lg\"><i class=\"d ").append(Html.pcls(p)).append("\"></i>").append(Html.esc(Fmt.platform(p, both))).append("</span>")
            sb.append("</div></details>")
        }
        sb.append("</div>")
    }

    /** The caption of one day: "Tue 15 Dec: 2 h 50 m — Switch 2 1 h 10 m, PC (Steam) 1 h 40 m". */
    internal fun dayText(d: LocalDate, byPlat: Map<String, Int>, unknown: Set<String>, both: Boolean): String {
        val label = Fmt.dayLabel(d)
        val ps = order(byPlat.keys)
        if (ps.isEmpty()) return if (unknown.isNotEmpty()) "$label: time unknown" else "$label: no play"
        return label + ": " + Fmt.minutes(byPlat.values.sum()) + " — " + ps.joinToString(", ") { Fmt.platform(it, both) + " " + Fmt.minutes(byPlat.getValue(it)) } +
            (if (unknown.isNotEmpty()) "; time unknown on " + order(unknown).joinToString(", ") { Fmt.platform(it, both) } else "")
    }

    /** The seven daily bars of one week, Monday first, stacked by platform (first platform at the bottom), scaled to the week's busiest day. */
    fun dayBars(sb: StringBuilder, monday: LocalDate, today: LocalDate, byDate: Map<String, List<ReportDay>>, both: Boolean) {
        class Day(val date: LocalDate, val byPlat: Map<String, Int>, val unknown: Set<String>)
        val days = (0L..6L).map { i ->
            val d = monday.plusDays(i)
            val rows = byDate[d.toString()] ?: emptyList()
            val m = HashMap<String, Int>()
            for (r in rows) if (r.minutes > 0) m[r.platform] = (m[r.platform] ?: 0) + r.minutes
            Day(d, m, rows.filter { !it.known && it.minutes <= 0 }.map { it.platform }.toSet())
        }
        val max = days.maxOf { it.byPlat.values.sum() }
        if (max <= 0) return
        sb.append("<div class=\"spark\" role=\"group\" aria-label=\"Minutes per day by platform, Monday to Sunday\">")
        val letters = "MTWTFSS"
        days.forEachIndexed { i, day ->
            val total = day.byPlat.values.sum()
            val text = dayText(day.date, day.byPlat, day.unknown, both)
            val unkOnly = total == 0 && day.unknown.isNotEmpty()
            val pct = if (total == 0) (if (unkOnly) 12 else 3) else maxOf(8, total * 100 / max)
            if (day.date.isAfter(today)) sb.append("<div class=\"sc\" aria-hidden=\"true\">")
            else sb.append("<div class=\"sc\" tabindex=\"0\" role=\"img\" title=\"").append(Html.esc(text)).append("\" aria-label=\"").append(Html.esc(text)).append("\">")
            sb.append("<div class=\"sb").append(if (day.date == today) " now" else "").append(if (total == 0) (if (unkOnly) " unk" else " idle") else "")
                .append("\" style=\"height:").append(pct).append("%\">")
            for (p in order(day.byPlat.keys)) sb.append("<i class=\"").append(Html.pcls(p)).append("\" style=\"flex:").append(day.byPlat.getValue(p)).append("\"></i>")
            sb.append("</div><b>").append(letters[i]).append("</b></div>")
        }
        sb.append("</div>")
    }

    const val CSS = """
.stat.plat .bar{height:8px;margin:8px 0 6px}
.stat.plat .plats{gap:2px 10px}
.spark{position:relative;display:flex;gap:6px;align-items:flex-end;height:64px;margin:0 0 14px;padding:0 0 0 12px}
.sc{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:flex-end;height:100%;gap:3px;cursor:default}
.sc:focus{outline:none}.sc:focus b{color:var(--text)}
.sc:focus::after{content:attr(aria-label);position:absolute;left:12px;bottom:calc(100% + 4px);z-index:2;max-width:calc(100% - 12px);padding:3px 8px;border-radius:8px;border:1px solid var(--border);background:var(--raised);color:var(--text);font-size:.75rem;line-height:1.35;box-shadow:var(--shadow)}
.sb{display:flex;flex-direction:column-reverse;width:100%;max-width:34px;border-radius:4px 4px 2px 2px;overflow:hidden;min-height:2px;gap:1px;background:var(--border)}
.sb.idle{background:var(--border)}
.sb i{display:block;min-height:2px;background:var(--pf,#586069)}
.sb.unk{background:repeating-linear-gradient(135deg,var(--muted) 0 2px,transparent 2px 5px);opacity:.7}
.sb.now{outline:2px solid var(--accent);outline-offset:1px}
.sc b{font-size:.68rem;font-weight:500;color:var(--muted)}
"""
}
