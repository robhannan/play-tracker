// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import java.time.ZoneId

/**
 * What the SHIELD's own screen shows, worked out from the same data as the report so the two agree: the header's "Updated …" state, the
 * overview tiles (this week against last week, the week's top game, games and days played), a bar per day of this week, and one line per
 * source with the report's wording ("ok", "needs attention", "not run yet", the fix for a known error). Plain text only; the activity draws it.
 */
class TvStatus(
    /** "Updated 5 minutes ago", or "No data collected yet". */
    val updated: String,
    val state: State,
    val weekMinutes: Int,
    /** This week minus last week, in minutes (the report's trend arrow). */
    val deltaMinutes: Int,
    /** Under the week's figure: "vs last week", "Same as last week", or the game count when neither week has time. */
    val comparison: String,
    /** The week's game with the most minutes; when no game has known minutes, the one played most recently. Null: nothing played. */
    val topGame: String?,
    val topMinutes: Int,
    /** The top game's time as the report's Overview words it: "1 h 5 m", "1 h 5 m + ?" or "Time unknown". */
    val topTime: String,
    val games: Int,
    val daysPlayed: Int,
    /** Monday to Sunday: minutes per day this week, and today's index (0 = Monday). */
    val perDay: List<Int>,
    val todayIndex: Int,
    val sources: List<Source>,
) {
    enum class State { READY, WAITING, WARNING }

    class Source(val label: String, val pill: String, val ok: Boolean?, val detail: String, val error: String?, val fix: String?)

    val attention: Int get() = sources.count { it.ok == false }

    companion object {
        fun from(data: ReportData, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): TvStatus {
            val today = Weeks.today(data.now, zone)
            val monday = Weeks.monday(today)
            val thisWeek = Weeks.dates(monday).toSet()
            val lastWeek = Weeks.dates(monday.minusDays(7)).toSet()
            val inWeek = data.days.filter { it.date in thisWeek }
            val total = inWeek.sumOf { it.minutes }
            val lastTotal = data.days.filter { it.date in lastWeek }.sumOf { it.minutes }
            val games = inWeek.map { it.gameId }.toSet().size
            val byGame = inWeek.groupBy { it.gameId }
            val topId = byGame.mapValues { e -> e.value.sumOf { it.minutes } }.filterValues { it > 0 }.maxByOrNull { it.value }?.key
                ?: inWeek.maxByOrNull { it.date }?.gameId
            val topRows = topId?.let { byGame[it] }.orEmpty()
            val topMinutes = topRows.sumOf { it.minutes }
            val perDay = Weeks.dates(monday).map { d -> inWeek.filter { it.date == d }.sumOf { it.minutes } }
            val comparison = when {
                total == 0 && lastTotal == 0 -> if (games == 1) "1 game" else "$games games"
                total == lastTotal -> "Same as last week"
                else -> "vs last week"
            }

            val updatedAt = data.sources.mapNotNull { it.lastOk?.let(Html::parseInstant) }.maxOrNull()
            // Failing sources first (stable, so each group keeps its order), so a failing card sits just under the banner.
            val sources = data.sources.map { source(it, zone) }.sortedBy { it.ok != false }
            val state = when {
                sources.any { it.ok == false } -> State.WARNING
                updatedAt == null -> State.WAITING
                else -> State.READY
            }
            return TvStatus(
                updated = if (updatedAt == null) "No data collected yet" else "Updated " + Fmt.ago(updatedAt, data.now),
                state = state,
                weekMinutes = total,
                deltaMinutes = total - lastTotal,
                comparison = comparison,
                topGame = topId?.let { id -> data.games.firstOrNull { it.id == id }?.name ?: "?" },
                topMinutes = topMinutes,
                topTime = when {
                    topRows.none { it.known } -> "Time unknown"
                    topRows.any { !it.known } -> Fmt.minutes(topMinutes) + " + ?"
                    else -> Fmt.minutes(topMinutes)
                },
                games = games,
                // From the same rows as [games], so the tile's "N games on M days" never counts a game on no day.
                daysPlayed = inWeek.map { it.date }.toSet().size,
                perDay = perDay,
                todayIndex = today.dayOfWeek.value - 1,
                sources = sources,
            )
        }

        /** The report's source card as text (Html.sourceCards): sent-to sources say "Last send", the others "Last good run". */
        private fun source(s: ReportSource, zone: ZoneId): Source {
            val bad = s.lastRunOk == false
            val ok = s.lastOk?.let(Html::parseInstant)
            val verb = if (s.name == "android" || s.name == "gpg") "Last send" else "Last good run"
            val detail = verb + ": " + (if (ok != null) Fmt.dateTime(ok, zone) else "never") +
                (if (s.lastRunOk == true && s.lastCount != null) " (${s.lastCount} new)" else "")
            val error = if (!bad) null else {
                val at = s.lastRunAt?.let(Html::parseInstant)
                (if (at != null) "Failed " + Fmt.dateTime(at, zone) + ": " else "Failed: ") + (s.error ?: "unknown error")
            }
            return Source(
                label = Fmt.source(s.name),
                pill = if (bad) "needs attention" else if (s.lastRunOk == true) "ok" else "not run yet",
                ok = s.lastRunOk,
                detail = detail,
                error = error,
                fix = if (bad) Fixes.forError(s.name, s.error) else null,
            )
        }

        private val DOW = listOf("M", "T", "W", "T", "F", "S", "S")

        /** One-letter day labels for the week bars, Monday first. */
        fun dayLetter(i: Int): String = DOW[i]

        /** The trend under the week's figure: "↗ 1 h 5 m" or "↘ 20 m", empty when there is no change. */
        fun trend(delta: Int): String = when {
            delta > 0 -> "↗ " + Fmt.minutes(delta)
            delta < 0 -> "↘ " + Fmt.minutes(-delta)
            else -> ""
        }
    }
}
