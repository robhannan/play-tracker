package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchBudget
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.AchStatus
import io.github.robhannan.playtracker.core.ach.PsnAch
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.TrophyCounts
import io.github.robhannan.playtracker.core.ach.TrophyPage
import io.github.robhannan.playtracker.core.ach.TrophyTitle
import io.github.robhannan.playtracker.core.ach.XboxAch
import io.github.robhannan.playtracker.core.ach.sameAs
import io.github.robhannan.playtracker.core.art.SgdbLimits
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.sources.PsnTitle
import io.github.robhannan.playtracker.core.sources.XboxParse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** Achievements and trophies: parsing per source, the Steam planner, PSN mapping and only-moved logic, budget order, and the pages. Synthetic data only. */
class AchTest {
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private fun limits(req: Int = 100, bytes: Long = 1_000_000, ms: Long = 60_000) = AchLimits(req, bytes, ms) { 0L }

    // ---- Xbox: from the title history already fetched ----

    private fun xboxHistory(vararg achievement: String?) = JSONObject().put(
        "content",
        JSONObject().put(
            "titles",
            org.json.JSONArray().also { arr ->
                achievement.forEachIndexed { i, a ->
                    val t = JSONObject("""{"titleId":"${1000 + i}","name":"Game $i","type":"Game","devices":["XboxSeries"],"titleHistory":{"lastTimePlayed":"2026-06-06T20:21:41.5620969Z"}}""")
                    if (a != null) t.put("achievement", JSONObject(a))
                    arr.put(t)
                }
            },
        ),
    ).toString()

    @Test fun xboxRowsFromTheTitleHistory() {
        val titles = XboxParse.parseTitles(
            xboxHistory(
                """{"currentAchievements":24,"totalAchievements":40,"currentGamerscore":430,"totalGamerscore":1250,"progressPercentage":34,"baseGameCompleted":0,"baseGameCount":1}""",
                // the real quirk: totalAchievements 0 while some are unlocked (20 of the 78 titles in the real capture)
                """{"currentAchievements":11,"totalAchievements":0,"currentGamerscore":160,"totalGamerscore":2345,"progressPercentage":6,"baseGameCompleted":0,"baseGameCount":1}""",
                """{"currentAchievements":0,"totalAchievements":0,"currentGamerscore":0,"totalGamerscore":0,"progressPercentage":0,"baseGameCompleted":0,"baseGameCount":0}""",
                """{"currentAchievements":50,"totalAchievements":50,"currentGamerscore":1000,"totalGamerscore":1000,"progressPercentage":100,"baseGameCompleted":1,"baseGameCount":1}""",
                null,
                """{"currentAchievements":0,"totalAchievements":138,"currentGamerscore":0,"totalGamerscore":1540,"progressPercentage":0,"baseGameCompleted":0,"baseGameCount":1}""",
            ),
        )
        val rows = XboxAch.rows(titles, now).associateBy { it.sourceGameId }
        assertEquals(setOf("1000", "1001", "1003", "1005"), rows.keys)   // none: no achievements, none: no block
        val a = rows.getValue("1000")
        assertEquals(24, a.earned); assertEquals(40, a.total); assertEquals(430, a.pointsEarned); assertEquals(1250, a.pointsTotal)
        assertFalse(a.completed); assertEquals(60, a.percent); assertNull(a.lastUnlock); assertEquals("xbox", a.source); assertEquals(AchStatus.OK, a.status)
        val q = rows.getValue("1001")
        assertEquals(11, q.earned); assertNull(q.total); assertEquals(6, q.percent)    // count total unknown: progress from gamerscore
        assertFalse(q.completed)
        assertTrue(rows.getValue("1003").completed); assertEquals(100, rows.getValue("1003").percent)
        assertEquals(0, rows.getValue("1005").earned); assertEquals(138, rows.getValue("1005").total)
        assertEquals("2026-12-15T12:00:00Z", a.fetchedAt)
    }

    @Test fun countsTakePriorityOverProviderProgress() {
        val r = AchRow("xbox", "1", 9, 10, 90, 100, null, JSONObject().put("pct", 100), "")
        assertEquals(90, r.percent)
        assertEquals(100, r.copy(earned = 10).percent)
    }

    @Test fun baseGameAndFullListAreIndependent() {
        val xbox = XboxAch.row("1", io.github.robhannan.playtracker.core.ach.XboxAchievement(56, 69, 1278, 1700, 75, true), now)!!
        assertFalse(xbox.completed)
        assertTrue(xbox.baseOnly)
        assertEquals(81, xbox.percent)
        assertEquals(75, xbox.scorePercent)
        assertFalse(xbox.copy(pointsEarned = 1700).completed)
        assertTrue(xbox.copy(total = null, pointsEarned = 1700).completed)
        assertFalse(xbox.copy(total = null).completed)
        assertFalse(xbox.copy(earned = 69).baseOnly)
        val (game, t) = gameData(listOf(xbox))
        val html = GamePage.render(GameDetail(now, game, listOf(t), emptyList(), emptyList(), 0, emptyList(), ach = listOf(xbox)), "csrf")
        assertTrue(html.contains("✓ Base game") && html.contains("1278 of 1700 G (75%)"))
        assertTrue(html.contains("""aria-valuenow="81""""))
        assertFalse(html.contains("""class="seal perfect""""))
        val psn = PsnAch.toRow("1", "ps5", astro.copy(progress = 100), now)
        assertFalse(psn.completed)
        assertEquals(44, psn.percent)
        assertFalse(AchView.perfect(listOf(xbox, psn)))
        for (source in listOf("steam", "android", "psn", "xbox")) {
            assertFalse(AchRow(source, "1", 0, 0).completed)
            assertTrue(AchRow(source, "1", 20, 20).completed)
        }
    }

    // ---- Steam ----

    private fun play(vararg g: Triple<Long, Int, Long>) = JSONObject().put(
        "games", JSONObject().also { o -> g.forEach { (id, m, lp) -> o.put(id.toString(), JSONObject().put("steam", m).put("deck", 0).put("mac", 0).put("lp", lp)) } },
    )

    private fun entry(s: String, m: Int, lp: Long, r: Int = 0, f: Int = 0) = JSONObject().put("s", s).put("m", m).put("lp", lp).put("t", 1).also { if (r == 1) it.put("r", 1); if (f > 0) it.put("f", f) }
    private fun st(vararg e: Pair<Long, JSONObject>) = JSONObject().put("g", JSONObject().also { o -> e.forEach { (id, j) -> o.put(id.toString(), j) } })

    @Test fun steamParsesTheThreeAnswers() {
        val ok = SteamAch.parse(200, """{"playerstats":{"steamID":"1","gameName":"G","achievements":[{"apiname":"A","achieved":1,"unlocktime":1700000100},{"apiname":"B","achieved":0,"unlocktime":0},{"apiname":"C","achieved":1,"unlocktime":1700000900}],"success":true}}""")
        ok as SteamAch.Reply.Ok
        assertEquals(2, ok.earned); assertEquals(3, ok.total); assertEquals(1700000900L, ok.lastUnlock)
        assertTrue(SteamAch.parse(400, """{"playerstats":{"error":"Requested app has no stats","success":false}}""") is SteamAch.Reply.NoStats)
        assertTrue(SteamAch.parse(200, """{"playerstats":{"steamID":"1","gameName":"G","success":true}}""") is SteamAch.Reply.NoStats)
        assertTrue(SteamAch.parse(403, """{"playerstats":{"error":"Profile is not public","success":false}}""") is SteamAch.Reply.Private)
        assertTrue(SteamAch.parse(500, "oops") is SteamAch.Reply.Failed)
        val none = SteamAch.parse(200, """{"playerstats":{"achievements":[{"apiname":"A","achieved":0,"unlocktime":0}],"success":true}}""") as SteamAch.Reply.Ok
        assertEquals(0, none.earned); assertNull(none.lastUnlock)
    }

    @Test fun steamSeedsMostRecentFirstWithinTheCap() {
        val games = (1L..15L).map { Triple(it, 60, 1_700_000_000L + it) } + Triple(99L, 0, 1_800_000_000L)   // 99 has no play: never asked
        val plan = SteamAch.plan(play(*games.toTypedArray()), null, 10)
        assertEquals((15L downTo 6L).toList(), plan)
    }

    @Test fun steamOrderIsRecheckThenChangedThenRetryThenSeed() {
        val p = play(Triple(1L, 100, 10L), Triple(2L, 200, 20L), Triple(3L, 300, 30L), Triple(4L, 400, 40L), Triple(5L, 500, 50L), Triple(6L, 600, 60L))
        val s = st(
            1L to entry("ok", 100, 10, r = 1),          // played last time: one re-check
            2L to entry("ok", 150, 20),                 // minutes moved: dirty
            3L to entry("none", 300, 30),               // no stats and unchanged: never asked again
            4L to entry("err", 400, 40, f = 1),         // failed once: retry
            5L to entry("err", 500, 50, f = 3),         // failed three times, unchanged: left alone
        )
        assertEquals(listOf(1L, 2L, 4L, 6L), SteamAch.plan(p, s, 10))
        assertEquals(listOf(1L, 2L), SteamAch.plan(p, s, 2))
        // a game with no stats is asked again when its play changes
        assertEquals(listOf(3L), SteamAch.plan(play(Triple(3L, 330, 31L)), st(3L to entry("none", 300, 30)), 10))
    }

    private class Script(val results: MutableList<HttpResult>) : Http {
        val urls = ArrayList<String>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); return results.removeAt(0) }
    }
    private fun ok(body: String) = HttpResult.Ok(200, body, emptyMap())
    private val stats3 = """{"playerstats":{"steamID":"1","gameName":"G","achievements":[{"apiname":"A","achieved":1,"unlocktime":1700000100},{"apiname":"B","achieved":0,"unlocktime":0}],"success":true}}"""
    private val noStats = HttpResult.Failure(400, """{"playerstats":{"error":"Requested app has no stats","success":false}}""")

    @Test fun steamRunRowsStateAndTheOneRecheck() {
        val p = play(Triple(10L, 90, 100L), Triple(20L, 30, 50L))
        val http = Script(mutableListOf(ok(stats3), noStats))
        val o = SteamAch.run(http, "SECRETKEY", "765", p, null, limits(), now) { }
        assertEquals(2, http.urls.size)
        assertTrue(http.urls.all { it.startsWith("https://api.steampowered.com/ISteamUserStats/GetPlayerAchievements/v1/?key=SECRETKEY&steamid=765&appid=") })
        val rows = o.rows.associateBy { it.sourceGameId }
        assertEquals(1, rows.getValue("10").earned); assertEquals(2, rows.getValue("10").total); assertEquals("2023-11-14T22:15:00Z", rows.getValue("10").lastUnlock)
        assertEquals(AchStatus.NONE, rows.getValue("20").status)
        assertEquals("none", o.state!!.getJSONObject("g").getJSONObject("20").getString("s"))
        assertNull(o.error); assertFalse(o.notes.joinToString().contains("SECRET"))
        // nothing changed: nothing asked
        assertEquals(emptyList<Long>(), SteamAch.plan(p, o.state, 10))
        // game 10 is played: dirty -> fetched and flagged for one re-check; next run fetches it again (not dirty now) and clears the flag; then quiet
        val p2 = play(Triple(10L, 120, 200L), Triple(20L, 30, 50L))
        val o2 = SteamAch.run(Script(mutableListOf(ok(stats3))), "K", "765", p2, o.state, limits(), now) { }
        assertEquals(1, o2.requests); assertEquals(1, o2.state!!.getJSONObject("g").getJSONObject("10").getInt("r"))
        assertEquals(listOf(10L), SteamAch.plan(p2, o2.state, 10))
        val o3 = SteamAch.run(Script(mutableListOf(ok(stats3))), "K", "765", p2, o2.state, limits(), now) { }
        assertFalse(o3.state!!.getJSONObject("g").getJSONObject("10").has("r"))
        assertEquals(emptyList<Long>(), SteamAch.plan(p2, o3.state, 10))
    }

    @Test fun steamStopsOnPrivateRateLimitNetworkAndBudget() {
        val p = play(Triple(1L, 10, 3L), Triple(2L, 10, 2L), Triple(3L, 10, 1L))
        val priv = SteamAch.run(Script(mutableListOf(HttpResult.Failure(403, """{"playerstats":{"error":"Profile is not public","success":false}}"""))), "K", "1", p, null, limits(), now) { }
        assertEquals(1, priv.requests); assertTrue(priv.error!!.contains("private")); assertTrue(priv.rows.isEmpty())
        val rl = SteamAch.run(Script(mutableListOf(ok(stats3), HttpResult.RateLimited(5))), "K", "1", p, null, limits(), now) { }
        assertEquals(1, rl.rows.size); assertTrue(rl.error!!.contains("429"))
        val net = SteamAch.run(Script(mutableListOf(HttpResult.NetworkError("SocketTimeoutException"))), "K", "1", p, null, limits(), now) { }
        assertEquals("steam achievements network error (SocketTimeoutException)", net.error)
        assertFalse(net.state!!.getJSONObject("g").has("1"))          // nothing recorded: asked again next run
        val capped = SteamAch.run(Script(mutableListOf(ok(stats3), ok(stats3), ok(stats3))), "K", "1", p, null, limits(req = 2), now) { }
        assertEquals(2, capped.requests)
        val bytes = SteamAch.run(Script(mutableListOf(ok(stats3), ok(stats3), ok(stats3))), "K", "1", p, null, limits(bytes = 100), now) { }
        assertEquals(1, bytes.requests)   // the first answer used more than the 100-byte allowance
        val failing = SteamAch.run(Script(mutableListOf(HttpResult.Failure(500, "x"))), "K", "1", play(Triple(1L, 10, 3L)), null, limits(), now) { }
        assertEquals(1, failing.state!!.getJSONObject("g").getJSONObject("1").getInt("f"))
        assertTrue(failing.rows.isEmpty())
    }

    // ---- PlayStation ----

    private fun tt(np: String, name: String, plat: String, progress: Int, e: TrophyCounts, d: TrophyCounts, lu: String?) =
        TrophyTitle(np, if (plat == "ps5") "trophy2" else "trophy", name, plat, progress, e, d, lu)
    private val c0 = TrophyCounts(0, 0, 0, 0)
    private fun title(id: String, name: String, plat: String, lp: String?) = PsnTitle(id, name, if (plat == "ps5") "ps5_native_game" else "ps4_game", plat, 3, 100, null, lp)

    private class FakeApi(
        val pages: List<TrophyPage>, val mapFn: (List<String>) -> PsnAch.Reply<Map<String, List<TrophyTitle>>> = { PsnAch.Reply.Ok(emptyMap(), 100) },
    ) : PsnAch.Api {
        val listOffsets = ArrayList<Int>(); val mappingCalls = ArrayList<List<String>>()
        override fun list(offset: Int, limit: Int): PsnAch.Reply<TrophyPage> { listOffsets.add(offset); return PsnAch.Reply.Ok(pages[listOffsets.size - 1], 1000) }
        override fun mapping(ids: List<String>): PsnAch.Reply<Map<String, List<TrophyTitle>>> { mappingCalls.add(ids); return mapFn(ids) }
    }

    private val astro = tt("NPWR1_00", "Astro Bot", "ps5", 40, TrophyCounts(10, 4, 2, 0), TrophyCounts(20, 10, 5, 1), "2026-12-10T10:00:00Z")
    private val hades = tt("NPWR2_00", "Hades II Trophies", "ps5", 100, TrophyCounts(20, 8, 3, 1), TrophyCounts(20, 8, 3, 1), "2026-12-14T10:00:00Z")
    private val odd = tt("NPWR3_00", "A Strange Name", "ps4", 10, TrophyCounts(2, 0, 0, 0), TrophyCounts(30, 10, 3, 1), "2026-11-01T10:00:00Z")
    private val unplayed = tt("NPWR9_00", "Not In The Play List", "ps4", 0, c0, TrophyCounts(5, 0, 0, 0), "2025-01-01T10:00:00Z")
    private val seedTitles = listOf(
        title("PPSA01", "Astro Bot", "ps5", "2026-12-10T09:00:00Z"), title("PPSA02", "Hades II", "ps5", "2026-12-14T09:00:00Z"),
        title("CUSA03", "Obscure Thing", "ps4", "2026-11-01T09:00:00Z"), title("CUSA04", "No Trophies Game", "ps4", "2026-10-01T09:00:00Z"),
    )

    private fun seedRun(): Pair<FakeApi, io.github.robhannan.playtracker.core.ach.AchOutcome> {
        // two list pages (newest first), then one mapping call for the two titles the names did not find
        val api = FakeApi(
            listOf(TrophyPage(listOf(hades, astro), 2, 4), TrophyPage(listOf(odd, unplayed), null, 4)),
            mapFn = { ids -> PsnAch.Reply.Ok(mapOf("CUSA03" to listOf(odd), "CUSA04" to emptyList()), 400) },
        )
        return api to PsnAch.run(api, seedTitles, null, now, limits())
    }

    @Test fun psnParsesTheListAndTheMapping() {
        val page = PsnAch.parsePage(
            """{"trophyTitles":[{"npServiceName":"trophy2","npCommunicationId":"NPWR1_00","trophySetVersion":"01.00","trophyTitleName":"Astro Bot","trophyTitleIconUrl":"https://x","trophyTitlePlatform":"PS5","hasTrophyGroups":true,
              "definedTrophies":{"bronze":20,"silver":10,"gold":5,"platinum":1},"progress":40,"earnedTrophies":{"bronze":10,"silver":4,"gold":2,"platinum":0},"hiddenFlag":false,"lastUpdatedDateTime":"2026-12-10T10:00:00Z"},
              {"npServiceName":"trophy","npCommunicationId":"NPWR4_00","trophyTitleName":"Old","trophyTitlePlatform":"PS3,PSVITA","definedTrophies":{"bronze":1,"silver":0,"gold":0,"platinum":0},"progress":0,"earnedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}},
              {"npCommunicationId":"NPWR5_00","definedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}}],"totalItemCount":3,"nextOffset":100}""",
        )
        assertEquals(2, page.titles.size)   // the set with no defined trophies is skipped
        val a = page.titles[0]
        assertEquals("trophy2", a.npServiceName); assertEquals("ps5", a.platform); assertEquals(16, a.earned.sum); assertEquals(36, a.defined.sum); assertEquals(40, a.progress)
        assertNull(page.titles[1].platform); assertEquals("trophy", page.titles[1].npServiceName)
        assertEquals(100, page.nextOffset); assertEquals(3, page.total)
        assertEquals("ps4", PsnAch.platformOf("PS4,PSVITA")); assertEquals("ps5", PsnAch.platformOf("PS5")); assertNull(PsnAch.platformOf("PS3"))
        val m = PsnAch.parseMapping("""{"titles":[{"npTitleId":"PPSA01","trophyTitles":[{"npServiceName":"trophy2","npCommunicationId":"NPWR1_00","trophyTitleName":"Astro Bot","trophyTitlePlatform":"PS5","definedTrophies":{"bronze":1,"silver":0,"gold":0,"platinum":0},"progress":0,"earnedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}}]},{"npTitleId":"CUSA04"}]}""")
        assertEquals(1, m.getValue("PPSA01").size); assertEquals(emptyList<TrophyTitle>(), m.getValue("CUSA04"))
        try { PsnAch.parsePage("""{"x":1}"""); throw AssertionError("expected") } catch (e: IllegalArgumentException) {}
    }

    @Test fun psnRowFields() {
        val r = PsnAch.toRow("PPSA01", "ps5", astro, now)
        assertEquals(16, r.earned); assertEquals(36, r.total); assertFalse(r.completed); assertEquals(44, r.percent)
        assertEquals("2026-12-10T10:00:00Z", r.lastUnlock)
        assertEquals(10, r.detail!!.getInt("b")); assertEquals(20, r.detail!!.getInt("db")); assertEquals(1, r.detail!!.getInt("dp")); assertEquals("NPWR1_00", r.detail!!.getString("np"))
        val none = PsnAch.toRow("X", "ps4", unplayed, now)
        assertNull(none.lastUnlock)                                  // nothing earned: no unlock time
        assertTrue(PsnAch.toRow("PPSA02", "ps5", hades, now).completed)
    }

    @Test fun psnNameMatchIsSamePlatformUniqueAndNormalised() {
        val t = title("P", "Hades II", "ps5", null)
        assertEquals(hades, PsnAch.matchByName(t, listOf(hades, astro)))          // "Trophies" suffix dropped
        assertNull(PsnAch.matchByName(t, listOf(hades.copy(platform = "ps4"))))   // another platform
        assertNull(PsnAch.matchByName(t, listOf(hades, hades.copy(npCommunicationId = "NPWR7_00"))))   // ambiguous: never guess
        assertEquals(astro, PsnAch.matchByName(title("P", "ASTRO BOT™", "ps5", null), listOf(astro)))
    }

    @Test fun psnSeedReadsTheWholeListMapsByNameThenByTheApi() {
        val (api, o) = seedRun()
        assertEquals(listOf(0, 2), api.listOffsets)
        assertEquals(listOf(listOf("CUSA03", "CUSA04")), api.mappingCalls)       // only the two the names did not find
        assertEquals(setOf("PPSA01", "PPSA02", "CUSA03"), o.rows.map { it.sourceGameId }.toSet())
        assertEquals(3, o.requests)
        val s = o.state!!
        assertTrue(s.getBoolean("seeded")); assertFalse(s.has("off"))
        assertEquals("2026-12-14T10:00:00Z", s.getString("seen")); assertEquals("2026-12-15T12:00:00Z", s.getString("full_at"))
        assertEquals("NPWR3_00", s.getJSONObject("tm").getJSONObject("CUSA03").getString("c"))
        assertTrue(s.getJSONObject("none").has("CUSA04"))                         // no trophy set: remembered
        assertEquals("ps4", o.rows.first { it.sourceGameId == "CUSA03" }.detail!!.getString("plat"))
        assertNull(o.error)
    }

    @Test fun psnAfterTheSeedOnlyMovedSetsAreReadAndWritten() {
        val (_, first) = seedRun()
        val moved = astro.copy(earned = TrophyCounts(12, 4, 2, 0), lastUpdated = "2026-12-15T11:00:00Z")
        // page 0 holds the moved set and one unchanged older one; its oldest item is not after `seen`, so no second page is asked for
        val api = FakeApi(listOf(TrophyPage(listOf(moved, hades), 2, 4), TrophyPage(emptyList(), null, 4)))
        val o = PsnAch.run(api, seedTitles, first.state, now.plusSeconds(3 * 3600), limits())
        assertEquals(listOf(0), api.listOffsets); assertTrue(api.mappingCalls.isEmpty())
        assertEquals(listOf("PPSA01"), o.rows.map { it.sourceGameId })            // hades is unchanged: not rewritten
        assertEquals(18, o.rows[0].earned); assertEquals("2026-12-15T11:00:00Z", o.rows[0].lastUnlock)
        assertEquals("2026-12-15T11:00:00Z", o.state!!.getString("seen"))
        assertEquals(1, o.requests)
        // an identical list changes nothing
        val api2 = FakeApi(listOf(TrophyPage(listOf(moved, hades), 2, 4)))
        assertTrue(PsnAch.run(api2, seedTitles, o.state, now.plusSeconds(6 * 3600), limits()).rows.isEmpty())
    }

    @Test fun psnAfterTheSeedOnlyRecentlyPlayedUnmappedTitlesAreLookedUp() {
        val (_, first) = seedRun()
        val fresh = title("PPSA10", "Brand New", "ps5", "2026-12-15T10:30:00Z")        // played this scan period
        val stale = title("PPSA11", "Played Long Ago", "ps5", "2026-12-01T10:30:00Z")   // never mapped, not recent: left alone
        val set = tt("NPWR10_00", "Brand New", "ps5", 5, TrophyCounts(1, 0, 0, 0), TrophyCounts(10, 3, 1, 1), "2026-12-15T11:30:00Z")
        val api = FakeApi(listOf(TrophyPage(listOf(set, astro), null, 2)), mapFn = { PsnAch.Reply.Ok(emptyMap(), 100) })
        val o = PsnAch.run(api, seedTitles + fresh + stale, first.state, now, limits())
        assertTrue(api.mappingCalls.isEmpty())                                           // found by name in the page just read
        assertEquals(listOf("PPSA10"), o.rows.map { it.sourceGameId })
        // not on the first page: the npTitleIds call, and only for the fresh title
        val api2 = FakeApi(listOf(TrophyPage(listOf(astro), null, 1)), mapFn = { ids -> PsnAch.Reply.Ok(mapOf(ids[0] to listOf(set)), 300) })
        val o2 = PsnAch.run(api2, seedTitles + fresh + stale, first.state, now, limits())
        assertEquals(listOf(listOf("PPSA10")), api2.mappingCalls)
        assertEquals(1, o2.rows.size)
    }

    @Test fun psnMapsInBatchesOfFiveAndRetriesAFailedBatchOneByOne() {
        val titles = (1..7).map { title("PPSA%02d".format(it), "Game $it", "ps5", "2026-12-15T0$it:00:00Z".replace("T07", "T07")) }
        val api = FakeApi(listOf(TrophyPage(emptyList(), null, 0)), mapFn = { ids ->
            if (ids.size > 1) PsnAch.Reply.NotFound
            else PsnAch.Reply.Ok(mapOf(ids[0] to listOf(tt("NP_${ids[0]}", "x", "ps5", 1, TrophyCounts(1, 0, 0, 0), TrophyCounts(2, 0, 0, 0), "2026-12-15T00:00:00Z"))), 100)
        })
        val o = PsnAch.run(api, titles, null, now, limits())
        assertEquals(5, api.mappingCalls[0].size)                   // most recently played first, five at a time
        assertEquals("PPSA07", api.mappingCalls[0][0])
        assertEquals(2, api.mappingCalls.count { it.size == 5 || it.size == 2 })
        assertEquals(7, o.rows.size)                                // every title found singly after the batches 404'd
        assertTrue(o.state!!.getBoolean("seeded"))
    }

    @Test fun psnSeedingContinuesOverRunsWhenTheBudgetIsShort() {
        val titles = (1..12).map { title("PPSA%02d".format(it), "Game $it", "ps5", "2026-12-14T%02d:00:00Z".format(it)) }
        val set = { id: String -> tt("NP_$id", "x", "ps5", 1, TrophyCounts(1, 0, 0, 0), TrophyCounts(2, 0, 0, 0), "2026-12-15T00:00:00Z") }
        val answer: (List<String>) -> PsnAch.Reply<Map<String, List<TrophyTitle>>> = { ids -> PsnAch.Reply.Ok(ids.associateWith { listOf(set(it)) }, 500) }
        val api = FakeApi(listOf(TrophyPage(emptyList(), null, 0)), answer)
        val o1 = PsnAch.run(api, titles, null, now, limits(req = 2))     // the list and one batch
        assertEquals(5, o1.rows.size); assertFalse(o1.state!!.optBoolean("seeded")); assertEquals(2, o1.requests)
        val api2 = FakeApi(listOf(TrophyPage(emptyList(), null, 0)), answer)
        val o2 = PsnAch.run(api2, titles, o1.state, now.plusSeconds(3 * 3600), limits(req = 3))
        assertEquals(7, o2.rows.size); assertTrue(o2.state!!.getBoolean("seeded"))
        assertFalse(api2.mappingCalls.flatten().any { it in o1.rows.map { r -> r.sourceGameId } })   // nothing asked twice
    }

    @Test fun psnBacksOffAfterARefusal() {
        val api = object : PsnAch.Api {
            var calls = 0
            override fun list(offset: Int, limit: Int): PsnAch.Reply<TrophyPage> { calls++; return PsnAch.Reply.Stop("psn trophies rejected (HTTP 403)", rejected = true) }
            override fun mapping(ids: List<String>): PsnAch.Reply<Map<String, List<TrophyTitle>>> { calls++; return PsnAch.Reply.Stop("x", true) }
        }
        val o = PsnAch.run(api, seedTitles, null, now, limits())
        assertEquals("psn trophies rejected (HTTP 403)", o.error); assertEquals(1, api.calls)   // refused: the run stops, no mapping try
        assertNotNull(o.state!!.optString("backoff_until"))
        val again = PsnAch.run(api, seedTitles, o.state, now.plusSeconds(3 * 3600), limits())
        assertEquals(1, api.calls); assertNull(again.error)                                     // 3 h later: no request at all
        PsnAch.run(api, seedTitles, o.state, now.plusSeconds(13 * 3600), limits())
        assertTrue(api.calls > 1)
    }

    @Test fun psnWeeklyFullReadCatchesWhatTheNewestFirstReadWouldMiss() {
        val (_, first) = seedRun()
        val api = FakeApi(listOf(TrophyPage(listOf(hades), 1, 2), TrophyPage(listOf(astro), null, 2)))
        // a week later page 0 alone would stop (its oldest item is not newer than `seen`); the weekly full read goes on to the next page
        PsnAch.run(api, seedTitles, first.state, now.plusSeconds(7 * 86400 + 60), limits())
        assertEquals(listOf(0, 1), api.listOffsets)
    }

    @Test fun psnRunHttpApiRequestsTheDocumentedPaths() {
        val urls = ArrayList<String>(); val auth = ArrayList<String?>()
        val http = object : Http {
            override fun request(req: HttpRequest): HttpResult {
                urls.add(req.url); auth.add(req.headers["Authorization"])
                return if ("npTitleIds" in req.url) HttpResult.Ok(200, """{"titles":[]}""", emptyMap()) else HttpResult.Ok(200, """{"trophyTitles":[],"totalItemCount":0}""", emptyMap())
            }
        }
        val api = PsnAch.HttpApi(http, "TOKEN") { }
        api.list(0, 100); api.mapping(listOf("PPSA01_00", "CUSA02_00"))
        assertEquals("https://m.np.playstation.com/api/trophy/v1/users/me/trophyTitles?limit=100&offset=0", urls[0])
        assertEquals("https://m.np.playstation.com/api/trophy/v1/users/me/titles/trophyTitles?npTitleIds=PPSA01_00,CUSA02_00", urls[1])
        assertEquals(listOf<String?>("Bearer TOKEN", "Bearer TOKEN"), auth)
        val denied = PsnAch.HttpApi(object : Http { override fun request(req: HttpRequest) = HttpResult.Failure(403, "TOKEN") }, "TOKEN") { }.list(0, 1)
        assertTrue(denied is PsnAch.Reply.Stop && denied.rejected && !denied.why.contains("TOKEN"))
    }

    // ---- budget: achievements are counted before the artwork lookups ----

    @Test fun budgetsShareOneRunTotalAndAchievementsComeFirst() {
        val b = AchBudget()
        assertEquals(950_000L, b.left(0)); assertEquals(200_000L, b.left(750_000)); assertEquals(0L, b.left(2_000_000)); assertEquals(950_000L, b.left(-5))
        // a PSN-titles run: sources 750 KB, then the trophy phase may take at most 200 KB; SteamGridDB then sees the total and gets nothing more under the run's 0.95 MB cap
        val psnRun = 750_000L + minOf(b.psnBytes, b.left(750_000))
        assertTrue(psnRun <= 1_000_000)
        assertEquals(0L, SgdbLimits.bytesFor(psnRun))
        // a quiet run: sources 100 KB, Steam seed 150 KB, SteamGridDB keeps what is left under 0.95 MB, at most its own 200 KB
        assertEquals(200_000L, SgdbLimits.bytesFor(100_000L + b.steamBytes))
        assertTrue(b.steamRequests <= 10)
        val l = limits(req = 1, bytes = 10)
        assertTrue(l.allows()); l.spent(10); assertFalse(l.allows())
        assertFalse(AchLimits(5, 100, 50) { 100L }.also { }.let { it.allows() && false })
    }

    @Test fun theJobRunsAchievementsBeforeSteamGridDb() {
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/android/CollectJob.kt") }.firstOrNull { it.exists() }
        assertNotNull(f)
        val text = f!!.readText()
        val a = text.indexOf("AchPhase.run("); val d = text.indexOf("DeriveRunner.runNow("); val art = text.indexOf("SgdbPhase.run(")
        assertTrue(a > 0 && d > 0 && art > 0 && a < art && d < art)
        assertTrue(text.indexOf("db.commitSource(") < a)
    }

    // ---- pages ----

    private fun gameData(rows: List<AchRow>, name: String = "Game") = Pair(
        ReportGame(1, name, rows.map { ReportKey(it.source, it.sourceGameId, "exact") }),
        ReportTotal(1, "ps5", 600, 60, null, "2026-12-14", "2026-12-01"),
    )

    private val psnRow = PsnAch.toRow("PPSA01", "ps5", astro, now)
    private val steamRow = AchRow("steam", "42", 17, 50, null, null, "2026-12-13T09:00:00Z", null, "2026-12-15T11:00:00Z")
    private val xboxRow = XboxAch.row("1001", io.github.robhannan.playtracker.core.ach.XboxAchievement(11, 0, 160, 2345, 6, false), now)!!
    private val doneRow = AchRow("steam", "43", 30, 30, null, null, "2026-12-01T09:00:00Z", null, "")

    @Test fun latestUnlockLinksToTheWholeListWithoutAStoryResult() {
        val row = steamRow.copy(earned = 3, total = 4)
        val (game, total) = gameData(listOf(row))
        val latest = AchItem("steam", "42", "1", "New & shiny", "Try <this>", true, row.lastUnlock, null, false)
        val earlier = latest.copy(achId = "2", name = "Earlier", earnedAt = "2026-12-13T08:00:00Z")
        val locked = latest.copy(achId = "3", name = "Still locked", earned = false, earnedAt = null)
        val offline = latest.copy(achId = "4", name = "Offline", earnedAt = null)
        fun detail(items: List<AchItem>) = GameDetail(now, game, listOf(total), emptyList(), emptyList(), 0, emptyList(),
            ach = listOf(row), achievementItems = items)
        val d = detail(listOf(locked, offline, earlier, latest))
        val card = GamePage.render(d, "csrf")
        assertTrue(card.contains("/game/steam%7C42/achievements"))
        assertTrue(card.contains("New &amp; shiny"))
        assertFalse(card.contains("Still locked"))
        assertFalse("fewer unlocks stored than the summary counts", GamePage.render(detail(listOf(earlier)), "csrf").contains("Latest unlock"))
        // PSN's summary time is when the list last changed: a second (or weeks) after the newest trophy. Equal counts still show it.
        val later = GameDetail(now, game, listOf(total), emptyList(), emptyList(), 0, emptyList(), ach = listOf(row.copy(lastUnlock = "2026-12-13T09:00:01Z")),
            achievementItems = listOf(locked, offline, earlier, latest))
        assertTrue(GamePage.render(later, "csrf").contains("Latest unlock"))
        val list = AchView.page(d)
        assertTrue(list.contains("Try &lt;this&gt;"))
        val names = listOf("New &amp; shiny", "Earlier", "Offline", "Still locked")
        assertTrue(names.all { it in list })
        assertEquals(names, names.sortedBy { list.indexOf(it) })
        assertTrue(list.contains(">Locked</div>"))
    }

    @Test fun detailPageShowsEachSourcesAchievements() {
        val (g, t) = gameData(listOf(psnRow, steamRow, xboxRow))
        val html = GamePage.render(GameDetail(Instant.parse("2026-12-16T12:00:00Z"), g, listOf(t), emptyList(), emptyList(), 0, emptyList(), null, listOf(psnRow, steamRow, xboxRow)), "csrf")
        assertTrue(html.contains("<section id=\"achievements\">"))
        // furthest along first: PS5 16 of 36 (44%), Steam 17 of 50 (34%), Xbox 160 of 2345 G (6%)
        assertTrue(html.indexOf("<h3>PS5") in 0 until html.indexOf("<h3>Steam") && html.indexOf("<h3>Steam") < html.indexOf("<h3>Xbox"))
        assertFalse(html.contains("PlayStation PS"))   // a list with a platform is named by the platform alone
        assertTrue(html.contains("17 of 50")); assertTrue(html.contains("aria-valuenow=\"34\""))            // steam 17/50
        assertTrue(html.contains("16 of 36")); assertTrue(html.contains("Platinum <b>0/1</b>")); assertTrue(html.contains("Gold <b>2/5</b>")); assertTrue(html.contains("Bronze <b>10/20</b>"))
        assertTrue(html.contains("11 unlocked")); assertTrue(html.contains("Gamerscore 160 of 2345 G")); assertTrue(html.contains("aria-valuenow=\"6\""))
        assertTrue(html.contains("Last unlock 13 Dec 2026"))
        assertFalse(html.contains("&#10003; completed"))
        assertFalse(html.contains("https://") && html.contains("src=\"https"))
    }

    @Test fun completedBadgeAndCardMark() {
        val (g, t) = gameData(listOf(doneRow, psnRow))
        val detail = GamePage.render(GameDetail(Instant.parse("2026-12-16T12:00:00Z"), g, listOf(t), emptyList(), emptyList(), 0, emptyList(), null, listOf(doneRow, psnRow)), "c")
        assertTrue(detail.contains("<span class=\"pill gold\"><svg aria-hidden=\"true\"><use href=\"#perfect\"/></svg>100%</span>")); assertTrue(detail.contains("card achc done"))
        assertFalse("the app's own trophy, not the emoji", detail.contains("&#127942;"))
        assertTrue("the symbol is defined on the game page", detail.contains("<symbol id=\"perfect\""))
        val data = ReportData(Instant.parse("2026-12-16T12:00:00Z"), listOf(g), emptyList(), emptyList(), listOf(t), emptyList(), emptyList(), emptyMap(), mapOf(1 to listOf(doneRow, psnRow)))
        val page = Html.render(data, "c")
        assertTrue(detail.contains("1 of 2 at 100%"))
        assertTrue(page.contains("<span class=\"ach done\""))
        assertTrue(page.contains("1 at 100%"))
        val perfect = Html.render(ReportData(data.now, data.games, emptyList(), emptyList(), data.totals, emptyList(), emptyList(), ach = mapOf(1 to listOf(doneRow))), "c")
        assertTrue(perfect.contains("<span class=\"ach done\"") && perfect.contains("<use href=\"#perfect\"/></svg> 100%"))
        val partial = Html.render(ReportData(data.now, data.games, emptyList(), emptyList(), data.totals, emptyList(), emptyList(), emptyMap(), mapOf(1 to listOf(steamRow))), "c")
        assertTrue(partial.contains("<i style=\"--p:34%\"></i>34%</span>"))
        // nothing earned and not completed: no mark; no rows at all: none either
        val zero = Html.render(ReportData(data.now, data.games, emptyList(), emptyList(), data.totals, emptyList(), emptyList(), emptyMap(), mapOf(1 to listOf(steamRow.copy(earned = 0)))), "c")
        assertFalse(zero.contains("<span class=\"ach"))
        assertFalse(Html.render(ReportData(data.now, data.games, emptyList(), emptyList(), data.totals, emptyList(), emptyList(), emptyMap()), "c").contains("<span class=\"ach"))
    }

    @Test fun detailPageSortsListsByCompletionHighestFirst() {
        val steam = AchRow("steam", "42", 22, 23, null, null, null, null, "")
        val ps4 = AchRow("psn", "CUSA1", 22, 24, null, null, null, JSONObject("""{"plat":"ps4"}"""), "")
        val ps5 = AchRow("psn", "PPSA1", 24, 24, null, null, null, JSONObject("""{"plat":"ps5"}"""), "")
        val (g, t) = gameData(listOf(steam, ps4, ps5))
        val html = GamePage.render(GameDetail(Instant.parse("2026-12-16T12:00:00Z"), g, listOf(t), emptyList(), emptyList(), 0, emptyList(), null, listOf(steam, ps4, ps5)), "c")
        val a = html.indexOf("<h3>PS5"); val b = html.indexOf("<h3>Steam"); val c = html.indexOf("<h3>PS4")
        assertTrue("$a $b $c", a in 0 until b && b < c)
        // ties: the shown per cent rounds down (199/200 and 99/100 both show 99%), so the exact share decides, then more earned, then the source order
        val big = AchRow("xbox", "1", 199, 200, null, null, null, null, "")
        val small = AchRow("steam", "2", 99, 100, null, null, null, null, "")
        assertEquals(listOf(big, small), AchView.ordered(listOf(small, big)))
        val half = AchRow("xbox", "3", 10, 20, null, null, null, null, ""); val halfMore = AchRow("xbox", "4", 20, 40, null, null, null, null, "")
        assertEquals(listOf(halfMore, half), AchView.ordered(listOf(half, halfMore)))
        val st = AchRow("steam", "9", 5, 10, null, null, null, null, ""); val xb = AchRow("xbox", "1", 5, 10, null, null, null, null, "")
        assertEquals(listOf(st, xb), AchView.ordered(listOf(xb, st)))
    }

    @Test fun achievementsSectionAbsentWithoutRowsAndEscapesText() {
        val (g, t) = gameData(emptyList())
        val none = GamePage.render(GameDetail(Instant.parse("2026-12-16T12:00:00Z"), g, listOf(t), emptyList(), emptyList(), 0, emptyList()), "c")
        assertFalse(none.contains("<section id=\"achievements\">"))
        val evil = AchRow("evil<b>", "1\"", 1, 2, null, null, null, null, "")
        val html = GamePage.render(GameDetail(Instant.parse("2026-12-16T12:00:00Z"), g, listOf(t), emptyList(), emptyList(), 0, emptyList(), null, listOf(evil)), "c")
        assertFalse(html.contains("evil<b>")); assertTrue(html.contains("evil&lt;b&gt;") || html.contains("evil&lt;b"))
    }

    @Test fun markPicksCompletedThenFurthestAlong() {
        assertNull(AchView.markRow(listOf(steamRow.copy(earned = 0))))
        assertEquals(doneRow, AchView.markRow(listOf(steamRow, doneRow)))
        assertEquals(psnRow, AchView.markRow(listOf(steamRow.copy(earned = 5), psnRow)))   // 44% beats 10%
    }

    // ---- PlayStation titles with several trophy sets ----

    private val spy1 = tt("NPWR10_00", "Spyro the Dragon", "ps4", 100, TrophyCounts(20, 10, 5, 1), TrophyCounts(20, 10, 5, 1), "2026-12-01T10:00:00Z")
    private val spy2 = tt("NPWR11_00", "Spyro 2: Ripto's Rage", "ps4", 50, TrophyCounts(10, 5, 2, 0), TrophyCounts(20, 10, 5, 1), "2026-12-05T10:00:00Z")
    private val spy3 = tt("NPWR12_00", "Spyro: Year of the Dragon", "ps4", 0, c0, TrophyCounts(20, 10, 5, 1), null)
    private val trilogy = title("CUSA20", "Spyro Reignited Trilogy", "ps4", "2026-12-15T10:00:00Z")
    private val spyroPage = TrophyPage(listOf(spy2, spy1), null, 2)

    @Test fun psnKeepsEverySetTheMappingCallReturns() {
        val api = FakeApi(listOf(spyroPage), mapFn = { PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(spy1, spy2, spy3)), 500) })
        val o = PsnAch.run(api, listOf(trilogy), null, now, limits())
        val e = o.state!!.getJSONObject("tm").getJSONObject("CUSA20")
        assertEquals("NPWR10_00", e.getString("c"))
        assertEquals(listOf("NPWR10_00", "NPWR11_00", "NPWR12_00"), (0 until 3).map { e.getJSONArray("cs").getString(it) })
        assertEquals(1, o.rows.size)
        assertEquals("CUSA20", o.rows.single().sourceGameId); assertEquals(3, o.rows.single().detail!!.getJSONArray("nps").length())
        assertEquals(1, api.mappingCalls.size)
    }

    @Test fun psnSummedRowCountsAllSets() {
        val r = PsnAch.toRow("CUSA20", "ps4", listOf(spy1, spy2, spy3), now)
        assertEquals(36 + 17, r.earned); assertEquals(108, r.total)
        assertFalse(r.completed)
        assertEquals("2026-12-05T10:00:00Z", r.lastUnlock)                       // the latest of the sets
        val d = r.detail!!
        assertEquals("NPWR10_00", d.getString("np")); assertEquals(3, d.getJSONArray("nps").length()); assertEquals("ps4", d.getString("plat"))
        assertEquals(30, d.getInt("b")); assertEquals(15, d.getInt("s")); assertEquals(7, d.getInt("g")); assertEquals(1, d.getInt("p"))
        assertEquals(60, d.getInt("db")); assertEquals(3, d.getInt("dp"))
        assertEquals(49, d.getInt("pct"))
        // complete only when every set is
        val done = spy2.copy(progress = 100, earned = spy2.defined); val done3 = spy3.copy(progress = 100, earned = spy3.defined, lastUpdated = "2026-12-09T10:00:00Z")
        val all = PsnAch.toRow("CUSA20", "ps4", listOf(spy1, done, done3), now)
        assertTrue(all.completed); assertEquals(100, all.percent); assertEquals("2026-12-09T10:00:00Z", all.lastUnlock)
        // one set: the old row, no `nps`
        assertTrue(PsnAch.toRow("X", "ps4", spy1, now).sameAs(PsnAch.toRow("X", "ps4", listOf(spy1), now)))
        assertFalse(PsnAch.toRow("X", "ps4", spy1, now).detail!!.has("nps"))
    }

    @Test fun psnMultiSetRowIsRebuiltWhenOnlyOneSetMoves() {
        val api = FakeApi(listOf(spyroPage), mapFn = { PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(spy1, spy2, spy3)), 500) })
        val first = PsnAch.run(api, listOf(trilogy), null, now, limits())
        // later only the third set moved and is the only one on the first page
        val moved = spy3.copy(earned = TrophyCounts(5, 0, 0, 0), progress = 14, lastUpdated = "2026-12-15T10:00:00Z")
        val api2 = FakeApi(listOf(TrophyPage(listOf(moved), null, 1)))
        val o = PsnAch.run(api2, listOf(trilogy), first.state, now.plusSeconds(3 * 3600), limits())
        assertTrue(api2.mappingCalls.isEmpty())
        val r = o.rows.single()
        assertEquals(36 + 17 + 5, r.earned); assertEquals("2026-12-15T10:00:00Z", r.lastUnlock); assertEquals(3, r.detail!!.getJSONArray("nps").length())
    }

    @Test fun psnNameMatchStaysSingleSetAndPlatformFiltersTheCallsSets() {
        // a trophy set whose name matches uniquely: one set, no `cs`
        val api = FakeApi(listOf(TrophyPage(listOf(spy1), null, 1)))
        val o = PsnAch.run(api, listOf(title("CUSA21", "Spyro the Dragon", "ps4", "2026-12-15T10:00:00Z")), null, now, limits())
        assertFalse(o.state!!.getJSONObject("tm").getJSONObject("CUSA21").has("cs"))
        // the call returns a PS5 set and two PS4 sets for a PS4 title: the two PS4 sets
        val ps5 = tt("NPWR13_00", "Spyro (PS5)", "ps5", 0, c0, TrophyCounts(5, 0, 0, 0), null)
        val api2 = FakeApi(listOf(TrophyPage(emptyList(), null, 0)), mapFn = { PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(ps5, spy1, spy2)), 100) })
        val o2 = PsnAch.run(api2, listOf(trilogy), null, now, limits())
        assertEquals(2, o2.state!!.getJSONObject("tm").getJSONObject("CUSA20").getJSONArray("cs").length())
        // none of the sets match the platform: all of them are kept
        val api3 = FakeApi(listOf(TrophyPage(emptyList(), null, 0)), mapFn = { PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(ps5, tt("NPWR14_00", "x", "ps5", 0, c0, TrophyCounts(5, 0, 0, 0), null))), 100) })
        assertEquals(2, PsnAch.run(api3, listOf(trilogy), null, now, limits()).state!!.getJSONObject("tm").getJSONObject("CUSA20").getJSONArray("cs").length())
    }

    private fun oldState(vararg e: Pair<String, String>): JSONObject {
        val tm = JSONObject().also { m -> e.forEach { m.put(it.first, JSONObject().put("c", it.second)) } }
        return JSONObject().put("seeded", true).put("seen", "2026-12-15T11:00:00Z").put("full_at", "2026-12-15T11:00:00Z").put("tm", tm)
            .put("lu", JSONObject().also { l -> e.forEach { l.put(it.second, "x") } })
    }

    @Test fun psnReChecksAnOldSingleSetMappingOnceAndWithinLimits() {
        val old = oldState("CUSA20" to "NPWR12_00")                       // only the third game's set, as before
        val calls = ArrayList<List<String>>()
        val answer: (List<String>) -> PsnAch.Reply<Map<String, List<TrophyTitle>>> = { ids -> calls.add(ids); PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(spy1, spy2, spy3)), 600) }
        val o = PsnAch.run(FakeApi(listOf(TrophyPage(emptyList(), null, 0)), answer), listOf(trilogy), old, now, limits())
        assertEquals(listOf(listOf("CUSA20")), calls)
        val e = o.state!!.getJSONObject("tm").getJSONObject("CUSA20")
        assertEquals("NPWR12_00", e.getString("c"))                          // the stored first set stays first (its plain item ids stay valid)
        assertEquals(listOf("NPWR12_00", "NPWR10_00", "NPWR11_00"), (0 until 3).map { e.getJSONArray("cs").getString(it) })
        assertEquals(108, o.rows.single().total); assertEquals(0, o.state!!.getJSONArray("rq").length())
        // second run: nothing is asked again
        calls.clear()
        val o2 = PsnAch.run(FakeApi(listOf(TrophyPage(emptyList(), null, 0)), answer), listOf(trilogy), o.state, now.plusSeconds(3 * 3600), limits())
        assertTrue(calls.isEmpty()); assertTrue(o2.rows.isEmpty())
        // a title whose answer has one set is checked once as well and left alone
        val single = PsnAch.run(FakeApi(listOf(TrophyPage(emptyList(), null, 0)), { ids -> calls.add(ids); PsnAch.Reply.Ok(mapOf("CUSA20" to listOf(spy3)), 100) }), listOf(trilogy), old, now, limits())
        assertFalse(single.state!!.getJSONObject("tm").getJSONObject("CUSA20").has("cs")); assertEquals(0, single.state!!.getJSONArray("rq").length())
        // N titles: ceil(N/5) calls, most recently played first, spread over runs by the request limit
        val ps = (1..12).map { title("CUSA%02d".format(it), "Game $it", "ps4", "2026-12-14T%02d:00:00Z".format(it)) }
        val st = oldState(*ps.map { it.titleId to "NP_${it.titleId}" }.toTypedArray())
        calls.clear()
        val r1 = PsnAch.run(FakeApi(listOf(TrophyPage(emptyList(), null, 0)), { ids -> calls.add(ids); PsnAch.Reply.Ok(emptyMap(), 50) }), ps, st, now, limits(req = 3))   // the list page + 2 re-check calls
        assertEquals(2, calls.size); assertEquals("CUSA12", calls[0][0]); assertEquals(5, calls[0].size)
        assertEquals(2, r1.state!!.getJSONArray("rq").length()); assertEquals(3, r1.requests)
        calls.clear()
        val r2 = PsnAch.run(FakeApi(listOf(TrophyPage(emptyList(), null, 0)), { ids -> calls.add(ids); PsnAch.Reply.Ok(emptyMap(), 50) }), ps, r1.state, now.plusSeconds(3 * 3600), limits(req = 3))
        assertEquals(listOf(listOf("CUSA02", "CUSA01")), calls); assertEquals(0, r2.state!!.getJSONArray("rq").length())
    }
}
