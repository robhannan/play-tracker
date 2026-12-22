package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.sources.XboxSource
import io.github.robhannan.playtracker.core.report.Fixes
import io.github.robhannan.playtracker.core.sources.XboxParse
import io.github.robhannan.playtracker.core.sources.XboxTitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class XboxParseTest {
    private val t0 = Instant.parse("2026-12-15T10:00:00Z")
    private fun res(n: String) = javaClass.getResource("/xbox/$n")!!.readText()
    private val titles = XboxParse.parseTitles(res("titlehistory.json"))
    private fun title(id: String, lp: Long) = XboxTitle(id, "T$id", lp)

    @Test fun parsesTitlesFiltersAndSevenDigitTimestamps() {
        // the app and the never-played (year 0001) one are out; no devices listed is kept
        assertEquals(listOf("1000000001", "1000000002", "1000000003", "1000000006"), titles.map { it.id })
        assertEquals(listOf("xbox", "xbox", "pc", "xbox"), titles.map { it.platform })   // PC-only -> pc; mixed or none listed -> xbox
        val racer = titles.first()
        assertEquals("Synthetic Racer", racer.name)
        assertEquals(Instant.parse("2026-06-06T20:21:41Z").epochSecond, racer.lastPlayed)
    }

    @Test fun parsesMinutesOrNull() {
        assertEquals(2945, XboxParse.parseMinutes(res("stats.json")))
        assertNull(XboxParse.parseMinutes(res("stats-none.json")))
        assertNull(XboxParse.parseMinutes("""{"content":{}}"""))
        try { XboxParse.parseMinutes("nope"); throw AssertionError("expected") } catch (e: IllegalArgumentException) {}
        try { XboxParse.parseTitles("""{"content":{}}"""); throw AssertionError("expected") } catch (e: IllegalArgumentException) {}
    }

    @Test fun firstSightEmitsWithKnownAndUnknownMinutes() {
        val (obs, st) = XboxParse.diff(titles, mapOf("1000000001" to 2945, "1000000002" to null), null, t0)
        assertEquals(2, obs.size)
        val a = obs.first { it.sourceGameId == "1000000001" }
        assertEquals(Kind.TOTAL, a.kind); assertEquals("xbox", a.source); assertEquals("xbox", a.platform); assertEquals("Synthetic Racer", a.title)
        assertEquals(2945, a.payload.getInt("minutes")); assertEquals("2026-06-06T20:21:41Z", a.payload.getString("last_played")); assertTrue(a.payload.isNull("first_played"))
        assertEquals("xbox:1000000001:2945:2026-06-06T20:21:41Z", a.dedupeKey)
        val b = obs.first { it.sourceGameId == "1000000002" }
        assertTrue(b.payload.isNull("minutes")); assertEquals("xbox:1000000002:na:2026-05-29T20:37:16Z", b.dedupeKey)
        assertEquals(2, st.getJSONObject("t").length())
    }

    @Test fun unchangedNothing() {
        val (_, st) = XboxParse.diff(titles, mapOf("1000000001" to 2945, "1000000002" to null), null, t0)
        assertEquals(listOf("1000000003", "1000000006"), XboxParse.plan(titles, st, 10).map { it.id })   // only the never-fetched ones are left
        val (obs, _) = XboxParse.diff(titles, mapOf("1000000001" to 2945, "1000000002" to null), st, t0)
        assertTrue(obs.isEmpty())
    }

    @Test fun minutesRoseEmitsOneTotal() {
        val (_, st) = XboxParse.diff(listOf(title("A", 1_800_000_000)), mapOf("A" to 100), null, t0)
        val moved = listOf(title("A", 1_800_100_000))
        assertEquals(listOf("A"), XboxParse.plan(moved, st, 10).map { it.id })
        val (obs, st2) = XboxParse.diff(moved, mapOf("A" to 130), st, t0)
        assertEquals(130, obs.single().payload.getInt("minutes"))
        assertEquals(1_800_100_000L, st2.getJSONObject("t").getJSONObject("A").getLong("l"))
        assertTrue(XboxParse.plan(moved, st2, 10).isEmpty())
    }

    @Test fun movedWithUnknownMinutesEmitsNullTotal() {
        val (_, st) = XboxParse.diff(listOf(title("A", 1_800_000_000)), mapOf("A" to null), null, t0)
        val (obs, st2) = XboxParse.diff(listOf(title("A", 1_800_100_000)), mapOf("A" to null), st, t0)
        assertTrue(obs.single().payload.isNull("minutes")); assertEquals(1, obs.size)
        // same lastPlayed again: no emission
        assertTrue(XboxParse.diff(listOf(title("A", 1_800_100_000)), mapOf("A" to null), st2, t0).first.isEmpty())
        // minutes appear later: emitted once
        val (o3, _) = XboxParse.diff(listOf(title("A", 1_800_100_000)), mapOf("A" to 50), st2, t0)
        assertEquals(50, o3.single().payload.getInt("minutes"))
    }

    @Test fun decreaseIgnoredAndHigherKept() {
        val (_, st) = XboxParse.diff(listOf(title("A", 1_800_000_000)), mapOf("A" to 100), null, t0)
        val (obs, st2) = XboxParse.diff(listOf(title("A", 1_800_100_000)), mapOf("A" to 90), st, t0)
        assertTrue(obs.isEmpty())
        assertEquals(100, st2.getJSONObject("t").getJSONObject("A").getInt("m"))
        // stats vanished: also nothing, minutes kept
        val (o2, st3) = XboxParse.diff(listOf(title("A", 1_800_200_000)), mapOf("A" to null), st2, t0)
        assertTrue(o2.isEmpty()); assertEquals(100, st3.getJSONObject("t").getJSONObject("A").getInt("m"))
    }

    @Test fun movedWithSameMinutesIsRecheckedOnce() {
        val (_, st) = XboxParse.diff(listOf(title("A", 1_800_000_000)), mapOf("A" to 100), null, t0)
        val moved = listOf(title("A", 1_800_100_000))
        val (o1, st2) = XboxParse.diff(moved, mapOf("A" to 100), st, t0)
        assertTrue(o1.isEmpty())
        assertEquals(listOf("A"), XboxParse.plan(moved, st2, 10).map { it.id })       // asked again
        val (o2, st3) = XboxParse.diff(moved, mapOf("A" to 112), st2, t0)             // the stats caught up
        assertEquals(112, o2.single().payload.getInt("minutes"))
        assertTrue(XboxParse.plan(moved, st3, 10).isEmpty())
        val (o3, st4) = XboxParse.diff(moved, mapOf("A" to 112), st2, t0)             // or did not: asked once, then done
        assertEquals(1, o3.size)
        val (_, st5) = XboxParse.diff(moved, mapOf("A" to 100), st, t0)
        val (_, st6) = XboxParse.diff(moved, mapOf("A" to 100), st5, t0)
        assertTrue(XboxParse.plan(moved, st6, 10).isEmpty())
        assertTrue(XboxParse.plan(moved, st4, 10).isEmpty())
    }

    @Test fun backfillRespectsMaxAndProgresses() {
        val all = (1..25).map { title("G$it", 1_700_000_000L + it * 1000) }
        var st: JSONObject? = null
        val seen = HashSet<String>()
        var runs = 0
        while (true) {
            val picks = XboxParse.plan(all, st, 10)
            if (picks.isEmpty()) break
            assertTrue(picks.size <= 10)
            runs++
            val (obs, ns) = XboxParse.diff(all, picks.associate { it.id to 60 }, st, t0)
            assertEquals(picks.size, obs.size)
            picks.forEach { assertTrue(seen.add(it.id)) }
            st = ns
        }
        assertEquals(3, runs); assertEquals(25, seen.size)
        // newest first
        assertEquals("G25", XboxParse.plan(all, null, 10).first().id)
    }

    @Test fun movedTitlesBeatBackfill() {
        val (_, st) = XboxParse.diff(listOf(title("OLD", 1_700_000_000)), mapOf("OLD" to 10), null, t0)
        val all = listOf(title("OLD", 1_700_500_000), title("NEW1", 1_790_000_000), title("NEW2", 1_790_000_001))
        assertEquals(listOf("OLD", "NEW2"), XboxParse.plan(all, st, 2).map { it.id })
    }

    @Test fun unfetchedTitlesKeepStateSoRateLimitedRunsRetry() {
        val (_, st) = XboxParse.diff(listOf(title("A", 1_800_000_000)), mapOf("A" to 100), null, t0)
        val moved = listOf(title("A", 1_800_100_000), title("B", 1_800_000_500))
        val (obs, st2) = XboxParse.diff(moved, emptyMap(), st, t0)   // stopped before any call
        assertTrue(obs.isEmpty())
        assertEquals(listOf("A", "B"), XboxParse.plan(moved, st2, 10).map { it.id })
    }

    @Test fun fixes() {
        assertTrue(Fixes.forError("xbox", "OpenXBL key rejected: create a new key at xbl.io and run tools/push-secret xbox.openxbl")!!.contains("xbl.io"))
        assertTrue(Fixes.forError("xbox", "xbox.openxbl not set")!!.contains("Settings, Accounts and keys (xbox.openxbl)"))
    }

    // ---- the source, with a scripted Http ----
    private class Script(val results: List<HttpResult>) : Http {
        val urls = ArrayList<String>(); val keys = ArrayList<String?>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); keys.add(req.headers["X-Authorization"]); return results[urls.size - 1] }
    }
    private fun secrets(key: String?) = object : Secrets {
        override fun get(key2: String) = if (key2 == "xbox.openxbl") key else null
        override fun put(key: String, value: String) {}
    }
    private fun ok(body: String, remaining: Int = 100) = HttpResult.Ok(200, body, mapOf("x-ratelimit-remaining" to remaining.toString()))
    private fun ctx(http: Http, key: String? = "K") = SourceContext(http, secrets(key), {}, { t0 })

    @Test fun sourceFetchesHistoryThenStatsAndSendsKeyHeader() {
        val http = Script(listOf(ok(res("titlehistory.json")), ok(res("stats.json")), ok(res("stats-none.json")), ok(res("stats.json")), ok(res("stats.json"))))
        val (obs, st) = XboxSource().collect(ctx(http), null)
        assertEquals(5, http.urls.size)
        assertTrue(http.urls[0].endsWith("/player/titleHistory")); assertTrue(http.urls[1].endsWith("/achievements/stats/1000000001"))
        assertTrue(http.keys.all { it == "K" })
        assertEquals(4, obs.size); assertEquals(4, st.getJSONObject("t").length())
    }

    @Test fun pcOnlyTitleEmitsPlatformPc() {
        val (obs, _) = XboxParse.diff(titles, mapOf("1000000003" to 90, "1000000001" to 5), null, t0)
        assertEquals("pc", obs.first { it.sourceGameId == "1000000003" }.platform)
        assertEquals("xbox", obs.first { it.sourceGameId == "1000000001" }.platform)
        assertEquals("PC", io.github.robhannan.playtracker.core.report.Fmt.platform("pc"))
    }

    @Test fun sourceStopsOnLowRateBudgetAnd429AndKeepsWhatItHas() {
        val low = Script(listOf(ok(res("titlehistory.json"), remaining = 15)))
        val (o1, s1) = XboxSource().collect(ctx(low), null)
        assertEquals(1, low.urls.size); assertTrue(o1.isEmpty()); assertEquals(0, s1.getJSONObject("t").length())
        val limited = Script(listOf(ok(res("titlehistory.json")), ok(res("stats.json")), HttpResult.RateLimited(1800)))
        val (o2, s2) = XboxSource().collect(ctx(limited), null)
        assertEquals(3, limited.urls.size); assertEquals(1, o2.size); assertEquals(1, s2.getJSONObject("t").length())
    }

    @Test fun sourceErrorsAreSafe() {
        fun msg(c: SourceContext) = try { XboxSource().collect(c, null); "no error" } catch (e: SourceException) { e.message!! }
        assertEquals("xbox.openxbl not set", msg(ctx(Script(listOf(ok("{}"))), null)))
        assertEquals(XboxSource.REJECTED, msg(ctx(Script(listOf(HttpResult.Failure(401, "SECRETKEY"))), "SECRETKEY")))
        assertEquals("xbox rate limited (429)", msg(ctx(Script(listOf(HttpResult.RateLimited(5))))))
        assertEquals("xbox title history response not understood", msg(ctx(Script(listOf(ok("""{"x":1}"""))))))
    }
}
