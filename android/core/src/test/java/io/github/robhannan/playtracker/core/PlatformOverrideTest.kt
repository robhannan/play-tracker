package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.prefs.*
import io.github.robhannan.playtracker.core.report.*
import io.github.robhannan.playtracker.core.sources.XboxEdition
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PlatformOverrideTest {
    private val now = Instant.parse("2026-12-21T12:00:00Z")
    private val key = KeyRef("steam", "1")

    @Test fun restoreAndClearAffectOnlyTheChosenEntry() {
        val decisions = listOf(
            PrefDecision(key, Pref.RATING, 4),
            PrefDecision(key, "steam", setOf(8, 12)),
            PrefDecision(key, "deck", setOf(-1)),
            PrefDecision(key, "steam", emptySet()),
        )
        val backup = Observation.toJsonArray(decisions.map { Prefs.toObservation(it, now) })
        val restored = Observation.parseRestore(backup.toString()).mapIndexed { i, o ->
            StoredPref(i.toLong(), o.observedAt, requireNotNull(Prefs.parse(o.payload)))
        }
        assertEquals(decisions, restored.map { it.decision })
        assertEquals(mapOf("steam" to setOf(8, 12), "deck" to setOf(-1)), Prefs.current(restored.take(3)).platformOverrides)
        val prefs = Prefs.current(restored.reversed())
        assertEquals(mapOf("deck" to setOf(-1)), prefs.platformOverrides)
        assertEquals(4, prefs.rating)
        for (bad in listOf(8 to null, 8 to "bogus", -4 to "steam", 99999 to "deck")) {
            assertNull(Prefs.parse(decisions[1].payload().put("trackedPlatform", bad.second).put("value", bad.first)))
        }
    }

    @Test fun olderSingleChoicesAndResetsStillLoad() {
        val choice = PrefDecision(key, "steam", setOf(12))
        val payload = choice.payload()
        assertEquals(choice, Prefs.parse(payload.put("value", 12)))
        assertEquals(PrefDecision(key, "steam", emptySet()), Prefs.parse(payload.put("value", 0)))
        for (bad in listOf("[12,0]", "[12,-4]", "[12,3.5]", "[12,99999]", """[12,"8"]""")) {
            assertNull(Prefs.parse(payload.put("value", org.json.JSONArray(bad))))
        }
    }

    @Test fun correctionsOverrideDetectionAcrossLibraryAndDetailWithoutChangingTotals() {
        val game = ReportGame(1, "Game", listOf(ReportKey("steam", "1", "exact"), ReportKey("xbox", "2", "exact")), xboxEditions = setOf(XboxEdition.X360))
        val totals = listOf(ReportTotal(1, "xbox", 45, 0, null, null, null), ReportTotal(1, "steam", 100, 0, null, null, null))
        val facts = listOf(ReportFact("xbox", "2", "xbox", "Game", now.toString(), null, null, null, null, null, null))
        val prefs = GamePrefs(platformOverrides = mapOf("xbox" to setOf(8, 49)))
        val report = Html.render(ReportData(now, listOf(game), emptyList(), emptyList(), totals, emptyList(), emptyList(), gamePrefs = mapOf(1 to prefs)), "test")
        val card = report.substringAfter("""<article class="gc"""").substringBefore("</article>")
        assertTrue(card.contains("""data-p="steam igdb-8 igdb-49 xbox""""))
        assertTrue(card.contains("""href="#lib-8"""") && report.contains("""<symbol id="lib-8""""))
        assertTrue(card.contains("""href="#lib-49"""") && report.contains("""<symbol id="lib-49""""))
        assertTrue(card.contains("""data-t="145""""))
        fun page(p: GamePrefs) = GamePage.render(GameDetail(now, game, totals, emptyList(), emptyList(), 0, facts, prefs = p), "test")
        val html = page(prefs)
        val header = html.substringAfter("""class="devices"""").substringBefore("</a>")
        assertTrue(header.contains("/platforms/8.svg") && header.contains("/platforms/steam.svg"))
        assertTrue(header.contains("/platforms/49.svg"))
        assertTrue(html.contains("""id="edit-tracked""""))
        assertTrue(html.contains("""value="xbox" data-key="xbox|2" data-selected="8 49" data-auto="Xbox 360""""))
        assertTrue(html.contains("""value="steam" data-key="steam|1" data-selected="""""))
        assertTrue(page(GamePrefs()).substringAfter("""class="devices"""").substringBefore("</a>").contains("/platforms/12.svg"))
        assertEquals("xbox", totals.first().platform)
        assertEquals(45, totals.first().lifetimeMinutes)
    }
}
