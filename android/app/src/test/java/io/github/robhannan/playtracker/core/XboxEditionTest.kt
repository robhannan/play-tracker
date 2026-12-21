package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.*
import io.github.robhannan.playtracker.core.sources.XboxEdition
import io.github.robhannan.playtracker.core.sources.XboxParse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class XboxEditionTest {
    private val now = Instant.parse("2026-12-21T12:00:00Z")

    @Test fun existingXboxTitlesPickUpEditionWithoutNewPlayOrStats() {
        val titles = XboxParse.parseTitles("""{"content":{"titles":[
            {"type":"Game","titleId":"1","name":"Racer","devices":["Xbox360","XboxOne","XboxSeries"],"titleHistory":{"lastTimePlayed":"2012-10-23T12:00:00Z"}},
            {"type":"Game","titleId":"2","name":"Shooter (PC)","devices":["Xbox360"],"titleHistory":{"lastTimePlayed":"2012-07-17T12:00:00Z"}},
            {"type":"Game","titleId":"3","name":"Arcade","mediaItemType":"XboxArcadeGame","titleHistory":{"lastTimePlayed":"2012-07-17T12:00:00Z"}}
        ]}}""")
        val old = JSONObject().put("t", JSONObject().apply {
            titles.forEach { put(it.id, JSONObject().put("l", it.lastPlayed)) }
        })
        val (observations, state) = XboxParse.diff(titles, emptyMap(), old, now)
        assertTrue(observations.isEmpty())
        assertTrue(XboxParse.plan(titles, state, 5).isEmpty())
        val editions = state.getJSONObject("editions")
        assertEquals(listOf(12, 6, 12), titles.map { editions.getInt(it.id) })
        assertTrue(titles[1].legacy360) // Keep the achievement endpoint independent of the artwork.
        assertEquals(XboxEdition.WINDOWS, XboxEdition.resolve(null, "2", editions) { error("unexpected fallback") })
    }

    @Test fun mergedPcAndConsoleAliasesShowBothDetectedPlatforms() {
        val game = ReportGame(1, "Game", listOf(ReportKey("xbox", "1", "exact"), ReportKey("xbox", "2", "name")),
            xboxEditions = setOf(XboxEdition.X360, XboxEdition.WINDOWS))
        val totals = listOf(ReportTotal(1, "xbox", 60, 0, null, null, null))
        val page = GamePage.render(GameDetail(now, game, totals, emptyList(), emptyList(), 0, emptyList()), "test")
        val header = page.substringAfter("""class="devices"""").substringBefore("</a>")
        assertTrue(header.contains("/platforms/6.svg") && header.contains("/platforms/12.svg"))
        assertTrue(page.contains("""data-auto="Windows + Xbox 360" data-id="6 12""""))
        assertEquals(setOf(49), game.copy(platformOverrides = mapOf("xbox" to setOf(49))).editions("xbox"))
    }

    @Test fun ambiguousDeviceListsAndReleasesStayGeneric() {
        assertNull(XboxEdition.fromHistory("Game", setOf("PC", "XboxOne", "XboxSeries"), "Application"))
        assertNull(XboxEdition.resolve("Game", "1", JSONObject().put("1", 0)) { listOf(12) })
        assertNull(XboxEdition.resolve("Game", "1", null) { listOf(12, 49, 169) })
        assertNull(XboxEdition.resolve("Game", "1", null) { emptyList() })
    }

    @Test fun legacyCardsAndDetailsUseTheSameEditionAndKeepUnknownPlaytime() {
        fun checkGame(name: String, releases: List<Int>, expected: XboxEdition, filters: String, icon: String) {
            val edition = XboxEdition.resolve(name, "1", null) { releases }
            assertEquals(expected, edition)
            val game = ReportGame(1, name, listOf(ReportKey("xbox", "1", "exact")), xboxEditions = setOfNotNull(edition))
            val totals = listOf(ReportTotal(1, "xbox", null, 0, null, null, null))
            val report = Html.render(ReportData(now, listOf(game), emptyList(), emptyList(), totals, emptyList(), emptyList()), "test")
            val card = report.substringAfter("""<article class="gc"""").substringBefore("</article>")
            assertTrue(card.contains("""data-p="$filters""""))
            assertTrue(card.contains("""href="#$icon"""") && report.contains("""<symbol id="$icon""""))
            assertTrue(card.contains("Time unknown"))
            val page = GamePage.render(GameDetail(now, game, totals, emptyList(), emptyList(), 0, emptyList()), "test")
            val header = page.substringAfter("""class="devices"""").substringBefore("</a>")
            assertTrue(header.contains("/platforms/${expected.platformId}.svg"))
            assertTrue(page.substringAfter("""id="platforms"""").substringBefore("</section>").contains(expected.label))
            assertEquals("xbox", totals.single().platform)
        }
        checkGame("Mass Effect™ 3", listOf(6, 12, 9), XboxEdition.X360, "igdb-12 xbox", "lib-12")
        checkGame("Halo 2 (PC)", listOf(11, 6, 49), XboxEdition.WINDOWS, "pc", "pi-pc")
    }
}
