package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Fixes
import io.github.robhannan.playtracker.core.sources.NintendoDevicePlays
import io.github.robhannan.playtracker.core.sources.NintendoParse
import io.github.robhannan.playtracker.core.sources.NintendoPlay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class NintendoParseTest {
    private val t0 = Instant.parse("2026-12-15T10:00:00Z")
    private val plays = NintendoParse.parseDaily(javaClass.getResource("/nintendo/daily.json")!!.readText())
    private fun dev(vararg p: NintendoPlay, platform: String = "switch2") = listOf(NintendoDevicePlays(platform, p.toList()))
    private fun play(id: String, date: String, s: Long) = NintendoPlay(id, "T $id", date, s)

    @Test fun multiPlayerSumAndUnitAndSubMinute() {
        val m = plays.associateBy { it.applicationId + it.date }
        assertEquals(2400L + 1800L, m["0100AAAA000000012026-12-14"]!!.seconds)  // two players summed
        assertEquals("Game One", m["0100AAAA000000012026-12-14"]!!.title)
        val (obs, _) = NintendoParse.diff(dev(*plays.toTypedArray()), null, t0)
        // today's misc-only entry has no game; the 59 s game-day is under a minute: skipped
        assertEquals(2, obs.size)
        val one = obs.first { it.sourceGameId == "0100AAAA00000001" }
        assertEquals(70, one.payload.getInt("minutes")); assertEquals("2026-12-14", one.payload.getString("date"))
        assertEquals(Kind.DAILY, one.kind); assertEquals("nintendo", one.source); assertEquals("switch2", one.platform)
        assertEquals("nintendo:0100AAAA00000001:2026-12-14:70", one.dedupeKey)
        assertEquals(20, obs.first { it.sourceGameId == "0100BBBB00000002" }.payload.getInt("minutes"))
    }

    @Test fun sameMinutesNothingGrowthReEmitsDecreaseNothing() {
        val (o1, s1) = NintendoParse.diff(dev(play("G", "2026-12-14", 600)), null, t0)
        assertEquals(1, o1.size)
        val (o2, s2) = NintendoParse.diff(dev(play("G", "2026-12-14", 640)), s1, t0)   // same whole minutes (10)
        assertTrue(o2.isEmpty())
        val (o3, s3) = NintendoParse.diff(dev(play("G", "2026-12-14", 1500)), s2, t0)
        assertEquals(25, o3.single().payload.getInt("minutes")); assertEquals("nintendo:G:2026-12-14:25", o3.single().dedupeKey)
        val (o4, s4) = NintendoParse.diff(dev(play("G", "2026-12-14", 300)), s3, t0)   // fell
        assertTrue(o4.isEmpty())
        val (o5, _) = NintendoParse.diff(dev(play("G", "2026-12-14", 1500)), s4, t0)   // back to the old value
        assertTrue(o5.isEmpty())
    }

    @Test fun newDayAndGameEmitOnlyTheNewOnes() {
        val (_, s1) = NintendoParse.diff(dev(play("G", "2026-12-14", 600)), null, t0)
        val (o, _) = NintendoParse.diff(dev(play("G", "2026-12-14", 600), play("G", "2026-12-15", 900), play("H", "2026-12-15", 120)), s1, t0)
        assertEquals(setOf("G:2026-12-15:15", "H:2026-12-15:2"), o.map { "${it.sourceGameId}:${it.payload.getString("date")}:${it.payload.getInt("minutes")}" }.toSet())
    }

    @Test fun twoConsolesOfOnePlatformAdd() {
        val d = listOf(NintendoDevicePlays("switch2", listOf(play("G", "2026-12-14", 600))), NintendoDevicePlays("switch2", listOf(play("G", "2026-12-14", 1200))))
        assertEquals(30, NintendoParse.diff(d, null, t0).first.single().payload.getInt("minutes"))
    }

    @Test fun platformMapping() {
        assertEquals("switch2", NintendoParse.platformOf("P01")); assertEquals("switch", NintendoParse.platformOf("P00"))
        assertEquals("switch", NintendoParse.platformOf(null)); assertEquals("switch", NintendoParse.platformOf("weird"))
        val devs = NintendoParse.parseDevices("""{"ownedDevices":[{"device":{"id":"d1","platformGeneration":"P01"}},{"device":{"id":"d2","platformGeneration":"P00"}},{"device":{}}]}""")
        assertEquals(listOf("d1" to "switch2", "d2" to "switch"), devs)
        val (o, _) = NintendoParse.diff(dev(play("G", "2026-12-14", 600), platform = "switch"), null, t0)
        assertEquals("switch", o.single().platform)
    }

    @Test fun legacyShapeAndBadInput() {
        val old = NintendoParse.parseDaily("""{"items":[{"date":"2026-12-10","devicePlayers":[{"playedApps":[{"applicationId":"X","title":"Old","playingTime":120}]}]}]}""")
        assertEquals(listOf(NintendoPlay("X", "Old", "2026-12-10", 120)), old)
        assertTrue(NintendoParse.parseDaily("""{"dailySummaries":[{"date":"nope","players":[]}]}""").isEmpty())
        try { NintendoParse.parseDaily("{}"); throw AssertionError("expected failure") } catch (e: IllegalArgumentException) { }
        try { NintendoParse.parseDevices("x"); throw AssertionError("expected failure") } catch (e: IllegalArgumentException) { }
    }

    @Test fun errorMappingAndFixes() {
        assertTrue(NintendoParse.isUpdateRequired("""{"errorCode":"update_required","title":"UpdateRequiredException"}"""))
        assertTrue(!NintendoParse.isUpdateRequired("""{"errorCode":"other"}""")); assertTrue(!NintendoParse.isUpdateRequired(null))
        assertTrue(Fixes.forError("nintendo", "Nintendo needs a new sign-in: run tools/auth-nintendo.ts start/finish")!!.contains("auth-nintendo.ts start"))
        assertTrue(Fixes.forError("nintendo", "nintendo.session not set")!!.contains("auth-nintendo.ts start"))
        assertTrue(Fixes.forError("nintendo", "Nintendo needs a newer Parental Controls app version (update the version/build constants)")!!.contains("APP_VERSION"))
        assertTrue(Fixes.forError("nintendo", "nintendo rate limited (429)")!!.contains("temporary"))
        assertNull(Fixes.forError("nintendo", "nintendo daily summaries response not understood"))
    }
}
