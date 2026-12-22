package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.StoryBrief
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.SgdbAttention
import io.github.robhannan.playtracker.core.report.SgdbInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The Games list's sort and filter: what the server renders for the script (the logic itself runs in the browser; see PLAN.md, "Report: sort and filter"). */
class GameFilterTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private fun g(id: Int, name: String) = ReportGame(id, name, listOf(ReportKey("steam", "$id", "exact")))
    private fun t(id: Int, p: String, life: Int?, tracked: Int, last: String?, first: String? = null, since: String? = null, days: Int = 0) =
        ReportTotal(id, p, life, tracked, first, last, since, false, days)
    private fun render(games: List<ReportGame>, totals: List<ReportTotal>, ach: Map<Int, List<AchRow>> = emptyMap(), art: Map<Int, GameArt> = emptyMap()) =
        Html.render(ReportData(now, games, emptyList(), emptyList(), totals, emptyList(), emptyList(), art = art, ach = ach), "c")
    private fun card(html: String, name: String): String {
        val i = html.indexOf("<article class=\"gc")
        val all = Regex("<article class=\"gc[^>]*>").findAll(html).map { it.value }.toList()
        assertTrue(i >= 0)
        return all.first { it.contains("data-n=\"$name\"") }
    }

    @Test fun gamesKeepsItsLocalFilterAndDockSearchAlwaysTargetsIgdb() {
        val html = render(listOf(g(1, "A")), listOf(t(1, "steam", 60, 0, null)))
        fun dock(page: String) = page.substringAfter("""<nav class="dock" """).substringBefore("</nav>")
        assertFalse(dock(html).contains("""href="#activity" """))
        assertTrue(html.contains("""<section id="activity">"""))
        assertTrue(dock(html).contains("""href="#games" aria-label="Library" """))
        assertTrue(html.contains("""<section id="games"><h2>Library</h2>"""))
        // Add played games: a + after the layout toggle, and an offer in "No games match".
        assertTrue(html.contains("""</div><button type="button" id="bulk-open" class="bulk-entry" """))
        assertTrue(html.contains("""<button type="button" id="bulk-find" aria-haspopup="dialog" hidden></button></p>"""))
        assertTrue(html.contains("""id="q" type="search" """))
        val search = """id="search-toggle" aria-label="Search IGDB" """
        assertTrue(dock(html).contains(search))
        assertTrue(scriptHas(html, """a.length ? "#games?" + a.join("&") : "#games" """))
        val empty = dock(render(emptyList(), emptyList()))
        assertTrue(empty.contains("""href="#games" """))
        assertTrue(empty.contains(search))
    }

    @Test fun layoutsShareOneLibraryAndSortDirectionIsAlwaysAvailable() {
        val games = (1..5).map { g(it, "Game $it") }
        val html = render(games, games.map { t(it.id, "ps5", 600, 120, "2026-12-14") })
        val quick = html.substringAfter("id=\"gfx\"").substringBefore("id=\"gfd\"")
        assertTrue(quick.contains("id=\"gs\"") && quick.contains("id=\"gd\""))
        assertTrue(html.contains("""data-layout="list" """) && html.contains("""data-layout="grid" """))
        assertEquals(games.size, Regex("""<article class="gc" """).findAll(html).count())
        assertTrue(scriptHas(html, """layout(o.view !== "list")""") && scriptHas(html, """a.push("view=list")"""))
        assertFalse(html.contains("showall"))
        assertTrue(html.contains("<span>5 games</span><span>60 hours</span>"))
    }

    @Test fun librarySummaryUsesAllGamesAndSpotlightsThePlaytimeLeader() {
        val data = ReportData(now, listOf(g(1, "Earlier"), g(2, "Recent & new")), emptyList(), emptyList(),
            listOf(t(1, "steam", 60, 30, "2026-12-12"), t(2, "ps5", null, 0, "2026-12-15")), emptyList(), emptyList(),
            story = mapOf(1 to StoryBrief(StoryState.FINISHED, null)), ach = mapOf(2 to listOf(AchRow("psn", "2", 3, 4))))
        val library = Html.render(data, "c").substringAfter("<section id=\"games\">").substringBefore("id=\"gfx\"")
        assertTrue(library.contains("<span>2 games</span><span>1+ hour</span>"))
        assertTrue(library.contains("50% completed") && library.contains("Earlier"))
        assertTrue(library.contains("Most played") && library.contains("1 h 30 m played in total") && !library.contains("Recent &amp; new"))
        val undated = render(listOf(g(1, "No date")), listOf(t(1, "steam", null, 0, null)))
        assertFalse(undated.contains("class=\"library-spotlight\""))
        assertTrue(undated.contains("<span>Time unknown</span>"))
    }

    @Test fun quickFiltersUseExplicitFavouritesIncludingHistoricalGames() {
        val historical = PlayedChoice(123, "Historical", true)
        val games = listOf(g(1, "Favourite"), g(2, "Rated"), g(3, "Perfect").copy(manualPerfect = true))
        val data = ReportData(now, games, emptyList(), emptyList(), games.map { t(it.id, "ps5", 60, 0, null) },
            emptyList(), emptyList(), gamePrefs = mapOf(1 to GamePrefs(favourite = true), 2 to GamePrefs(rating = 5)),
            story = mapOf(1 to StoryBrief(StoryState.FINISHED, null)), playedGames = listOf(historical),
            playedPrefs = mapOf(historical.pageKey to GamePrefs(favourite = true)),
            ach = mapOf(1 to listOf(AchRow("psn", "1", 5, 10)), 2 to listOf(AchRow("psn", "2", 10, 10)),
                3 to listOf(AchRow("psn", "3", 2, 10))))
        val html = Html.render(data, "c")
        for (name in listOf("favourite", "historical")) assertTrue(card(html, name).contains(" data-fav"))
        assertFalse(card(html, "rated").contains(" data-fav"))
        for (key in listOf("fav", "finished", "prog", "done")) assertTrue(html.contains("""data-shortcut="$key" """))
        assertTrue(scriptHas(html, """a.push("fav=1")""") && scriptHas(html, """o.fav === "1""""))
    }

    @Test fun gamesAddedByHandCanBeMergedIntoATrackedGame() {
        val historical = PlayedChoice(427, "Final Fantasy VII", true, platforms = setOf(7))
        val data = ReportData(now, listOf(g(1, "Final Fantasy VII (2013)")), emptyList(), emptyList(), listOf(t(1, "steam", 60, 0, null)), emptyList(), emptyList(),
            playedGames = listOf(historical))
        val merge = Html.render(data, "c").substringAfter("""<select id="ma"""").substringBefore("</select>")
        assertTrue(merge.contains("Final Fantasy VII (added by hand)</option>"))
        assertTrue(merge.contains(" data-played>"))
        assertTrue(merge.contains("Final Fantasy VII (2013)</option>"))
    }

    @Test fun historicalGamesCarryTheirIgdbReleaseDateAndGenres() {
        val historical = PlayedChoice(123, "Historical", true)
        val games = listOf(g(1, "Tracked"))
        val data = ReportData(now, games, emptyList(), emptyList(), listOf(t(1, "ps5", 60, 0, null)), emptyList(), emptyList(),
            playedGames = listOf(historical), playedIgdb = mapOf(123L to IgdbBrief(listOf("Role-playing (RPG)"), "2022-01-28")))
        val html = Html.render(data, "c")
        val c = card(html, "historical")
        assertTrue(c.contains(" data-r=\"2022-01-28\"") && c.contains(" data-g=\"role-playing-rpg\""))
        assertTrue("the release sort is offered even when only a historical game has a date", html.contains("Release date"))
        assertTrue("no SteamGridDB link: marked for the Metadata error filter", c.contains(" data-o=\"s\""))
        val linked = Html.render(ReportData(now, games, emptyList(), emptyList(), listOf(t(1, "ps5", 60, 0, null)), emptyList(), emptyList(),
            playedGames = listOf(historical), pageSgdbLinked = setOf(historical.artworkEntry.pageKey)), "c")
        assertFalse(card(linked, "historical").contains(" data-o="))
    }

    @Test fun cardsCarryShortDataAttributes() {
        val games = listOf(g(1, "Both"), g(2, "Bare"), g(3, "<b>\"Evil\" & co"))
        val totals = listOf(
            t(1, "ps5", 600, 120, "2026-12-14", "2026-01-02T10:00:00Z", "2026-11-20", 3), t(1, "steam", 60, 0, null),
            t(2, "switch", null, 0, null),
            t(3, "pc", 10, 5, "2026-12-01", null, "2026-12-01", 1),
        )
        val ach = mapOf(
            1 to listOf(AchRow("steam", "1", 10, 10), AchRow("psn", "x", 5, 10)),
            3 to listOf(AchRow("steam", "3", 10, 10)),
        )
        val html = render(games, totals, ach)
        assertTrue(html.contains("data-filter=\"c=done\""))
        assertTrue(html.contains("2 at 100%"))
        val both = card(html, "both")
        assertTrue(both, both.contains("data-p=\"ps5 steam\"") && both.contains("data-t=\"780\"") && both.contains("data-k=\"120\""))
        assertTrue(both, both.contains("data-l=\"2026-12-14\"") && both.contains("data-f=\"2026-01-02\"") && both.contains("data-d=\"3\""))
        assertTrue("any-list filter includes one of two completed lists", both.contains("data-a=\"100\" data-c=\"1\""))
        val bare = card(html, "bare")
        assertEquals("a game with nothing to say has just its platform, the unknown-time mark (null minutes, none tracked) and its missing links", " data-p=\"switch\" data-u=\"1\" data-o=\"s i\"", bare.substringAfter("data-n=\"bare\"").removeSuffix(">"))
        val evil = card(html, "&lt;b&gt;&quot;evil&quot; &amp; co")
        assertFalse(both.contains("data-z="))
        assertTrue(evil.contains("data-z=\"1\""))
        assertTrue(evil, evil.contains("data-c=\"1\"") && evil.contains("data-a=\"100\""))
        assertFalse(html.contains("data-n=\"<b>"))
    }

    @Test fun attributeOverheadPerCardIsSmall() {
        val games = (1..360).map { g(it, "Game $it") }
        val totals = games.map { t(it.id, "ps5", 600, 120, "2026-12-14", "2026-01-02", "2026-11-20", 5) }
        val html = render(games, totals)
        val per = Regex("<article class=\"gc[^>]*>").findAll(html).map { it.value.length }.average()
        val attrs = Regex(" data-[ptklfda]=\"[^\"]*\"").findAll(html).sumOf { it.value.length }.toDouble() / 360
        assertTrue("per-card attribute bytes $attrs", attrs < 100)
        assertTrue(per < 180)
    }

    @Test fun controlsOnlyOfferPlatformsPresent() {
        val html = render(listOf(g(1, "A"), g(2, "B")), listOf(t(1, "ps5", 60, 0, null), t(2, "switch2", 60, 0, null)))
        assertTrue(html.contains("<button type=\"button\" class=\"pf\" aria-pressed=\"false\" data-p=\"ps5\">") && html.contains("data-p=\"switch2\"><i class=\"d switch2\"></i>Switch 2</button>"))
        assertFalse(html.contains("class=\"pf\" aria-pressed=\"false\" data-p=\"xbox\""))
        assertTrue(html.contains("id=\"gs\"") && html.contains("id=\"gc\"") && html.contains("id=\"gt\"") && html.contains("id=\"gp\"") && html.contains("id=\"gempty\""))
        assertTrue("hidden until the script runs, so without JS only the list shows", html.contains("id=\"gfx\" hidden"))
        val both = render(listOf(g(1, "A")), listOf(t(1, "steam", 60, 0, null), t(1, "pc", 60, 0, null)))
        assertTrue(both.contains("PC (Steam)</button>") && both.contains("PC (Xbox)</button>"))
        assertTrue(render(listOf(g(1, "A")), listOf(t(1, "steam", 60, 0, null))).contains("</i>PC</button>"))
    }

    @Test fun scriptAndDateThresholdsArePresent() {
        val html = render(listOf(g(1, "A")), listOf(t(1, "ps5", 60, 0, null)))
        assertTrue(html.contains("data-y=\"2026-01-01\" data-m=\"2026-11-16\""))
        assertTrue(html.contains("id=\"device\"") && html.contains("All platforms"))
        assertTrue(scriptHas(html, "{el,n:") && scriptHas(html, "fr.appendChild(c.el)") && scriptHas(html, "c.el.hidden"))
        assertTrue(html.contains("#games?") && html.contains("replaceState") && !html.contains("localStorage"))
        assertEquals("one inline script, nothing external", 1, Regex("<script").findAll(html).count())
        assertFalse(Regex("(src|href|action)=\"(https?:)?//").containsMatchIn(html))
    }

    @Test fun linksFilterOffersOnlyWhatIsMissing() {
        val games = listOf(g(1, "Linked"), g(2, "Platform art"), g(3, "No igdb"))
        val totals = games.map { t(it.id, "steam", 60, 0, null) }
        val linked = GameArt(sgdb = SgdbInfo(1, "Linked", false), igdb = true)
        val none = render(games.take(2), totals, art = mapOf(1 to linked, 2 to GameArt(sgdb = SgdbInfo(null, null, true), igdb = true)))
        assertFalse("nothing missing: no Metadata error filter and no attribute", none.contains("id=\"gl\"") || none.contains("data-o="))
        val html = render(games, totals, art = mapOf(1 to linked, 2 to GameArt(sgdb = SgdbInfo(null, null, true), igdb = true), 3 to GameArt(sgdb = SgdbInfo(5, "x", false), attention = SgdbAttention.IGDB_AMBIGUOUS)))
        assertTrue(html.contains("id=\"gl\"") && html.contains("<option value=\"any\">Missing any</option>"))
        assertTrue(html.contains("<option value=\"i\">No IGDB</option>") && html.contains("<option value=\"a\">Needs a pick</option>"))
        assertFalse("no game lacks SteamGridDB", html.contains("<option value=\"s\">"))
        assertTrue(card(html, "no igdb").contains("data-o=\"i a\""))
        assertFalse(card(html, "linked").contains("data-o=") || card(html, "platform art").contains("data-o="))
    }
}
