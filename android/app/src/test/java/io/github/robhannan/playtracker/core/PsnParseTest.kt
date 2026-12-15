package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.sources.PsnAuth
import io.github.robhannan.playtracker.core.sources.PsnAuthStep
import io.github.robhannan.playtracker.core.sources.PsnParse
import io.github.robhannan.playtracker.core.sources.PsnSchedule
import io.github.robhannan.playtracker.core.sources.PsnTitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PsnParseTest {
    private val t0 = Instant.parse("2026-12-15T10:00:00Z")
    private val page = PsnParse.parsePage(javaClass.getResource("/psn/titles.json")!!.readText())

    private fun mins(o: Observation) = o.payload.getInt("minutes")
    private fun byId(obs: List<Observation>) = obs.associateBy { it.sourceGameId }
    private fun TitleList.with(id: String, f: (PsnTitle) -> PsnTitle) = map { if (it.titleId == id) f(it) else it }

    @Test fun durations() {
        assertEquals(0, PsnParse.durationMinutes("PT59.9S")); assertEquals(59L, PsnParse.durationSeconds("PT59.9S"))
        assertEquals(69 * 60 + 47, PsnParse.durationMinutes("PT69H47M12S"))
        assertEquals(3, PsnParse.durationMinutes("PT3M20S")); assertEquals(200L, PsnParse.durationSeconds("PT3M20S"))
        assertEquals(0, PsnParse.durationMinutes("PT56S")); assertEquals(0, PsnParse.durationMinutes("PT0S"))
        assertEquals(300, PsnParse.durationMinutes("PT5H"))
        assertEquals(2 * 1440 + 90, PsnParse.durationMinutes("P2DT1H30M"))
        assertEquals(1, PsnParse.durationMinutes("PT60.5S")); assertEquals(60L, PsnParse.durationSeconds("PT60.5S"))
        assertEquals(90, PsnParse.durationMinutes("PT1.5H"))
        assertEquals(7 * 1440, PsnParse.durationMinutes("P1W"))
        assertEquals(1, PsnParse.durationMinutes("pt1m"))
        assertEquals(2894 * 60, PsnParse.durationMinutes("PT2894H"))
        listOf(null, "", "P", "PT", "PT1", "1H", "PT-5M", "P1M", "P1Y", "PT1H2", "garbage", "PT1S2M", "PT1H ago").forEach { assertNull(it, PsnParse.durationMinutes(it)) }
    }

    @Test fun parsePageFieldsAndPlatforms() {
        assertEquals(6, page.titles.size); assertEquals(6, page.total); assertNull(page.nextOffset)
        val m = page.titles.associateBy { it.titleId }
        assertEquals("ps5", m["PPSA00001_00"]!!.platform); assertEquals("ps5_native_game", m["PPSA00001_00"]!!.category)
        assertEquals("ps4", m["CUSA00002_00"]!!.platform)
        assertEquals(4187, m["PPSA00001_00"]!!.minutes); assertEquals(50, m["PPSA00001_00"]!!.playCount)
        assertEquals("2026-12-08T17:00:17Z", m["PPSA00001_00"]!!.lastPlayed)
        assertNull(m["PPSA00005_00"]!!.lastPlayed); assertNull(m["PPSA00006_00"]!!.minutes)
        assertNull(PsnParse.platformOf("pspc_game")); assertNull(PsnParse.platformOf(null))
        val other = PsnParse.parsePage("""{"titles":[{"titleId":"X","category":"pspc_game","playDuration":"PT1H"}]}""")
        assertTrue(other.titles.isEmpty())  // unknown category skipped
    }

    @Test fun paginationFields() {
        fun p(json: String) = PsnParse.parsePage(json)
        assertEquals(200, PsnParse.nextOffset(p("""{"nextOffset":200,"totalItemCount":300,"titles":[{"titleId":"A","category":"ps4_game"}]}"""), 0))
        assertNull(PsnParse.nextOffset(p("""{"totalItemCount":1,"titles":[{"titleId":"A","category":"ps4_game"}]}"""), 0))
        assertEquals(1, PsnParse.nextOffset(p("""{"totalItemCount":2,"titles":[{"titleId":"A","category":"ps4_game"}]}"""), 0))
        assertNull(PsnParse.nextOffset(p("""{"nextOffset":0,"titles":[{"titleId":"A","category":"ps4_game"}]}"""), 0))  // no advance
        assertNull(PsnParse.nextOffset(p("""{"totalItemCount":5,"titles":[]}"""), 0))
    }

    @Test fun firstRunEmitsOneTotalPerTitleWithMinutes() {
        val (obs, state) = PsnParse.diff(page.titles, null, t0)
        val m = byId(obs)
        assertEquals(setOf("PPSA00001_00", "CUSA00002_00", "CUSA00004_00"), m.keys)  // 56 s, 0 s, no duration: no minutes, no total
        assertEquals(4187, mins(m["PPSA00001_00"]!!)); assertEquals("ps5", m["PPSA00001_00"]!!.platform)
        assertEquals("Example Quest", m["PPSA00001_00"]!!.title)
        assertEquals("ps5_native_game", m["PPSA00001_00"]!!.payload.getString("category"))
        assertEquals(50, m["PPSA00001_00"]!!.payload.getInt("play_count"))
        assertEquals(1000001L, m["PPSA00001_00"]!!.payload.getLong("concept_id")); assertTrue(m["CUSA00002_00"]!!.payload.isNull("concept_id"))
        assertEquals("2026-10-06T20:33:36Z", m["PPSA00001_00"]!!.payload.getString("first_played"))
        assertEquals("2026-12-08T17:00:17Z", m["PPSA00001_00"]!!.payload.getString("last_played"))
        assertEquals("ps4", m["CUSA00002_00"]!!.platform); assertEquals(3, mins(m["CUSA00002_00"]!!))
        obs.forEach { assertEquals("psn", it.source); assertEquals(Kind.TOTAL, it.kind); assertEquals(t0.iso(), it.observedAt); Observation.fromJson(JSONObject(it.toJson().toString())) }
        assertEquals(obs.size, obs.map { it.dedupeKey }.toSet().size)
        assertEquals(setOf("psn:PPSA00001_00:4187:2026-12-08T17:00:17Z:c1000001"), setOf(m["PPSA00001_00"]!!.dedupeKey))
        assertEquals(5, state.getJSONObject("titles").length())  // PPSA00006 had no duration and no state: not stored
    }

    @Test fun conceptIdLinksAndAReEmitHappensOnceForStateWithoutIt() {
        // State from before the concept id was kept (no "c"): same minutes, but the concept is new information, so one more total.
        val old = JSONObject("""{"titles":{"PPSA00001_00":{"m":4187,"lp":"2026-12-08T17:00:17Z"},"CUSA00002_00":{"m":3,"lp":"2019-04-02T21:15:30Z"},"CUSA00004_00":{"m":300,"lp":"2020-01-05T00:00:00Z"}}}""")
        val (obs, s1) = PsnParse.diff(page.titles, old, t0)
        assertEquals(listOf("PPSA00001_00"), obs.map { it.sourceGameId }); assertEquals(1000001L, obs[0].payload.getLong("concept_id"))
        assertEquals(1000001L, s1.getJSONObject("titles").getJSONObject("PPSA00001_00").getLong("c"))
        assertTrue(PsnParse.diff(page.titles, s1, t0.plusSeconds(3600)).first.isEmpty())
        val two = PsnParse.parsePage("""{"titles":[{"titleId":"A","category":"ps5_native_game","concept":{"id":9}},{"titleId":"B","category":"ps4_game","concept":{"id":"x"}},{"titleId":"C","category":"ps4_game","concept":"no"}]}""")
        assertEquals(listOf<Long?>(9L, null, null), two.titles.map { it.conceptId })
    }

    @Test fun unchangedSecondRunEmitsNothing() {
        val (_, s1) = PsnParse.diff(page.titles, null, t0)
        val (obs, s2) = PsnParse.diff(page.titles, s1, t0.plusSeconds(3600))
        assertTrue(obs.isEmpty()); assertEquals(s1.toString(), s2.toString())
    }

    @Test fun changedMinutesEmitExactlyOne() {
        val (_, s1) = PsnParse.diff(page.titles, null, t0)
        val g = page.titles.with("PPSA00001_00") { it.copy(minutes = it.minutes!! + 25, lastPlayed = "2026-12-15T09:40:00Z") }
        val (obs, s2) = PsnParse.diff(g, s1, t0.plusSeconds(3600))
        assertEquals(1, obs.size); assertEquals(4212, mins(obs[0])); assertEquals("PPSA00001_00", obs[0].sourceGameId)
        assertEquals(4212, s2.getJSONObject("titles").getJSONObject("PPSA00001_00").getInt("m"))
    }

    @Test fun lastPlayedChangeAloneEmitsOnceWhenThereAreMinutes() {
        val (_, s1) = PsnParse.diff(page.titles, null, t0)
        val g = page.titles.with("CUSA00002_00") { it.copy(lastPlayed = "2019-05-01T00:00:00Z") }
        val (obs, _) = PsnParse.diff(g, s1, t0.plusSeconds(60))
        assertEquals(listOf("CUSA00002_00"), obs.map { it.sourceGameId }); assertEquals(3, mins(obs[0]))
        // a title with 0 minutes never emits, even when it was just played for seconds
        val h = page.titles.with("CUSA00003_00") { it.copy(lastPlayed = "2026-12-14T00:00:00Z", minutes = 0) }
        assertTrue(PsnParse.diff(h, s1, t0).first.none { it.sourceGameId == "CUSA00003_00" })
    }

    @Test fun minutesCrossingZeroToOneEmitsAfterFirstSightWithZero() {
        val (_, s1) = PsnParse.diff(page.titles, null, t0)
        val g = page.titles.with("CUSA00003_00") { it.copy(minutes = 1, lastPlayed = "2026-12-14T00:00:00Z") }
        val (obs, _) = PsnParse.diff(g, s1, t0.plusSeconds(60))
        assertEquals(listOf("CUSA00003_00"), obs.map { it.sourceGameId }); assertEquals(1, mins(obs[0]))
    }

    @Test fun decreaseAndMissingAreNotEmitted() {
        val (_, s1) = PsnParse.diff(page.titles, null, t0)
        val lower = page.titles.with("PPSA00001_00") { it.copy(minutes = 4000, lastPlayed = "2026-12-15T09:40:00Z") }.filter { it.titleId != "CUSA00002_00" }
        val (obs, s2) = PsnParse.diff(lower, s1, t0.plusSeconds(3600))
        assertTrue(obs.isEmpty())
        assertEquals(4000, s2.getJSONObject("titles").getJSONObject("PPSA00001_00").getInt("m"))
        assertEquals(3, s2.getJSONObject("titles").getJSONObject("CUSA00002_00").getInt("m"))  // missing title keeps its state
        // missing duration for a known title: nothing emitted, state kept
        val noDur = page.titles.with("PPSA00001_00") { it.copy(minutes = null) }
        val (o3, s3) = PsnParse.diff(noDur, s1, t0.plusSeconds(3600))
        assertTrue(o3.isEmpty()); assertEquals(4187, s3.getJSONObject("titles").getJSONObject("PPSA00001_00").getInt("m"))
        // coming back to the old value uses the same key as the first sight: a db no-op
        val (back, _) = PsnParse.diff(page.titles.with("PPSA00001_00") { it.copy(lastPlayed = "2026-12-08T17:00:17Z") }, s2, t0.plusSeconds(7200))
        assertEquals("psn:PPSA00001_00:4187:2026-12-08T17:00:17Z:c1000001", back.single().dedupeKey)
    }

    // ---- auth ----
    private val now = Instant.parse("2026-12-15T10:00:00Z")

    @Test fun authPlanPrefersCachedAccessThenRefreshThenNpsso() {
        fun plan(access: Long?, refresh: Long?, hasR: Boolean, hasN: Boolean) =
            PsnAuth.plan(now, access?.let { now.plusSeconds(it) }, refresh?.let { now.plusSeconds(it) }, hasR, hasN)
        assertEquals(listOf(PsnAuthStep.USE_ACCESS, PsnAuthStep.REFRESH, PsnAuthStep.NPSSO), plan(3000, 800_000, true, true))
        assertEquals(listOf(PsnAuthStep.REFRESH, PsnAuthStep.NPSSO), plan(null, 800_000, true, true))
        assertEquals(listOf(PsnAuthStep.REFRESH, PsnAuthStep.NPSSO), plan(299, 800_000, true, true))   // within the 5 min margin
        assertEquals(listOf(PsnAuthStep.REFRESH, PsnAuthStep.NPSSO), plan(301 - 1, null, true, true))
        assertEquals(listOf(PsnAuthStep.USE_ACCESS, PsnAuthStep.NPSSO), plan(301, -5, true, true))     // refresh expired: skip it
        assertEquals(listOf(PsnAuthStep.REFRESH), plan(null, null, true, false))                       // refresh expiry unknown: try it
        assertEquals(listOf(PsnAuthStep.NPSSO), plan(null, null, false, true))
        assertTrue(plan(null, null, false, false).isEmpty())
    }

    @Test fun authCodeAndTokenParsing() {
        assertEquals("v3.abC", PsnAuth.authCode("com.scee.psxandroid.scecompcall://redirect/?code=v3.abC&cid=9"))
        assertEquals("a b", PsnAuth.authCode("x://r?cid=1&code=a%20b"))
        assertNull(PsnAuth.authCode("x://r?error=login_required")); assertNull(PsnAuth.authCode("x://r?code=")); assertNull(PsnAuth.authCode(null))
        val t = PsnAuth.parseTokens("""{"access_token":"A","expires_in":3599,"refresh_token":"R","refresh_token_expires_in":863999,"scope":"s"}""")!!
        assertEquals("A", t.access); assertEquals("R", t.refresh); assertEquals(3599L, t.expiresInSeconds); assertEquals(863999L, t.refreshExpiresInSeconds)
        assertNull(PsnAuth.parseTokens("""{"error":"invalid_grant"}""")); assertNull(PsnAuth.parseTokens("nope"))
        assertNull(PsnAuth.parseTokens("""{"access_token":"A","expires_in":1}""")!!.refresh)
    }

    private fun st(at: String?, force: Boolean? = null) = JSONObject().also { if (at != null) it.put("titles_at", at); if (force != null) it.put("force_next", force) }
    private val last = "2026-12-15T10:00:00Z"
    private fun at(h: Int, m: Int) = Instant.parse(last).plusSeconds(h * 3600L + m * 60L)

    @Test fun scheduleFetchesWithoutHistory() {
        assertTrue(PsnSchedule.decide(null, t0).fetch)
        assertTrue(PsnSchedule.decide(JSONObject().put("titles", JSONObject()), t0).fetch)
        assertTrue(PsnSchedule.decide(st("junk"), t0).fetch)
    }

    @Test fun scheduleSkipsThenFetchesAtThreeHoursLessTolerance() {
        assertFalse(PsnSchedule.decide(st(last), at(0, 0)).fetch)
        assertFalse(PsnSchedule.decide(st(last), at(1, 0)).fetch)
        val d = PsnSchedule.decide(st(last), at(2, 39))
        assertFalse(d.fetch); assertEquals(at(3, 0), d.nextAfter)
        assertTrue(PsnSchedule.decide(st(last), at(2, 40)).fetch)   // 3 h - 20 min
        assertTrue(PsnSchedule.decide(st(last), at(2, 50)).fetch)   // an early job in the flex window
        assertTrue(PsnSchedule.decide(st(last), at(5, 0)).fetch)
    }

    @Test fun scheduleClockWentBack() {
        assertTrue(PsnSchedule.decide(st(last), at(0, 0).minusSeconds(3600)).fetch)
        assertFalse(PsnSchedule.decide(st(last), at(0, 0).minusSeconds(60)).fetch)
    }

    @Test fun scheduleForceOverride() {
        assertTrue(PsnSchedule.decide(st(last, true), at(0, 1)).fetch)
        assertFalse(PsnSchedule.decide(st(last, false), at(0, 1)).fetch)
        val forced = PsnSchedule.withForceNext(st(last))
        assertTrue(PsnSchedule.decide(forced, at(0, 1)).fetch)
        assertEquals("forced", PsnSchedule.decide(forced, at(0, 1)).reason)
        assertTrue(PsnSchedule.decide(PsnSchedule.withForceNext(null), t0).fetch)
        // A successful fetch stamps the time and drops the flag, so the next hourly run skips again.
        val after = PsnSchedule.stamped(JSONObject(forced.toString()), at(0, 1))
        assertFalse(after.has("force_next"))
        assertEquals(at(0, 1), PsnSchedule.titlesAt(after))
        assertFalse(PsnSchedule.decide(after, at(1, 1)).fetch)
        // withForceNext doesn't mutate its input.
        val orig = st(last); PsnSchedule.withForceNext(orig); assertFalse(orig.has("force_next"))
    }
}

private typealias TitleList = List<PsnTitle>
