package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.android.sources.SteamSource
import io.github.robhannan.playtracker.core.sources.SteamGame
import io.github.robhannan.playtracker.core.sources.SteamParse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class SteamParseTest {
    private fun fixture(n: String) = javaClass.getResource("/steam/$n")!!.readText()
    private val t0 = Instant.parse("2026-12-15T10:00:00Z")
    private val owned = SteamParse.parseGames(fixture("owned.json"))

    private fun mins(o: Observation) = o.payload.getInt("minutes")
    private fun by(obs: List<Observation>) = obs.associateBy { "${it.sourceGameId}/${it.platform}" }

    @Test fun firstRunEmitsOneTotalPerPlayedPlatformAndNothingForUnplayed() {
        val (obs, state) = SteamParse.diff(owned, null, t0)
        val m = by(obs)
        assertEquals(setOf("400/steam", "32360/deck", "39140/steam", "39140/deck", "8930/steam", "8930/mac"), m.keys)
        assertTrue(obs.none { it.sourceGameId == "550" })
        assertEquals(757, mins(m["400/steam"]!!)); assertEquals("2013-06-03T19:17:53Z", m["400/steam"]!!.payload.getString("last_played"))
        // deck and mac split out, remainder is steam; Monkey Island is all deck so it has no steam remainder
        assertEquals(80, mins(m["32360/deck"]!!))
        assertEquals(4275, mins(m["39140/deck"]!!)); assertEquals(5965 - 4275, mins(m["39140/steam"]!!))
        assertEquals(120, mins(m["8930/mac"]!!)); assertEquals(180, mins(m["8930/steam"]!!))
        obs.forEach { assertEquals("steam", it.source); assertEquals(Kind.TOTAL, it.kind); assertEquals(t0.iso(), it.observedAt); assertTrue(it.dedupeKey!!.startsWith("steam:")) }
        assertEquals(obs.size, obs.map { it.dedupeKey }.toSet().size)
        obs.forEach { Observation.fromJson(JSONObject(it.toJson().toString())) }
        assertEquals(4, state.getJSONObject("games").length())  // the unplayed game is not stored
    }

    @Test fun unchangedSecondRunEmitsNothing() {
        val (_, s1) = SteamParse.diff(owned, null, t0)
        val (obs, s2) = SteamParse.diff(owned, s1, t0.plusSeconds(86400))
        assertTrue(obs.isEmpty()); assertEquals(s1.toString(), s2.toString())
    }

    @Test fun onlyChangedPlatformsAreEmitted() {
        val (_, s1) = SteamParse.diff(owned, null, t0)
        val g = owned.map { if (it.appid == 39140L) it.copy(forever = it.forever + 30, deck = it.deck!! + 30, lastPlayed = it.lastPlayed!! + 5000) else it }
        val (obs, _) = SteamParse.diff(g, s1, t0.plusSeconds(3600))
        assertEquals(listOf("39140/deck"), obs.map { "${it.sourceGameId}/${it.platform}" })
        assertEquals(4305, mins(obs[0]))
    }

    @Test fun decreasesAndMissingGamesAreRecordedNotEmitted() {
        val (_, s1) = SteamParse.diff(owned, null, t0)
        val lower = owned.filter { it.appid != 400L }.map { if (it.appid == 39140L) it.copy(forever = 4500, deck = 3000) else it }
        val (obs, s2) = SteamParse.diff(lower, s1, t0.plusSeconds(3600))
        assertTrue(obs.isEmpty())
        val ff = s2.getJSONObject("games").getJSONObject("39140")
        assertEquals(3000, ff.getInt("deck")); assertEquals(1500, ff.getInt("steam"))
        assertEquals(757, s2.getJSONObject("games").getJSONObject("400").getInt("steam"))  // missing game keeps its state
        // coming back to the old value re-emits only what is above the lowered value, with the same key as before (a no-op in the db)
        val (back, _) = SteamParse.diff(owned, s2, t0.plusSeconds(7200))
        assertEquals(setOf("39140/steam", "39140/deck"), by(back).keys)
        assertEquals("steam:39140:deck:4275:1791071454", by(back)["39140/deck"]!!.dedupeKey)
        assertTrue(back.all { it.payload.getInt("minutes") >= 0 })
    }

    @Test fun recentOnlyUpdatesTotalsOfListedGames() {
        val (_, s1) = SteamParse.diff(owned, null, t0)
        val recent = SteamParse.parseGames(fixture("recent.json"))
        assertEquals(2, recent.size); assertNull(recent[1].deck); assertNull(recent[1].lastPlayed)
        val (obs, s2) = SteamParse.diff(recent, s1, t0.plusSeconds(3600))
        val m = by(obs)
        // FF7: deck 4275 -> 4365, steam remainder 1690 -> 1690 (unchanged, not emitted)
        assertEquals(setOf("39140/deck", "400/steam"), m.keys)
        assertEquals(4365, mins(m["39140/deck"]!!)); assertEquals(777, mins(m["400/steam"]!!))
        // Portal's response had no last_played or OS fields: its previous last_played is kept
        assertEquals("2013-06-03T19:17:53Z", m["400/steam"]!!.payload.getString("last_played"))
        assertEquals(4, s2.getJSONObject("games").length())
    }

    @Test fun emptyRecentIsFineAndZeroPlayWithLastPlayedIsOneSteamTotal() {
        assertTrue(SteamParse.parseGames("""{"response":{"total_count":0}}""").isEmpty())
        assertTrue(SteamParse.parseGames("""{"response":{}}""").isEmpty())
        val g = SteamGame(1, "X", 0, 0, 0, 1700000000)
        val (obs, _) = SteamParse.diff(listOf(g), null, t0)
        assertEquals(1, obs.size); assertEquals(0, mins(obs[0])); assertEquals("steam", obs[0].platform)
        try { SteamParse.parseGames("<html>"); fail() } catch (e: IllegalArgumentException) {}
    }

    @Test fun placeholderLastPlayedIsUnknownAndRemainderIsFloored() {
        val (obs, _) = SteamParse.diff(listOf(SteamGame(440, "TF2", 51, 0, 0, 86400), SteamGame(2, "Y", 10, 20, 0, null)), null, t0)
        val m = by(obs)
        assertTrue(m["440/steam"]!!.payload.isNull("last_played"))
        assertEquals(20, mins(m["2/deck"]!!)); assertNull(m["2/steam"])
    }

    // ---- the source, with a scripted Http ----
    private class Script(val bodies: List<HttpResult>) : Http {
        val urls = ArrayList<String>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); return bodies[urls.size - 1] }
    }
    private fun secrets(key: String?) = object : Secrets {
        override fun get(key2: String) = if (key2 == "steam.apikey") key else null
        override fun put(key: String, value: String) {}
    }
    private fun ok(n: String) = HttpResult.Ok(200, fixture(n), emptyMap())

    @Test fun sourceFetchesOwnedFirstThenRecentUntilADayHasPassed() {
        val http = Script(listOf(ok("owned.json"), ok("recent.json"), ok("owned.json")))
        var now = t0
        val ctx = SourceContext(http, secrets("KEY"), {}, { now })
        val src = SteamSource("7656")
        val (o1, s1) = src.collect(ctx, null)
        assertEquals(6, o1.size); assertTrue(http.urls[0].contains("GetOwnedGames") && http.urls[0].contains("include_played_free_games=1"))
        now = t0.plusSeconds(3600)
        val (o2, s2) = src.collect(ctx, s1)
        assertTrue(http.urls[1].contains("GetRecentlyPlayedGames")); assertEquals(2, o2.size)
        assertEquals(s1.getString("owned_at"), s2.getString("owned_at"))
        now = t0.plusSeconds(24 * 3600)
        val (_, s3) = src.collect(ctx, s2)
        assertTrue(http.urls[2].contains("GetOwnedGames")); assertEquals(now.iso(), s3.getString("owned_at"))
    }

    @Test fun sourceErrorsAreSafeAndWriteNothing() {
        val ctx = { key: String?, r: HttpResult -> SourceContext(Script(listOf(r)), secrets(key), {}, { t0 }) }
        fun msg(c: SourceContext, id: String = "7656") = try { SteamSource(id).collect(c, null); "no error" } catch (e: SourceException) { e.message!! }
        assertEquals("steam.apikey not set", msg(ctx(null, ok("owned.json"))))
        assertTrue(msg(ctx("K", ok("owned.json")), "").startsWith("steam id not set"))
        assertEquals("steam HTTP 403 (key rejected?)", msg(ctx("SECRETKEY", HttpResult.Failure(403, "SECRETKEY"))))
        assertEquals("steam network error (UnknownHostException)", msg(ctx("K", HttpResult.NetworkError("UnknownHostException"))))
        assertTrue(msg(ctx("K", HttpResult.Ok(200, """{"response":{}}""", emptyMap()))).contains("no games"))
    }
}
