package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class LibrarySpotlightTest {
    private val today = LocalDate.of(2026, 12, 21)
    private val games = (1..4).map { ReportGame(it, "Game $it", listOf(ReportKey("steam", "$it", "exact"))) }
    private fun report(
        titles: List<ReportGame> = games, totals: List<ReportTotal> = emptyList(), prefs: Map<Int, GamePrefs> = emptyMap(),
        ach: Map<Int, List<AchRow>> = emptyMap(), history: Map<LocalDate, List<HeatPlay>> = emptyMap(),
        older: Map<Int, LocalDate> = emptyMap(), played: Map<KeyRef, GamePrefs> = emptyMap(),
    ) = ReportData(Instant.parse("2026-12-21T12:00:00Z"), titles, emptyList(), emptyList(), totals, emptyList(), emptyList(), gamePrefs = prefs,
        ach = ach, dayGames = history, olderPlayDates = older, playedPrefs = played)

    private fun total(id: Int, minutes: Int?, platform: String = "steam") = ReportTotal(id, platform, minutes, 0, null, null, null)
    private fun pick(data: ReportData, date: LocalDate = today, home: Int? = null) =
        LibrarySpotlight.slides(data, date, home, emptyList()).firstOrNull()

    @Test fun rotatesByLocalDayAcrossEligibleCategories() {
        val history = (0L..3L).associate { today.plusDays(it).minusYears(1) to listOf(HeatPlay(3, 20, true)) }
        val data = report(totals = listOf(total(1, 60), total(1, 45, "ps5"), total(2, 90)),
            prefs = mapOf(2 to GamePrefs(rating = 4)), history = history,
            ach = mapOf(4 to listOf(AchRow("psn", "4", 9, 10))))
        val picks = (0L..3L).map { pick(data, today.plusDays(it))!! }
        assertEquals(listOf("Most played", "Personal favourite", "On this day", "Nearly there"), picks.map { it.title })
        assertEquals(listOf(1, 2, 3, 4), picks.map { it.game!!.id })
        assertEquals("1 h 45 m played in total", picks[0].caption)
        assertEquals("You played on 23 Dec 2025", picks[2].caption)
        assertEquals("1 trophy left on PlayStation", picks[3].caption)
        assertEquals(picks[0], pick(data))
        val slides = LibrarySpotlight.slides(data, today, 1, emptyList())
        assertNotEquals(1, slides.first().game!!.id)
        assertEquals(picks.map { it.title }.toSet(), slides.map { it.title }.toSet())
        val html = Html.render(data, "c")
        assertTrue(html.contains("""class="spotlight-dots" hidden"""))
        assertEquals(1, Regex("""class="library-spotlight">""").findAll(html).count())
        assertEquals(3, Regex("""class="library-spotlight" hidden>""").findAll(html).count())
        assertFalse(Html.render(report(totals = listOf(total(1, 60))), "c").contains("""id="spotlights""""))
    }

    @Test fun stableOrderAndFallbackWhenHomeHasTheOnlyPick() {
        val prefs = mapOf(1 to GamePrefs(favourite = true), 2 to GamePrefs(rating = 5), 3 to GamePrefs(rating = 3))
        val first = pick(report(prefs = prefs))
        assertEquals(first, pick(report(titles = games.reversed(), prefs = prefs)))
        assertNotEquals(first, pick(report(prefs = prefs), today.plusDays(1)))
        assertEquals(1, pick(report(totals = listOf(total(1, 100), total(2, 80))), home = 1)!!.game!!.id)
        assertNull(pick(report(totals = listOf(total(1, null), total(2, 0)), prefs = mapOf(1 to GamePrefs(rating = 3)))))
    }

    @Test fun matchingDatesOnlyAndNoCompletedLists() {
        val leap = LocalDate.of(2024, 2, 29)
        val history = listOf(leap, leap.minusYears(1), leap.plusDays(1)).associateWith { listOf(HeatPlay(1, 0, false)) }
        assertNull(pick(report(history = history), leap))
        assertEquals("You played on 29 Feb 2020", pick(report(history = history, older = mapOf(2 to leap.minusYears(4))), leap)!!.caption)
        val close = AchRow("steam", "x", 98, 100)
        val ach = mapOf(1 to listOf(close, AchRow("psn", "y", 10, 10)), 2 to listOf(close),
            3 to listOf(close.copy(earned = 89)), 4 to listOf(close.copy(total = null)))
        assertNull(pick(report(titles = games.map { it.copy(manualPerfect = it.id == 2) }, ach = ach)))
    }

    @Test fun historicallyPlayedFavouriteLinksToItsOwnPage() {
        val game = PlayedChoice(123, "Past game", true)
        val data = report(played = mapOf(game.pageKey to GamePrefs(favourite = true)))
        assertNull(pick(data))
        val result = LibrarySpotlight.slides(data, today, null, listOf(game)).single()
        assertEquals("Personal favourite", result.title)
        assertEquals(GameKey.href(game.pageKey), result.href)
    }
}
