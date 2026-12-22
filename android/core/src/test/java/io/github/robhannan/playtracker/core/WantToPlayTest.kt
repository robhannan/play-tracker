package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.report.GameKey
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbTrailer
import org.json.JSONObject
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
        assertTrue(html.contains("""class="want-grip" data-id="14""""))
        assertTrue(html.contains("""id="want-reorder" role="switch" aria-checked="false""""))
        assertTrue(html.contains("https://images.igdb.com/igdb/image/upload/t_cover_big/co_new.jpg"))
        assertTrue(html.contains(">2006</span>"))
        for (entry in listOf(old, new)) {
            val url = GameKey.href(entry.pageKey)
            assertTrue(html.contains("""<a class="gl" href="$url">Prey</a>"""))
            assertEquals(entry.pageKey, GameKey.parsePath(url))
        }
        assertNotEquals(old.pageKey, new.pageKey)
        val ambiguous = ReportData(now, listOf(game.copy(name = "Prey")), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), wantedGames = entries)
        val shelf = Html.render(ambiguous, "csrf").substringAfter("""<section id="want">""").substringBefore("</section>")
        assertTrue(entries.all { shelf.contains(GameKey.href(it.pageKey)) })
    }

    @Test fun movesSurviveRestoreWithoutChangingEditionsOrCreatingPlay() {
        val plain = WantToPlay("Hades")
        val old = WantToPlay("Prey", igdbId = 12)
        val new = WantToPlay("Prey", igdbId = 14)
        val entries = listOf(plain, old, new)
        val rows = entries.mapIndexed { i, game -> game.observation(now.plusSeconds(i.toLong())) }
        val front = WantToPlay.Move(plain.pageKey.sourceGameId, "14").observation(entries, now.plusSeconds(3))
        val end = WantToPlay.Move("14", null).observation(entries, now.plusSeconds(4))
        assertEquals(listOf(plain, new, old), WantToPlay.entries(rows + front))
        val restored = Observation.parseRestore(Observation.toJsonArray(rows + front + end).toString()).reversed()
        assertEquals(listOf(plain, old, new), WantToPlay.entries(restored))
        assertEquals(listOf("Doom", "Hades", "Prey"), titles(restored + choice("Doom", 5) + old.copy(add = false).observation(now.plusSeconds(6))))
        assertEquals(Derive.run(emptyList()), Derive.run(restored))
        assertThrows(InvalidObservation::class.java) { WantToPlay.Move("12", "99").observation(entries, now) }
        assertThrows(InvalidObservation::class.java) { WantToPlay.Move("99", null).observation(entries, now) }
    }

    @Test fun marksUnreleasedPicks() {
        val today = java.time.LocalDate.parse("2026-12-18")
        fun epoch(d: String) = java.time.LocalDate.parse(d).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond()
        val pick = WantToPlay("Hollow Knight: Silksong", igdbId = 40, year = 2027)
        assertEquals("Coming 2027", WantToPlay.upcoming(pick, emptyMap(), today))
        assertNull(WantToPlay.upcoming(pick.copy(year = 2026), emptyMap(), today))
        assertEquals("Date TBA", WantToPlay.upcoming(pick.copy(year = null), emptyMap(), today))
        assertNull(WantToPlay.upcoming(WantToPlay("Hades"), mapOf(40L to null), today))
        assertEquals("Date TBA", WantToPlay.upcoming(pick, mapOf(40L to null), today))
        assertEquals("Coming 2028", WantToPlay.upcoming(pick, mapOf(40L to epoch("2028-12-31")), today))
        assertEquals("Coming Dec", WantToPlay.upcoming(pick, mapOf(40L to epoch("2026-12-31")), today))
        assertNull(WantToPlay.upcoming(pick, mapOf(40L to epoch("2026-12-18")), today))
        val html = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            wantedGames = listOf(pick, WantToPlay("Hades")), wantReleases = mapOf(40L to null)), "csrf")
        assertEquals(1, Regex("want-soon").findAll(html.substringAfter("<section id=\"want\"")).count())
        assertTrue(html.contains("""<div class="gc upcoming">""") && html.contains(">Date TBA</span>"))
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

    @Test fun opensSavedDetailsUnlessThereIsAUniqueLibraryMatch() {
        val empty = section(emptyList())
        assertTrue(empty.contains("Search IGDB"))
        assertFalse(empty.contains("Add title only"))
        assertTrue(empty.contains("""&lt;script&gt;"""))
        val saved = GameKey.href(WantToPlay("Outer Wilds").pageKey)
        assertTrue(empty.contains(saved))
        assertTrue(section(listOf(game)).contains("/game/steam%7C1"))
        assertTrue(section(listOf(game, game.copy(id = 2))).contains(saved))
    }

    @Test fun unplayedGameUsesTheGamePageWithoutTrackingControls() {
        val entry = WantToPlay("A & B", true, 12, "co_12", 2027)
        val page = GamePage.render(entry.detail(now, null), "csrf").substringBefore("<script>").substringAfter("<body>")
        assertTrue(page.contains("<h1>A &amp; B</h1>") && page.contains("co_12.jpg") && page.contains(">2027</p>"))
        val header = page.substringBefore("</section>")
        assertTrue(header.contains("<span>In Start Playing</span>") && header.contains(">Drop</button>"))
        assertTrue(header.contains("""aria-label="Drop from Start Playing · A &amp; B"""))
        assertFalse(page.contains(">Drop from Start Playing</button>") || page.contains(">Start Playing</p>"))
        assertTrue(page.contains("Game details are unavailable") && page.contains("Search IGDB"))
        assertFalse(page.contains("data-pref=") || page.contains("Tracking details") || page.contains("Play history"))
        val json = IgdbMeta.trim(JSONObject("""{"name":"A & B","summary":"A saved game","genres":[{"name":"Adventure"}]}"""), null)
        val info = requireNotNull(IgdbMeta.parse(json.toString()))
        val withTrailer = IgdbDetail(null, info.copy(trailers = listOf(IgdbTrailer("abc_DEF-123", "Trailer"))))
        val enriched = GamePage.render(entry.detail(now, withTrailer), "csrf")
        val toolbar = enriched.substringAfter("""class="tools saved-tools"""").substringBefore("</section>")
        assertTrue(toolbar.contains("abc_DEF-123") && toolbar.contains("Watch trailer</a>") && toolbar.contains(">Drop</button>"))
        assertTrue(enriched.contains("A saved game") && enriched.contains("Adventure") && enriched.contains("id=\"about\""))
    }

    @Test fun trackedGameOnlyOffersDropInTheMenuWhenSaved() {
        fun page(saved: Boolean) = GamePage.render(GameDetail(now, game, emptyList(), emptyList(), emptyList(), 0, emptyList(), wanted = if (saved) WantToPlay(game.name) else null), "csrf")
        assertFalse(page(false).contains("""data-act="want""""))
        assertTrue(page(true).substringAfter("""class="more"""").substringBefore("</details>").contains(">Drop from Start Playing</button>"))
    }
}
