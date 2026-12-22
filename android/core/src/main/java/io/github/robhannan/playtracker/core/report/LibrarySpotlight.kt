// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.prefs.GamePrefs
import java.time.LocalDate

/** One local calendar day selects a category and one entry within it, independent of query order. */
internal object LibrarySpotlight {
    data class Pick(val title: String, val caption: String, val name: String, val href: String?, val art: GameArt?, val game: ReportGame?)

    fun slides(
        data: ReportData, today: LocalDate, homeId: Int?, historical: List<PlayedChoice>,
        totals: Map<Int, List<ReportTotal>> = data.totals.groupBy { it.gameId },
    ): List<Pick> {
        val leaders = mutableListOf<Pick>()
        val favourites = mutableListOf<Pick>()
        val anniversaries = mutableListOf<Pick>()
        val close = mutableListOf<Pick>()
        var longest = 0L
        fun matches(day: LocalDate) = day.year < today.year && day.month == today.month && day.dayOfMonth == today.dayOfMonth
        val dates = data.olderPlayDates.filterValues(::matches).toMutableMap()
        for ((day, plays) in data.dayGames.orEmpty()) {
            if (matches(day)) for (play in plays) dates.merge(play.gameId, day, ::maxOf)
        }
        for (game in data.games) {
            val id = game.id
            fun entry(title: String, caption: String) = Pick(title, caption, game.name, GameKey.href(game), data.art[id], game)
            val times = totals[id].orEmpty()
            val minutes = times.sumOf { (it.lifetimeMinutes ?: 0).toLong() + it.trackedMinutes }
            if (minutes > 0 && minutes >= longest) {
                if (minutes > longest) leaders.clear()
                longest = minutes
                val time = Fmt.total(times) + if (Fmt.someUnknown(times)) " + ?" else ""
                leaders.add(entry("Most played", "$time played in total"))
            }
            favourite(data.gamePrefs[id])?.let { favourites.add(entry("Personal favourite", it)) }
            dates[id]?.let { anniversaries.add(entry("On this day", "You played on ${Fmt.dateLabel(it)}")) }
            if (game.manualPerfect) continue
            val lists = AchView.distinctLists(data.ach[id] ?: continue)
            if (lists.any { it.completed }) continue
            val row = lists.filter { it.total != null && it.earned < it.total && it.percent >= 90 }
                .maxByOrNull { it.percent } ?: continue
            val remaining = requireNotNull(row.total) - row.earned
            val unit = if (row.source == "psn") (if (remaining == 1) "trophy" else "trophies")
                else (if (remaining == 1) "achievement" else "achievements")
            close.add(entry("Nearly there", "$remaining $unit left on ${Fmt.achSource(row.source)}"))
        }
        for (game in historical) {
            val caption = favourite(data.playedPrefs[game.pageKey]) ?: continue
            val art = PlayedChoice.art(game.coverId, data.playedArt[game.pageKey])
            favourites.add(Pick("Personal favourite", caption, game.title, GameKey.href(game.pageKey), art, null))
        }
        val groups = listOf(leaders, favourites, anniversaries, close).filter { it.isNotEmpty() }
        if (groups.isEmpty()) return emptyList()
        // Prefer alternatives to Home for the daily opener, but keep every category reachable by swiping.
        val preferred = groups.map { group -> group.filter { it.game == null || it.game.id != homeId } }
        val eligible = preferred.indices.filter { preferred[it].isNotEmpty() }.ifEmpty { groups.indices.toList() }
        val day = today.toEpochDay()
        val first = eligible[Math.floorMod(day, eligible.size.toLong()).toInt()]
        val cycle = Math.floorDiv(day, eligible.size.toLong())
        return List(groups.size) { offset ->
            val index = (first + offset) % groups.size
            val sorted = preferred[index].ifEmpty { groups[index] }.sortedWith(compareBy({ it.href }, { it.name }))
            sorted[Math.floorMod(cycle, sorted.size.toLong()).toInt()]
        }
    }

    private fun favourite(prefs: GamePrefs?): String? = when {
        prefs == null -> null
        prefs.rating >= 4 -> "You rated it ${prefs.rating} out of 5"
        prefs.favourite -> "You marked this as a favourite"
        else -> null
    }
}
