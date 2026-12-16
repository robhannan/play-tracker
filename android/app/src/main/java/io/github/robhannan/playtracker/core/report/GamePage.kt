package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * One game's detail page (`GET /game/<key>`, WP9 follow-up): a header band with a large monogram tile in the game's main platform colour,
 * a stats row, a 26-week activity chart (plain HTML and CSS), per-platform totals, the tracked history by month, exact sessions, what the
 * platforms themselves reported, and the game's keys with the same Split / Reset actions as the report. Same tokens, CSS and script as
 * [Html] (the layout, a title band over a stats row over sections, follows the open-source Trakt web client's movie and show pages as a
 * design reference only; no code or CSS was copied; see the note in [Html]). Pure: no `android.*`, no I/O, nothing fetched.
 */
object GamePage {
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val SHORT = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private const val WEEKS = 26
    private const val OPEN_MONTHS = 6

    private fun localDate(iso: String?, zone: ZoneId): LocalDate? {
        if (iso == null) return null
        val i = Html.parseInstant(iso)
        return if (i != null) i.atZone(zone).toLocalDate() else if (iso.length >= 10) Fmt.parseDate(iso.substring(0, 10)) else null
    }

    private fun basisLabel(b: String) = when (b) {
        "daily" -> "daily report"; "delta" -> "from total change"; "sessions" -> "from sessions"; "import" -> "Sony data report"; else -> ""
    }

    fun render(d: GameDetail, csrf: String, zone: ZoneId = Totals.LONDON): String {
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
        val span = AchView.span(d.ach)
        val mainPlatform = perPlat.maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first?.platform
            ?: d.days.groupingBy { it.platform }.eachCount().maxByOrNull { it.value }?.key ?: d.facts.firstOrNull()?.platform ?: ""
        val orderedPlatforms = platforms.sortedWith(compareByDescending<String> { p -> perPlat.firstOrNull { it.first.platform == p }?.second ?: 0 }.thenBy { it })

        val dayDates = d.days.map { it.date }
        val firstPlayed = (d.totals.mapNotNull { localDate(it.firstPlayed, zone) } + dayDates.mapNotNull(Fmt::parseDate)).minOrNull()
        val lastPlayed = (dayDates.mapNotNull(Fmt::parseDate) + d.facts.mapNotNull { localDate(it.lastPlayed, zone) }).maxOrNull()
        val daysPlayed = dayDates.toSet().size

        val sb = StringBuilder(32 * 1024)
        sb.append("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\">").append(Favicon.LINK)
        sb.append("<meta name=\"csrf\" content=\"").append(esc(csrf)).append("\">")
        sb.append("<title>").append(esc(g.name)).append(" - Playd</title><style>").append(Html.CSS).append(AchView.CSS).append(StoryView.CSS).append(IgdbView.CSS).append(CSS).append("</style></head><body>").append(PlatformIcons.sprite()).append("<main>")
        sb.append("<nav class=\"crumbs\" aria-label=\"Back\"><a class=\"back\" href=\"/\">&larr; Back to report</a></nav>")

        // Header band.
        // With artwork: the backdrop (wide, blurred and dimmed) behind the band, the poster at the side, and the logo in place of the written title.
        // The heading stays a heading with the game's name as the logo's alt text, so it reads the same without the image.
        val art = d.art
        val bd = art?.backdrop
        val logo = art?.logo
        sb.append("<section class=\"band ").append(Html.pcls(mainPlatform)).append(if (bd != null || logo != null) " hasbd" else "").append("\">")
        if (bd != null) {
            sb.append("<img class=\"bdimg\" src=\"").append(esc(bd.src)).append("\" width=\"").append(bd.width).append("\" height=\"").append(bd.height)
                .append("\" alt=\"\" aria-hidden=\"true\"").append(Html.imgAttrs(Html.ON_ERROR_DROP)).append(">")
        }
        Html.tile(sb, g.name, mainPlatform, big = true, art = art?.poster ?: art?.tile, attention = art?.attention)
        sb.append("<div class=\"bt\">")
        if (logo != null) {
            // Logos are wide and transparent: shown at most 280 px wide and 90 px high, at their own shape.
            val w = minOf(280, logo.width, maxOf(1, logo.width * 90 / maxOf(logo.height, 1)))
            val h = maxOf(1, Math.round(w.toDouble() * logo.height / maxOf(logo.width, 1)).toInt())
            sb.append("<h1 class=\"logoh\"><img class=\"logo\" src=\"").append(esc(logo.src)).append("\" width=\"").append(w).append("\" height=\"").append(h)
                .append("\"").append(Html.imgAttrs(Html.ON_ERROR_LOGO)).append(" alt=\"").append(esc(g.name)).append("\"></h1>")
        } else {
            sb.append("<h1>").append(esc(g.name)).append("</h1>")
        }
        sb.append("<div class=\"chips\">")
        for (p in orderedPlatforms) Html.chip(sb, p, both)
        sb.append("</div><p class=\"muted\">")
        if (firstPlayed == null && lastPlayed == null && span != null) {
            sb.append("Played ").append(esc(span.years)).append(" <span title=\"From the dates of earned achievements\">(approx.)</span>")
        } else if (firstPlayed == null && lastPlayed == null) {
            sb.append("Not played since tracking began.")
        } else {
            if (firstPlayed != null) sb.append("First played ").append(esc(Fmt.dateLabel(firstPlayed)))
            if (firstPlayed != null && lastPlayed != null) sb.append(" · ")
            if (lastPlayed != null) sb.append("Last played ").append(Html.lastPlayed(lastPlayed.toString(), today))
        }
        sb.append("</p></div></section>")

        // About (IGDB): only when details are stored for the game.
        IgdbView.about(sb, d.igdb)

        // Stats.
        sb.append("<div class=\"hero stats\">")
        val knownTrackedSince = dayDates.minOrNull()?.let { Fmt.parseDate(it) }
        if (allUnk) Html.stat(sb, "Total", Fmt.UNKNOWN, Fmt.unknownWhy(d.totals.first().platform), true)
        else if (someUnk) Html.stat(sb, "Total", Fmt.total(lifetime, tracked, anyAtLeast) + " + ?",
            "at least; " + d.totals.filter { it.unknown }.joinToString(" and ") { Fmt.platform(it.platform, both) } + " time is unknown", true)
        else Html.stat(sb, "Total", if (anyMinutes) Fmt.total(lifetime, tracked, anyAtLeast) else "–", if (anyMinutes) (if (anyAtLeast) "at least; imported figures are lower bounds" else "") else "time not reported", true)
        Html.stat(sb, "Before tracking", if (allUnk) Fmt.UNKNOWN else if (d.totals.any { it.lifetimeMinutes != null || it.lifetimeAtLeast }) Fmt.lifetime(d.totals) else "–",
            if (allUnk) "" else if (d.importedDays.isNotEmpty()) "${Fmt.minutes(d.importedDays.sumOf { it.minutes })} dated" else "undated", false)
        Html.stat(sb, "Tracked", if (allUnk && dayDates.isNotEmpty()) Fmt.UNKNOWN else Fmt.minutes(tracked), if (knownTrackedSince != null) "since " + Fmt.dateLabel(knownTrackedSince) else "no tracked play yet", false)
        Html.stat(sb, if (daysPlayed == 1) "Day played" else "Days played", daysPlayed.toString(),
            if (d.sessionCount > 0) (if (d.sessionCount == 1) "1 session" else "${d.sessionCount} sessions") else "", false)
        val ago = lastPlayed?.let { today.toEpochDay() - it.toEpochDay() }
        Html.stat(sb, "Last played", if (lastPlayed == null) "–" else (Html.relative(ago!!) ?: Fmt.dateLabel(lastPlayed)).replaceFirstChar { it.uppercase() },
            if (lastPlayed != null) Fmt.dateLabel(lastPlayed) else "", false)
        sb.append("</div>")

        sb.append("<div class=\"cols\"><div class=\"col\">")
        StoryView.section(sb, d.story, zone)
        AchView.section(sb, d.ach, zone, today)
        activity(sb, d, today)
        platformsSection(sb, d, perPlat, both, zone)
        history(sb, d, both, today)
        sb.append("</div><div class=\"col\">")
        sessionsSection(sb, d, both, zone)
        factsSection(sb, d, both, zone, today)
        sb.append("</div></div>")
        advanced(sb, d, platforms = d.facts.groupBy { it.source to it.sourceGameId }.mapValues { e -> e.value.map { it.platform }.toSet() })

        sb.append("<footer class=\"muted\">Days are local (").append(esc(zone.id)).append("). A day's minutes come from each platform's own totals, so they are exact only where a session is listed. Game artwork loads from SteamGridDB and the platforms' image servers; nothing else leaves your network.</footer>")
        sb.append("</main><script>").append(Html.JS).append("</script></body></html>")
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
        sb.append("<section id=\"platforms\"><h2>By platform</h2>")
        if (perPlat.isEmpty()) {
            sb.append("<p class=\"muted\">No totals yet.</p></section>")
            return
        }
        val grand = perPlat.sumOf { it.second }
        if (grand > 0) {
            sb.append("<div class=\"bar\" aria-hidden=\"true\">")
            for ((t, m) in perPlat) if (m > 0) sb.append("<i class=\"").append(Html.pcls(t.platform)).append("\" style=\"flex:").append(m).append("\"></i>")
            for ((t, _) in perPlat) if (t.unknown) sb.append("<i class=\"unk\" style=\"flex:").append(maxOf(1, grand / 8)).append("\"></i>")   // hatched grey: unknown, not zero
            sb.append("</div>")
        }
        sb.append("<div class=\"cards\">")
        for ((t, m) in perPlat.sortedByDescending { it.second }) {
            val ds = d.days.filter { it.platform == t.platform }
            sb.append("<div class=\"card pl\"><h3>"); Html.chip(sb, t.platform, both)
            if (t.unknown) {
                sb.append("<span class=\"total unkt\">").append(Fmt.UNKNOWN).append("</span></h3><p class=\"muted\">").append(esc(Fmt.unknownWhy(t.platform))).append("</p>")
                if (ds.isNotEmpty()) sb.append("<p class=\"muted small\">").append(ds.map { it.date }.toSet().size.let { "$it ${if (it == 1) "day" else "days"} marked as played" }).append("</p>")
                sb.append("</div>")
                continue
            }
            sb.append("<span class=\"total\">").append(esc(Fmt.total(t, m))).append("</span></h3><p class=\"muted\">")
            val parts = ArrayList<String>()
            if (t.lifetimeMinutes != null) parts.add("Before tracking " + esc(Fmt.minutes(t.lifetimeMinutes, t.lifetimeAtLeast)))
            else if (t.lifetimeAtLeast) parts.add("Before tracking: " + Fmt.LITTLE_WHILE.removePrefix("played "))
            parts.add("Tracked " + esc(Fmt.minutes(t.trackedMinutes)))
            if (ds.isNotEmpty()) parts.add(ds.map { it.date }.toSet().size.let { "$it ${if (it == 1) "day" else "days"}" })
            sb.append(parts.joinToString(" · ")).append("</p>")
            val first = localDate(t.firstPlayed, zone)
            if (first != null) sb.append("<p class=\"muted small\">First played ").append(esc(Fmt.dateLabel(first))).append("</p>")
            sb.append("</div>")
        }
        sb.append("</div></section>")
    }

    // ---- history ----

    private fun history(sb: StringBuilder, d: GameDetail, both: Boolean, today: LocalDate) {
        val total = d.totals.sumOf { it.lifetimeMinutes ?: 0 }
        val all = d.days + d.importedDays
        sb.append("<section id=\"history\"><h2>Play history <span class=\"sub\">").append(if (d.importedDays.isEmpty()) "tracked days" else "tracked days and days from the Sony data report").append("</span></h2>")
        if (all.isEmpty()) {
            sb.append("<p class=\"muted\">No tracked play yet.")
            if (total > 0) sb.append(" The ").append(esc(Fmt.lifetime(d.totals))).append(" in the total was played before tracking began, so it has no dates.")
            sb.append("</p></section>")
            return
        }
        val months = all.groupBy { it.date.take(7) }.toSortedMap(reverseOrder())
        var n = 0
        for ((ym, rows) in months) {
            val y = ym.substringBefore('-').toIntOrNull()
            val m = ym.substringAfter('-').toIntOrNull()
            val label = if (y != null && m != null && m in 1..12) "${MONTHS[m - 1]} $y" else ym
            val daysCount = rows.map { it.date }.toSet().size
            sb.append("<details class=\"mon\"").append(if (n++ < OPEN_MONTHS) " open" else "").append("><summary><span>").append(esc(label)).append("</span><span class=\"sub\">")
                .append(daysCount).append(if (daysCount == 1) " day" else " days").append("</span><span class=\"total\">").append(esc(Fmt.minutes(rows.sumOf { it.minutes }))).append("</span></summary><ul class=\"rows\">")
            for (r in rows.sortedWith(compareByDescending<ReportDay> { it.date }.thenBy { it.platform })) {
                val date = Fmt.parseDate(r.date)
                sb.append("<li class=\"row hrow\"><div class=\"rb\"><div class=\"rn\">").append(esc(if (date != null) Fmt.dayLabel(date) else r.date))
                if (date == today) sb.append(" <span class=\"pill today\">today</span>")
                sb.append("</div><div class=\"rm\">"); Html.chip(sb, r.platform, both)
                val b = basisLabel(r.basis)
                if (b.isNotEmpty()) sb.append(" <span class=\"muted\">").append(b).append("</span>")
                sb.append("</div></div><div class=\"rt\">")
                if (r.known) sb.append(esc(Fmt.minutes(r.minutes))) else sb.append("<span class=\"muted\">played, time unknown</span>")
                sb.append("</div></li>")
            }
            sb.append("</ul></details>")
        }
        sb.append("</section>")
    }

    // ---- sessions ----

    private fun sessionsSection(sb: StringBuilder, d: GameDetail, both: Boolean, zone: ZoneId) {
        sb.append("<section id=\"sessions\"><h2>Sessions")
        if (d.sessionCount > 0) sb.append(" <span class=\"sub\">").append(d.sessionCount).append("</span>")
        sb.append("</h2>")
        if (d.sessions.isEmpty()) {
            sb.append("<p class=\"muted\">No session times for this game. Exact start and end times come from the Mac agent; platforms that only report totals give days.</p></section>")
            return
        }
        sb.append("<ul class=\"rows\">")
        for (s in d.sessions) {
            val start = Html.parseInstant(s.start)
            val end = s.end?.let(Html::parseInstant)
            val label = if (start == null) s.start else Fmt.dayLabel(start.atZone(zone).toLocalDate()) + " " + Fmt.clock(start, zone) + "–" + (if (end != null) Fmt.clock(end, zone) else "")
            sb.append("<li class=\"row hrow\"><div class=\"rb\"><div class=\"rn\">").append(esc(label)).append("</div><div class=\"rm\">")
            Html.chip(sb, s.platform, both)
            sb.append(" <span class=\"pill\">").append(esc(if (s.basis == "exact") "exact" else if (s.basis == "inferred") "inferred" else s.basis)).append("</span></div></div><div class=\"rt\">")
            if (start != null && end != null && !end.isBefore(start)) sb.append(esc(Fmt.minutes(Duration.between(start, end).toMinutes().toInt()))) else sb.append("<span class=\"muted\">no end</span>")
            sb.append("</div></li>")
        }
        sb.append("</ul>")
        if (d.sessionCount > d.sessions.size) sb.append("<p class=\"muted small\">The newest ").append(d.sessions.size).append(" of ").append(d.sessionCount).append(" are shown.</p>")
        sb.append("</section>")
    }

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
            if (key.source == "mac" || key.source == "nintendo") cards.putIfAbsent(key.source to key.sourceGameId, emptyList())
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
                    else -> "<span class=\"muted\">not reported</span>"
                }
                rows.append("<li><span class=\"k\">"); Html.chip(rows, platform, both); rows.append("</span><b>").append(time).append("</b></li>")
            }
            val playCount = facts.mapNotNull { it.playCount }.takeIf { it.size == facts.size && it.isNotEmpty() }?.sum()
            val category = facts.mapNotNull { it.category }.distinct().singleOrNull()
            val concept = facts.mapNotNull { it.conceptId }.distinct().singleOrNull()
            if (playCount != null) kv(rows, "Times played (PlayStation's count)", playCount.toString())
            if (category != null) kv(rows, "Category", esc(pretty(category)))
            if (concept != null) kv(rows, "PlayStation concept", concept.toString())
            val first = facts.mapNotNull { localDate(it.firstPlayed, zone) }.minOrNull()
            val last = facts.mapNotNull { localDate(it.lastPlayed, zone) }.maxOrNull()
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
        if (sg != null && !sg.cleared && sg.id != null) {
            sb.append("Art: SteamGridDB")
            sb.append("</p><div class=\"edit\"><button type=\"button\" class=\"quiet\" data-act=\"artplat\" data-keys=\"").append(keys).append("\">Use platform art</button><span class=\"msg\" role=\"status\"></span></div>")
            sb.append("<p class=\"muted small\">Wrong game? Use the platforms' own images for this game, or set the SteamGridDB game below.</p>")
        } else if (sg != null && sg.cleared) {
            sb.append("Art: the platforms' images (you chose these)")
            sb.append("</p><div class=\"edit\"><button type=\"button\" class=\"quiet\" data-act=\"artsgdb\" data-keys=\"").append(keys).append("\">Use SteamGridDB art</button><span class=\"msg\" role=\"status\"></span></div>")
        } else {
            sb.append("Art: the platforms' images (no SteamGridDB art)</p>")
        }
        val id = m?.sgdbId
        sb.append("<p class=\"small\" id=\"sgnow\">SteamGridDB game: ")
        if (id != null) sb.append("<a href=\"").append(SgdbId.gameUrl(id)).append("\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">").append(id).append("</a>")
        if (id != null && !m.name.isNullOrEmpty()) sb.append(" · ").append(esc(m.name))
        if (id != null) sb.append(" · ")
        sb.append(esc(matchNote(m))).append(" · <a href=\"").append(esc(SgdbId.searchUrl(d.game.name))).append("\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">Search on SteamGridDB</a></p>")
        sb.append("<div class=\"edit sgform\"><label for=\"sgid\">SteamGridDB game</label><input id=\"sgid\" type=\"text\" maxlength=\"200\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"ID or steamgriddb.com/game/...\">")
        sb.append("<button type=\"button\" data-act=\"sgpin\" data-keys=\"").append(keys).append("\">Use this</button><span class=\"msg\" role=\"status\"></span></div>")
        sb.append("</section>")
    }

    /** Everything about how this game was put together (keys, name merge, Split/Reset, art choice), collapsed at the bottom of the page. */
    private fun advanced(sb: StringBuilder, d: GameDetail, platforms: Map<Pair<String, String>, Set<String>>) {
        // Open when the warning badge is on: the box that fixes it is in here.
        sb.append("<details class=\"adv\" id=\"advanced\"").append(if (d.art?.attention != null) " open" else "").append("><summary>Advanced: keys, merging and story</summary>")
        val how = listOfNotNull(
            if (d.game.keys.any { it.how == "name" }) "<span class=\"pill name\">merged by name</span>" else null,
            if (d.game.keys.any { it.how == "user" }) "<span class=\"pill\">edited by you</span>" else null,
        )
        if (how.isNotEmpty()) sb.append("<p>").append(how.joinToString(" ")).append("</p>")
        keysSection(sb, d, platforms)
        StoryView.controls(sb, d.game, d.story)
        IgdbView.box(sb, d.igdb, d.game.name, d.game.keys)
        artSection(sb, d)
        sb.append("</details>")
    }

    private fun keysSection(sb: StringBuilder, d: GameDetail, platforms: Map<Pair<String, String>, Set<String>>) {
        val g = d.game
        sb.append("<section id=\"keys\"><h2>Keys <span class=\"sub\">").append(g.keys.size).append("</span></h2><ul class=\"kl\">")
        val both = Fmt.pcBoth(d.totals.map { it.platform } + d.days.map { it.platform } + d.facts.map { it.platform })
        for (k in g.keys.sortedWith(compareBy({ it.source }, { it.sourceGameId }))) {
            sb.append("<li><div><strong>").append(esc(Fmt.source(k.source))).append("</strong> <code>").append(esc(k.sourceGameId)).append("</code></div><div class=\"rm\">")
            for (p in platforms[k.source to k.sourceGameId].orEmpty().sorted()) { Html.chip(sb, p, both); sb.append(' ') }
            sb.append("<span class=\"pill").append(if (k.how == "name") " name" else "").append("\">").append(esc(k.how)).append("</span></div></li>")
        }
        sb.append("</ul>")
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
details.adv{margin:16px 0}details.adv>summary{padding:4px 0}details.adv section{margin:8px 0 0}
.crumbs{margin:0 0 8px}.back{display:inline-block;text-decoration:none;font-size:.88rem;font-weight:500;padding:5px 12px;border-radius:999px;border:1px solid var(--border);background:var(--surface);color:var(--text)}.back:hover{border-color:var(--accent);color:var(--accent)}
.band{display:flex;gap:16px;align-items:center;margin:0 0 12px;border-top:4px solid var(--pf,var(--border));background:linear-gradient(160deg,var(--accent-bg),var(--surface) 65%)}
.band h1{font-size:1.7rem;line-height:1.2;margin:0 0 6px}
.band .bt{min-width:0;flex:1}.band p{margin:8px 0 0}
.chips{display:flex;flex-wrap:wrap;gap:4px 6px;align-items:center}
.band.hasbd{position:relative;overflow:hidden;isolation:isolate;border-top-color:transparent;color:#fff;--text:#fff;--muted:#d4d1dc;--border:rgba(255,255,255,.35);background:#1b1a1f}
.bdimg{position:absolute;inset:-12px;width:calc(100% + 24px);height:calc(100% + 24px);max-width:none;object-fit:cover;filter:blur(10px) brightness(.45) saturate(1.1);z-index:-1}
.band.hasbd::after{content:"";position:absolute;inset:0;z-index:-1;background:linear-gradient(90deg,rgba(0,0,0,.5),rgba(0,0,0,.1))}
.band .logoh{margin:0 0 8px;line-height:0}
.logo{display:block;max-width:100%;height:auto;object-fit:contain;filter:drop-shadow(0 1px 4px rgba(0,0,0,.5))}
.tile.big{width:96px;height:120px;border-radius:14px;font-size:2rem;box-shadow:0 2px 8px rgba(0,0,0,.25)}
.stats{grid-template-columns:repeat(5,1fr)}
.wk{display:flex;gap:3px;align-items:flex-end;height:96px;margin:4px 0 22px}
.wk span{flex:1;min-width:0;height:100%;display:flex;flex-direction:column;justify-content:flex-end;align-items:center;position:relative}
.wk i{display:block;width:100%;background:var(--accent);border-radius:3px 3px 1px 1px;min-height:2px}
.wk i.z{background:var(--border)}
.wk b{position:absolute;bottom:-18px;left:0;font-size:.66rem;font-weight:500;color:var(--muted);white-space:nowrap}
details.mon{margin:0 0 8px;border:1px solid var(--border);border-radius:var(--r);background:var(--raised)}
details.mon summary{display:flex;gap:8px;align-items:baseline;padding:8px 12px;font-weight:600;color:var(--text);font-size:.95rem;list-style:none}
details.mon summary::-webkit-details-marker{display:none}
details.mon summary::before{content:"\25B8";color:var(--muted);font-size:.8rem}
details.mon[open] summary::before{content:"\25BE"}
details.mon ul.rows{padding:0 8px 8px}
.hrow{background:var(--surface)}
.card.pl h3{margin:0 0 4px}.card.pl p{margin:2px 0 0}
.kvs,.kl{list-style:none;margin:0;padding:0}
.kvs li{display:flex;gap:12px;align-items:center;justify-content:space-between;padding:5px 0;border-top:1px solid var(--border);font-size:.88rem}
.kvs li:first-child{border-top:0}.kvs .k{color:var(--muted)}.kvs b{font-weight:600;text-align:right;font-variant-numeric:tabular-nums}
.kl li{padding:8px 0;border-top:1px solid var(--border)}.kl li:first-child{border-top:0}
.kl .rm{margin-top:4px}
@media (max-width:900px){.stats{grid-template-columns:repeat(3,1fr)}}
@media (max-width:640px){
 .stats{grid-template-columns:1fr 1fr}.stats .stat:last-child{grid-column:1/-1}
 .band{gap:12px;align-items:flex-start}.band h1{font-size:1.35rem}
 .tile.big{width:64px;height:84px;font-size:1.4rem;border-radius:12px}
 .tile.art.big{width:calc(var(--w)*.65);height:calc(var(--h)*.65)}
 .logo{max-width:200px}
 .wk{gap:2px}
}
"""
}
