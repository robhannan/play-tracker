// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One achievement or trophy earned in the year (`ach_items`), with the game it belongs to now. [rarity] is the percent of players who have it, if known. */
data class ReplayUnlock(val gameId: Int, val name: String, val earnedAt: String, val rarity: Double?, val icon: String?, val source: String)

/**
 * What a year's Replay is built from, already cut to that year by the loader (`ReportQueries.loadReplay`). Local dates are in [io.github.robhannan.playtracker.core.LocalZone].
 * [days] are `play_days` rows dated in the year, tracked and imported alike (basis `import` = Sony's data report: approximate, but play); [sessions] the exact
 * sessions that started in the year; [evidence] the days a game was played with no time for it (achievements earned, a platform's reported last played);
 * [firstSeen] each game's earliest known play ever (any year: play day, first-played date, first unlock), which tells a new game from a returning one;
 * [finished] the local date each game's story was finished, when that is in the year; [completed] the games whose achievement list reached 100% in the year.
 */
class ReplayInput(
    val now: Instant,
    val year: Int,
    val games: List<ReportGame>,
    val days: List<ReportDay>,
    val sessions: List<ReportSession> = emptyList(),
    val unlocks: List<ReplayUnlock> = emptyList(),
    val evidence: Map<LocalDate, List<HeatUnk>> = emptyMap(),
    val firstSeen: Map<Int, LocalDate> = emptyMap(),
    val finished: Map<Int, LocalDate> = emptyMap(),
    val completed: Set<Int> = emptySet(),
    val art: Map<Int, GameArt> = emptyMap(),
    /** Every year that has any play or unlock, for the year switcher. */
    val years: List<Int> = emptyList(),
    /** The day live tracking began (the earliest tracked play day ever), if any. */
    val trackedSince: LocalDate? = null,
)

/** One game's year: [minutes] known, [unknown] when some of its play has no time, [days] distinct days played, [platforms] by minutes. */
data class ReplayGame(
    val game: ReportGame, val minutes: Int, val unknown: Boolean, val days: Int, val achievements: Int, val platforms: List<String>,
    val firstDay: LocalDate, val lastDay: LocalDate, val months: Int,
)

data class ReplayPlatform(val platform: String, val minutes: Int, val days: Int, val games: Int)

data class ReplayStreak(val days: Int, val from: LocalDate, val to: LocalDate)

data class ReplayDay(val date: LocalDate, val minutes: Int, val games: List<Int>)

/** The kind of player the year describes: [title] ("The Night Owl"), one line [why]. */
data class ReplayPersona(val key: String, val title: String, val why: String)

/** Everything the Replay page shows, computed from [ReplayInput] by [Replay.compute]. Empty lists and nulls mean "not enough data for that slide". */
data class ReplayStats(
    val year: Int,
    val partial: Boolean,
    val minutes: Int,
    val hasUnknown: Boolean,
    val approximate: Boolean,
    val activeDays: Int,
    val daysInYear: Int,
    val games: List<ReplayGame>,
    val platforms: List<ReplayPlatform>,
    /** Minutes per month, January first (12 entries), and active days per month. */
    val months: List<Int>,
    val monthDays: List<Int>,
    val busiestMonth: Int?,
    /** Minutes per weekday, Monday first (7 entries). */
    val weekdays: List<Int>,
    val streak: ReplayStreak?,
    val busiestDay: ReplayDay?,
    /** Minutes per local hour (24 entries) from exact sessions, and how many sessions; null with fewer than [Replay.MIN_SESSIONS]. */
    val hours: List<Int>?,
    val sessionCount: Int,
    val longestSession: Pair<ReportSession, Int>?,
    val newGames: List<ReplayGame>,
    val unlocks: Int,
    val unlockGames: Int,
    val rarest: ReplayUnlock?,
    val unlockDay: Pair<LocalDate, Int>?,
    val finished: List<Pair<ReplayGame, LocalDate>>,
    val completed: List<ReplayGame>,
    val persona: ReplayPersona?,
    val sources: ReplaySources,
)

/** Where the year's numbers came from, for the honest footnote: tracked days, imported days, and days known only from achievements or last played. */
data class ReplaySources(val tracked: Int, val imported: Int, val evidenceOnly: Int)

object Replay {
    const val MIN_SESSIONS = 5
    const val TOP = 5
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

    fun monthName(m: Int): String = MONTHS[m - 1]
    fun weekdayName(d: Int): String = WEEKDAYS[d - 1]

    /** The year a Replay opens on: this year, except in the first weeks of January, when last year's is the one worth seeing. */
    fun defaultYear(now: Instant, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): Int {
        val d = now.atZone(zone).toLocalDate()
        return if (d.monthValue == 1 && d.dayOfMonth <= 14) d.year - 1 else d.year
    }

    private class Acc(val id: Int) {
        var minutes = 0
        var unknown = false
        val days = HashSet<LocalDate>()
        var ach = 0
        val plat = HashMap<String, Int>()
    }

    fun compute(input: ReplayInput, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): ReplayStats {
        val year = input.year
        val start = LocalDate.of(year, 1, 1)
        val end = LocalDate.of(year, 12, 31)
        val today = input.now.atZone(zone).toLocalDate()
        val partial = today.year == year
        val last = if (partial) today else end
        fun inYear(d: LocalDate?) = d != null && !d.isBefore(start) && !d.isAfter(end)
        val gamesById = input.games.associateBy { it.id }

        val accs = HashMap<Int, Acc>()
        fun acc(id: Int) = accs.getOrPut(id) { Acc(id) }
        val dayMinutes = HashMap<LocalDate, Int>()
        val dayGames = HashMap<LocalDate, MutableSet<Int>>()
        val platDays = HashMap<String, MutableSet<LocalDate>>()
        val platGames = HashMap<String, MutableSet<Int>>()
        val platMinutes = HashMap<String, Int>()
        val trackedDays = HashSet<LocalDate>()
        val importedDays = HashSet<LocalDate>()
        var approximate = false
        var hasUnknown = false

        for (r in input.days) {
            if (r.gameId !in gamesById) continue
            val d = Fmt.parseDate(r.date) ?: continue
            if (!inYear(d)) continue
            val a = acc(r.gameId)
            a.days.add(d)
            val m = if (r.known) r.minutes.coerceAtLeast(0) else 0
            a.minutes += m
            if (!r.known) { a.unknown = true; hasUnknown = true }
            a.plat.merge(r.platform, m, Int::plus)
            dayMinutes.merge(d, m, Int::plus)
            dayGames.getOrPut(d) { HashSet() }.add(r.gameId)
            platDays.getOrPut(r.platform) { HashSet() }.add(d)
            platGames.getOrPut(r.platform) { HashSet() }.add(r.gameId)
            platMinutes.merge(r.platform, m, Int::plus)
            if (r.basis == "import") { importedDays.add(d); approximate = true } else trackedDays.add(d)
        }
        val evidenceOnly = HashSet<LocalDate>()
        for ((d, list) in input.evidence) {
            if (!inYear(d)) continue
            for (u in list) {
                if (u.gameId !in gamesById) continue
                val a = acc(u.gameId)
                if (a.days.add(d)) { a.unknown = true; hasUnknown = true }
                if (dayGames.getOrPut(d) { HashSet() }.add(u.gameId) && d !in dayMinutes) evidenceOnly.add(d)
            }
        }
        val unlocks = input.unlocks.filter { it.gameId in gamesById && inYear(Fmt.localDate(it.earnedAt, zone)) }
        for (u in unlocks) acc(u.gameId).ach++

        val games = accs.values.filter { it.days.isNotEmpty() || it.ach > 0 }.map { a ->
            val days = a.days.ifEmpty { unlocks.filter { it.gameId == a.id }.mapNotNull { Fmt.localDate(it.earnedAt, zone) }.toSet() }
            ReplayGame(
                gamesById.getValue(a.id), a.minutes, a.unknown || a.minutes == 0, days.size, a.ach,
                a.plat.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key },
                days.min(), days.max(), days.map { it.monthValue }.toSet().size,
            )
        }.sortedWith(rank)

        val activeDays = dayGames.keys.filter { inYear(it) }.toSortedSet()
        val months = MutableList(12) { 0 }
        val monthDays = MutableList(12) { 0 }
        val weekdays = MutableList(7) { 0 }
        for ((d, m) in dayMinutes) { months[d.monthValue - 1] += m; weekdays[d.dayOfWeek.value - 1] += m }
        for (d in activeDays) monthDays[d.monthValue - 1]++
        val busiestMonth = (1..12).maxWithOrNull(compareBy<Int>({ months[it - 1] }, { monthDays[it - 1] }))?.takeIf { months[it - 1] > 0 || monthDays[it - 1] > 0 }

        val busiestDay = dayMinutes.entries.filter { it.value > 0 }.maxWithOrNull(compareBy<Map.Entry<LocalDate, Int>>({ it.value }, { it.key }))?.let { e ->
            ReplayDay(e.key, e.value, dayGames[e.key].orEmpty().sortedBy { it })
        }

        // Sessions: the hours of the day, split across hour boundaries in local time.
        val sessions = input.sessions.filter { s -> s.gameId != null && s.gameId in gamesById && s.end != null }
        var hours: MutableList<Int>? = null
        var longest: Pair<ReportSession, Int>? = null
        var counted = 0
        val h = MutableList(24) { 0 }
        for (s in sessions) {
            val a = Html.parseInstant(s.start) ?: continue
            val b = s.end?.let(Html::parseInstant) ?: continue
            if (!b.isAfter(a) || a.atZone(zone).year != year) continue
            val mins = ((b.epochSecond - a.epochSecond) / 60).toInt()
            if (mins > 24 * 60) continue
            counted++
            if (longest == null || mins > longest.second) longest = s to mins
            var t = a
            while (t.isBefore(b)) {
                val z = t.atZone(zone)
                val next = z.withMinute(0).withSecond(0).withNano(0).plusHours(1).toInstant()
                val stop = if (next.isBefore(b)) next else b
                h[z.hour] += ((stop.epochSecond - t.epochSecond) / 60).toInt()
                t = stop
            }
        }
        if (counted >= MIN_SESSIONS && h.sum() > 0) hours = h

        val platforms = platDays.keys.map { p -> ReplayPlatform(p, platMinutes[p] ?: 0, platDays[p]!!.size, platGames[p]!!.size) }
            .sortedWith(compareByDescending<ReplayPlatform> { it.minutes }.thenByDescending { it.days }.thenBy { it.platform })

        val newGames = games.filter { g -> inYear(input.firstSeen[g.game.id] ?: g.firstDay) }

        val unlockDay = unlocks.mapNotNull { Fmt.localDate(it.earnedAt, zone) }.groupingBy { it }.eachCount()
            .maxWithOrNull(compareBy<Map.Entry<LocalDate, Int>>({ it.value }, { it.key }))?.let { it.key to it.value }
        val rarest = unlocks.filter { it.rarity != null && it.rarity > 0.0 }.minWithOrNull(compareBy<ReplayUnlock>({ it.rarity }, { it.earnedAt }))

        val byId = games.associateBy { it.game.id }
        val finished = input.finished.filterValues { inYear(it) }.mapNotNull { (id, d) ->
            val g = byId[id] ?: gamesById[id]?.let { ReplayGame(it, 0, true, 0, 0, emptyList(), d, d, 1) }
            g?.let { it to d }
        }.sortedBy { it.second }
        val completed = input.completed.mapNotNull { byId[it] }.sortedWith(rank)

        val minutes = dayMinutes.values.sum()
        val streak = streak(activeDays.toList())
        val stats = ReplayStats(
            year, partial, minutes, hasUnknown, approximate, activeDays.size,
            (if (partial) last.dayOfYear else end.dayOfYear),
            games, platforms, months, monthDays, busiestMonth, weekdays, streak, busiestDay, hours, counted, longest, newGames,
            unlocks.size, unlocks.map { it.gameId }.toSet().size, rarest, unlockDay, finished, completed, null,
            ReplaySources(trackedDays.size, (importedDays - trackedDays).size, evidenceOnly.size),
        )
        return stats.copy(persona = persona(stats))
    }

    /** Most minutes first, then most days, then most achievements, then by name: a game with no known time still ranks by how often it was played. */
    val rank: Comparator<ReplayGame> = compareByDescending<ReplayGame> { it.minutes }.thenByDescending { it.days }.thenByDescending { it.achievements }
        .thenBy { it.game.name.lowercase() }

    /** The longest run of consecutive days in [sorted] (ascending, distinct); the latest wins a tie. */
    fun streak(sorted: List<LocalDate>): ReplayStreak? {
        if (sorted.isEmpty()) return null
        var best = ReplayStreak(1, sorted[0], sorted[0])
        var from = sorted[0]
        for (i in 1 until sorted.size) {
            if (sorted[i].toEpochDay() != sorted[i - 1].toEpochDay() + 1) from = sorted[i]
            val n = (sorted[i].toEpochDay() - from.toEpochDay() + 1).toInt()
            if (n >= best.days) best = ReplayStreak(n, from, sorted[i])
        }
        return best
    }

    /**
     * The year's player type, the first rule that fits: one game took most of the time; late nights; many new games; finishing things; weekends; a
     * long streak; else the platform that carried the year. Null for a year with almost nothing in it.
     */
    fun persona(s: ReplayStats): ReplayPersona? {
        if (s.games.isEmpty()) return null
        val top = s.games.first()
        val hours = s.hours
        if (hours != null) {
            val total = hours.sum().toDouble()
            val late = (listOf(22, 23) + (0..3)).sumOf { hours[it] }
            if (total > 0 && late / total >= 0.4) return ReplayPersona("owl", "The Night Owl", "${pct(late / total)} of your sessions' time came after 10 pm.")
            val early = (5..10).sumOf { hours[it] }
            if (total > 0 && early / total >= 0.35) return ReplayPersona("lark", "The Early Bird", "${pct(early / total)} of your sessions' time came before 11 am.")
        }
        if (s.minutes >= 600 && top.minutes >= s.minutes * 0.45) {
            return ReplayPersona("devotee", "The Devotee", "${top.game.name} took ${pct(top.minutes.toDouble() / s.minutes)} of your time.")
        }
        if (s.completed.size + s.finished.size >= 3) {
            return ReplayPersona("finisher", "The Finisher", "You saw ${s.finished.size + s.completed.size} things through to the end.")
        }
        if (s.newGames.size >= 8) return ReplayPersona("explorer", "The Explorer", "${s.newGames.size} games were new to you.")
        val weekend = s.weekdays[5] + s.weekdays[6]
        val all = s.weekdays.sum()
        if (all >= 600 && weekend.toDouble() / all >= 0.55) return ReplayPersona("weekender", "The Weekender", "${pct(weekend.toDouble() / all)} of your play landed on Saturdays and Sundays.")
        val st = s.streak
        if (st != null && st.days >= 14) return ReplayPersona("streaker", "The Regular", "You played ${st.days} days in a row.")
        if (s.games.size >= 4 && top.minutes < s.minutes * 0.25) return ReplayPersona("sampler", "The Sampler", "No single game took more than a quarter of your time.")
        val p = s.platforms.firstOrNull() ?: return ReplayPersona("player", "The Player", "${s.games.size} games, ${s.activeDays} days.")
        return ReplayPersona("loyal", "The ${Fmt.platform(p.platform)} Loyalist", "${Fmt.platform(p.platform)} carried your year.")
    }

    private fun pct(f: Double): String = "${Math.round(f * 100)}%"

    /** "128 hours", "1 hour", "45 minutes": the big headline number, whole hours from two hours up. */
    fun big(m: Int): Pair<String, String> = when {
        m >= 120 -> "${(m + 30) / 60}" to "hours"
        m >= 60 -> "1" to "hour"
        else -> "$m" to (if (m == 1) "minute" else "minutes")
    }

    /** The favourite weekday (most minutes), 1 = Monday; null with no minutes. */
    fun favouriteWeekday(s: ReplayStats): Int? = (1..7).maxByOrNull { s.weekdays[it - 1] }?.takeIf { s.weekdays[it - 1] > 0 }

    /** When in the day the sessions' time falls, as a phrase: "late at night", "in the evening", "in the afternoon", "in the morning". */
    fun peak(hours: List<Int>): Pair<Int, String> {
        val peak = (0..23).maxByOrNull { hours[it] } ?: 20
        val phrase = when (peak) {
            in 5..11 -> "in the morning"
            in 12..17 -> "in the afternoon"
            in 18..21 -> "in the evening"
            else -> "late at night"
        }
        return peak to phrase
    }
}
