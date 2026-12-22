package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.PlatformIcons
import io.github.robhannan.playtracker.core.report.GameKey
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportFact
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.report.AchView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class GamePageTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")   // Wednesday
    private fun key(s: String, i: String, how: String = "exact") = ReportKey(s, i, how)
    private fun detail(
        name: String = "Game", keys: List<ReportKey> = listOf(key("steam", "1")), totals: List<ReportTotal> = emptyList(), days: List<ReportDay> = emptyList(),
        sessions: List<ReportSession> = emptyList(), sessionCount: Int = sessions.size, facts: List<ReportFact> = emptyList(),
        importedDays: List<ReportDay> = emptyList(), ach: List<AchRow> = emptyList(),
    ) = GameDetail(now, ReportGame(1, name, keys), totals, days, sessions, sessionCount, facts, importedDays = importedDays, ach = ach)
    private fun page(d: GameDetail) = GamePage.render(d, "csrf-x")
    private fun fact(src: String, id: String, plat: String, minutes: Int?, lp: String? = null, title: String? = null, category: String? = null, plays: Int? = null, concept: Long? = null) =
        ReportFact(src, id, plat, title, "2026-12-16T10:00:00Z", minutes, lp, null, category, plays, concept)

    @Test fun aMergedGameWithTwoNamesOffersMakePrimaryOnTheOtherKey() {
        val keys = listOf(key("steam", "1", "user"), key("xbox", "X", "user"))
        val facts = listOf(fact("steam", "1", "steam", 60, title = "Halo: The Master Chief Collection"), fact("xbox", "X", "xbox", 30, title = "Halo MCC (PC)"))
        val html = page(detail(name = "Halo MCC", keys = keys, facts = facts))
        assertTrue(html.contains("data-act=\"primary\" data-k=\"steam|1\""))
        assertFalse(html.contains("data-k=\"xbox|X\""))
        assertTrue(html.contains("<span class=\"pill\">primary</span>"))
        val same = page(detail(name = "Halo", keys = keys, facts = facts.map { it.copy(title = "Halo") }))
        assertFalse("nothing to swap when the names agree", same.contains("data-act=\"primary\""))
    }

    @Test fun posterBadgeAcceptsAnyCompletedListAndNeverJustPlaytime() {
        val steam = AchRow("steam", "1", 10, 10)
        val xbox = AchRow("xbox", "2", 1, null)
        val played = page(detail(totals = listOf(ReportTotal(1, "steam", 80, 0, null, "2026-12-01", null))))
        assertFalse(played.contains("class=\"seal"))
        assertTrue(played.substringBefore("</section>").contains("1 Dec 2026"))
        val mixed = page(detail(ach = listOf(steam, xbox)))
        assertTrue(mixed.contains("class=\"seal perfect\""))
        assertTrue(mixed.contains("</svg>11</a>"))
        val perfect = page(detail(ach = listOf(steam)))
        assertTrue(perfect.contains("class=\"seal perfect\" href=\"#achievements\""))
        assertTrue(perfect.contains("</svg>100%</a>"))
        assertTrue(perfect.contains("</svg>10 / 10</a>"))
    }

    @Test fun platformSharesUseKnownTotalsInDescendingOrder() {
        val rows = listOf(ReportTotal(1, "mac", 30, 0, null, null, null), ReportTotal(1, "steam", 90, 0, null, null, null))
        val html = page(detail(totals = rows))
        assertTrue(html.indexOf("75.0%") in 0 until html.indexOf("25.0%"))
        val logos = html.substringAfter("""class="devices" href="#platforms">""").substringBefore("</a>")
        assertTrue(logos.indexOf("/platforms/steam.svg") in 0 until logos.indexOf("/platforms/14.svg"))
        assertFalse(page(detail(totals = rows + rows[0].copy(platform = "pc", lifetimeMinutes = null))).contains("75.0%"))
        assertFalse(page(detail(totals = listOf(rows[0].copy(lifetimeAtLeast = true), rows[1]))).contains("75.0%"))
    }

    // ---- keys in addresses ----

    @Test fun keysRoundTripThroughTheAddress() {
        for (k in listOf(KeyRef("steam", "553850"), KeyRef("psn", "PPSA01230_00"), KeyRef("mac", "com.playstack.balatro"), KeyRef("import:x", "a b/c|d%e+f"), KeyRef("nintendo", "ドラゴン"))) {
            val href = GameKey.href(k)
            assertTrue(href, href.startsWith("/game/") && href.substring(6).all { it.isLetterOrDigit() && it.code < 128 || it in "%-._~" })
            assertEquals(k, GameKey.parsePath(href))
        }
        assertEquals("/game/steam%7C553850", GameKey.href(KeyRef("steam", "553850")))
        assertEquals(KeyRef("steam", "1"), GameKey.parsePath("/game/steam|1"))   // a browser may leave | raw
    }

    @Test fun malformedKeysAreRejected() {
        for (p in listOf("/game/", "/game/steam", "/game/%7C1", "/game/steam%7C", "/game/steam%7C1/extra", "/game/steam%7C%", "/game/steam%7C%zz", "/game/steam%7C%C3", "/game/st eam%7C1",
            "/game/steam%7C%00", "/game/bad%20src%7C1", "/game/steam%7C" + "x".repeat(201), "/game/ste%2Fam%7C1", "/game/steam%7Cé", "/gam/steam%7C1")) {
            assertNull(p, GameKey.parsePath(p))
        }
    }

    @Test fun theReportLinksWithTheSmallestKeyOfAGame() {
        val g = ReportGame(1, "G", listOf(key("steam", "9"), key("psn", "Z", "name"), key("psn", "A", "name")))
        assertEquals("/game/psn%7CA", GameKey.href(g))
        assertNull(GameKey.href(ReportGame(2, "none", emptyList())))
    }

    // ---- keys across rebuilds ----

    private fun total(src: String, id: String, title: String, plat: String, at: String, minutes: Int, lp: String, concept: Long? = null) = Observation(
        src, Kind.TOTAL, at, id, title, plat,
        JSONObject().put("minutes", minutes).put("last_played", lp).put("first_played", JSONObject.NULL).also { if (concept != null) it.put("concept_id", concept) }, "t$id$at$minutes",
    )
    private val cluster = listOf(
        total("steam", "553850", "HELLDIVERS", "steam", "2026-12-10T10:00:00Z", 100, "2026-12-09T09:00:00Z"),
        total("psn", "CUSA1", "HELLDIVERS", "ps4", "2026-12-10T10:01:00Z", 50, "2026-12-09T09:00:00Z", concept = 9),
        total("psn", "PPSA1", "HELLDIVERS", "ps5", "2026-12-10T10:02:00Z", 70, "2026-12-09T09:00:00Z", concept = 9),
        total("steam", "999", "Aardvark", "steam", "2026-12-10T10:03:00Z", 10, "2026-12-09T09:00:00Z"),
    )

    /** What ReportQueries.loadGame does, on derive's tables: find the game of a key, then that game's keys, days and lifetime. */
    private fun detailOf(r: DeriveResult, k: KeyRef): GameDetail? {
        val gid = r.aliases.firstOrNull { it.source == k.source && it.sourceGameId == k.sourceGameId }?.gameId ?: return null
        val name = r.games.first { it.id == gid }.name
        val keys = r.aliases.filter { it.gameId == gid }.map { ReportKey(it.source, it.sourceGameId, it.how) }
        val totals = r.lifetime.filter { it.gameId == gid }.map { ReportTotal(gid, it.platform, it.minutes, 0, it.firstPlayed, null, null) }
        val days = r.playDays.filter { it.gameId == gid }.map { ReportDay(gid, it.platform, it.date, it.minutes, it.minutesKnown, it.basis) }
        return GameDetail(now, ReportGame(gid, name, keys), totals, days, emptyList(), 0, emptyList())
    }

    @Test fun aKeyKeepsOpeningItsGameAcrossAMergeAndASplitRebuild() {
        val merged = detailOf(Derive.run(cluster), KeyRef("psn", "CUSA1"))!!
        assertEquals(3, merged.game.keys.size)
        assertEquals("the same game from any of its keys", merged.game.keys.toSet(), detailOf(Derive.run(cluster), KeyRef("steam", "553850"))!!.game.keys.toSet())
        assertTrue(page(merged).contains(">merged by name</span>"))

        val split = Resolve.toObservations(
            Resolve.parse("""{"action":"split","keys":[{"source":"psn","source_game_id":"CUSA1"},{"source":"psn","source_game_id":"PPSA1"}]}"""),
            Instant.parse("2026-12-16T12:00:00Z"), { true }, { "id1" },
        )
        val after = Derive.run(cluster + split)
        val psn = detailOf(after, KeyRef("psn", "CUSA1"))!!
        val steam = detailOf(after, KeyRef("steam", "553850"))!!
        assertEquals(setOf("CUSA1", "PPSA1"), psn.game.keys.map { it.sourceGameId }.toSet())
        assertEquals(listOf("553850"), steam.game.keys.map { it.sourceGameId })
        assertNotEquals(psn.game.id, steam.game.id)
        assertFalse(page(steam).contains(">merged by name</span>"))
        assertTrue("the detached cluster is edited by you, with a Reset", page(psn).contains("edited by you") && page(psn).contains("data-act=\"reset\""))
        // a key that no game has any more is unknown
        assertNull(detailOf(after, KeyRef("psn", "GONE")))
    }

    // ---- rendering ----

    @Test fun namesAndIdsAreEscapedEverywhere() {
        val evil = "<script>alert(1)</script> & \"q\""
        val html = page(detail(
            name = evil, keys = listOf(key("steam", "<i>1", "name"), key("psn", "\"><b>x", "name")),
            totals = listOf(ReportTotal(1, "steam", 10, 5, "2026-01-01T00:00:00Z", "2026-12-15", "2026-12-15")),
            days = listOf(ReportDay(1, "steam", "2026-12-15", 5, true, "daily")),
            sessions = listOf(ReportSession(1, "<mac>", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z", "<exact>")),
            facts = listOf(fact("psn", "\"><b>x", "ps5", 3, title = "<b>T</b>", category = "<c>", plays = 2, concept = 7)),
        ))
        assertFalse(html.contains("<script>alert")); assertFalse(html.contains("<i>1")); assertFalse(html.contains("\"><b>")); assertFalse(html.contains("<b>T</b>"))
        assertFalse(html.contains("<mac>")); assertFalse(html.contains("<exact>")); assertFalse(html.contains("<c>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;q&quot;"))
        assertEquals("only the page's own script", 1, Regex("<script").findAll(html).count())
        assertTrue(html.contains("<meta name=\"csrf\" content=\"csrf-x\">"))
    }

    @Test fun aGameWithNoTrackedPlayHasEveryEmptyState() {
        val html = page(detail(totals = listOf(ReportTotal(1, "steam", 600, 0, "2020-05-01T10:00:00Z", null, null))))
        assertTrue(html.contains("No tracked play yet."))
        assertTrue(html.contains("10 h in the total was played before tracking began"))
        assertTrue(html.contains("No tracked play in the last 26 weeks."))
        assertFalse(html.contains("id=\"when\""))                     // no sessions, no time-of-day card
        assertTrue(html.contains("Nothing stored from the platforms"))
        assertTrue(html.contains("First played 1 May 2020"))
        assertTrue(html.contains("<strong>10 h</strong>"))
        assertFalse(html.contains("class=\"wk\""))
        assertTrue(html.contains("href=\"/\"") && html.contains("Back to report"))
        // a game with nothing at all
        val bare = page(detail())
        assertTrue(bare.contains("Not played since tracking began.") && bare.contains("time not reported"))
    }

    @Test fun historyIsGroupedByMonthNewestFirstWithUnknownMinutesAndBasis() {
        val days = listOf(
            ReportDay(1, "steam", "2026-11-03", 60, true, "delta"), ReportDay(1, "steam", "2026-12-15", 90, true, "daily"),
            ReportDay(1, "pc", "2026-12-15", 0, false, "delta"), ReportDay(1, "steam", "2026-12-02", 30, true, "sessions"),
        )
        val html = page(detail(days = days, totals = listOf(ReportTotal(1, "steam", null, 180, null, "2026-12-15", "2026-11-03"), ReportTotal(1, "pc", null, 0, null, "2026-12-15", "2026-12-15"))))
        val dec = html.indexOf("December 2026"); val nov = html.indexOf("November 2026")
        assertTrue(dec in 0 until nov)
        assertTrue(html.indexOf("Tue 15 Dec") < html.indexOf("Wed 2 Dec"))
        assertTrue(html.contains("time unknown") && html.contains("from total change"))
        assertFalse("the usual bases go unsaid", html.contains("daily report") || html.contains("from sessions"))
        assertTrue("days without session times say so", html.contains("no times reported") && html.contains("times not listed"))
        assertTrue(html.contains("1 h 30 m"))
        assertTrue(html.contains("class=\"wk\""))   // some play in the last 26 weeks
        assertTrue(html.contains("<summary><span>December 2026</span><span class=\"sub\">2 days</span><span class=\"total\">2 h</span>"))
    }

    @Test fun importedDaysAreAttributedAndStayOutOfTracked() {
        val imported = listOf(ReportDay(1, "ps5", "2024-03-02", 90, true, "import"), ReportDay(1, "ps5", "2024-03-01", 30, true, "import"))
        val html = page(detail(totals = listOf(ReportTotal(1, "ps5", 600, 0, null, null, null)), importedDays = imported))
        assertTrue(html.contains("Sony data report") && !html.contains("approx."))
        assertTrue(html.contains("2 h dated<") || html.contains("2 h dated\""))                       // the "Before tracking" stat says how much of it is dated
        assertTrue(html.contains("<summary><span>March 2024</span><span class=\"sub\">2 days</span><span class=\"total\">2 h</span>"))
        assertTrue(html.contains("10 h"))                                      // the total is the lifetime alone: imports add nothing on top
        assertTrue(!html.contains("No tracked play yet"))
    }

    @Test fun pcLabelsNameTheSourceOnlyWhenAGameHasBoth() {
        val t = listOf(ReportTotal(1, "steam", 100, 10, null, null, null), ReportTotal(1, "pc", 50, 5, null, null, null))
        val both = page(detail(totals = t, days = listOf(ReportDay(1, "steam", "2026-12-15", 10, true, "delta"), ReportDay(1, "pc", "2026-12-15", 5, true, "delta"))))
        assertTrue(both.contains("<span class=\"chip steam\">" + PlatformIcons.use("steam") + "PC (Steam)</span>") && both.contains("<span class=\"chip pc\">" + PlatformIcons.use("pc") + "PC (Xbox)</span>"))
        val one = page(detail(totals = listOf(t[0]), days = listOf(ReportDay(1, "steam", "2026-12-15", 10, true, "delta"))))
        assertTrue(one.contains("<span class=\"chip steam\">" + PlatformIcons.use("steam") + "PC</span>")); assertFalse(one.contains("PC (Steam)"))
        val deck = page(detail(totals = listOf(ReportTotal(1, "deck", 5, 0, null, null, null))))
        assertTrue(deck.contains("<span class=\"chip deck\">" + PlatformIcons.use("deck") + "Steam Deck</span>"))
        assertTrue("the band takes the main platform's colour", both.contains("<section class=\"band steam\">"))
    }

    @Test fun sessionsSitUnderTheirDayOnATimeOfDayTrack() {
        val s = listOf(
            ReportSession(1, "mac", "2026-12-15T19:05:00Z", "2026-12-15T20:25:00Z", "exact"),
            ReportSession(1, "ps5", "2026-12-14T17:40:00Z", null, "inferred"),
        )
        val days = listOf(ReportDay(1, "mac", "2026-12-15", 80, true, "sessions"), ReportDay(1, "ps5", "2026-12-14", 0, false, "daily"))
        val html = page(detail(sessions = s, sessionCount = 5, days = days))
        assertTrue(html.contains("19:05–20:25") && html.contains("17:40– no end"))
        assertTrue(html.indexOf("Tue 15 Dec") < html.indexOf("19:05–20:25") && html.indexOf("19:05–20:25") < html.indexOf("Mon 14 Dec"))
        assertTrue("19:05 is 79.5% of the day", html.contains("<i class=\"mac\" style=\"left:79.51%;width:5.56%\""))
        assertTrue(html.contains("1 h 20 m") && html.contains("<span class=\"pill gold\">inferred</span>") && !html.contains("<span class=\"pill gold\">exact</span>"))
        assertTrue(html.contains("Session times are listed for the newest 2 of 5 sessions."))
        assertTrue(html.contains("2 days · 5 sessions"))
        assertTrue(html.contains("id=\"when\"") && html.contains("newest 2 sessions") && html.contains("Mostly <b>19:00–21:00</b>"))
        assertFalse("no separate sessions list", html.contains("id=\"sessions\""))
    }

    @Test fun aSessionPastMidnightShowsOnBothDays() {
        val s = listOf(ReportSession(1, "mac", "2026-12-15T23:30:00Z", "2026-12-16T00:30:00Z", "exact"))
        val days = listOf(ReportDay(1, "mac", "2026-12-15", 30, true, "sessions"), ReportDay(1, "mac", "2026-12-16", 30, true, "sessions"))
        val html = page(detail(sessions = s, days = days))
        assertTrue(html.contains("<i class=\"mac\" style=\"left:97.92%;width:2.08%\"") && html.contains("<i class=\"mac\" style=\"left:0.00%;width:2.08%\""))
        assertEquals("listed once, under the day it started", 1, Regex("23:30–00:30").findAll(html).count() - Regex("title=\"23:30–00:30\"").findAll(html).count())
        assertFalse("one platform: no chips under the days", html.contains("<div class=\"hd-s\"><span><span class=\"chip"))
    }

    @Test fun psnEditionsSharePlatformStatsAndOneTrophyList() {
        val facts = listOf(
            fact("psn", "A", "ps4", 4464, "2018-02-18T11:16:38Z", plays = 44, concept = 9).copy(firstPlayed = "2017-12-27T17:06:35Z"),
            fact("psn", "B", "ps4", 310, "2022-04-01T15:50:33Z", plays = 7, concept = 9).copy(firstPlayed = "2022-03-07T21:53:25Z"),
        )
        val trophy = AchRow("psn", "B", 63, 79, detail = JSONObject("""{"np":"shared","plat":"ps4","pct":78,"db":65,"b":54}"""), fetchedAt = "2022-04-01T16:00:00Z")
        val rows = listOf(trophy.copy(sourceGameId = "A", earned = 62, fetchedAt = "2022-03-01T16:00:00Z"), trophy)
        val html = page(detail(keys = facts.map { key(it.source, it.sourceGameId) }, facts = facts, ach = rows))
        val cards = html.substringAfter("id=\"platform-facts\"").substringBefore("</section>")
        assertEquals(1, "Times played".toRegex().findAll(cards).count())
        assertTrue(cards.contains("79 h 34 m") && cards.contains("<b>51</b>"))
        assertTrue(cards.contains("27 Dec 2017") && cards.contains("1 Apr 2022"))
        assertFalse(cards.contains("18 Feb 2018") || cards.contains("7 Mar 2022"))
        assertEquals(1, "card achc".toRegex().findAll(html).count())
        assertTrue(html.contains("63 of 79") && html.contains("54/65") && html.contains("78%"))
        assertFalse(html.contains("0 of 2 completed"))
        val mark = StringBuilder().also { AchView.mark(it, rows) }.toString()
        assertTrue(mark.contains("63 of 79") && !mark.contains("62 of 79"))
    }

    @Test fun psnConsolesAndIndependentOrUnidentifiedTrophyListsStaySeparate() {
        val facts = listOf(fact("psn", "A", "ps4", 60, plays = 2), fact("psn", "B", "ps5", 30, plays = 3))
        val rows = listOf("one", "two", null, null).mapIndexed { i, id -> AchRow("psn", "id$i", 3, 5, detail = JSONObject().put("np", id)) }
        val html = page(detail(keys = facts.map { key(it.source, it.sourceGameId) }, facts = facts, ach = rows))
        assertEquals(2, "Times played".toRegex().findAll(html).count())
        assertTrue(html.contains("0 of 4 at 100%"))
    }

    @Test fun platformFactsShowOnlyStoredFields() {
        val facts = listOf(
            fact("psn", "PPSA1", "ps5", 600, lp = "2026-12-10T12:00:00Z", title = "Game PS5", category = "ps5_native_game", plays = 12, concept = 777),
            fact("xbox", "X1", "xbox", null, lp = "2026-12-01T12:00:00Z"),
            fact("steam", "1", "steam", 120, lp = "2026-12-12T12:00:00Z"), fact("steam", "1", "deck", 40), fact("steam", "1", "mac", 5),
        )
        val d = detail(keys = listOf(key("psn", "PPSA1"), key("xbox", "X1"), key("steam", "1"), key("nintendo", "N1")), facts = facts,
            days = listOf(ReportDay(1, "switch2", "2026-12-14", 30, true, "daily"), ReportDay(1, "switch2", "2026-12-13", 20, true, "daily")))
        val html = page(d)
        assertTrue(html.contains("Times played (PlayStation&#39;s count)") && html.contains("<b>12</b>"))
        assertTrue(html.contains("ps5 native game") && html.contains("PlayStation concept") && html.contains("777"))
        assertTrue(html.contains("Listed as Game PS5"))
        assertTrue(html.contains("not reported for this title"))
        assertTrue(html.contains("Steam Deck") && html.contains("<span class=\"chip mac\">" + PlatformIcons.use("mac") + "Mac</span>"))
        assertTrue(html.contains("Days with play reported") && html.contains("<b>2</b>"))
        assertFalse(html.contains("account"))
    }

    @Test fun importedLowerBoundsShowAPlusAndTheImportBlock() {
        val k = listOf(key("import:switch-play-activity", "title:mk8", "name"), key("nintendo", "N1"))
        val facts = listOf(ReportFact.parse("import:switch-play-activity", "title:mk8", "switch", "Mario Kart 8 Deluxe", "2026-12-15T12:00:00Z",
            """{"minutes":2400,"last_played":null,"first_played":null,"at_least":true}""")!!)
        assertTrue(facts[0].atLeast)
        val html = page(detail(keys = k, facts = facts, totals = listOf(ReportTotal(1, "switch", 2400, 90, null, "2026-12-16", "2026-12-16", true)),
            days = listOf(ReportDay(1, "switch", "2026-12-16", 90, true, "daily"))))
        assertTrue(html.contains("Switch Play Activity") && html.contains("(imported 15 Dec 2026)"))
        assertTrue(html.contains("40 h+ <span class=\"muted\">or more</span>"))
        assertTrue(html.contains("41 h 30 m+"))            // total: 40 h lower bound + 1 h 30 tracked
        assertTrue(html.contains("Before tracking 40 h+"))
        assertTrue(html.contains("Tracked 1 h 30 m"))
        assertFalse(html.contains("as of Tue 15 Dec") && html.contains("Switch Play Activity <span class=\"sub\">as of"))
        val little = page(detail(keys = listOf(key("import:switch-play-activity", "title:vb")),
            facts = listOf(ReportFact.parse("import:switch-play-activity", "title:vb", "switch", "Virtual Boy", "2026-12-15T12:00:00Z", """{"minutes":null,"at_least":true}""")!!),
            totals = listOf(ReportTotal(1, "switch", null, 0, null, null, null, true))))
        assertTrue(little.contains("played a little while"))
        assertFalse(little.contains("time not reported"))
        // an ordinary total is unchanged: no plus
        assertFalse(page(detail(totals = listOf(ReportTotal(1, "steam", 120, 0, null, null, null)))).contains("2 h+"))
    }

    @Test fun factParsingKeepsNullsAndRejectsGarbage() {
        val f = ReportFact.parse("xbox", "1", "xbox", "T", "2026-12-16T10:00:00Z", """{"minutes":null,"last_played":"2026-12-01T00:00:00Z","first_played":null}""")!!
        assertNull(f.minutes); assertNull(f.firstPlayed); assertEquals("2026-12-01T00:00:00Z", f.lastPlayed)
        val p = ReportFact.parse("psn", "1", "ps5", null, "x", """{"minutes":5,"category":"ps5_native_game","play_count":3,"concept_id":99}""")!!
        assertEquals(5, p.minutes); assertEquals(3, p.playCount); assertEquals(99L, p.conceptId)
        assertNull(ReportFact.parse("psn", "1", "ps5", null, "x", "not json"))
    }

    @Test fun theDetailPageIsSelfContainedAndHasTheEditActions() {
        val d = detail(keys = listOf(key("steam", "1"), key("psn", "A", "name"), key("psn", "B", "name")), days = listOf(ReportDay(1, "steam", "2026-12-15", 10, true, "delta")))
        val html = page(d)
        assertFalse(Regex("(src|action)=\"(https?:)?//", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertTrue("the only outside links are plain steamgriddb.com and igdb.com links that open in a new tab", Regex("href=\"((?:https?:)?//[^\"]*)\"").findAll(html).all { it.groupValues[1].startsWith("https://www.steamgriddb.com/") || it.groupValues[1].startsWith("https://www.igdb.com") })
        assertFalse(html.contains("url(") || html.contains("@import") || html.replace(Favicon.LINK, "").contains("<link") || Regex("""<img [^>]*>""").findAll(html).any { !it.value.contains("""src="/platforms/""") })
        assertTrue(html.contains("prefers-color-scheme:dark") && html.contains("max-width:640px"))
        assertTrue(html.contains("data-act=\"split\"") && html.contains("choose keys") && html.contains("psn|A"))
        assertFalse("the anchor key is not offered for splitting", html.contains("data-k=\"steam|1\""))
        assertTrue(page(detail()).contains("not merged by name"))
    }

    @Test fun keysAndMergingSitCollapsedAtTheBottomOfTheDetailPage() {
        val html = page(detail(keys = listOf(key("steam", "1"), key("psn", "A", "name"), key("psn", "B", "user"))))
        val adv = html.indexOf("<details class=\"adv\" id=\"advanced\"><summary>Advanced: keys, merging, story and goals</summary>")
        assertTrue(adv > 0)
        assertTrue(html.contains("""data-act="hide" data-keys="[&quot;steam|1&quot;,&quot;psn|A&quot;,&quot;psn|B&quot;]""""))
        assertFalse("collapsed by default", html.substring(adv, adv + 60).contains(" open"))
        for (s in listOf("merged by name", "edited by you", "data-act=\"split\"", "data-act=\"reset\"", "id=\"keys\""))
            assertTrue("$s is inside the advanced block", html.indexOf(s) > adv)
        assertTrue("after the page's own sections", adv > html.indexOf("id=\"platforms\"").let { if (it < 0) 0 else it })
        assertTrue("a split from the detail page goes back to the report", scriptHas(html, "location.assign('/')"))
    }

    /** With REPORT_HISTORY_SAMPLE_OUT set, writes a game page with a few months of Mac sessions and PS5 days. */
    @Test fun writeHistorySample() {
        val out = System.getenv("REPORT_HISTORY_SAMPLE_OUT")
        org.junit.Assume.assumeTrue(out != null)
        val rnd = java.util.Random(7)
        val today = java.time.LocalDate.of(2026, 12, 15)
        val days = ArrayList<ReportDay>(); val imported = ArrayList<ReportDay>(); val sessions = ArrayList<ReportSession>()
        for (back in 0 until 170) {
            val d = today.minusDays(back.toLong())
            val rate = if (d.monthValue >= 10) .32 else if (d.monthValue >= 8) .12 else .06
            if (back != 0 && rnd.nextDouble() >= rate) continue
            if (d.monthValue >= 10 && (back == 0 || rnd.nextDouble() < .72)) {
                var start = if (rnd.nextDouble() < .15) 12 * 60 + 20 else 19 * 60 + rnd.nextInt(150)
                var total = 0
                repeat(if (rnd.nextDouble() < .25) 2 else 1) {
                    val len = 25 + rnd.nextInt(140)
                    val s = d.atStartOfDay(java.time.ZoneOffset.UTC).plusMinutes(start.toLong())
                    sessions.add(ReportSession(1, "mac", s.toInstant().toString(), s.plusMinutes(len.toLong()).toInstant().toString(), if (rnd.nextDouble() < .08) "inferred" else "exact"))
                    total += len; start += len + 30 + rnd.nextInt(60)
                }
                days.add(ReportDay(1, "mac", d.toString(), total, true, "sessions"))
                if (rnd.nextDouble() < .18) days.add(ReportDay(1, "ps5", d.toString(), 20 + rnd.nextInt(90), true, "daily"))
            } else if (d.monthValue < 10) imported.add(ReportDay(1, "ps5", d.toString(), 30 + rnd.nextInt(150), true, "import"))
            else if (rnd.nextDouble() < .15) days.add(ReportDay(1, "ps5", d.toString(), 0, false, "daily"))
            else days.add(ReportDay(1, "ps5", d.toString(), 30 + rnd.nextInt(150), true, if (rnd.nextDouble() < .4) "delta" else "daily"))
        }
        val totals = listOf(ReportTotal(1, "mac", 0, days.filter { it.platform == "mac" }.sumOf { it.minutes }, null, null, null),
            ReportTotal(1, "ps5", 600, days.filter { it.platform == "ps5" }.sumOf { it.minutes }, null, null, null))
        sessions.sortByDescending { it.start }
        java.io.File(out!!).apply { parentFile?.mkdirs() }.writeText(page(detail(name = "Hollow Lanterns", totals = totals, days = days, sessions = sessions, importedDays = imported)))
    }
}
