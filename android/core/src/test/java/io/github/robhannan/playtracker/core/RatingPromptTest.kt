package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class RatingPromptTest {
    private val now = Instant.parse("2026-12-20T15:00:00Z")
    private fun total(id: Int, minutes: Int, day: String? = "2026-12-20") =
        ReportTotal(id, "steam", minutes, 0, null, day, null)
    private fun report(
        totals: List<ReportTotal> = emptyList(), prefs: Map<Int, GamePrefs> = emptyMap(),
        stories: Map<Int, StoryBrief> = emptyMap(), manual: Map<KeyRef, String> = emptyMap(),
        sessions: List<ReportSession> = emptyList(),
    ) = ReportData(now, (1..4).map { ReportGame(it, "Game & $it", listOf(ReportKey("steam", "$it", "exact"))) },
        emptyList(), sessions, totals, emptyList(), emptyList(), story = stories, gamePrefs = prefs, recentManualFinishes = manual)

    private fun prompts(data: ReportData) = RatingPrompt.candidates(data, ContinuePlaying.recent(data, ZoneOffset.UTC),
        emptyList(), ZoneOffset.UTC, data.totals.groupBy { it.gameId })

    @Test fun thresholdsUseCombinedMinutesAndRequireKnownPlayOrder() {
        assertTrue(prompts(report(listOf(total(1, 600), total(2, 6100, null)))).isEmpty())
        val extra = ReportTotal(1, "ps5", null, 1, null, null, null)
        assertEquals(listOf("10h"), prompts(report(listOf(total(1, 600), extra))).map { it.milestone })
        assertEquals(listOf("100h", "10h"), prompts(report(listOf(total(1, 5999), extra))).map { it.milestone })
    }

    @Test fun mostRecentEligibleGamePerMilestoneUsesSessionTimes() {
        val data = report(listOf(total(1, 6001), total(2, 601), total(3, 8000), total(4, 6100)),
            mapOf(3 to GamePrefs(rating = 2), 4 to GamePrefs(favourite = true)),
            sessions = listOf(ReportSession(2, "steam", "2026-12-20T12:00:00Z", null, "exact"),
                ReportSession(1, "steam", "2026-12-20T10:00:00Z", null, "exact")))
        assertEquals(listOf("1", "2"), prompts(data).map { it.key.sourceGameId })
        assertTrue(prompts(report(listOf(total(1, 6100)), mapOf(1 to GamePrefs(rating = 4)))).isEmpty())
        assertEquals(listOf("10h"), prompts(report(listOf(total(1, 6100)), mapOf(1 to GamePrefs(favourite = true)))).map { it.milestone })
    }

    @Test fun completionComesFirstAndPreservesExistingRating() {
        val data = report(listOf(total(1, 6000), total(2, 601)), mapOf(3 to GamePrefs(rating = 4)),
            mapOf(3 to StoryBrief(StoryState.FINISHED, "2026-12-19")))
        assertEquals(listOf("completed-2026-12-19", "100h", "10h"), prompts(data).map { it.milestone })
        val html = Html.render(data, "csrf")
        assertTrue(html.substringBefore("</main>").contains("""<aside class="rating-prompt" """))
        val toast = html.substringAfter("""<aside class="rating-prompt" """).substringBefore("</aside>")
        assertTrue(toast.contains("Game &amp; 3") && toast.contains("Still 4 stars?"))
        assertEquals(4, Regex("""aria-pressed="true"""").findAll(toast).count())
        assertTrue(toast.contains("Rate 5 out of 5"))
        assertEquals(5, Regex("""data-pref="rating"""").findAll(toast).count())
        assertTrue(html.contains("""data-pref="favourite" value="1" aria-pressed="false"><span>"""))
        assertTrue(scriptHas(html, "function preferenceControls(buttons)") && scriptHas(html, "display(pref, value, before)"))
        assertTrue(scriptHas(html, "display(pref, before)"))
    }

    @Test fun undatedManualFinishNeedsRecentDecisionAndCurrentCompletion() {
        val story = StoryBrief(StoryState.FINISHED, null, manual = true)
        val decisions = mapOf(KeyRef("steam", "1") to now.toString())
        assertEquals(1, prompts(report(stories = mapOf(1 to story), manual = decisions)).size)
        assertTrue(prompts(report(stories = mapOf(1 to story))).isEmpty())
        assertTrue(prompts(report(stories = mapOf(1 to story.copy(state = StoryState.NOT_FINISHED)), manual = decisions)).isEmpty())
        assertTrue(prompts(report(stories = mapOf(1 to story.copy(finishedAt = "2026-12-18")), manual = decisions)).isEmpty())
    }
}
