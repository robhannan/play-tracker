package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.android.Db
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.XboxAchievement
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.Fmt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.sources.XboxParse
import io.github.robhannan.playtracker.core.sources.XboxTitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** Unknown play time (not zero) end to end, and the Xbox unlock-date fetch (WP3 addendum "Xbox: unknown time and 360 dates"). Synthetic data only. */
class XboxUnknownTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")

    // ---- derive keeps null and 0 apart ----

    private var seq = 0
    private fun total(id: String, minutes: Int?, at: String, lp: String?) = Observation(
        "xbox", Kind.TOTAL, at, id, "Game $id", "xbox",
        JSONObject().put("minutes", minutes ?: JSONObject.NULL).put("last_played", lp ?: JSONObject.NULL).put("first_played", JSONObject.NULL), "x${seq++}",
    )

    @Test fun deriveKeepsUnknownAndZeroApart() {
        val r = Derive.run(listOf(total("1", null, "2026-12-10T10:00:00Z", "2026-12-09T20:00:00Z"), total("2", 0, "2026-12-10T10:00:00Z", "2026-12-09T20:00:00Z")))
        val byGame = r.lifetime.associate { it.gameId to it.minutes }
        assertEquals(setOf<Int?>(null, 0), byGame.values.toSet())   // game 1 unknown (null), game 2 a known zero
        assertTrue(r.playDays.isEmpty())
        // history moves while minutes stay unknown: a marker day (played, 0 minutes, not known), still no lifetime figure
        val r2 = Derive.run(listOf(total("1", null, "2026-12-10T10:00:00Z", "2026-12-09T20:00:00Z"), total("1", null, "2026-12-12T10:00:00Z", "2026-12-11T20:00:00Z")))
        assertNull(r2.lifetime.single().minutes)
        val day = r2.playDays.single()
        assertEquals(0, day.minutes); assertFalse(day.minutesKnown); assertEquals("2026-12-11", day.date)
    }

    // ---- unknown on the report ----

    private fun g(id: Int, name: String, vararg k: ReportKey) = ReportGame(id, name, k.toList())
    private fun key(s: String, i: String) = ReportKey(s, i, "exact")
    private fun t(id: Int, p: String, life: Int?, tracked: Int, last: String? = null, known: Boolean = false) =
        ReportTotal(id, p, life, tracked, null, last, if (tracked > 0) "2026-11-01" else null, false, if (tracked > 0) 2 else 0, known)
    private fun dates(id: String, first: String, last: String, days: Int) =
        AchRow("xbox", id, 20, null, 300, null, last, null, "2026-12-15T00:00:00Z", firstUnlock = first, unlockDays = days)

    private val games = listOf(
        g(1, "Unknown Reach", key("xbox", "1")), g(2, "Half Known", key("xbox", "2"), key("steam", "22")), g(3, "Known Zero", key("steam", "3")),
        g(4, "Known Big", key("steam", "4")), g(5, "Unknown One Year", key("xbox", "5")), g(6, "Unknown No Dates", key("xbox", "6")),
    )
    private val totals = listOf(
        t(1, "xbox", null, 0), t(2, "xbox", null, 0), t(2, "steam", 300, 0), t(3, "steam", 0, 0), t(4, "steam", 6000, 30, "2026-12-14"),
        t(5, "xbox", null, 0), t(6, "xbox", null, 0),
    )
    private val ach = mapOf(
        1 to listOf(dates("1", "2010-03-03T20:00:00Z", "2012-08-14T21:00:00Z", 23)),
        5 to listOf(dates("5", "2011-02-01T10:00:00Z", "2011-09-09T10:00:00Z", 5)),
    )
    private val html = Html.render(ReportData(now, games, emptyList(), emptyList(), totals, emptyList(), emptyList(), ach = ach), "c")
    private fun card(name: String): String = Regex("<article class=\"gc[^>]*data-n=\"${name.lowercase()}\".*?</article>", RegexOption.DOT_MATCHES_ALL).find(html)!!.value

    @Test fun unknownCardShowsNoZeroAndTheAchievementYears() {
        val c = card("Unknown Reach")
        assertTrue(c, c.contains("Time unknown"))
        assertFalse(c, c.contains("0 m"))
        assertTrue(c, c.contains("Played 2010–2012"))
        assertFalse("no 'Last played' dash when dates exist", c.contains("Last played"))
        assertTrue(c, c.contains("aria-label=\"Xbox: time unknown\""))
        assertTrue("an all-unknown game gets an all-hatched bar (its tooltip names the platform)", c.contains("class=\"bar ptb\"") && c.contains("<i class=\"unk\"") && !Regex("<i class=\"(?!unk)").containsMatchIn(c.substringAfter("class=\"bar ptb\"").substringBefore("</div>")))
        assertTrue(c, c.contains(" data-u=\"1\"") && c.contains("data-l=\"2012-08-14\"") && c.contains("data-f=\"2010-03-03\"") && c.contains("data-x=\"1\""))
        assertTrue(card("Unknown One Year").contains("Played 2011") && !card("Unknown One Year").contains("2011–2011"))
        val none = card("Unknown No Dates")
        assertTrue(none, none.contains("Time unknown") && !none.contains("Last played") && !none.contains("No tracked date") && !none.contains("data-x"))
    }

    @Test fun partlyKnownShowsTheSumWithAMarkerAndAHatchedSegment() {
        val c = card("Half Known")
        assertTrue(c, c.contains("<span class=\"gt\">5 h<span class=\"unkm\""))
        assertTrue(c, c.contains("+ ?"))
        assertTrue(c, c.contains("<i class=\"unk\" style=\"flex:"))
        assertFalse(c, c.contains(" data-u="))
        assertTrue(c, c.contains("aria-label=\"Xbox: time unknown\"") && (c.contains("aria-label=\"PC (Steam): 5 h\"") || c.contains("aria-label=\"PC: 5 h\"")))
    }

    @Test fun aKnownZeroStaysZero() {
        val c = card("Known Zero")
        assertTrue(c, c.contains("0 m") && !c.contains("Time unknown") && !c.contains("data-u"))
    }

    @Test fun sortAndFilterKnowAboutUnknown() {
        assertTrue(html.contains("<option value=\"unk\">Unknown</option>"))
        assertTrue("total sort puts unknown last in both directions", scriptHas(html, "f==='t'?c.u"))
        assertTrue("ranges exclude unknown, Unknown matches only unknown", scriptHas(html, "if(gt.value==='unk'){if(!c.u)return false;}else if(gt.value&&(c.u||c.t<lo||c.t>=hi))return false;"))
        assertTrue(scriptHas(html, "u:d.u==='1'"))
        fun at(n: String) = html.indexOf("data-n=\"$n\"")
        assertTrue("default order uses the approximate dates too (2012 before 2011), after tracked play", at("known big") < at("unknown reach") && at("unknown reach") < at("unknown one year") && at("unknown one year") < at("unknown no dates"))
    }

    @Test fun unknownLogic() {
        assertTrue(t(1, "xbox", null, 0).unknown)
        assertFalse(t(1, "xbox", 0, 0).unknown)
        assertFalse(t(1, "xbox", null, 30).unknown)
        assertFalse(t(1, "xbox", null, 0, known = true).unknown)
        assertFalse(ReportTotal(1, "switch", null, 0, null, null, null, true).unknown)   // "played a little while" is a lower bound, not unknown
        assertTrue(Fmt.allUnknown(listOf(t(1, "xbox", null, 0), t(1, "pc", null, 0))))
        assertTrue(Fmt.someUnknown(listOf(t(1, "xbox", null, 0), t(1, "steam", 1, 0))))
        assertFalse(Fmt.allUnknown(emptyList()))
    }

    private fun detail(id: Int, totals: List<ReportTotal>, ach: List<AchRow>) = GameDetail(now, games.first { it.id == id }, totals, emptyList(), emptyList(), 0, emptyList(), null, ach)

    @Test fun detailPageSaysUnknownAndExplainsIt() {
        val h = GamePage.render(detail(1, listOf(t(1, "xbox", null, 0)), ach.getValue(1)), "c")
        assertTrue(h, h.contains("<strong>Unknown</strong>") && h.contains("Xbox doesn&#39;t report play time for this game") || h.contains("Xbox doesn't report play time for this game"))
        val total = h.substringAfter("<span class=\"muted\">Total</span>").substringBefore("</div>")
        assertFalse(total, total.contains("0 m"))
        assertTrue(h, h.contains("First achievement 3 Mar 2010 · last 14 Aug 2012</p>")); assertFalse(h, h.contains("unlocks on"))
        assertTrue(h, h.contains("Played 2010–2012"))
        assertTrue(h, h.contains("<span class=\"total unkt\">Unknown</span>"))
    }

    @Test fun detailPageForPartlyKnown() {
        val h = GamePage.render(detail(2, listOf(t(2, "xbox", null, 0), t(2, "steam", 300, 0)), emptyList()), "c")
        val total = h.substringAfter("<span class=\"muted\">Total</span>").substringBefore("</div>")
        assertTrue(total, total.contains("5 h + ?") && total.contains("at least; Xbox time is unknown"))
        assertTrue(h.contains("<i class=\"unk\" style=\"flex:"))
    }

    // ---- the unlock-dates parse ----

    @Test fun parsesTheOneShape() {
        val p = XboxDates.parsePage(
            """{"content":{"achievements":[
              {"id":"1","name":"A","progressState":"Achieved","progression":{"timeUnlocked":"2019-03-03T20:12:11.1234567Z"}},
              {"id":"2","name":"B","progressState":"NotStarted","progression":{"timeUnlocked":"0001-01-01T00:00:00.0000000Z"}},
              {"id":"3","name":"C","progressState":"Achieved","progression":{"timeUnlocked":"2019-03-04T10:00:00Z"}}],
              "pagingInfo":{"continuationToken":"tok1","totalRecords":3}}}""",
        )
        assertEquals(listOf(Instant.parse("2019-03-03T20:12:11Z"), Instant.parse("2019-03-04T10:00:00Z")), p.unlocks)
        assertEquals("tok1", p.next)
    }

    @Test fun parsesThe360Shape() {
        val p = XboxDates.parsePage(
            """{"code":200,"content":{"achievements":[
              {"id":1,"name":"A","unlocked":true,"unlockedOnline":true,"timeUnlocked":"2010-03-03T20:12:11.0000000"},
              {"id":2,"name":"B","unlocked":false,"unlockedOnline":false,"timeUnlocked":"0001-01-01T00:00:00.0000000"},
              {"id":3,"name":"C","unlocked":true,"timeUnlocked":"2012-08-14T21:00:00Z"},
              {"id":4,"name":"D","unlockedOnline":true,"timeUnlocked":"1601-01-01T00:00:00Z"}],
              "pagingInfo":{"continuationToken":null,"totalRecords":4}}}""",
        )
        assertEquals(listOf(Instant.parse("2010-03-03T20:12:11Z"), Instant.parse("2012-08-14T21:00:00Z")), p.unlocks)   // no Z is read as UTC; unlocked=false and pre-2001 times are out
        assertNull(p.next)
        assertEquals(1, XboxDates.parsePage("""{"content":[{"unlocked":true,"timeUnlocked":"2011-01-01T00:00:00Z"}]}""").unlocks.size)   // a bare array under content
        try { XboxDates.parsePage("""{"content":{}}"""); throw AssertionError("expected") } catch (e: IllegalArgumentException) {}
        try { XboxDates.parsePage("nope"); throw AssertionError("expected") } catch (e: IllegalArgumentException) {}
    }

    @Test fun countsDistinctLondonDaysAcrossDst() {
        fun days(vararg i: String) = XboxDates.summarize(i.map { Instant.parse(it) }, now)!!.third
        // 29 Mar 2026: clocks go forward at 01:00. 23:30Z on the 28th is 23:30 on the 28th, 00:30Z on the 29th is the 29th, 23:30Z on the 29th is 00:30 on the 30th (BST).
        assertEquals(3, days("2026-03-28T23:30:00Z", "2026-03-29T00:30:00Z", "2026-03-29T23:30:00Z"))   // three UTC dates would say 2
        // 25 Oct 2026: clocks go back at 02:00 BST. 23:30Z on the 24th is 00:30 on the 25th (BST), 00:10Z on the 25th is 01:10 BST: one London day
        assertEquals(1, days("2026-10-24T23:30:00Z", "2026-10-25T00:10:00Z"))
        assertEquals(2, days("2026-07-01T22:59:00Z", "2026-07-01T23:00:00Z"))   // 23:59 and 00:00 BST
        val s = XboxDates.summarize(listOf(Instant.parse("2012-08-14T21:00:00Z"), Instant.parse("2010-03-03T20:12:11Z")), now)!!
        assertEquals("2010-03-03T20:12:11Z", s.first); assertEquals("2012-08-14T21:00:00Z", s.second)
        assertNull(XboxDates.summarize(emptyList(), now))
    }

    // ---- the planner ----

    private fun title(id: String, lp: Long, earned: Int, legacy: Boolean = true, modern: Boolean = false) =
        XboxTitle(id, "T$id", lp, ach = XboxAchievement(earned, 0, earned * 10, 0, 0, false), legacy360 = legacy, modernDevices = modern)
    private fun state(vararg e: Pair<String, Int?>) = JSONObject().put("t", JSONObject().also { t -> for ((id, m) in e) t.put(id, JSONObject().put("l", 1).also { if (m != null) it.put("m", m) }) })

    @Test fun plannerPicksOnlyUnknownMinutesWithEarnedAchievements() {
        val titles = listOf(title("A", 100, 5), title("B", 300, 5), title("C", 200, 0), title("D", 400, 5), title("E", 500, 5), title("F", 600, 5))
        // A, B unknown; C unknown but nothing earned; D known minutes; E never had stats fetched yet (no state entry); F unknown
        val st = state("A" to null, "B" to null, "C" to null, "D" to 120, "F" to null)
        assertEquals(listOf("F", "B", "A"), XboxDates.plan(titles, st, emptyMap(), 100, now).map { it.id })   // most recently played first
    }

    @Test fun plannerCapsAtFivePerRunAndNeedsTwentyRemaining() {
        val titles = (1..9).map { title("T$it", it.toLong(), 3) }
        val st = state(*(1..9).map { "T$it" to null as Int? }.toTypedArray())
        assertEquals(listOf("T9", "T8", "T7", "T6", "T5"), XboxDates.plan(titles, st, emptyMap(), 150, now).map { it.id })
        assertEquals(5, XboxDates.plan(titles, st, emptyMap(), 20, now).size)
        assertTrue(XboxDates.plan(titles, st, emptyMap(), 19, now).isEmpty())
        assertTrue("unknown remaining counts as none", XboxDates.plan(titles, st, emptyMap(), null, now).isEmpty())
        assertEquals(2, XboxDates.plan(titles, st, emptyMap(), 150, now, max = 2).size)
    }

    @Test fun plannerAsksOncePerTitleAndAgainOnlyWhenEarnedRises() {
        val st = state("A" to null)
        val stored = { status: String, earned: Int, at: String -> mapOf("A" to XboxDates.Stored(earned, status, Instant.parse(at).epochSecond)) }
        assertEquals(1, XboxDates.plan(listOf(title("A", 1, 5)), st, emptyMap(), 100, now).size)
        assertTrue(XboxDates.plan(listOf(title("A", 1, 5)), st, stored("ok", 5, "2026-12-01T00:00:00Z"), 100, now).isEmpty())
        assertTrue(XboxDates.plan(listOf(title("A", 1, 5)), st, stored("none", 5, "2026-12-01T00:00:00Z"), 100, now).isEmpty())
        assertEquals(1, XboxDates.plan(listOf(title("A", 1, 6)), st, stored("ok", 5, "2026-12-01T00:00:00Z"), 100, now).size)   // earned rose
        assertTrue("a recent failure waits", XboxDates.plan(listOf(title("A", 1, 5)), st, stored("failed", 5, "2026-12-15T00:00:00Z"), 100, now).isEmpty())
        assertEquals("an old failure is retried", 1, XboxDates.plan(listOf(title("A", 1, 5)), st, stored("failed", 5, "2026-12-01T00:00:00Z"), 100, now).size)
        assertEquals("a failure retries at once when earned rose", 1, XboxDates.plan(listOf(title("A", 1, 7)), st, stored("failed", 5, "2026-12-15T00:00:00Z"), 100, now).size)
    }

    // ---- the fetch ----

    private class Script(val results: MutableList<HttpResult>) : Http {
        val urls = ArrayList<String>(); val keys = ArrayList<String?>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); keys.add(req.headers["X-Authorization"]); return results.removeAt(0) }
    }
    private fun ok(body: String, remaining: Int = 100) = HttpResult.Ok(200, body, mapOf("x-ratelimit-remaining" to remaining.toString()))
    private fun lim(req: Int = 5) = AchLimits(req, 1_000_000, 60_000) { 0L }
    private val one = """{"content":{"achievements":[{"progressState":"Achieved","progression":{"timeUnlocked":"2019-03-03T20:12:11Z"}},{"progressState":"Achieved","progression":{"timeUnlocked":"2019-03-03T21:00:00Z"}},{"progressState":"Achieved","progression":{"timeUnlocked":"2019-04-01T10:00:00Z"}}]}}"""
    private val x360 = """{"content":{"achievements":[{"unlocked":true,"timeUnlocked":"2010-03-03T20:12:11"},{"unlocked":true,"timeUnlocked":"2012-08-14T21:00:00Z"}]}}"""

    @Test fun fetchUsesTheRightEndpointAndStoresOnlyDates() {
        val http = Script(mutableListOf(ok(x360), ok(one)))
        val o = XboxDates.run(http, "KEY", "777", listOf(title("A", 2, 2), title("B", 1, 3, legacy = false, modern = true)), lim(), 100, now) { }
        assertTrue(http.urls[0].endsWith("/api/v2/achievements/x360/777/title/A"))
        assertTrue(http.urls[1].endsWith("/api/v2/achievements/player/777/B"))
        assertTrue(http.keys.all { it == "KEY" })
        val a = o.rows[0]
        assertEquals("ok", a.status); assertEquals("2010-03-03T20:12:11Z", a.first); assertEquals("2012-08-14T21:00:00Z", a.last); assertEquals(2, a.days); assertEquals(2, a.earned)
        val b = o.rows[1]
        assertEquals("2019-03-03T20:12:11Z", b.first); assertEquals(2, b.days)   // two unlocks on 3 Mar count once
        assertEquals(2, o.requests); assertNull(o.error)
    }

    @Test fun mixedTitleAsks360FirstAndFallsBackToTheOneList() {
        val http = Script(mutableListOf(ok("""{"content":{"achievements":[]}}"""), ok(one)))
        val o = XboxDates.run(http, "K", "1", listOf(title("A", 2, 2, legacy = true, modern = true)), lim(), 100, now) { }
        assertTrue(http.urls[0].contains("/achievements/x360/1/title/A") && http.urls[1].contains("/achievements/player/1/A"))
        assertEquals("ok", o.rows.single().status)
        // the 360 list answers: one request
        val h2 = Script(mutableListOf(ok(x360)))
        assertEquals("ok", XboxDates.run(h2, "K", "1", listOf(title("A", 2, 2, legacy = true, modern = true)), lim(), 100, now) { }.rows.single().status)
        assertEquals(1, h2.urls.size)
    }

    @Test fun budgetSpentBeforeTheFallbackLeavesNoRow() {
        // B's 360 list is empty and the run's last request is gone: B gets no row (asked again next run), not "none"
        val http = Script(mutableListOf(ok(x360), ok("""{"content":{"achievements":[]}}""")))
        val o = XboxDates.run(http, "K", "1", listOf(title("A", 2, 2, legacy = true, modern = true), title("B", 1, 2, legacy = true, modern = true)), lim(2), 100, now) { }
        assertEquals(listOf("A"), o.rows.map { it.titleId })
        assertTrue(o.notes.contains("budget reached"))
    }

    @Test fun followsTheContinuationTokenAndCapsPages() {
        val page = { tok: String? -> ok("""{"content":{"achievements":[{"unlocked":true,"timeUnlocked":"2011-01-0${if (tok == null) 3 else 1}T10:00:00Z"}],"pagingInfo":{"continuationToken":${if (tok == null) "null" else "\"$tok\""}}}}""") }
        val http = Script(mutableListOf(page("a b"), page(null)))
        val o = XboxDates.run(http, "K", "1", listOf(title("A", 2, 2)), lim(), 100, now) { }
        assertTrue(http.urls[1].endsWith("?continuationToken=a+b"))
        assertEquals(2, o.rows.single().days)
        val endless = Script(MutableList(10) { page("t") })
        XboxDates.run(endless, "K", "1", listOf(title("A", 2, 2)), lim(10), 100, now) { }
        assertEquals(XboxDates.MAX_PAGES, endless.urls.size)
    }

    @Test fun failuresAndStops() {
        // 404 / unparseable: a failed row (retried later), the run goes on
        val http = Script(mutableListOf(HttpResult.Failure(404, ""), ok("not json"), ok(one)))
        val o = XboxDates.run(http, "K", "1", listOf(title("A", 3, 1, legacy = false, modern = true), title("B", 2, 1, legacy = false, modern = true), title("C", 1, 1, legacy = false, modern = true)), lim(), 100, now) { }
        assertEquals(listOf("failed", "failed", "ok"), o.rows.map { it.status })
        // 429 ends the run without a row for that title
        val h2 = Script(mutableListOf(ok(one), HttpResult.RateLimited(5)))
        val o2 = XboxDates.run(h2, "K", "1", listOf(title("A", 3, 1), title("B", 2, 1), title("C", 1, 1)), lim(), 100, now) { }
        assertEquals(1, o2.rows.size); assertTrue(o2.error!!.contains("429")); assertEquals(2, h2.urls.size)
        // an answer without dated unlocks is "none"
        assertEquals("none", XboxDates.run(Script(mutableListOf(ok("""{"content":{"achievements":[]}}"""))), "K", "1", listOf(title("A", 1, 1, legacy = false, modern = true)), lim(), 100, now) { }.rows.single().status)
    }

    @Test fun stopsWhenTheHourlyBudgetRunsLow() {
        val http = Script(mutableListOf(ok(one, remaining = 19), ok(one)))
        val o = XboxDates.run(http, "K", "1", listOf(title("A", 3, 1, legacy = false, modern = true), title("B", 2, 1, legacy = false, modern = true)), lim(), 100, now) { }
        assertEquals(1, http.urls.size); assertEquals(1, o.rows.size); assertEquals(19, o.remaining)
        val h2 = Script(MutableList(6) { ok(one) })
        assertEquals(5, XboxDates.run(h2, "K", "1", (1..6).map { title("T$it", 1, 1, legacy = false, modern = true) }, lim(5), 100, now) { }.requests)
    }

    @Test fun xuidAndDeviceFlagsComeFromTheTitleHistory() {
        assertEquals("0000000000000001", XboxParse.parseXuid(javaClass.getResource("/xbox/titlehistory.json")!!.readText()))
        assertNull(XboxParse.parseXuid("""{"content":{"xuid":"abc"}}"""))
        val titles = XboxParse.parseTitles(javaClass.getResource("/xbox/titlehistory.json")!!.readText()).associateBy { it.id }
        assertTrue(titles.getValue("1000000002").legacy360 && !titles.getValue("1000000002").modernDevices)
        assertTrue(!titles.getValue("1000000001").legacy360 && titles.getValue("1000000001").modernDevices)
        assertEquals("XboxHandoff(2 titles)", io.github.robhannan.playtracker.core.ach.XboxHandoff(titles.values.take(2), "999", 50, now).toString())   // never the xuid
    }

    // ---- storage ----

    @Test fun migrationToVersion8AddsTheDatesTableOnly() {
        val sql = Db.MIGRATION_V8_SQL.joinToString("\n")
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS ach_dates") && sql.contains("first_unlock TEXT, last_unlock TEXT, unlock_days INTEGER NOT NULL DEFAULT 0") && sql.contains("PRIMARY KEY (source, source_game_id)"))
        assertFalse(sql.contains("DROP") || sql.contains("DELETE") || sql.contains("ALTER"))
        val db = source("android/Db.kt")
        assertTrue(db.contains("const val VERSION = 19") && db.contains("8 to { db -> MIGRATION_V8_SQL.forEach(db::execSQL) }"))
        // not observations, not play days: the phase and the table never touch them
        val phase = source("android/AchPhase.kt")
        assertFalse(phase.contains("insertObservations") || phase.contains("play_days"))
        assertNotNull(Db.MIGRATIONS[8])
    }

    @Test fun datesNeverReachTheTotalsOrTheLastPlayedColumn() {
        // the rows only add firstUnlock/lastUnlock to the achievement rows: ReportTotal has no dates from them, so the heatmap, weeks, hero and totals cannot see them
        assertTrue(totals.all { it.lastPlayed == null || it.trackedMinutes > 0 })
        val h = html.substringAfter("id=\"heat\"").substringBefore("hm-f")
        assertFalse(h.contains("2012"))
    }

    /** Writes the samples when REPORT_XBOXUNK_SAMPLE_DIR names a directory (made-up data only); otherwise nothing. */
    @Test fun writeSamples() {
        val dir = System.getenv("REPORT_XBOXUNK_SAMPLE_DIR")
        org.junit.Assume.assumeTrue(dir != null)
        File(dir!!).mkdirs()
        File(dir, "xbox-unknown-report.html").writeText(html)
        File(dir, "xbox-unknown-detail.html").writeText(GamePage.render(detail(1, listOf(t(1, "xbox", null, 0)), ach.getValue(1)), "c"))
        File(dir, "xbox-unknown-detail-partial.html").writeText(GamePage.render(detail(2, listOf(t(2, "xbox", null, 0), t(2, "steam", 300, 0)), emptyList()), "c"))
    }

    private fun source(rel: String): String {
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/$rel") }.firstOrNull { it.exists() }
        assertNotNull(rel, f)
        return f!!.readText()
    }
}
