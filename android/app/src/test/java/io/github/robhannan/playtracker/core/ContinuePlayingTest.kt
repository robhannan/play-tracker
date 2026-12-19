package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class ContinuePlayingTest {
    private val now = Instant.parse("2026-12-18T18:00:00Z")
    private val games = (1..10).map { ReportGame(it, "Game $it", listOf(ReportKey("steam", "$it", "exact")), manualPerfect = it == 4) }
    private val key = games.first().keys.first().ref

    private fun report(dropped: Set<KeyRef> = emptySet()) = ReportData(
        now, games, listOf(ReportDay(3, "steam", "2026-12-16", 30, true)),
        listOf(ReportSession(1, "steam", "2026-12-18T09:00:00Z", "2026-12-18T10:00:00Z", "exact"),
            ReportSession(2, "steam", "2026-12-18T11:00:00Z", null, "exact")),
        games.map { ReportTotal(it.id, "steam", if (it.id == 7) 0 else 10, 0, null, null, null) },
        emptyList(), emptyList(), ach = mapOf(5 to listOf(AchRow("steam", "5", 3, 3))),
        story = mapOf(6 to StoryBrief(StoryState.FINISHED, null), 8 to StoryBrief(StoryState.NOT_FINISHED, null)),
        reportedLast = mapOf(8 to LocalDate.parse("2026-12-17")), droppedKeys = dropped,
        art = mapOf(1 to GameArt(landscape = ArtRef("grid.jpg", 920, 430), backdrop = ArtRef("hero.jpg", 1920, 620),
            platformBackdrop = ArtRef("platform.jpg", 460, 215))),
        gamePrefs = mapOf(2 to io.github.robhannan.playtracker.core.prefs.GamePrefs(rating = 4, favourite = true)),
        wantedGames = listOf(WantToPlay("Game 1"), WantToPlay("Unplayed")),
    )

    @Test fun ranksByPlayAndExcludesCompletedAndZeroTimeGames() {
        val ranked = ContinuePlaying.ranked(report(), ZoneOffset.UTC)
        assertEquals(listOf(2, 1, 8, 3, 10, 9), ranked.map { it.game.id })
        assertNull(ranked.last().last)
    }

    @Test fun summaryShowsStatsBeforeBothShelvesAndCountsDistinctRecentDays() {
        val html = Html.render(report(), "csrf")
        val recent = html.indexOf("""<section id="continue">""")
        val start = html.indexOf("""<section id="want">""")
        val stats = html.indexOf("""<div class="hero">""")
        val breakdown = html.indexOf("""<details class="breakdown">""")
        assertTrue(stats >= 0 && stats < recent && recent < breakdown && breakdown < start)
        assertTrue(html.substring(recent, start).contains("""</section><details class="breakdown">"""))
        assertTrue(html.contains("""class="play-strip landscape" """))
        val firstCard = html.substringAfter("data-plays=\"[[").substringBefore("]")
        val shelf = html.substring(recent, start)
        assertTrue(shelf.indexOf("grid.jpg") >= 0 && shelf.indexOf("grid.jpg") < shelf.indexOf("hero.jpg"))
        assertTrue(shelf.indexOf("hero.jpg") < shelf.indexOf("platform.jpg"))
        assertTrue(firstCard.endsWith(",null,true,4"))
        assertTrue(html.contains("/v1/want/search") && html.contains("/v1/continue"))
        assertTrue(html.contains("""class="play-strip posters" """))
        assertTrue(html.contains("""aria-controls="want-search">+ Add"""))
        assertTrue(html.contains("Played 1 of 7 days"))
        assertTrue(html.contains("""<details class="play-actions">"""))
    }

    @Test fun shelvesAndSearchReuseTheDelayedReloadAnimation() {
        val html = Html.render(report(), "csrf")
        val dialog = html.substringAfter("""<dialog id="reload" """).substringBefore("</dialog>")
        assertTrue(dialog.contains("""id="playd-loading" """))
        assertTrue(dialog.contains("prefers-reduced-motion: no-preference"))
        assertTrue(html.substringAfter("""data-plays="""").substringBefore("</div>").contains("href=\"#playd-loading\""))
        assertTrue(html.substringAfter("""id="want-loading" """).substringBefore("</div>").contains("href=\"#playd-loading\""))
        assertTrue(html.contains("#reload[open],.widget-loader{animation:playd-wait 200ms"))
    }

    @Test fun dropAndRestoreSurviveBackupAndDoNotChangeHistoryOrStartPlaying() {
        val drop = ContinueChoice.parseBody("""{"game":"/game/steam%7C1","drop":true}""")
        val rows = listOf(drop.observation(now), drop.copy(drop = false).observation(now.plusSeconds(1)))
        val restored = Observation.parseRestore(Observation.toJsonArray(rows).toString())
        assertEquals(setOf(key), ContinueChoice.dropped(restored.take(1)))
        assertTrue(ContinueChoice.dropped(restored.reversed()).isEmpty())
        assertEquals(Derive.run(emptyList()), Derive.run(rows))
        val html = Html.render(report(setOf(key)), "csrf")
        assertTrue(html.contains("""Continue Playing <span class="sub">5"""))
        assertFalse(html.contains("continue-dropped"))
        assertFalse(html.contains("Dropped ("))
        assertFalse(ContinuePlaying.ranked(report(setOf(key)), ZoneOffset.UTC).any { it.game.id == 1 })
        assertTrue(html.contains("""Start Playing <span class="sub">2"""))
        assertTrue(html.contains("Drop from Start Playing"))
        assertTrue(html.contains("""Games <span class="sub">10"""))
        assertTrue(Html.render(report(), "csrf").contains("Continue Playing <span class=\"sub\">6"))
    }
}
