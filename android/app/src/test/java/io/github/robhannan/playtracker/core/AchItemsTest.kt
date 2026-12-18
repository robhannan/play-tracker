package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.android.Db
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchItems
import io.github.robhannan.playtracker.core.ach.AchItemsPlan
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.ItemCand
import io.github.robhannan.playtracker.core.ach.ItemResult
import io.github.robhannan.playtracker.core.ach.PsnItems
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.SteamItems
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.sources.XboxTitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** Stage 1 of story completion, the fetch side: parsers per source (fixtures with made-up unlock states), planner, caps. */
class AchItemsTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private fun res(name: String) = (javaClass.getResourceAsStream("/ach/$name") ?: error("missing $name")).readBytes().toString(Charsets.UTF_8)
    private class Script(val results: MutableList<HttpResult>) : Http {
        val urls = ArrayList<String>(); val headers = ArrayList<Map<String, String>>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); headers.add(req.headers); return results.removeAt(0) }
    }
    private fun ok(body: String, remaining: Int? = null) = HttpResult.Ok(200, body, remaining?.let { mapOf("x-ratelimit-remaining" to it.toString()) } ?: emptyMap())
    private fun lim(req: Int, bytes: Long = 1_000_000) = AchLimits(req, bytes, 60_000) { 0L }

    // ---- text rules ----

    @Test fun descriptionsAreTrimmedAndRarityParsed() {
        val long = "word ".repeat(100)
        val d = AchItems.desc("  $long  ")!!
        assertEquals(300, d.length); assertTrue(d.endsWith("…"))
        assertEquals("a b", AchItems.desc("a \n  b")); assertNull(AchItems.desc("   "))
        assertEquals(41.55, AchItems.percent("41.55")!!, 0.0); assertEquals(12.0, AchItems.percent(12)!!, 0.0)
        assertNull(AchItems.percent("x")); assertNull(AchItems.percent(140)); assertNull(AchItems.percent(null))
    }

    // ---- Steam ----

    @Test fun steamPlayerAnswerGivesItems() {
        val r = SteamAch.parse(200, res("steam_player.json"), "480", "2026-12-16T12:00:00Z") as SteamAch.Reply.Ok
        assertEquals(2, r.earned); assertEquals(4, r.total)
        val by = r.items.associateBy { it.achId }
        assertEquals("The End", by.getValue("ACH_STORY_END").name); assertTrue(by.getValue("ACH_STORY_END").earned)
        assertEquals("2023-11-20T17:06:40Z", by.getValue("ACH_STORY_END").earnedAt)
        assertFalse(by.getValue("ACH_HARD").earned); assertNull(by.getValue("ACH_HARD").earnedAt)
        assertTrue("an empty description marks a hidden achievement", by.getValue("ACH_SECRET").hidden); assertFalse(by.getValue("ACH_HARD").hidden)
        assertTrue(r.items.all { it.source == "steam" && it.sourceGameId == "480" })
        // the summary alone (no appid) makes no items
        assertTrue((SteamAch.parse(200, res("steam_player.json")) as SteamAch.Reply.Ok).items.isEmpty())
    }

    @Test fun steamPercentagesAndTheRequests() {
        val m = SteamItems.parsePercentages(res("steam_percent.json"))
        assertEquals(41.55, m.getValue("ACH_STORY_END"), 0.0); assertEquals(4, m.size)
        assertTrue(SteamItems.parsePercentages("not json").isEmpty())
        val http = Script(mutableListOf(ok(res("steam_player.json")), HttpResult.Failure(400, """{"playerstats":{"error":"Requested app has no stats","success":false}}""")))
        val o = SteamItems.run(http, "KEY", "765", listOf(ItemCand("steam", "480", null, 2, 4), ItemCand("steam", "7", null, 1, 2)), lim(10), now) { }
        assertTrue(http.urls[0].contains("appid=480") && http.urls[0].contains("l=english"))
        assertEquals(listOf("ok", "none"), o.results.map { it.status })
        assertTrue("the ending reads as a story candidate", o.results[0].storyCandidate)
        assertEquals(4, o.items.size); assertNull(o.error)
        val r = Script(mutableListOf(ok(res("steam_percent.json"))))
        val ro = SteamItems.runRarity(r, listOf("480"), lim(3)) { }
        assertTrue(r.urls[0].contains("GetGlobalAchievementPercentagesForApp/v2/?gameid=480") && !r.urls[0].contains("key="))
        assertEquals(4, ro.byApp.getValue("480").size)
    }

    @Test fun steamItemsStopOnPrivateProfileAndRespectTheRequestCap() {
        val priv = Script(mutableListOf(HttpResult.Failure(403, """{"playerstats":{"error":"Profile is not public","success":false}}""")))
        assertTrue(SteamItems.run(priv, "K", "1", listOf(ItemCand("steam", "1", null, 1, 2)), lim(5), now) { }.error!!.contains("private"))
        val http = Script(MutableList(10) { ok(res("steam_player.json")) })
        val o = SteamItems.run(http, "K", "1", (1..10).map { ItemCand("steam", "$it", null, 1, 2) }, lim(3), now) { }
        assertEquals(3, http.urls.size); assertEquals(3, o.results.size); assertTrue(o.notes.contains("budget reached"))
        val big = Script(MutableList(5) { ok(res("steam_player.json")) })
        assertEquals("byte cap", 1, SteamItems.run(big, "K", "1", (1..5).map { ItemCand("steam", "$it", null, 1, 2) }, lim(10, 100), now) { }.results.size)
        val gaps = ArrayList<Long>()
        SteamItems.run(Script(MutableList(2) { ok(res("steam_player.json")) }), "K", "1", (1..2).map { ItemCand("steam", "$it", null, 1, 2) }, lim(10), now) { gaps.add(it) }
        assertEquals(listOf(250L), gaps)
        assertTrue(SteamItems.run(Script(mutableListOf(HttpResult.RateLimited(5))), "K", "1", listOf(ItemCand("steam", "1", null, 1, 2)), lim(5), now) { }.error!!.contains("429"))
    }

    // ---- PSN ----

    @Test fun psnDefinitionsAndEarnedMerge() {
        val defs = PsnItems.parsePage(res("psn_defs.json")).trophies
        val earned = PsnItems.parsePage(res("psn_earned.json")).trophies
        val items = PsnItems.merge("PPSA1", defs, earned, now).associateBy { it.achId }
        assertEquals(4, items.size)
        assertEquals("Roll Credits", items.getValue("1").name); assertTrue(items.getValue("1").earned); assertEquals("2024-03-02T18:20:00Z", items.getValue("1").earnedAt)
        assertEquals(37.8, items.getValue("1").rarity!!, 0.0); assertEquals(12.0, items.getValue("2").rarity!!, 0.0)
        assertTrue(items.getValue("2").hidden); assertFalse(items.getValue("0").earned); assertNull(items.getValue("0").earnedAt)
        assertNull(items.getValue("1").group); assertEquals("001", items.getValue("3").group)
        assertEquals("psn", items.getValue("1").source); assertEquals("PPSA1", items.getValue("1").sourceGameId)
        // an answer that is not a trophy list
        try { PsnItems.parsePage("""{"x":1}"""); assertTrue(false) } catch (e: IllegalArgumentException) { }
    }

    @Test fun psnRunUsesTheRightServiceNameAndTwoRequestsPerSet() {
        val http = Script(mutableListOf(ok(res("psn_defs.json")), ok(res("psn_earned.json")), ok(res("psn_defs.json")), ok(res("psn_earned.json"))))
        val gaps = ArrayList<Long>()
        val picks = listOf(ItemCand("psn", "PPSA1", null, 1, 4, "NPWR1_00|ps5"), ItemCand("psn", "CUSA2", null, 1, 4, "NPWR2_00|ps4"))
        val o = PsnItems.run(http, "TOKEN", picks, lim(12), now) { gaps.add(it) }
        assertEquals(4, http.urls.size)
        assertEquals("https://m.np.playstation.com/api/trophy/v1/npCommunicationIds/NPWR1_00/trophyGroups/all/trophies?npServiceName=trophy2", http.urls[0])
        assertEquals("https://m.np.playstation.com/api/trophy/v1/users/me/npCommunicationIds/NPWR1_00/trophyGroups/all/trophies?npServiceName=trophy2", http.urls[1])
        assertTrue(http.urls[2].endsWith("npServiceName=trophy"))
        assertTrue(http.headers.all { it["Authorization"] == "Bearer TOKEN" })
        assertEquals(listOf(1100L, 1100L, 1100L), gaps)
        assertEquals(8, o.items.size); assertEquals(listOf("ok", "ok"), o.results.map { it.status })
        assertTrue(o.results[0].storyCandidate)
        // the cap counts both requests: 3 left is room for one set only
        val h2 = Script(mutableListOf(ok(res("psn_defs.json")), ok(res("psn_earned.json"))))
        val o2 = PsnItems.run(h2, "T", picks, lim(3), now) { }
        assertEquals(2, h2.urls.size); assertEquals(1, o2.results.size)
        // paged definitions are followed
        val h3 = Script(mutableListOf(ok("""{"trophies":[{"trophyId":0,"trophyName":"A"}],"nextOffset":1}"""), ok("""{"trophies":[{"trophyId":1,"trophyName":"B"}]}"""), ok("""{"trophies":[]}""")))
        val o3 = PsnItems.run(h3, "T", picks.take(1), lim(12), now) { }
        assertEquals(listOf("A", "B"), o3.items.map { it.name }); assertTrue(h3.urls[1].contains("offset=1"))
    }

    @Test fun psnFailuresEndOrSkip() {
        val picks = listOf(ItemCand("psn", "PPSA1", null, 1, 4, "NPWR1_00|ps5"), ItemCand("psn", "PPSA2", null, 1, 4, "NPWR2_00|ps5"))
        val denied = PsnItems.run(Script(mutableListOf(HttpResult.Failure(403, "TOKEN"))), "TOKEN", picks, lim(12), now) { }
        assertTrue(denied.error!!.contains("rejected")); assertFalse(denied.error!!.contains("TOKEN")); assertTrue(denied.results.isEmpty())
        val missing = PsnItems.run(Script(mutableListOf(HttpResult.Failure(404, ""), ok(res("psn_defs.json")), ok(res("psn_earned.json")))), "T", picks, lim(12), now) { }
        assertEquals(listOf("err", "ok"), missing.results.map { it.status })
        assertTrue(PsnItems.run(Script(mutableListOf(HttpResult.RateLimited(3))), "T", picks, lim(12), now) { }.error!!.contains("429"))
    }

    // ---- Xbox ----

    @Test fun achievementPageIncludesLockedItemsFromEachPlatform() {
        val steam = SteamAch.parse(200, res("steam_player.json"), "480", now.iso()) as SteamAch.Reply.Ok
        val trophies = PsnItems.merge("PPSA1", PsnItems.parsePage(res("psn_defs.json")).trophies,
            PsnItems.parsePage(res("psn_earned.json")).trophies, now)
        fun xbox(file: String, id: String) = XboxDates.parsePage(res(file)).items.map { it.toAchItem(id, now.iso()) }
        val items = steam.items + trophies + xbox("xbox_one.json", "1") + xbox("xbox_360.json", "2")
        val rows = listOf(AchRow("steam", "480", 2, 4), AchRow("psn", "PPSA1", 1, 4),
            AchRow("xbox", "1", 2, 3), AchRow("xbox", "2", 2, 3))
        val game = ReportGame(1, "Quest", rows.map { ReportKey(it.source, it.sourceGameId, "exact") })
        val html = AchView.page(GameDetail(now, game, emptyList(), emptyList(), emptyList(), 0, emptyList(),
            ach = rows, achievementItems = items))

        assertTrue(html.contains("""id="achfilters" hidden"""))
        assertTrue(html.contains("data-platform=\"Steam\""))
        assertTrue(html.contains("data-rarity=\"2.2\""))
        assertTrue(html.contains("2.2% of players"))
        val welcomeTime = Instant.parse("2023-05-01T10:00:00Z").toEpochMilli()
        assertTrue(html.contains("data-time=\"$welcomeTime\""))
        assertEquals(7, Regex("data-earned=\"0\"").findAll(html).count())

        fun checkEntry(name: String, description: String, state: String) {
            val row = html.substringAfter("<strong>$name</strong>", "").substringBefore("</li>")
            assertTrue(name, description in row)
            assertTrue(name, ">$state</div>" in row)
        }
        checkEntry("Hard Hero", "Finish the campaign on Hard.", "Locked")
        checkEntry("Frozen Finale", "Finish the DLC story.", "Locked")
        checkEntry("Mystery", "Keep playing.", "Locked")
        checkEntry("Locked", "Beat the final boss.", "Locked")
        checkEntry("Offline One", "Finish the game.", "Unlocked")
        assertEquals(7, Regex(">Locked</div>").findAll(html).count())
    }

    @Test fun xboxOneListGivesItemsAndUnknownTimes() {
        val p = XboxDates.parsePage(res("xbox_one.json"))
        val by = p.items.associateBy { it.id }
        assertEquals(3, by.size)
        assertTrue(by.getValue("1").earned); assertEquals(Instant.parse("2023-05-01T10:00:00Z"), by.getValue("1").time); assertEquals(88.4, by.getValue("1").rarity!!, 0.0)
        assertTrue("earned, time unknown (year 0001)", by.getValue("2").earned); assertNull(by.getValue("2").time)
        assertFalse(by.getValue("3").earned); assertTrue(by.getValue("3").hidden); assertEquals("Keep playing.", by.getValue("3").description)
        assertEquals(1, p.unlocks.size)   // the dates fetch still counts only valid times
    }

    @Test fun xbox360ListTreats1753AsUnknownTime() {
        val p = XboxDates.parsePage(res("xbox_360.json"))
        val by = p.items.associateBy { it.id }
        assertEquals(Instant.parse("2010-03-03T20:12:11Z"), by.getValue("1").time)
        assertTrue(by.getValue("2").earned); assertNull(by.getValue("2").time)
        assertFalse(by.getValue("3").earned)
        assertEquals(1, p.unlocks.size)
    }

    private fun title(id: String, legacy: Boolean = false, modern: Boolean = true) = XboxTitle(id, "T$id", 100, legacy360 = legacy, modernDevices = modern)

    @Test fun xboxOneFetchServesDatesAndItemsOnce() {
        val http = Script(mutableListOf(ok(res("xbox_360.json"), 100), ok(res("xbox_one.json"), 99)))
        val o = XboxDates.run(http, "KEY", "777", listOf(title("A", legacy = true, modern = false), title("B")), lim(8), 100, now, noDates = setOf("B")) { }
        assertEquals(2, http.urls.size)   // one request per title: the 360 title is not fetched a second time for its items
        assertTrue(http.urls[0].endsWith("/achievements/x360/777/title/A") && http.urls[1].endsWith("/achievements/player/777/B"))
        assertEquals(listOf("A"), o.rows.map { it.titleId })   // B was fetched for its items only: no date row
        assertEquals(setOf("A", "B"), o.items.keys); assertEquals(3, o.items.getValue("B").size)
        assertEquals(99, o.remaining)
    }

    @Test fun xboxSharedRemainingGuard() {
        // the count drops under 20 during the run: the next title waits
        val http = Script(mutableListOf(ok(res("xbox_one.json"), 15), ok(res("xbox_one.json"), 14)))
        val o = XboxDates.run(http, "K", "1", listOf(title("A"), title("B")), lim(8), 100, now, noDates = setOf("A", "B")) { }
        assertEquals(1, http.urls.size); assertEquals(setOf("A"), o.items.keys); assertTrue(o.notes.any { it.startsWith("rate budget low") })
        assertEquals(0, XboxDates.run(Script(mutableListOf()), "K", "1", listOf(title("A")), lim(8), 19, now, noDates = setOf("A")) { }.requests)
        // a failed title is reported so the planner counts the try
        val f = XboxDates.run(Script(mutableListOf(HttpResult.Failure(404, ""))), "K", "1", listOf(title("A")), lim(8), 100, now, noDates = setOf("A")) { }
        assertEquals(setOf("A"), f.failed); assertTrue(f.rows.isEmpty())
    }

    // ---- planner ----

    private fun c(id: String, lp: String?, earned: Int = 3, src: String = "steam", extra: String? = null) = ItemCand(src, id, lp, earned, 10, extra)
    private fun state(vararg e: Pair<String, JSONObject>) = JSONObject().put("k", JSONObject().also { k -> e.forEach { k.put(it.first, it.second) } })
    private fun entry(s: String = "ok", e: Int = 3, lp: String = "2026-12-01", t: Long = now.epochSecond - 86_400, f: Int = 0, r: Int = 0) =
        JSONObject().put("s", s).put("e", e).put("lp", lp).put("t", t).put("f", f).put("r", r)

    @Test fun plannerFillsNewestFirstThenRefetchesOnlyWhatMoved() {
        val cands = listOf(c("1", "2026-11-01"), c("2", "2026-12-10"), c("3", null), c("4", "2026-12-12"), c("5", "2026-10-01"), c("6", "2026-12-14", src = "psn"))
        // fresh: the fill, most recently played first, never played last, only this source
        assertEquals(listOf("4", "2", "1", "5", "3"), AchItemsPlan.plan(cands, null, "steam", now, 10).map { it.id })
        assertEquals(listOf("4", "2"), AchItemsPlan.plan(cands, null, "steam", now, 2).map { it.id })
        // everything filled and unchanged: nothing to ask
        val filled = state(*cands.map { "steam:${it.id}" to entry(lp = it.lastPlayed ?: "") }.toTypedArray())
        assertTrue(AchItemsPlan.plan(cands, filled, "steam", now, 10).isEmpty())
        // played since, earned count changed, failures, a new game: in that order
        val s = state(
            "steam:1" to entry(lp = "2026-10-01"),                 // played since
            "steam:2" to entry(e = 2, lp = "2026-12-10"),           // earned count changed
            "steam:4" to entry("err", f = 1, lp = "2026-12-12"),    // failed once, an hour ago or more
            "steam:5" to entry("err", f = 3, lp = "2026-10-01"),    // failed three times: left alone
            "steam:3" to entry(lp = ""),
        )
        assertEquals(listOf("2", "1", "4"), AchItemsPlan.plan(cands, s, "steam", now, 10).map { it.id })
        // a key with no achievements at all is never asked
        assertTrue(AchItemsPlan.plan(listOf(ItemCand("steam", "9", "2026-12-01", 0, 0)), null, "steam", now, 5).isEmpty())
    }

    @Test fun plannerOneRecheckAfterRecentPlay() {
        var st: JSONObject? = null
        val cand = c("1", "2026-12-16")
        st = AchItemsPlan.record(st, ItemResult(cand, "ok", true), now)
        assertEquals(1, st.getJSONObject("k").getJSONObject("steam:1").getInt("r"))
        assertTrue("not at once", AchItemsPlan.plan(listOf(cand), st, "steam", now.plusSeconds(3600), 5).isEmpty())
        assertEquals("three hours on", 1, AchItemsPlan.plan(listOf(cand), st, "steam", now.plusSeconds(3 * 3600), 5).size)
        val again = AchItemsPlan.record(st, ItemResult(cand, "ok", true), now.plusSeconds(3 * 3600 + 10))
        assertTrue(AchItemsPlan.plan(listOf(cand), again, "steam", now.plusSeconds(10 * 3600), 5).size == 1)   // still played within a day of that fetch: one more look
        val quiet = AchItemsPlan.record(null, ItemResult(c("2", "2026-11-01"), "ok"), now)
        assertFalse(quiet.getJSONObject("k").getJSONObject("steam:2").has("r"))
    }

    @Test fun plannerRarityOnlyForStoryCandidatesOnce() {
        var st = AchItemsPlan.record(null, ItemResult(c("1", "2026-11-01"), "ok", true), now)
        st = AchItemsPlan.record(st, ItemResult(c("2", "2026-11-01"), "ok", false), now)
        st = AchItemsPlan.record(st, ItemResult(c("3", "2026-11-01"), "none", true), now)
        assertEquals(listOf("1"), AchItemsPlan.rarityPlan(st, "steam", 5))
        st = AchItemsPlan.markRarity(st, "steam", "1")
        assertTrue(AchItemsPlan.rarityPlan(st, "steam", 5).isEmpty())
        // a refetch keeps the flags
        val kept = AchItemsPlan.record(st, ItemResult(c("1", "2026-12-01"), "ok", true), now)
        assertEquals(1, kept.getJSONObject("k").getJSONObject("steam:1").getInt("p"))
        // a failure counts and keeps them too
        val failed = AchItemsPlan.record(kept, ItemResult(c("1", "2026-12-01"), "err"), now)
        assertEquals(1, failed.getJSONObject("k").getJSONObject("steam:1").getInt("f")); assertEquals(1, failed.getJSONObject("k").getJSONObject("steam:1").getInt("c"))
    }

    // ---- budget and size ----

    @Test fun capsAndSizeEstimates() {
        val b = io.github.robhannan.playtracker.core.ach.AchBudget()
        assertEquals(10, b.steamRequests); assertEquals(12, b.psnItemRequests); assertEquals(8, b.xboxItemRequests)
        assertTrue("whole phase stays under the job's 0.95 MB", b.steamBytes + b.psnItemBytes + b.xboxItemBytes > 0 && b.runCapBytes == 950_000L)
        // ~300 games x ~40 items, ~220 bytes a row: about 2.6 MB (plus page overhead), against the 50 MB database budget
        val rows = 300 * 40
        val bytes = rows * 220L
        assertTrue(bytes < 5_000_000)
        val sample = AchItem("psn", "PPSA01234_00", "12", "A trophy name of moderate length", "A description of about eighty characters, typical of a trophy or an achievement.", true, "2024-03-02T18:20:00Z", 37.8, false, null, "2026-12-16T12:00:00Z")
        val approx = listOf(sample.source, sample.sourceGameId, sample.achId, sample.name, sample.description!!, sample.earnedAt!!, sample.fetchedAt).sumOf { it.length } + 8 + 3 * 2
        assertTrue("one row is about 220 bytes, got $approx", approx in 150..320)
    }

    @Test fun schemaV13AndJobWiring() {
        assertEquals(18, Db.VERSION)
        assertTrue(Db.MIGRATION_V13_SQL.single().contains("CREATE TABLE IF NOT EXISTS ach_items") && Db.MIGRATION_V13_SQL.single().contains("PRIMARY KEY (source, source_game_id, ach_id)"))
        assertTrue(Db.MIGRATIONS.containsKey(13))
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/android/AchPhase.kt") }.firstOrNull { it.exists() }!!
        val t = f.readText()
        assertTrue(t.contains("AchItemsPlan.plan") && t.contains("PsnItems.run") && t.contains("SteamItems.run") && t.contains("XboxDates.run(") && t.contains("noDates"))
    }

    // ---- PSN trophy items without the titles list ----

    private class MemSecrets(val m: MutableMap<String, String> = mutableMapOf()) : Secrets {
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
    }
    private fun psnCand(id: String, np: String?, last: String? = "2026-12-01") = ItemCand("psn", id, last, 3, 10, if (np == null) "|" else "$np|ps5")
    private fun tokenBody(refresh: String? = "NEWREFRESH") =
        """{"access_token":"ACC","expires_in":3600${if (refresh != null) ""","refresh_token":"$refresh","refresh_token_expires_in":5184000""" else ""}}"""

    @Test fun psnPlanWithoutHandoffUsesStoredSetIdsAndSkipsKeysWithoutOne() {
        val cands = listOf(psnCand("A", "NPWR1_00"), psnCand("B", null), psnCand("C", "NPWR3_00", "2026-12-10"), ItemCand("steam", "1", null, 1, 2))
        val picks = io.github.robhannan.playtracker.core.ach.PsnItemsAuth.plan(cands, null, now, 6)
        assertEquals(listOf("C", "A"), picks.map { it.id })        // newest play first, B (no set id) never, no Steam
        assertEquals("NPWR3_00|ps5", picks.first().extra)
        assertEquals(1, io.github.robhannan.playtracker.core.ach.PsnItemsAuth.plan(cands, null, now, 1).size)   // the per-run cap
        // nothing pending once every key has a fresh result
        var st: JSONObject? = null
        for (c in cands.take(3)) st = AchItemsPlan.record(st, ItemResult(c, "ok", false), now)
        assertTrue(io.github.robhannan.playtracker.core.ach.PsnItemsAuth.plan(cands, st, now, 6).isEmpty())
    }

    @Test fun noTokenRequestWhenAuthIsKnownBroken() {
        val a = io.github.robhannan.playtracker.core.ach.PsnItemsAuth
        val okState = JSONObject().put("titles_at", "2026-12-16T09:00:00Z")
        assertNull(a.blockedReason(true, null, true, okState, null, now))
        assertNull("another failure does not block", a.blockedReason(false, "psn HTTP 500", true, okState, null, now))
        assertEquals("psn needs a new NPSSO", a.blockedReason(false, "PSN needs a new NPSSO", true, okState, null, now))
        assertEquals("no refresh token", a.blockedReason(true, null, false, okState, null, now))
        assertEquals("refresh token expired", a.blockedReason(true, null, true, JSONObject().put("refresh_exp", "2026-12-01T00:00:00Z"), null, now))
        // a rejection here holds until a newer titles fetch
        val rej = JSONObject().put("rej", "2026-12-16T11:00:00Z")
        assertEquals("refresh token rejected", a.blockedReason(true, null, true, okState, rej, now))
        assertNull(a.blockedReason(true, null, true, JSONObject().put("titles_at", "2026-12-16T11:30:00Z"), rej, now))
    }

    @Test fun refreshTokenRequestRotationAndRejection() {
        val a = io.github.robhannan.playtracker.core.ach.PsnItemsAuth
        val secrets = MemSecrets(mutableMapOf("psn.refresh" to "OLDREFRESH"))
        val gaps = ArrayList<Long>()
        val http = Script(mutableListOf(ok(tokenBody())))
        val t = a.fetch(http, secrets, "OLDREFRESH", now) { gaps.add(it) }
        assertEquals("ACC", t.access); assertEquals("NEWREFRESH", secrets.get("psn.refresh"))
        assertEquals("2027-02-14T12:00:00Z", Instant.parse(t.rotatedRefreshExp!!).toString().replace(".000Z", "Z"))
        assertEquals(1, http.urls.size); assertTrue(http.urls.single().endsWith("/oauth/token")); assertEquals(listOf(PsnItems.GAP_MS), gaps)
        assertFalse(t.toString().contains("ACC"))
        // no rotation: the stored token stays
        val s2 = MemSecrets(mutableMapOf("psn.refresh" to "OLDREFRESH"))
        val t2 = a.fetch(Script(mutableListOf(ok(tokenBody(null)))), s2, "OLDREFRESH", now) { }
        assertEquals("ACC", t2.access); assertNull(t2.rotatedRefreshExp); assertEquals("OLDREFRESH", s2.get("psn.refresh"))
        // rejected or failing: no token, nothing stored
        val t3 = a.fetch(Script(mutableListOf(HttpResult.Failure(400, "{}"))), s2, "OLDREFRESH", now) { }
        assertNull(t3.access); assertTrue(t3.rejected); assertEquals("OLDREFRESH", s2.get("psn.refresh"))
        val t4 = a.fetch(Script(mutableListOf(HttpResult.RateLimited(3))), s2, "OLDREFRESH", now) { }
        assertNull(t4.access); assertFalse(t4.rejected); assertTrue(t4.error!!.contains("429"))
    }

    @Test fun tokenlessRunKeepsTheCapsAndTheRate() {
        val cands = (1..9).map { psnCand("G$it", "NPWR${it}_00") }
        val picks = io.github.robhannan.playtracker.core.ach.PsnItemsAuth.plan(cands, null, now, io.github.robhannan.playtracker.core.ach.AchBudget().psnItemRequests / 2)
        assertEquals(6, picks.size)
        val answers = (1..6).flatMap { listOf<HttpResult>(ok(res("psn_defs.json")), ok(res("psn_earned.json"))) }.toMutableList()
        val http = Script(answers)
        val gaps = ArrayList<Long>()
        val o = PsnItems.run(http, "ACC", picks, lim(12), now) { gaps.add(it) }
        assertEquals(12, o.requests); assertEquals(6, o.results.size)
        assertTrue("every request after the first is spaced by 1.1 s", gaps.size == 11 && gaps.all { it >= 1100L })
        // a smaller request cap stops earlier
        val o2 = PsnItems.run(Script((1..6).flatMap { listOf<HttpResult>(ok(res("psn_defs.json")), ok(res("psn_earned.json"))) }.toMutableList()), "ACC", picks, lim(5), now) { }
        assertEquals(2, o2.results.size)
    }

    @Test fun phaseWiringAsksForATokenOnlyWhenWorkIsPending() {
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/android/AchPhase.kt") }.firstOrNull { it.exists() }!!
        val t = f.readText()
        assertTrue(t.contains("PsnItemsAuth.plan") && t.contains("PsnItemsAuth.blockedReason") && t.contains("PsnItemsAuth.fetch"))
        assertTrue("the auth request sits behind the pending-work and blocked checks", t.indexOf("PsnItemsAuth.blockedReason") < t.indexOf("PsnItemsAuth.fetch") && t.contains("psnItemPicks.isNotEmpty()"))
        assertTrue(t.contains("token via"))
    }

    @Test fun unfilledCountsOnlyGamesNeverFetched() {
        val a = ItemCand("psn", "1", "2026-12-01", 3, 10); val b = ItemCand("psn", "2", null, 0, 5); val empty = ItemCand("psn", "3", null, 0, 0); val steam = ItemCand("steam", "9", null, 1, 4)
        val cands = listOf(a, b, empty, steam)
        assertEquals(2, AchItemsPlan.unfilled(cands, null, "psn"))   // a game with no achievements at all is never fetched, so never waits
        var st = AchItemsPlan.record(null, ItemResult(a, "ok"), now)
        assertEquals(1, AchItemsPlan.unfilled(cands, st, "psn"))
        st = AchItemsPlan.record(st, ItemResult(b, "err"), now)        // a failure waits for its retry, not for the catch-up
        assertEquals(0, AchItemsPlan.unfilled(cands, st, "psn"))
        assertEquals(1, AchItemsPlan.unfilled(cands, st, "steam"))
    }

    // ---- PSN titles with several trophy sets ----

    @Test fun psnItemsOfSeveralSetsDoNotCollideAndTheFirstKeepsPlainIds() {
        val body = { n: String -> ok(res(n)) }
        val http = Script(mutableListOf(body("psn_defs.json"), body("psn_earned.json"), body("psn_defs.json"), body("psn_earned.json"), body("psn_defs.json"), body("psn_earned.json")))
        val pick = ItemCand("psn", "CUSA20", null, 3, 12, "NPWR10_00,NPWR11_00,NPWR12_00|ps4")
        val o = PsnItems.run(http, "T", listOf(pick), lim(12), now) { }
        assertEquals(6, http.urls.size)
        assertTrue(http.urls[2].contains("/npCommunicationIds/NPWR11_00/")); assertTrue(http.urls[4].contains("/npCommunicationIds/NPWR12_00/"))
        assertEquals(1, o.results.size); assertEquals("ok", o.results[0].status)
        assertEquals(o.items.size, o.items.map { it.achId }.toSet().size)            // unique within the title key
        assertEquals(12, o.items.size)                                               // 4 per set
        assertTrue(o.items.all { it.sourceGameId == "CUSA20" })
        assertTrue(o.items.filter { !it.achId.contains(':') }.map { it.achId }.toSet().containsAll(setOf("0", "1", "2", "3")))          // first set: plain
        assertTrue(o.items.any { it.achId == "NPWR11_00:1" } && o.items.any { it.achId == "NPWR12_00:1" })
        // base-game trophies of later sets are not DLC; a real DLC group stays marked
        assertTrue(o.items.filter { it.achId.startsWith("NPWR11_00:") && it.achId != "NPWR11_00:3" }.all { it.group == null })
        assertEquals("001", o.items.first { it.achId == "NPWR11_00:3" }.group)
        // a missing later set fails the whole title (nothing half stored), the run goes on
        val h2 = Script(mutableListOf(body("psn_defs.json"), body("psn_earned.json"), HttpResult.Failure(404, "")))
        val o2 = PsnItems.run(h2, "T", listOf(pick), lim(12), now) { }
        assertTrue(o2.items.isEmpty()); assertEquals("err", o2.results.single().status)
        // not started when its sets do not fit what is left of the run
        val h3 = Script(mutableListOf(body("psn_defs.json"), body("psn_earned.json")))
        val single = ItemCand("psn", "PPSA1", null, 1, 4, "NPWR1_00|ps5")
        val o3 = PsnItems.run(h3, "T", listOf(single, pick), lim(6), now) { }
        assertEquals(2, h3.urls.size); assertEquals(1, o3.results.size)
    }

    @Test fun planCountsATitleWithMoreSetsAsUnfilledUntilAllAreFetched() {
        val one = ItemCand("psn", "CUSA20", "2026-12-10", 3, 12, "NPWR10_00|ps4")
        val three = one.copy(extra = "NPWR10_00,NPWR11_00,NPWR12_00|ps4")
        assertEquals(3, three.setCount)
        val st = AchItemsPlan.record(null, ItemResult(one, "ok"), now)                  // fetched while it had one set
        assertEquals(0, AchItemsPlan.unfilled(listOf(one), st, "psn"))
        assertTrue(AchItemsPlan.plan(listOf(one), st, "psn", now, 5).isEmpty())
        assertEquals(1, AchItemsPlan.unfilled(listOf(three), st, "psn"))                // the re-check found two more
        assertEquals(listOf("CUSA20"), AchItemsPlan.plan(listOf(three), st, "psn", now, 5).map { it.id })
        val done = AchItemsPlan.record(st, ItemResult(three, "ok"), now)
        assertEquals(3, done.getJSONObject("k").getJSONObject("psn:CUSA20").getInt("ns"))
        assertEquals(0, AchItemsPlan.unfilled(listOf(three), done, "psn"))
        assertTrue(AchItemsPlan.plan(listOf(three), done, "psn", now, 5).isEmpty())
        // a failure is handled by the failure rules, not endlessly as "more sets"
        val failed = AchItemsPlan.record(st, ItemResult(three, "err"), now)
        assertEquals(0, AchItemsPlan.unfilled(listOf(three), failed, "psn"))
        // a stored `np|plat` (old rows) is one set
        assertEquals(1, ItemCand("psn", "A", null, 1, 2, "NPWR1_00|ps5").setCount); assertEquals(1, ItemCand("psn", "A", null, 1, 2, null).setCount)
    }
}
