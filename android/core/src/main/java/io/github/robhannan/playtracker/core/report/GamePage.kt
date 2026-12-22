// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.derive.Games
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Server-rendered game details. Uses only cached report data and the report's shared styles and controls. */
object GamePage {
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private const val WEEKS = 26
    private const val OPEN_MONTHS = 2

    fun render(d: GameDetail, csrf: String, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): String {
        val g = d.game
        val today = Weeks.today(d.now, zone)
        val platforms = (d.totals.map { it.platform } + d.days.map { it.platform } + d.facts.map { it.platform }).filter { it.isNotEmpty() }.toSet()
        val both = Fmt.pcBoth(platforms)
        val perPlat = d.totals.sortedBy { it.platform }.map { it to ((it.lifetimeMinutes ?: 0) + it.trackedMinutes) }
        val lifetime = d.totals.sumOf { it.lifetimeMinutes ?: 0 }
        val tracked = d.days.sumOf { it.minutes }
        val anyMinutes = d.totals.any { it.lifetimeMinutes != null || it.lifetimeAtLeast } || d.days.any { it.known }
        val anyAtLeast = d.totals.any { it.lifetimeAtLeast }
        val allUnk = Fmt.allUnknown(d.totals)
        val someUnk = Fmt.someUnknown(d.totals)
        val span = AchView.span(d.ach, zone)
        val mainPlatform = perPlat.maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first?.platform
            ?: d.days.groupingBy { it.platform }.eachCount().maxByOrNull { it.value }?.key ?: d.facts.firstOrNull()?.platform ?: ""
        val orderedPlatforms = platforms.sortedWith(compareByDescending<String> { p -> perPlat.firstOrNull { it.first.platform == p }?.second ?: 0 }.thenBy { it })

        val dayDates = d.days.map { it.date }
        val firstPlayed = (d.totals.mapNotNull { Fmt.localDate(it.firstPlayed, zone) } + dayDates.mapNotNull(Fmt::parseDate)).minOrNull()
        val lastPlayed = (d.totals.mapNotNull { Fmt.localDate(it.lastPlayed, zone) } + dayDates.mapNotNull(Fmt::parseDate) + d.facts.mapNotNull { Fmt.localDate(it.lastPlayed, zone) }).maxOrNull()
        val daysPlayed = dayDates.toSet().size

        val sb = StringBuilder(32 * 1024)
        sb.append("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\">").append(Favicon.LINK)
        sb.append("<meta name=\"csrf\" content=\"").append(esc(csrf)).append("\">")
        sb.append("<title>").append(esc(g.name)).append(" - Playd</title><style>").append(Html.CSS).append(AchView.CSS).append(StoryView.CSS).append(GoalView.CSS).append(IgdbView.CSS).append(GameHeader.CSS).append(CSS).append(Motion.CSS).append("</style></head><body>").append(PlatformIcons.sprite()).append(LibraryIcons.sprite(platforms.flatMapTo(mutableSetOf(), g::editions))).append(Overview.marks).append(Overview.reload).append("<main>")
        val total = when {
            allUnk -> Fmt.UNKNOWN
            someUnk -> Fmt.total(lifetime, tracked, anyAtLeast) + " + ?"
            anyMinutes -> Fmt.total(lifetime, tracked, anyAtLeast)
            else -> "–"
        }
        GameHeader.render(sb, d, mainPlatform, orderedPlatforms, total, lastPlayed)
        if (d.plannedOnly || d.historical != null) {
            d.historical?.let {
                StoryView.playedControls(sb, it.pageKey, d.story, zone)
                sb.append(PlayedPlatforms.dialog())
            }
            if (d.igdb?.info?.hasContent == true) {
                IgdbView.about(sb, d.igdb)
            } else {
                val search = io.github.robhannan.playtracker.core.igdb.IgdbId.searchUrl(g.name)
                sb.append("""<section class="about" id="about"><h2>About</h2><p class="muted">Game details are unavailable right now.</p>""")
                sb.append("""<a href="${esc(search)}" target="_blank" rel="noopener noreferrer">Search IGDB</a></section>""")
            }
            val artKey = d.wanted?.pageKey ?: d.historical?.artworkEntry?.pageKey
            if (artKey != null) savedArtwork(sb, d, artKey)
            return finish(sb)
        }
        sb.append("<div class=\"cols overview\"><div class=\"col\">")
        platformsSection(sb, d, perPlat.sortedByDescending { it.second }, both, zone)
        sb.append("</div><div class=\"col\">")
        AchView.section(sb, d.ach, zone, today, d.achievementItems, GameKey.href(g))
        GoalView.section(sb, d.goals, GameKey.linkKey(g), zone)
        // A goal list with a story goal says whether the story is finished (and sets it), so the Story section would only repeat it.
        if (d.goals?.story.isNullOrEmpty()) StoryView.section(sb, d.story, zone)
        StoryView.dlcSection(sb, d.story, zone, io.github.robhannan.playtracker.core.ach.Dlc.covers(d.igdb?.info))
        sb.append("</div></div>")
        IgdbView.about(sb, d.igdb)

        sb.append("<details class=\"tracking\"><summary>Tracking details</summary><p class=\"muted\">")
        if (firstPlayed == null && lastPlayed == null && span != null) {
            sb.append("Played ").append(esc(span.years)).append(" <span title=\"From the dates of earned achievements\">(approx.)</span>")
        } else if (firstPlayed == null && lastPlayed == null) {
            sb.append("Not played since tracking began.")
        } else {
            if (firstPlayed != null) sb.append("First played ").append(esc(Fmt.dateLabel(firstPlayed)))
            if (firstPlayed != null && lastPlayed != null) sb.append(" · ")
            if (lastPlayed != null) sb.append("Last played ").append(Html.lastPlayed(lastPlayed.toString(), today))
        }
        sb.append("</p>")
        // Stats.
        sb.append("<div class=\"hero stats\">")
        val knownTrackedSince = dayDates.minOrNull()?.let { Fmt.parseDate(it) }
        if (allUnk) Html.stat(sb, "Total", total, Fmt.unknownWhy(d.totals.first().platform), true)
        else if (someUnk) Html.stat(sb, "Total", total,
            "at least; " + d.totals.filter { it.unknown }.joinToString(" and ") { d.game.platformName(it.platform, both) } + " time is unknown", true)
        else Html.stat(sb, "Total", total, if (anyMinutes) (if (anyAtLeast) "at least; imported figures are lower bounds" else "") else "time not reported", true)
        Html.stat(sb, "Before tracking", if (allUnk) Fmt.UNKNOWN else if (d.totals.any { it.lifetimeMinutes != null || it.lifetimeAtLeast }) Fmt.lifetime(d.totals) else "–",
            if (allUnk) "" else if (d.importedDays.isNotEmpty()) "${Fmt.minutes(d.importedDays.sumOf { it.minutes })} dated" else "undated", false)
        Html.stat(sb, "Tracked", if (allUnk && dayDates.isNotEmpty()) Fmt.UNKNOWN else Fmt.minutes(tracked), if (knownTrackedSince != null) "since " + Fmt.dateLabel(knownTrackedSince) else "no tracked play yet", false)
        Html.stat(sb, if (daysPlayed == 1) "Day played" else "Days played", daysPlayed.toString(),
            if (d.sessionCount > 0) (if (d.sessionCount == 1) "1 session" else "${d.sessionCount} sessions") else "", false)
        val ago = lastPlayed?.let { today.toEpochDay() - it.toEpochDay() }
        Html.stat(sb, "Last played", if (lastPlayed == null) "–" else (Html.relative(ago!!) ?: Fmt.dateLabel(lastPlayed)).replaceFirstChar { it.uppercase() },
            if (lastPlayed != null) Fmt.dateLabel(lastPlayed) else "", false)
        sb.append("</div></details>")

        sb.append("<div class=\"cols\"><div class=\"col\">")
        history(sb, d, both, today, zone)
        sb.append("</div><div class=\"col\">")
        activity(sb, d, today)
        whenYouPlay(sb, d, zone)
        factsSection(sb, d, both, zone, today)
        sb.append("</div></div>")
        if (g.keys.isNotEmpty()) {
            sb.append("""<div class="edit"><button type="button" class="quiet" data-act="hide" data-keys="${esc(Html.keysJson(g.keys))}">Hide game</button>""")
            sb.append("""<span class="muted small">Exclude all linked platforms from reports and totals. Restore from Hidden games on the report.</span><span class="msg" role="status"></span></div>""")
        }
        advanced(sb, d, platforms = d.facts.groupBy { it.source to it.sourceGameId }.mapValues { e -> e.value.map { it.platform }.toSet() })

        if (g.keys.isNotEmpty() && orderedPlatforms.any { it in PlatformIcons.IDS }) sb.append(PlayedPlatforms.dialog(d, orderedPlatforms))
        sb.append("<footer class=\"muted\">Days are local (").append(esc(zone.id)).append("). A day's minutes come from each platform's own totals, so they are exact only where a session is listed. Game artwork loads from SteamGridDB, IGDB and the platforms' image servers.</footer>")
        return finish(sb)
    }

    private fun finish(sb: StringBuilder): String {
        sb.append("</main><script>").append(Html.JS).append(GameHeader.JS).append(GoalView.JS).append(Motion.JS).append("</script></body></html>")
        return sb.toString()
    }

    // ---- activity ----

    private fun activity(sb: StringBuilder, d: GameDetail, today: LocalDate) {
        val start = Weeks.monday(today).minusWeeks((WEEKS - 1).toLong())
        val minutes = IntArray(WEEKS)
        val played = BooleanArray(WEEKS)
        for (day in d.days) {
            val date = Fmt.parseDate(day.date) ?: continue
            val idx = (ChronoUnit.DAYS.between(start, date) / 7).toInt()
            if (date.isBefore(start) || idx !in 0 until WEEKS) continue
            minutes[idx] += day.minutes
            played[idx] = true
        }
        val active = played.count { it }
        sb.append("<section id=\"activity\"><h2>Activity <span class=\"sub\">last ").append(WEEKS).append(" weeks</span>")
        if (active > 0) sb.append("<span class=\"total\">").append(esc(Fmt.minutes(minutes.sum()))).append("</span>")
        sb.append("</h2>")
        if (active == 0) {
            sb.append("<p class=\"muted\">No tracked play in the last ").append(WEEKS).append(" weeks.</p></section>")
            return
        }
        val max = minutes.max()
        sb.append("<div class=\"wk\" role=\"img\" aria-label=\"Minutes played per week, oldest first\">")
        var prevMonth = -1
        for (i in 0 until WEEKS) {
            val monday = start.plusWeeks(i.toLong())
            val pct = when {
                !played[i] -> 0
                minutes[i] == 0 || max == 0 -> 6
                else -> maxOf(8, minutes[i] * 100 / max)
            }
            val tip = "Week of " + Fmt.dayLabel(monday).substringAfter(' ') + ": " + when {
                !played[i] -> "no play"; minutes[i] == 0 -> "played, time unknown"; else -> Fmt.minutes(minutes[i])
            }
            sb.append("<span title=\"").append(esc(tip)).append("\"><i").append(if (pct == 0) " class=\"z\"" else "").append(" style=\"height:").append(maxOf(pct, 2)).append("%\"></i><b>")
            if (monday.monthValue != prevMonth) sb.append(SHORT[monday.monthValue - 1])
            prevMonth = monday.monthValue
            sb.append("</b></span>")
        }
        sb.append("</div><p class=\"muted small\">Played in ").append(active).append(if (active == 1) " week" else " weeks")
            .append(" of ").append(WEEKS).append(". Hover or tap a bar for its week.</p></section>")
    }

    // ---- per platform ----

    private fun platformsSection(sb: StringBuilder, d: GameDetail, perPlat: List<Pair<ReportTotal, Int>>, both: Boolean, zone: ZoneId) {
        sb.append("<section id=\"platforms\"><h2>Playtime by platform</h2>")
        if (perPlat.isEmpty()) {
            sb.append("<p class=\"muted\">No totals yet.</p></section>")
            return
        }
        val grand = perPlat.sumOf { it.second }
        val showShare = perPlat.size > 1 && grand > 0 && perPlat.none { it.first.unknown || it.first.lifetimeAtLeast }
        if (grand > 0) {
            sb.append("<div class=\"bar\" aria-hidden=\"true\">")
            for ((t, m) in perPlat) if (m > 0) sb.append("<i class=\"").append(Html.pcls(d.game.platformColour(t.platform))).append("\" style=\"flex:").append(m).append("\"></i>")
            for ((t, _) in perPlat) if (t.unknown) sb.append("<i class=\"unk\" style=\"flex:").append(maxOf(1, grand / 8)).append("\"></i>")   // hatched grey: unknown, not zero
            sb.append("</div>")
        }
        sb.append("<div class=\"cards\">")
        for ((t, m) in perPlat) {
            val ds = d.days.filter { it.platform == t.platform }
            sb.append("<details class=\"card pl\"><summary>"); Html.chip(sb, t.platform, both, d.game.editions(t.platform))
            if (t.unknown) {
                sb.append("<span class=\"total unkt\">").append(Fmt.UNKNOWN).append("</span></summary><p class=\"muted\">").append(esc(Fmt.unknownWhy(t.platform))).append("</p>")
                if (ds.isNotEmpty()) sb.append("<p class=\"muted small\">").append(ds.map { it.date }.toSet().size.let { "$it ${if (it == 1) "day" else "days"} marked as played" }).append("</p>")
                sb.append("</details>")
                continue
            }
            sb.append("<span class=\"total\">").append(esc(Fmt.total(t, m))).append("</span>")
            if (showShare) {
                sb.append("<small class=\"muted\">").append(String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * m / grand)).append("</small>")
            }
            sb.append("</summary><p class=\"muted\">")
            val parts = ArrayList<String>()
            if (t.lifetimeMinutes != null) parts.add("Before tracking " + esc(Fmt.minutes(t.lifetimeMinutes, t.lifetimeAtLeast)))
            else if (t.lifetimeAtLeast) parts.add("Before tracking: " + Fmt.LITTLE_WHILE.removePrefix("played "))
            parts.add("Tracked " + esc(Fmt.minutes(t.trackedMinutes)))
            if (ds.isNotEmpty()) parts.add(ds.map { it.date }.toSet().size.let { "$it ${if (it == 1) "day" else "days"}" })
            sb.append(parts.joinToString(" · ")).append("</p>")
            val first = Fmt.localDate(t.firstPlayed, zone)
            if (first != null) sb.append("<p class=\"muted small\">First played ").append(esc(Fmt.dateLabel(first))).append("</p>")
            sb.append("</details>")
        }
        sb.append("</div></section>")
    }

    // ---- history: one timeline of days, each with its sessions on a midnight-to-midnight track ----

    /** A session with its times parsed; [end] is null when it has none (or one before its start). */
    private class Span(val s: ReportSession, val start: Instant, val end: Instant?)

    private fun spans(d: GameDetail): List<Span> = d.sessions.mapNotNull { s ->
        val start = Html.parseInstant(s.start) ?: return@mapNotNull null
        Span(s, start, s.end?.let(Html::parseInstant)?.takeIf { !it.isBefore(start) })
    }

    private fun pct(from: Instant, at: Instant, len: Long): Double = Duration.between(from, at).seconds * 100.0 / len

    private fun history(sb: StringBuilder, d: GameDetail, both: Boolean, today: LocalDate, zone: ZoneId) {
        val total = d.totals.sumOf { it.lifetimeMinutes ?: 0 }
        val all = d.days + d.importedDays
        val dayCount = all.map { it.date }.toSet().size
        sb.append("<section id=\"history\"><h2>Play history")
        if (dayCount > 0) {
            sb.append(" <span class=\"sub\">").append(dayCount).append(if (dayCount == 1) " day" else " days")
            if (d.sessionCount > 0) sb.append(" · ").append(d.sessionCount).append(if (d.sessionCount == 1) " session" else " sessions")
            sb.append("</span>")
        }
        sb.append("</h2>")
        if (all.isEmpty()) {
            sb.append("<p class=\"muted\">No tracked play yet.")
            if (total > 0) sb.append(" The ").append(esc(Fmt.lifetime(d.totals))).append(" in the total was played before tracking began, so it has no dates.")
            sb.append("</p></section>")
            return
        }
        val spans = spans(d)
        val multi = (all.map { it.platform } + spans.map { it.s.platform }).toSet().size > 1
        // Every local day a session touches, so one that runs past midnight shows on both days' tracks.
        val byDate = HashMap<LocalDate, MutableList<Span>>()
        for (sp in spans) {
            var day = sp.start.atZone(zone).toLocalDate()
            val last = (sp.end ?: sp.start).atZone(zone).toLocalDate()
            var guard = 0
            while (!day.isAfter(last) && guard++ < 7) { byDate.getOrPut(day) { ArrayList() }.add(sp); day = day.plusDays(1) }
        }
        val trackPlatforms = spans.map { it.s.platform }.toSet()
        if (trackPlatforms.size > 1) {
            sb.append("<div class=\"hlg\">")
            for (p in trackPlatforms.sorted()) sb.append("<span class=\"").append(Html.pcls(d.game.platformColour(p))).append("\"><i></i>").append(esc(d.game.platformName(p, both))).append("</span>")
            sb.append("</div>")
        }
        val months = all.groupBy { it.date.take(7) }.toSortedMap(reverseOrder())
        var n = 0
        for ((ym, rows) in months) {
            val y = ym.substringBefore('-').toIntOrNull()
            val m = ym.substringAfter('-').toIntOrNull()
            val label = if (y != null && m != null && m in 1..12) "${MONTHS[m - 1]} $y" else ym
            val daysCount = rows.map { it.date }.toSet().size
            sb.append("<details class=\"mon\"").append(if (n++ < OPEN_MONTHS) " open" else "").append("><summary><span>").append(esc(label)).append("</span><span class=\"sub\">")
                .append(daysCount).append(if (daysCount == 1) " day" else " days").append("</span><span class=\"total\">").append(esc(Fmt.minutes(rows.sumOf { it.minutes }))).append("</span></summary><ul class=\"days\">")
            sb.append("<li class=\"htk\" aria-hidden=\"true\"><span></span><div><span>00</span><span>06</span><span>12</span><span>18</span><span>24</span></div><span></span></li>")
            for ((key, dayRows) in rows.groupBy { it.date }.toSortedMap(reverseOrder())) {
                val date = Fmt.parseDate(key)
                val sorted = dayRows.sortedBy { it.platform }
                sb.append("<li class=\"hd\"><div class=\"hd-n\">").append(esc(if (date != null) Fmt.dayLabel(date) else key))
                if (date == today) sb.append(" <span class=\"pill today\">today</span>")
                sb.append("</div>")
                val daySpans = date?.let { byDate[it] }.orEmpty().sortedBy { it.start }
                if (date != null && daySpans.isNotEmpty()) {
                    val from = date.atStartOfDay(zone).toInstant()
                    val to = date.plusDays(1).atStartOfDay(zone).toInstant()
                    val len = Duration.between(from, to).seconds
                    sb.append("<div class=\"hd-t\" role=\"img\" aria-label=\"Sessions by time of day\">")
                    for (sp in daySpans) {
                        val a = maxOf(sp.start, from)
                        val b = minOf(sp.end ?: sp.start, to)
                        val left = pct(from, a, len)
                        val width = maxOf(0.6, pct(a, b, len)).coerceAtMost(100.0 - left)
                        sb.append("<i class=\"").append(Html.pcls(sp.s.platform)).append("\" style=\"left:").append(String.format(java.util.Locale.ROOT, "%.2f", left))
                            .append("%;width:").append(String.format(java.util.Locale.ROOT, "%.2f", width)).append("%\" title=\"")
                            .append(esc(Fmt.clock(sp.start, zone) + "–" + (sp.end?.let { Fmt.clock(it, zone) } ?: ""))).append("\"></i>")
                    }
                    sb.append("</div>")
                } else {
                    sb.append("<div class=\"hd-t none\">").append(if (sorted.any { it.basis == "sessions" }) "times not listed" else "no times reported").append("</div>")
                }
                val known = sorted.filter { it.known }
                sb.append("<div class=\"hd-m\">")
                if (known.isEmpty()) sb.append("<span class=\"muted\">–</span>") else sb.append(esc(Fmt.minutes(known.sumOf { it.minutes })))
                sb.append("</div>")
                // Under the track: the sessions that start this day, then each platform's day without session times.
                val items = ArrayList<String>()
                for (sp in daySpans) {
                    if (sp.start.atZone(zone).toLocalDate() != date) continue
                    val item = StringBuilder("<span>")
                    if (multi) Html.chip(item, sp.s.platform, both, d.game.editions(sp.s.platform))
                    item.append(esc(Fmt.clock(sp.start, zone))).append("–")
                    if (sp.end != null) item.append(esc(Fmt.clock(sp.end, zone))) else item.append(" no end")
                    if (sp.s.basis != "exact") item.append(" <span class=\"pill gold\">").append(esc(sp.s.basis)).append("</span>")
                    items.add(item.append("</span>").toString())
                }
                for (r in sorted) {
                    if (r.basis == "sessions") continue
                    val note = when (r.basis) { "import" -> "Sony data report"; "delta" -> "from total change"; else -> "" }
                    val item = StringBuilder("<span>")
                    if (multi) Html.chip(item, r.platform, both, d.game.editions(r.platform))
                    val text = if (!r.known) "time unknown" else if (sorted.size > 1) Fmt.minutes(r.minutes) else ""
                    item.append(esc(text))
                    if (note.isNotEmpty()) item.append(" <span class=\"muted\">").append(note).append("</span>")
                    if (multi || text.isNotEmpty() || note.isNotEmpty()) items.add(item.append("</span>").toString())
                }
                if (items.isNotEmpty()) sb.append("<div class=\"hd-s\">").append(items.joinToString("")).append("</div>")
                sb.append("</li>")
            }
            sb.append("</ul></details>")
        }
        if (d.sessionCount > d.sessions.size) sb.append("<p class=\"muted small\">Session times are listed for the newest ").append(d.sessions.size).append(" of ").append(d.sessionCount).append(" sessions.</p>")
        sb.append("</section>")
    }

    // ---- when you play: the loaded sessions by time of day ----

    private fun whenYouPlay(sb: StringBuilder, d: GameDetail, zone: ZoneId) {
        val spans = spans(d)
        if (spans.isEmpty()) return
        val hours = IntArray(24)
        val starts = IntArray(24)
        val bands = StringBuilder()
        for (sp in spans) {
            val z = sp.start.atZone(zone)
            starts[z.hour]++
            val a = z.hour * 60 + z.minute
            val mins = sp.end?.let { Duration.between(sp.start, it).toMinutes().toInt() } ?: 0
            val b = minOf(1440, a + mins)
            bands.append("<i style=\"left:").append(String.format(java.util.Locale.ROOT, "%.2f", a / 14.4)).append("%;width:")
                .append(String.format(java.util.Locale.ROOT, "%.2f", maxOf(0.4, (b - a) / 14.4))).append("%\"></i>")
            var t = sp.start
            val end = sp.end ?: continue
            var guard = 0
            while (t.isBefore(end) && guard++ < 72) {
                val next = minOf(t.atZone(zone).truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant(), end)
                hours[t.atZone(zone).hour] += Duration.between(t, next).toMinutes().toInt()
                t = next
            }
        }
        sb.append("<section id=\"when\"><h2>When you play <span class=\"sub\">")
        sb.append(if (d.sessionCount > spans.size) "newest ${spans.size} sessions" else if (spans.size == 1) "1 session" else "${spans.size} sessions").append("</span></h2>")
        sb.append("<div class=\"wyp\" aria-hidden=\"true\">").append(bands).append("</div>")
        val peak = hours.max()
        if (peak > 0) {
            sb.append("<div class=\"wyp-h\" role=\"img\" aria-label=\"Minutes played by hour of day\">")
            for (h in 0 until 24) {
                sb.append("<i title=\"").append(two(h)).append(":00 ").append(esc(Fmt.minutes(hours[h]))).append("\" style=\"height:").append(maxOf(if (hours[h] > 0) 4 else 0, hours[h] * 100 / peak)).append("%\"></i>")
            }
            sb.append("</div>")
        }
        sb.append("<div class=\"wyp-l\" aria-hidden=\"true\"><span>00</span><span>06</span><span>12</span><span>18</span><span>24</span></div>")
        if (peak > 0) {
            val top = hours.indexOfFirst { it == peak }
            var lo = top; var hi = top
            while (lo > 0 && hours[lo - 1] * 100 >= peak * 35) lo--
            while (hi < 23 && hours[hi + 1] * 100 >= peak * 35) hi++
            val start = starts.indices.maxByOrNull { starts[it] }!!
            sb.append("<p class=\"small wyp-n\">Mostly <b>").append(two(lo)).append(":00–").append(two(hi + 1)).append(":00</b>. Sessions most often start between ")
                .append(two(start)).append(":00 and ").append(two(start + 1)).append(":00.</p>")
        }
        sb.append("</section>")
    }

    /** An hour 0..24 as two digits. */
    private fun two(h: Int) = h.toString().padStart(2, '0')

    // ---- what the platforms reported ----

    private fun kv(sb: StringBuilder, k: String, v: String) {
        sb.append("<li><span class=\"k\">").append(esc(k)).append("</span><b>").append(v).append("</b></li>")
    }

    private fun pretty(s: String) = s.replace('_', ' ')

    private fun factsSection(sb: StringBuilder, d: GameDetail, both: Boolean, zone: ZoneId, today: LocalDate) {
        sb.append("<section id=\"platform-facts\"><h2>From the platforms</h2><div class=\"cards\">")
        var shown = 0
        // PSN reports each edition separately. Other sources (e.g. Steam) can report several platforms per key.
        val cards = d.facts.groupBy { it.source to if (it.source == "psn") it.platform else it.sourceGameId }.toMutableMap()
        for (key in d.game.keys) {
            if (key.source == "mac" || key.source == "nintendo" || key.source == "android") cards.putIfAbsent(key.source to key.sourceGameId, emptyList())
        }
        for ((key, facts) in cards.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))) {
            val source = key.first
            val rows = StringBuilder()
            for ((platform, editions) in facts.groupBy { it.platform }.toSortedMap()) {
                val minutes = editions.mapNotNull { it.minutes }.takeIf { it.isNotEmpty() }?.sum()
                val atLeast = editions.any { it.atLeast } || (minutes != null && editions.any { it.minutes == null })
                val time = when {
                    minutes != null -> esc(Fmt.minutes(minutes, atLeast)) + if (atLeast) " <span class=\"muted\">or more</span>" else ""
                    atLeast -> "<span class=\"muted\">${esc(Fmt.LITTLE_WHILE)}</span>"
                    source == "xbox" -> "<span class=\"muted\">not reported for this title</span>"
                    source == "android" -> "<span class=\"muted\">not reported by Google Play Games</span>"
                    else -> "<span class=\"muted\">not reported</span>"
                }
                rows.append("<li><span class=\"k\">"); Html.chip(rows, platform, both, d.game.editions(platform)); rows.append("</span><b>").append(time).append("</b></li>")
            }
            val playCount = facts.mapNotNull { it.playCount }.takeIf { it.size == facts.size && it.isNotEmpty() }?.sum()
            val category = facts.mapNotNull { it.category }.distinct().singleOrNull()
            val concept = facts.mapNotNull { it.conceptId }.distinct().singleOrNull()
            if (playCount != null) kv(rows, "Times played (PlayStation's count)", playCount.toString())
            if (category != null) kv(rows, "Category", esc(pretty(category)))
            if (concept != null) kv(rows, "PlayStation concept", concept.toString())
            val first = facts.mapNotNull { Fmt.localDate(it.firstPlayed, zone) }.minOrNull()
            val last = facts.mapNotNull { Fmt.localDate(it.lastPlayed, zone) }.maxOrNull()
            if (first != null) kv(rows, "First played", esc(Fmt.dateLabel(first)))
            if (last != null) kv(rows, "Last played", Html.lastPlayed(last.toString(), today))
            if (source == "nintendo") {
                val nd = d.days.filter { it.basis == "daily" && (it.platform == "switch" || it.platform == "switch2") }
                if (nd.isNotEmpty()) kv(rows, "Days with play reported", nd.map { it.date }.toSet().size.toString())
            }
            if (source == "mac") {
                val n = d.sessions.count { it.platform == "mac" }
                if (n > 0) kv(rows, "Sessions recorded by the Mac agent", n.toString())
            }
            if (source == "android") {
                val n = d.sessions.count { it.platform == "android" }
                if (n > 0) kv(rows, "Sessions recorded by the phone", n.toString())
            }
            if (rows.isEmpty()) continue
            shown++
            sb.append("<div class=\"card\"><h3>").append(esc(Fmt.source(source)))
            val at = facts.map { it.observedAt }.maxOrNull()?.let(Html::parseInstant)
            if (source.startsWith("import:")) {
                if (at != null) sb.append(" <span class=\"sub\">(imported ").append(esc(Fmt.dateLabel(at.atZone(zone).toLocalDate()))).append(")</span>")
            } else if (at != null) sb.append(" <span class=\"sub\">as of ").append(esc(Fmt.dateTime(at, zone))).append("</span>")
            sb.append("</h3>")
            val title = facts.mapNotNull { it.title }.distinct().singleOrNull()
            if (title != null && title != d.game.name) sb.append("<p class=\"muted small\">Listed as ").append(esc(title)).append("</p>")
            sb.append("<ul class=\"kvs\">").append(rows).append("</ul></div>")
        }
        sb.append("</div>")
        if (shown == 0) sb.append("<p class=\"muted\">Nothing stored from the platforms for this game yet.</p>")
        sb.append("</section>")
    }

    // ---- keys ----

    /** How the stored SteamGridDB match came about, in the words of the Artwork section. */
    internal fun matchNote(m: SgdbMatchInfo?): String = when {
        m == null -> "no SteamGridDB match yet"
        m.how == "user" && m.status == ArtStatus.FAILED -> "set by you, but SteamGridDB has no game with this id"
        m.how == "user" -> "set by you"
        m.status == ArtStatus.NONE || m.status == ArtStatus.FAILED -> when (m.how) {
            "ambiguous" -> "ambiguous: several SteamGridDB entries have this name"
            "failed" -> "lookup failed, will retry"
            else -> "no SteamGridDB match"
        }
        else -> when (m.how) {
            "exact" -> "matched by name"; "near" -> "matched by a close name"; "steam" -> "matched by Steam id"; else -> "matched"
        }
    }

    /**
     * Where the artwork came from: "Art: SteamGridDB" linking to the matched game (so a wrong match is easy to spot) with a button to use the platforms'
     * images instead, or "Art: the platforms' images" with a button to go back to SteamGridDB's when the user chose that. Always: the current SteamGridDB id
     * with how it was matched, a link to search SteamGridDB for the game's name, and a form to set the id by hand (an id or a steamgriddb.com/game/ address).
     */
    private fun artSection(sb: StringBuilder, d: GameDetail) {
        val a = d.art ?: GameArt()
        val sg = a.sgdb
        val m = a.match
        val keys = esc(Html.keysJson(d.game.keys))
        sb.append("<section id=\"art\"><h2>Artwork</h2><p class=\"small\">")
        val igdbCover = a.poster?.src?.startsWith("https://images.igdb.com/") == true
        val useGrid = sg != null && !sg.cleared && sg.id != null
        sb.append(when {
            igdbCover -> "Cover from IGDB."
            a.poster?.src?.startsWith("/v1/android-icon/") == true -> "App icon from your Android phone."
            a.poster == null && d.game.keys.any { it.source == "android" } -> "No cover available."
            useGrid -> "Art: SteamGridDB"
            sg?.cleared == true -> "Art: the platforms' images (you chose these)"
            else -> "Art: the platforms' images (no SteamGridDB art)"
        })
        if (useGrid) {
            sb.append("</p><div class=\"edit\"><button type=\"button\" class=\"quiet\" data-act=\"artplat\" data-keys=\"").append(keys).append("\">Use platform art</button><span class=\"msg\" role=\"status\"></span></div>")
            sb.append("<p class=\"muted small\">Wrong game? Use the platforms' own images for this game, or set the SteamGridDB game below.</p>")
        } else if (sg?.cleared == true) {
            sb.append("</p><div class=\"edit\"><button type=\"button\" class=\"quiet\" data-act=\"artsgdb\" data-keys=\"").append(keys).append("\">Use SteamGridDB art</button><span class=\"msg\" role=\"status\"></span></div>")
        } else {
            sb.append("</p>")
        }
        if (useGrid) artworkPicker(sb, a, keys, planned = false)
        sgdbForm(sb, m, d.game.name, keys)
        sb.append("</section>")
    }

    /** The current SteamGridDB game with how it was matched, a link to search SteamGridDB, and a form to set the game by hand (an id or address). */
    private fun sgdbForm(sb: StringBuilder, m: SgdbMatchInfo?, name: String, keys: String) {
        val id = m?.sgdbId
        sb.append("<p class=\"small\" id=\"sgnow\">SteamGridDB game: ")
        if (id != null) sb.append("<a href=\"").append(SgdbId.gameUrl(id)).append("\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">").append(id).append("</a>")
        if (id != null && !m.name.isNullOrEmpty()) sb.append(" · ").append(esc(m.name))
        if (id != null) sb.append(" · ")
        sb.append(esc(matchNote(m))).append(" · <a href=\"").append(esc(SgdbId.searchUrl(name))).append("\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">Search on SteamGridDB</a></p>")
        sb.append("<div class=\"edit sgform\"><label for=\"sgid\">SteamGridDB game</label><input id=\"sgid\" type=\"text\" maxlength=\"200\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"ID or steamgriddb.com/game/...\">")
        sb.append("<button type=\"button\" data-act=\"sgpin\" data-keys=\"").append(keys).append("\">Use this</button><span class=\"msg\" role=\"status\"></span></div>")
    }

    /** Start Playing and played-game pages: the same artwork controls as a tracked game's, under Advanced, for their saved `start` key. */
    private fun savedArtwork(sb: StringBuilder, d: GameDetail, key: KeyRef) {
        val keys = esc(Html.keysJson(listOf(ReportKey(key.source, key.sourceGameId, "saved"))))
        val art = d.art ?: GameArt()
        sb.append("""<details class="adv" id="advanced"><summary>Advanced: artwork</summary><section id="art"><h2>Artwork</h2>""")
        artworkPicker(sb, art, keys, planned = true)
        sgdbForm(sb, art.match, d.game.name, keys)
        sb.append("</section></details>")
    }

    private fun artworkPicker(sb: StringBuilder, art: GameArt, keys: String, planned: Boolean) {
        val id = art.sgdb?.takeUnless { it.cleared }?.id ?: return
        sb.append("""<div class="art-picker" data-keys="$keys" data-id="$id">""")
        fun row(role: ArtRole, label: String, src: String?, action: String) {
            val current = esc(src.orEmpty())
            val hero = if (role == ArtRole.LANDSCAPE) art.backdrop?.takeIf { it.width > it.height }?.src else null
            sb.append("""<div class="edit art-row" data-role="${role.wire}" data-current="$current" data-hero="${esc(hero.orEmpty())}">
                <div class="art-preview">""")
            if (current.isNotEmpty()) sb.append("""<img loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror="this.remove()" src="$current" alt="Current $label">""")
            else sb.append("""<span class="small muted">None</span>""")
            sb.append("""</div><div><h3>$label</h3><button type="button" class="quiet" data-act="art-options" aria-expanded="false">Choose $action</button>""")
            if (role in art.customRoles) sb.append(""" <button type="button" class="quiet" data-act="art-select" aria-label="Use automatic $action">Use automatic</button>""")
            sb.append("""</div><div class="art-results" hidden><div class="art-options"></div></div><span class="msg" role="status"></span></div>""")
        }
        if (!planned) row(ArtRole.LANDSCAPE, "Continue Playing thumbnail", art.wideImages.firstOrNull(), "thumbnail")
        row(ArtRole.POSTER, "Poster", art.poster?.src, "poster")
        row(ArtRole.BACKDROP, "Backdrop", art.backdrop?.src, "backdrop")
        row(ArtRole.LOGO, "Logo", art.logo?.src, "logo")
        if (!planned) row(ArtRole.ICON, "Calendar icon", art.icon?.src, "icon")
        sb.append("</div>")
    }

    /** Everything about how this game was put together (keys, name merge, Split/Reset, art choice), collapsed at the bottom of the page. */
    private fun advanced(sb: StringBuilder, d: GameDetail, platforms: Map<Pair<String, String>, Set<String>>) {
        // Open when the warning badge is on: the box that fixes it is in here.
        sb.append("<details class=\"adv\" id=\"advanced\"").append(if (d.art?.attention != null) " open" else "").append("><summary>Advanced: keys, merging, story and goals</summary>")
        val how = listOfNotNull(
            if (d.game.keys.any { it.how == "name" }) "<span class=\"pill name\">merged by name</span>" else null,
            if (d.game.keys.any { it.how == "user" }) "<span class=\"pill\">edited by you</span>" else null,
        )
        if (how.isNotEmpty()) sb.append("<p>").append(how.joinToString(" ")).append("</p>")
        keysSection(sb, d, platforms)
        StoryView.controls(sb, d.game, d.story, io.github.robhannan.playtracker.core.ach.Dlc.names(d.igdb?.info))
        GoalView.controls(sb, d.game, d.goals)
        IgdbView.box(sb, d.igdb, d.game.name, d.game.keys)
        artSection(sb, d)
        sb.append("</details>")
    }

    private fun keysSection(sb: StringBuilder, d: GameDetail, platforms: Map<Pair<String, String>, Set<String>>) {
        val g = d.game
        sb.append("<section id=\"keys\"><h2>Keys <span class=\"sub\">").append(g.keys.size).append("</span></h2><ul class=\"kl\">")
        val both = Fmt.pcBoth(d.totals.map { it.platform } + d.days.map { it.platform } + d.facts.map { it.platform })
        // Each key's own name (its latest titled total), so a merged game can take its name from another key ("Make primary").
        val titles = d.facts.filter { !it.title.isNullOrBlank() }.groupBy { it.source to it.sourceGameId }
            .mapValues { (_, fs) -> Games.genericTitle(fs.maxBy { it.observedAt }.title!!.trim()) }
        val names = g.keys.mapNotNull { titles[it.source to it.sourceGameId] }.distinct()
        val canSwap = g.keys.size > 1 && names.size > 1
        for (k in g.keys.sortedWith(compareBy({ it.source }, { it.sourceGameId }))) {
            val title = titles[k.source to k.sourceGameId]
            sb.append("<li><div><strong>").append(esc(Fmt.source(k.source))).append("</strong> <code>").append(esc(k.sourceGameId)).append("</code>")
            if (canSwap && title != null) sb.append(" <span class=\"muted\">").append(esc(title)).append("</span>")
            sb.append("</div><div class=\"rm\">")
            for (p in platforms[k.source to k.sourceGameId].orEmpty().sorted()) { Html.chip(sb, p, both, d.game.editions(p)); sb.append(' ') }
            sb.append("<span class=\"pill").append(if (k.how == "name") " name" else "").append("\">").append(esc(k.how)).append("</span>")
            if (canSwap && title != null) {
                if (title == g.name) sb.append(" <span class=\"pill\">primary</span>")
                else sb.append(" <button type=\"button\" class=\"quiet\" data-act=\"primary\" data-k=\"").append(esc(Html.keyStr(k.ref)))
                    .append("\" aria-label=\"Make ").append(esc(title)).append(" the primary name\">Make primary</button>")
            }
            sb.append("</div></li>")
        }
        sb.append("</ul>")
        if (canSwap) sb.append("<p class=\"muted small\">The primary key gives this merged game its name; choose another key to switch it.</p><span class=\"msg\" role=\"status\"></span>")
        val nameKeys = g.keys.filter { it.how == "name" }
        val userKeys = g.keys.filter { it.how == "user" }
        if (nameKeys.isNotEmpty() || userKeys.isNotEmpty()) {
            sb.append("<div class=\"edit\">"); Html.editButtons(sb, nameKeys, userKeys); sb.append("</div>")
            sb.append("<p class=\"muted small\">Split detaches the name-merged keys into a game of their own; Reset gives the automatic rules back.</p>")
        } else {
            sb.append("<p class=\"muted small\">Each key is one game on one platform's store. This game is not merged by name and has not been edited. To join it with another game, use \"Merge two games by hand\" on the report.</p>")
        }
        sb.append("</section>")
    }

    private const val CSS = """
.art-picker{margin:16px 0}
.art-picker .art-row{display:grid;grid-template-columns:clamp(80px,22vw,136px) minmax(0,1fr);gap:8px 14px;align-items:center;padding:12px 0;border-top:1px solid var(--border)}
.art-row h3{font-size:1rem;margin:0 0 6px}.art-row .msg,.art-results{grid-column:1/-1}.art-row .msg:empty{display:none}
.art-preview{height:76px;display:grid;place-items:center}.art-preview img,.art-options img{display:block;width:100%;height:100%;object-fit:contain;border-radius:8px}
.art-preview img{max-height:76px}.art-row[data-role=poster] .art-preview,.art-row[data-role=poster] .art-preview img{height:104px;max-height:104px}
.art-options{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(var(--card,155px),100%),1fr));gap:10px}
.art-options button{padding:4px;border-radius:12px;min-width:0}
.art-options img{height:auto;aspect-ratio:var(--ratio,920/430);margin-bottom:5px}
.art-row[data-role=poster]{--ratio:2/3;--card:108px}.art-row[data-role=icon]{--ratio:1;--card:88px}
.art-row[data-role=logo] img{background:#24232c}.art-row[data-role=backdrop]{--ratio:3/1;--card:220px}
main>section,.col>section,details.adv section{border:none;border-radius:var(--panel);box-shadow:none;padding:clamp(16px,3vw,24px)}
main h2{font-size:clamp(1.2rem,2.5vw,1.4rem);font-weight:700;letter-spacing:-.4px;align-items:center}
main h2 .sub{letter-spacing:0}
.edit label[for=stdate]{flex-basis:100%;margin-top:6px}
details.adv,.tracking{margin:18px 0;border-block:1px solid var(--border)}
:is(.adv,.tracking)>summary{font-size:1rem;padding-block:16px}
:is(.adv,.tracking)>summary:after{top:22px}
#platform-facts .card{border:0;padding:14px}
#platform-facts .cards:empty{display:none}
.overview .card{background:none;padding:8px 0;border:0}
.overview .cards{gap:0}
.overview .card p{font-size:.82rem}
.overview .bar{height:8px;margin-bottom:12px}
.overview .pl small{min-width:48px;text-align:right}
@media(min-width:701px){
 .cols.overview{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px}
 .overview section:first-child{margin-top:0}
 .overview>.col:first-child:has(+ .col:empty){grid-column:1/-1}
}
.stats{grid-template-columns:repeat(5,1fr)}
.wk{display:flex;gap:3px;align-items:flex-end;height:96px;margin:4px 0 22px}
.wk span{flex:1;min-width:0;height:100%;display:flex;flex-direction:column;justify-content:flex-end;align-items:center;position:relative}
.wk i{display:block;width:100%;background:var(--accent);border-radius:3px 3px 1px 1px;min-height:2px}
.wk i.z{background:var(--border)}
.wk b{position:absolute;bottom:-18px;left:0;font-size:.73rem;font-weight:500;color:var(--muted);white-space:nowrap}
details.mon{border-top:1px solid var(--border)}
details.mon:first-of-type{border-top:0}
details.mon summary{display:flex;gap:8px;align-items:baseline;padding:10px 0;font-weight:600;color:var(--text);font-size:.95rem;list-style:none}
details.mon summary::-webkit-details-marker{display:none}
details.mon summary:after{align-self:center}
details.mon summary .total{min-width:64px;text-align:right}
ul.days{list-style:none;margin:0;padding:0 0 8px}
.hd,.htk{display:grid;grid-template-columns:118px minmax(0,1fr) 64px;column-gap:12px}
.htk{font-size:.64rem;color:var(--muted);font-variant-numeric:tabular-nums;padding:0 0 2px}
.htk div,.wyp-l{display:flex;justify-content:space-between}
.hd{align-items:center;padding:7px 0;border-top:1px solid color-mix(in srgb,var(--border) 60%,transparent)}
.htk+.hd{border-top:0}
.hd-n{font-weight:600;font-size:.9rem;display:flex;flex-wrap:wrap;gap:4px 6px;align-items:center}
.hd-t{position:relative;height:12px;border-radius:3px;overflow:hidden;background:linear-gradient(to right,transparent calc(25% - 1px),var(--border) calc(25% - 1px) 25%,transparent 25% calc(50% - 1px),var(--border) calc(50% - 1px) 50%,transparent 50% calc(75% - 1px),var(--border) calc(75% - 1px) 75%,transparent 75%),color-mix(in srgb,var(--border) 40%,transparent)}
.hd-t i{position:absolute;top:0;bottom:0;border-radius:2px;background:var(--pf,var(--accent))}
.hd-t.none{background:none;height:auto;font-size:.75rem;color:var(--muted);font-style:italic}
.hd-m{text-align:right;white-space:nowrap;font-variant-numeric:tabular-nums;font-weight:600;font-size:.9rem}
.hd-s{grid-column:2/-1;display:flex;flex-wrap:wrap;gap:2px 14px;font-size:.8rem;color:var(--muted);font-variant-numeric:tabular-nums;margin-top:3px}
.hd-s>span{display:inline-flex;flex-wrap:wrap;gap:2px 6px;align-items:center}
.hd-s .chip{font-size:.66rem;padding:0 6px}
.hlg{display:flex;flex-wrap:wrap;gap:4px 12px;font-size:.78rem;color:var(--muted);margin:-4px 0 4px}
.hlg span{display:inline-flex;gap:5px;align-items:center}.hlg i{width:10px;height:6px;border-radius:2px;background:var(--pf)}
.wyp{position:relative;height:34px;border-radius:6px;overflow:hidden;background:color-mix(in srgb,var(--border) 45%,transparent)}
.wyp i{position:absolute;top:0;bottom:0;background:var(--accent);opacity:.28;border-radius:2px}
.wyp-h{display:flex;align-items:flex-end;gap:1px;height:28px;margin-top:10px}
.wyp-h i{flex:1;background:var(--accent);opacity:.55;border-radius:2px 2px 0 0}
.wyp-l{font-size:.64rem;color:var(--muted);margin-top:4px;font-variant-numeric:tabular-nums}
.wyp-n{margin:10px 0 0}
.pl summary{display:flex;align-items:center;gap:8px;font-size:.92rem;color:var(--text);list-style:none}
.pl summary::-webkit-details-marker{display:none}

.pl .chip{color:inherit;background:none;font-size:.88rem;padding:0;white-space:normal}
.pl .ci{color:var(--pf);margin:0 8px 0 0}
.pl .total{margin-left:auto}
.card.pl p{margin:2px 0 0}
.kvs,.kl{list-style:none;margin:0;padding:0}
.kvs li{display:flex;gap:12px;align-items:center;justify-content:space-between;padding:5px 0;border-top:1px solid var(--border);font-size:.88rem}
.kvs li:first-child{border-top:0}.kvs .k{color:var(--muted)}.kvs b{font-weight:600;text-align:right;font-variant-numeric:tabular-nums}
.kl li{padding:8px 0;border-top:1px solid var(--border)}.kl li:first-child{border-top:0}
.kl .rm{margin-top:4px}
@media (max-width:900px){.stats{grid-template-columns:repeat(3,1fr)}}
@media (max-width:640px){
 .stats{grid-template-columns:1fr 1fr}.stats .stat:last-child{grid-column:1/-1}
 .wk{gap:2px}.wk span:last-child b{left:auto;right:0}
 .hd-s{grid-column:1/-1;margin-top:6px}
 .hd,.htk{grid-template-columns:84px minmax(0,1fr) 68px;column-gap:8px}
}
"""
}
