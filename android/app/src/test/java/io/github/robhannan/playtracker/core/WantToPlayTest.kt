package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.WantToPlay
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class WantToPlayTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")
    private fun titles(rows: List<Observation>) = WantToPlay.entries(rows).map { it.title }
    private fun choice(title: String, offset: Long, add: Boolean = true) =
        WantToPlay.parseBody("""{"title":"$title","add":$add}""").observation(now.plusSeconds(offset))

    @Test fun restoredListKeepsLatestChoicesAndNeverCreatesPlay() {
        val rows = listOf(choice("Outer   Wilds ", 0), choice("Hades", 1), choice("outer wilds", 2))
        assertEquals(listOf("Hades", "Outer Wilds"), titles(rows))
        val changes = rows + choice("HADES", 3, false)
        val restored = Observation.parseRestore(Observation.toJsonArray(changes).toString())
        assertEquals(listOf("Outer Wilds"), titles(restored.reversed()))
        assertEquals(listOf("Hades", "Outer Wilds"), titles(restored + choice("Hades", 4)))
        assertEquals(Derive.run(emptyList()), Derive.run(restored))
    }

    @Test fun searchUpgradesTitleAndKeepsDistinctEditionsThroughBackup() {
        val old = WantToPlay("Prey", true, 12, "co_old", 2006)
        val new = WantToPlay("Prey", true, 14, "co_new", 2017)
        val rows = listOf(WantToPlay("prey"), old, new, old, WantToPlay("PREY")).mapIndexed { i, w ->
            WantToPlay.parseBody(w.payload().toString()).observation(now.plusSeconds(i.toLong()))
        }
        val restored = Observation.parseRestore(Observation.toJsonArray(rows).toString())
        val entries = WantToPlay.entries(restored)
        assertEquals(listOf(new, old), entries)
        assertEquals(old, WantToPlay.match(entries, "Prey (2006)", 12))
        assertNull(WantToPlay.match(entries, "Prey", null))
        assertEquals(listOf(new), WantToPlay.entries(rows + old.copy(add = false).observation(now.plusSeconds(10))))
        val html = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), wantedGames = entries), "csrf")
        assertTrue(html.contains("https://images.igdb.com/igdb/image/upload/t_cover_big/co_new.jpg"))
        assertTrue(html.contains(">2006</span>"))
    }

    @Test fun rejectsInvalidInput() {
        for (body in listOf("bad", """{"title":"A","add":true,"igdbId":0}""",
            """{"title":"A","add":true,"igdbId":123,"coverId":"../bad"}""", """{"title":"  ","add":true}""", """{"title":1,"add":true}""",
            """{"title":"Game","add":"false"}""", """{"title":"${"x".repeat(513)}","add":true}""")) {
            assertThrows(InvalidObservation::class.java) { WantToPlay.parseBody(body) }
        }
    }

    private val game = ReportGame(1, "Outer Wilds", listOf(ReportKey("steam", "1", "exact")))
    private fun section(games: List<ReportGame>): String {
        val data = ReportData(now, games, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            wantedGames = listOf(WantToPlay("outer wilds"), WantToPlay("<script>")))
        return Html.render(data, "csrf").substringAfter("""<section id="want">""").substringBefore("</section>")
    }

    @Test fun worksWithoutGamesAndLinksOnlyUniqueMatches() {
        val empty = section(emptyList())
        assertTrue(empty.contains("Search IGDB"))
        assertFalse(empty.contains("Add title only"))
        assertTrue(empty.contains("""&lt;script&gt;"""))
        assertFalse(empty.contains("/game/"))
        assertTrue(section(listOf(game)).contains("/game/steam%7C1"))
        assertFalse(section(listOf(game, game.copy(id = 2))).contains("/game/"))
    }

    @Test fun gamePageOffersTheOppositeAction() {
        fun page(saved: Boolean) = GamePage.render(GameDetail(now, game, emptyList(), emptyList(), emptyList(), 0, emptyList(), wanted = if (saved) WantToPlay(game.name) else null), "csrf")
        assertTrue(page(false).contains(">Add to Start Playing</button>"))
        assertTrue(page(true).contains(">Drop from Start Playing</button>"))
    }
}
