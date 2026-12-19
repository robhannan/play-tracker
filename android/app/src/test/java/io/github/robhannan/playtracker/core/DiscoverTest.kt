package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.igdb.*
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class DiscoverTest {
    private val day = LocalDate.parse("2026-12-19")
    private val now = day.atStartOfDay(ZoneOffset.UTC).toInstant()
    private val liked = Taste(IgdbMeta.parse("""{"n":"Portal <2>","g":["Puzzle"],"sim":[[7,"Test"]],"dev":["A studio"]}""")!!, GamePrefs(rating = 5))
    private val games = """[
        {"id":7,"name":"Test <script>","platforms":[6],"genres":[{"name":"Puzzle"}],"cover":{"image_id":"co7"},"screenshots":[{"image_id":"sc7"}],"summary":"Test & play"},
        {"id":8,"name":"Next","platforms":[6],"first_release_date":${now.epochSecond + 86400},"cover":{"image_id":"../bad"}},
        {"id":9,"name":"Released","platforms":[6],"first_release_date":${now.epochSecond},"rating":85,"rating_count":35,"involved_companies":[{"developer":true,"company":{"name":"A studio"}}]},
        {"id":10,"name":"Console only","platforms":[167]}]"""
    private val chart = """[{"game_id":9},{"game_id":7},{"game_id":8}]"""
    private fun cache() = JSONObject().also { cache ->
        Discover.refresh(cache, day, setOf(6), listOf(liked)) { endpoint, query ->
            assertFalse(query.contains("Portal"))
            if (endpoint == "games") {
                assertTrue(query.contains("platforms = (6)"))
                games
            } else chart
        }
    }

    @Test fun refreshResumesWithoutReplacingSuccessfulBatchesAndTrimsHistory() {
        val cache = cache()
        assertEquals(day.toString(), cache.getString("day"))
        Discover.refresh(cache, day, setOf(6), listOf(liked)) { _, _ -> error("already fetched") }
        val tomorrow = day.plusDays(1)
        Discover.refresh(cache, tomorrow, setOf(6), listOf(liked)) { endpoint, _ -> if (endpoint == "games") null else chart }
        assertEquals(day.toString(), cache.getString("day"))
        assertEquals(3, Discover.games(cache, setOf(6)).size)
        Discover.refresh(cache, tomorrow, setOf(6), listOf(liked)) { endpoint, _ -> assertEquals("games", endpoint); games }
        assertEquals(tomorrow.toString(), cache.getString("day"))
        Discover.refresh(cache, day.plusDays(33), setOf(6), emptyList()) { _, _ -> null }
        assertTrue(Discover.ranks(cache, day).isEmpty())
    }

    @Test fun ratingsChangeRecommendationsOfflineAndPlatformsAreFiltered() {
        val cards = Discover.games(cache(), setOf(6))
        assertEquals(setOf(7L,8L,9L), cards.map { it.id }.toSet())
        assertEquals(7L, Discover.rank(cards, listOf(liked)).first().game.id)
        assertEquals(7L, Discover.rank(cards, listOf(liked.copy(prefs = GamePrefs(rating = 1)))).last().game.id)
        assertNull(cards.single { it.id == 8L }.cover)
        assertEquals(10L, Discover.games(cache(), setOf(167)).single().id)
        for (card in cards) assertEquals(card.choice, WantToPlay.parseBody(card.choice.payload().toString()))
    }

    @Test fun dismissedTitlesHaveAccessibleRestoreActionsAndAnAccurateCount() {
        val hidden = JSONObject().put("7", "Test <script>").put("8", "Next")
        val html = DiscoverView.render(JSONObject(), emptyList(), emptyList(), hidden, day, true)
        assertTrue(html.contains("Not interested <span>2</span>"))
        assertTrue(html.contains("""data-restore="7" aria-label="Restore Test &lt;script&gt;""""))
        assertTrue(html.contains("""data-restore="8" aria-label="Restore Next""""))
        assertFalse(html.contains("<script>"))
    }

    @Test fun viewEscapesMetadataShowsRealRankChangesAndUsesTheExistingSaveAction() {
        val cache = cache()
        val cards = Discover.games(cache, setOf(6))
        fun render() = DiscoverView.render(cache, cards, listOf(liked), JSONObject(), day, true)
        val firstDay = render()
        assertTrue(firstDay.contains("Popular now"))
        assertTrue(firstDay.contains("""data-period="0""""))
        assertFalse(firstDay.contains("chart-period"))
        assertFalse(firstDay.contains("Rising ·"))
        cache.getJSONObject("history").put(day.minusDays(7).toString(), org.json.JSONArray("[7,8,9]"))
        val html = render()
        assertTrue(html.contains("""id="chart-period""""))
        assertTrue(html.contains("Popular now</option>"))
        for (page in listOf(firstDay, html)) {
            val heading = page.substringAfter("<h3>Trending games").substringBefore("""<div class="discover-chart"""")
            assertTrue(heading.contains("""<small class="muted">Excludes games you’ve played or marked “Not interested”."""))
        }
        for (part in listOf("↑ 2", "Rising · 7 days", "Test &lt;script&gt;", "Portal &lt;2&gt;", "New releases", "Coming soon",
            "Hidden gems", "From developers you love", "sc7.jpg", "data-act=\"want\"", "data-dismiss=\"7\"")) assertTrue(part, html.contains(part))
        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("../bad"))
        val report = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), "test")
        val dock = report.substringAfter("""<nav class="dock" """).substringBefore("</nav>")
        assertTrue(dock.indexOf("#overview") < dock.indexOf("#discover") && dock.indexOf("#discover") < dock.indexOf("#games"))
        assertTrue(report.contains("/v1/discover"))
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            val dir = java.io.File(path).parentFile
            dir.resolve("discover-report.html").writeText(report)
            dir.resolve("discover-response.json").writeText(JSONObject().put("html", html).toString())
        }
    }
}
