// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

/** One game as one source knows it, on one platform. Steam's deck/mac/steam are three series of one source game id. */
data class SeriesKey(val source: String, val sourceGameId: String, val platform: String)

/** How a day's minutes were found. Higher beats lower when the same game, platform and date has several: sessions > daily > delta > import (a dated import such as Sony's GDPR report, approximate). */
enum class Basis(val wire: String) { IMPORT("import"), DELTA("delta"), DAILY("daily"), SESSIONS("sessions") }

/** Minutes on one local date from one series. [known] false = "played, but not how long" (minutes 0). */
data class DayEntry(val key: SeriesKey, val date: String, val minutes: Int, val known: Boolean, val basis: Basis)

/** The first total seen for a series: play from before tracking began. [minutes] null when the source didn't say. */
data class LifetimeEntry(val key: SeriesKey, val minutes: Int?, val firstPlayed: String?, val asOf: String, val atLeast: Boolean = false)

/** One closed session of a series, as whole-second UTC ISO times (`sessions` rows of basis `exact`). */
data class SessionEntry(val key: SeriesKey, val start: String, val end: String)

class TotalsResult(val days: List<DayEntry>, val lifetime: List<LifetimeEntry>, val sessions: List<SessionEntry> = emptyList())

/**
 * `total` / `daily` / `session` observations -> per-series dated minutes (no `android.*`, no I/O).
 *
 * Totals: per series, snapshots in time order. The first is a lifetime total, not play that day. Each later one adds
 * (minutes - previous minutes) on the local date of its `last_played`; when the window since the previous snapshot spans
 * several local dates, the delta is spread evenly over them (integer minutes; the remainder goes one minute each to the
 * latest dates, so the sum always matches). The window starts at the previous `last_played`, but no earlier than the previous
 * snapshot's observation (play already counted by it can't be new; this stops an old `last_played` from the first sighting,
 * years back, spreading a delta over years). A fall in minutes is ignored and logged, and the lower value becomes the baseline
 * (as in the sources' own state). Unknown minutes (null) give a marker day (0 minutes, not known) for a later `last_played`.
 *
 * Imports (`import:<name>` sources) are the exception (their `daily` observations are dated days of basis `import`, reconciled by [ImportDays]): an import is a lifetime figure as of the day it was made, never dated play. Their
 * totals never make a delta or a marker day (so never a play day), whatever `last_played` says; the series' lifetime is its latest snapshot
 * (a corrected import replaces the earlier figure; ties on time go to the larger minutes), and `at_least: true` in the payload (the
 * figure is a lower bound, or null = "played, how long unknown") is carried to the lifetime entry.
 */
object Totals {
    /** The SHIELD's zone ([io.github.robhannan.playtracker.core.LocalZone.LONDON]). */
    val LONDON: ZoneId = io.github.robhannan.playtracker.core.LocalZone.LONDON

    private const val NONE = Long.MIN_VALUE

    /** Times are epoch seconds ([NONE] = absent): parsing ISO text with java.time is slow on the SHIELD, so [Clock] does it by hand. */
    private class Snap(val at: Long, val observedIso: String, val minutes: Int?, val lastPlayed: Long, val firstPlayed: String?, val atLeast: Boolean = false)

    fun compute(observations: List<Observation>, log: (String) -> Unit = {}, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): TotalsResult {
        val days = ArrayList<DayEntry>()
        val lifetime = ArrayList<LifetimeEntry>()
        val clock = Clock(zone)
        val totals = HashMap<SeriesKey, MutableList<Snap>>()
        val daily = HashMap<Pair<SeriesKey, String>, Pair<Long, Int?>>()
        val sessions = HashMap<Pair<SeriesKey, Long>, Pair<Long, Long>>()  // (key, start) -> (observedAt, end or NONE)
        val keys = HashMap<String, HashMap<String, HashMap<String, SeriesKey>>>()  // source -> id -> platform -> key, so each series has one key object

        for (o in observations) {
            val id = o.sourceGameId ?: continue
            val plat = o.platform ?: o.source
            val key = keys.getOrPut(o.source) { HashMap() }.getOrPut(id) { HashMap() }.getOrPut(plat) { SeriesKey(o.source, id, plat) }
            val at = Clock.parse(o.observedAt)
            if (at == NONE) continue
            when (o.kind) {
                Kind.TOTAL -> totals.getOrPut(key) { ArrayList() }.add(
                    Snap(at, o.observedAt, intOrNull(o.payload, "minutes")?.takeIf { it >= 0 }, Clock.parse(o.payload.opt("last_played") as? String), o.payload.opt("first_played") as? String, o.payload.opt("at_least") == true),
                )
                Kind.DAILY -> {
                    val date = (o.payload.opt("date") as? String)?.let { runCatching { LocalDate.parse(it).toString() }.getOrNull() } ?: continue
                    val k = key to date
                    val old = daily[k]
                    if (old == null || at >= old.first) daily[k] = at to intOrNull(o.payload, "minutes")?.takeIf { it >= 0 }
                }
                Kind.SESSION -> {
                    val start = Clock.parse(o.payload.opt("start") as? String)
                    if (start == NONE) continue
                    val end = Clock.parse(o.payload.opt("end") as? String)
                    val k = key to start
                    val old = sessions[k]
                    // The same session may arrive open, then closed: keep one with an end, else the latest.
                    val better = old == null || (end != NONE && old.second == NONE) || ((end != NONE) == (old.second != NONE) && at >= old.first)
                    if (better) sessions[k] = at to end
                }
                else -> {}
            }
        }

        val bySnap = Comparator<Snap> { a, b ->
            val c = a.at.compareTo(b.at)
            if (c != 0) c else {
                val m = (a.minutes ?: -1).compareTo(b.minutes ?: -1)
                if (m != 0) m else a.lastPlayed.compareTo(b.lastPlayed)
            }
        }
        for ((key, list) in totals) {
            list.sortWith(bySnap)
            if (Observation.isImportSource(key.source)) {
                val s = list.last()
                lifetime.add(LifetimeEntry(key, s.minutes, s.firstPlayed, s.observedIso, s.atLeast))
                continue
            }
            var prev: Snap? = null
            for (s in list) {
                val p = prev
                prev = s
                if (p == null) { lifetime.add(LifetimeEntry(key, s.minutes, s.firstPlayed, s.observedIso)); continue }
                if (s.minutes == null) {
                    if (s.lastPlayed != NONE && s.lastPlayed > p.lastPlayed) days.add(DayEntry(key, clock.date(s.lastPlayed), 0, false, Basis.DELTA))
                    continue
                }
                if (p.minutes == null) continue  // no baseline to measure from
                val d = s.minutes - p.minutes
                if (d < 0) { log("negative delta ignored: ${key.source}/${key.platform} ${key.sourceGameId} $d min"); continue }
                if (d == 0) continue
                val endDay = clock.day(if (s.lastPlayed != NONE) s.lastPlayed else s.at)
                val startDay = clock.day(maxOf(if (p.lastPlayed != NONE) p.lastPlayed else p.at, p.at))
                if (startDay >= endDay) { days.add(DayEntry(key, Clock.dayString(endDay), d, true, Basis.DELTA)); continue }
                val n = (endDay - startDay + 1).toInt()
                val base = d / n
                val rem = d % n
                for (i in 0 until n) {
                    val m = base + if (i >= n - rem) 1 else 0
                    if (m > 0) days.add(DayEntry(key, Clock.dayString(startDay + i), m, true, Basis.DELTA))
                }
            }
        }

        for ((k, v) in daily) days.add(DayEntry(k.first, k.second, v.second ?: 0, v.second != null, if (Observation.isImportSource(k.first.source)) Basis.IMPORT else Basis.DAILY))

        val seconds = HashMap<Pair<SeriesKey, String>, Long>()
        val closed = ArrayList<SessionEntry>()
        for ((k, v) in sessions) {
            val end = v.second
            if (end == NONE) continue  // still open: not counted yet, and not listed either (it is once its closed copy arrives)
            val start = k.second
            if (end < start) { log("session ends before it starts ignored: ${k.first.source}/${k.first.platform}"); continue }
            val dk = k.first to clock.date(start)
            seconds[dk] = (seconds[dk] ?: 0L) + (end - start)
            closed.add(SessionEntry(k.first, Instant.ofEpochSecond(start).toString(), Instant.ofEpochSecond(end).toString()))
        }
        for ((k, sec) in seconds) days.add(DayEntry(k.first, k.second, ((sec + 30) / 60).toInt(), true, Basis.SESSIONS))

        return TotalsResult(days, lifetime, closed)
    }

    fun date(i: Instant, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): String = Clock(zone).date(i.epochSecond)

    private fun intOrNull(o: JSONObject, k: String): Int? = (o.opt(k) as? Number)?.toInt()
}

/**
 * Epoch-second arithmetic for derive: a strict fast parser for the `YYYY-MM-DDTHH:MM:SS[.fff]Z` text the app stores (anything
 * else falls back to java.time, then to "absent"), and local-date lookup that asks the zone's rules only when a time leaves the
 * current offset segment. Not thread-safe: one per [Totals.compute] call.
 */
internal class Clock(private val zone: ZoneId) {
    private var segStart = 1L
    private var segEnd = 0L          // empty segment: the first lookup fills it
    private var offset = 0L

    /** The local calendar day (days since 1970-01-01) of an epoch second. */
    fun day(epochSecond: Long): Long {
        if (epochSecond < segStart || epochSecond >= segEnd) {
            val i = Instant.ofEpochSecond(epochSecond)
            val rules = zone.rules
            offset = rules.getOffset(i).totalSeconds.toLong()
            segStart = rules.previousTransition(i.plusSeconds(1))?.instant?.epochSecond ?: Long.MIN_VALUE
            segEnd = rules.nextTransition(i)?.instant?.epochSecond ?: Long.MAX_VALUE
        }
        return Math.floorDiv(epochSecond + offset, 86400L)
    }

    fun date(epochSecond: Long): String = dayString(day(epochSecond))

    companion object {
        private const val NONE = Long.MIN_VALUE

        /** Epoch seconds, or [NONE]. */
        fun parse(s: String?): Long {
            if (s == null) return NONE
            val n = s.length
            if (n >= 20 && s[n - 1] == 'Z' && s[4] == '-' && s[7] == '-' && s[10] == 'T' && s[13] == ':' && s[16] == ':' && (n == 20 || (n >= 22 && s[19] == '.'))) {
                val y = num(s, 0, 4); val mo = num(s, 5, 2); val d = num(s, 8, 2)
                val h = num(s, 11, 2); val mi = num(s, 14, 2); val se = num(s, 17, 2)
                if (y >= 0 && mo in 1..12 && d in 1..31 && h in 0..23 && mi in 0..59 && se in 0..59) {
                    var ok = true
                    for (i in 20 until n - 1) if (s[i] !in '0'..'9') { ok = false; break }
                    if (ok) return daysFromCivil(y, mo, d) * 86400L + h * 3600L + mi * 60L + se
                }
            }
            return try { Instant.parse(s).epochSecond } catch (e: DateTimeParseException) { NONE }
        }

        private fun num(s: String, at: Int, len: Int): Int {
            var v = 0
            for (i in at until at + len) { val c = s[i]; if (c !in '0'..'9') return -1; v = v * 10 + (c - '0') }
            return v
        }

        /** Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's algorithm). */
        fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = Math.floorDiv(y, 400L)
            val yoe = y - era * 400
            val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146097 + doe - 719468
        }

        /** `YYYY-MM-DD` for days since 1970-01-01. */
        fun dayString(days: Long): String {
            val z = days + 719468
            val era = Math.floorDiv(z, 146097L)
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val y = (yoe + era * 400 + if (m <= 2) 1 else 0).toInt()
            return String(charArrayOf(
                '0' + y / 1000 % 10, '0' + y / 100 % 10, '0' + y / 10 % 10, '0' + y % 10, '-', '0' + m / 10, '0' + m % 10, '-', '0' + d / 10, '0' + d % 10,
            ))
        }
    }
}
