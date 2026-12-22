package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.Replay
import io.github.robhannan.playtracker.core.report.ReplayInput
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.report.ReplayUnlock
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.LocalDate

class ReplayTest {
    private val now = Instant.parse("2026-12-18T12:00:00Z")
    private fun g(id: Int, name: String, src: String = "steam") = ReportGame(id, name, listOf(ReportKey(src, "$id", "exact")))
    private val hades = g(1, "Hades II")
    private val astro = g(2, "Astro Bot", "psn")
    private val forza = g(3, "Forza Horizon 5", "xbox")
    private val old = g(4, "Destiny 2")
    private fun d(game: ReportGame, p: String, date: String, m: Int, known: Boolean = true, basis: String = "delta") = ReportDay(game.id, p, date, m, known, basis)

    private fun input(
        days: List<ReportDay>, unlocks: List<ReplayUnlock> = emptyList(), sessions: List<ReportSession> = emptyList(),
        evidence: Map<LocalDate, List<HeatUnk>> = emptyMap(), firstSeen: Map<Int, LocalDate> = emptyMap(), year: Int = 2026,
        finished: Map<Int, LocalDate> = emptyMap(), completed: Set<Int> = emptySet(),
    ) = ReplayInput(now, year, listOf(hades, astro, forza, old), days, sessions, unlocks, evidence, firstSeen, finished, completed, years = listOf(2026, 2025))

    @Test fun ranksGamesByKnownMinutesThenDaysAndAddsUpTheYear() {
        val s = Replay.compute(input(listOf(
            d(hades, "steam", "2026-03-01", 120), d(hades, "deck", "2026-03-02", 60),
            d(astro, "ps5", "2026-03-01", 200),
            d(forza, "xbox", "2026-04-01", 0, known = false), d(forza, "xbox", "2026-04-02", 0, known = false),
            d(old, "steam", "2025-12-31", 500),   // last year: ignored
        )))
        assertEquals(listOf("Astro Bot", "Hades II", "Forza Horizon 5"), s.games.map { it.game.name })
        assertEquals(380, s.minutes)
        assertEquals(4, s.activeDays)
        assertTrue(s.hasUnknown)
        assertEquals(listOf("steam", "deck"), s.games[1].platforms)
        assertTrue(s.games[2].unknown)
        assertEquals(listOf("ps5", "steam", "deck", "xbox"), s.platforms.map { it.platform })
        assertEquals(3, s.busiestMonth)
        assertEquals(LocalDate.parse("2026-03-01"), s.busiestDay!!.date)
        assertEquals(320, s.busiestDay!!.minutes)
        assertTrue(s.partial)
        assertEquals(LocalDate.parse("2026-12-18").dayOfYear, s.daysInYear)
    }

    @Test fun streakIsTheLongestRunOfDaysAndTheLatestWinsATie() {
        val days = listOf("2026-01-01", "2026-01-02", "2026-01-05", "2026-01-06", "2026-01-07", "2026-02-01", "2026-02-02", "2026-02-03").map(LocalDate::parse)
        val st = Replay.streak(days)!!
        assertEquals(3, st.days); assertEquals(LocalDate.parse("2026-02-01"), st.from); assertEquals(LocalDate.parse("2026-02-03"), st.to)
        assertNull(Replay.streak(emptyList()))
    }

    @Test fun achievementAndLastPlayedDaysCountAsPlayWithoutTime() {
        val day = LocalDate.parse("2026-05-10")
        val s = Replay.compute(input(
            listOf(d(hades, "steam", "2026-05-01", 30)),
            unlocks = listOf(
                ReplayUnlock(forza.id, "Common", "2026-05-10T20:00:00Z", 40.0, null, "xbox"),
                ReplayUnlock(forza.id, "Rare one", "2026-05-10T21:00:00Z", 0.4, "https://example/icon.jpg", "xbox"),
                ReplayUnlock(forza.id, "Last year", "2025-05-10T21:00:00Z", 0.1, null, "xbox"),
            ),
            evidence = mapOf(day to listOf(HeatUnk(forza.id, achievements = 2))),
        ))
        assertEquals(2, s.activeDays)
        assertEquals(2, s.unlocks)
        assertEquals("Rare one", s.rarest!!.name)
        val f = s.games.first { it.game.id == forza.id }
        assertEquals(1, f.days); assertEquals(2, f.achievements); assertTrue(f.unknown)
        assertEquals(1, s.sources.evidenceOnly); assertEquals(1, s.sources.tracked)
    }

    @Test fun aNewGameIsOneWhoseFirstKnownPlayIsInTheYear() {
        val s = Replay.compute(input(
            listOf(d(hades, "steam", "2026-05-01", 30), d(old, "steam", "2026-05-02", 90), d(astro, "ps5", "2026-06-01", 10)),
            firstSeen = mapOf(hades.id to LocalDate.parse("2026-05-01"), old.id to LocalDate.of(1970, 1, 1), astro.id to LocalDate.parse("2024-02-02")),
        ))
        assertEquals(listOf("Hades II"), s.newGames.map { it.game.name })
    }

    @Test fun sessionsGiveTheHoursAcrossHourBoundariesInLocalTime() {
        // 21:30 to 23:15 London time in summer (BST): 20:30Z to 22:15Z.
        val sessions = (1..5).map { ReportSession(hades.id, "mac", "2026-07-0${it}T20:30:00Z", "2026-07-0${it}T22:15:00Z", "exact") }
        val s = Replay.compute(input(listOf(d(hades, "mac", "2026-07-01", 105)), sessions = sessions))
        val h = s.hours!!
        assertEquals(5 * 30, h[21]); assertEquals(5 * 60, h[22]); assertEquals(5 * 15, h[23]); assertEquals(5 * 105, h.sum())
        assertEquals(5, s.sessionCount)
        assertEquals(105, s.longestSession!!.second)
        assertEquals("owl", s.persona!!.key)
        // fewer than the minimum: no clock slide
        assertNull(Replay.compute(input(listOf(d(hades, "mac", "2026-07-01", 105)), sessions = sessions.take(4))).hours)
    }

    @Test fun personaPicksTheDevoteeWhenOneGameTookMostOfTheTime() {
        val s = Replay.compute(input(listOf(d(hades, "steam", "2026-02-01", 900), d(astro, "ps5", "2026-02-02", 100))))
        assertEquals("devotee", s.persona!!.key)
        assertTrue(s.persona!!.why.contains("Hades II"))
    }

    @Test fun finishedStoriesAndCompletedListsInTheYear() {
        val s = Replay.compute(input(
            listOf(d(hades, "steam", "2026-02-01", 60)),
            finished = mapOf(hades.id to LocalDate.parse("2026-02-01"), astro.id to LocalDate.parse("2025-03-03")), completed = setOf(hades.id),
        ))
        assertEquals(listOf("Hades II"), s.finished.map { it.first.game.name })
        assertEquals(listOf("Hades II"), s.completed.map { it.game.name })
    }

    @Test fun defaultYearIsLastYearInEarlyJanuary() {
        assertEquals(2026, Replay.defaultYear(now))
        assertEquals(2026, Replay.defaultYear(Instant.parse("2027-01-10T12:00:00Z")))
        assertEquals(2027, Replay.defaultYear(Instant.parse("2027-01-20T12:00:00Z")))
    }

    @Test fun yearParamAcceptsOnlyAPlausibleYear() {
        assertEquals(2025, ReplayPage.yearParam("/replay?y=2025", now))
        assertEquals(2025, ReplayPage.yearParam("/replay?x=1&y=2025", now))
        for (t in listOf("/replay", "/replay?y=", "/replay?y=20255", "/replay?y=abcd", "/replay?y=1900", "/replay?y=2099", "/replay?y=-202")) assertNull(t, ReplayPage.yearParam(t, now))
    }

    @Test fun pageEscapesNamesAndLoadsNothingButArtwork() {
        val evil = ReportGame(9, "<script>alert(1)</script>\"&", listOf(ReportKey("steam", "9", "exact")))
        val inp = ReplayInput(
            now, 2026, listOf(evil, hades), listOf(ReportDay(9, "steam", "2026-03-01", 300, true), ReportDay(1, "steam", "2026-03-02", 30, true)),
            unlocks = listOf(ReplayUnlock(9, "<b>x</b>", "2026-03-01T10:00:00Z", 1.5, "https://shared.akamai.steamstatic.com/a.jpg", "steam")),
            art = mapOf(9 to GameArt(poster = ArtRef("https://cdn2.steamgriddb.com/p.png", 600, 900))), years = listOf(2026, 2024),
        )
        val html = ReplayPage.render(Replay.compute(inp), inp)
        assertFalse(html.contains("<script>alert"))
        assertFalse(html.contains("<b>x</b>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;&quot;&amp;"))
        assertTrue(html.contains("href=\"/replay?y=2024\""))
        assertTrue(html.contains("href=\"/game/steam%7C9\""))
        // every src is an artwork address or the favicon; no stylesheet, font or script from outside
        val srcs = Regex("""\bsrc="([^"]*)"""").findAll(html).map { it.groupValues[1] }.toList()
        assertTrue(srcs.isNotEmpty())
        assertTrue(srcs.toString(), srcs.all { it.startsWith("https://cdn2.steamgriddb.com/") || it.startsWith("https://shared.akamai.steamstatic.com/") })
        assertFalse(html.contains("@import")); assertFalse(Regex("""url\(""").containsMatchIn(html))
        assertTrue(Regex("<img[^>]*>").findAll(html).all { it.value.contains("referrerpolicy=\"no-referrer\"") })
        assertTrue(html.contains("Your game of the year"))
        val card = html.substringAfter("aria-label=\"Summary\"").substringBefore("id=\"save-status\"")
        assertTrue(card.contains("Download Replay card as PNG"))
        assertTrue(card.contains("data-cover=\"/replay/cover/9\""))
        assertFalse(card.contains("Replay another year"))
    }

    @Test fun platformSlideUsesTheLeadingMarkAndItsColour() {
        val inp = input(listOf(d(astro, "ps5", "2026-05-02", 120), d(hades, "steam", "2026-05-01", 30)))
        val html = ReplayPage.render(Replay.compute(inp), inp)
        val slide = html.substringAfter("aria-label=\"Platforms\"").substringBefore("</section>")
        assertTrue(html.contains(io.github.robhannan.playtracker.core.report.Brand.PLAYD_REPLAY))
        assertTrue(html.contains("id=\"pi-ps5\""))
        assertTrue(slide.substringBefore("<h2").contains("href=\"#pi-ps5\""))
        assertTrue(slide.contains("--d:1;color:#70deeb\"" + ">PS5</h2>"))
        assertTrue(slide.substringAfter("<ul").contains("href=\"#pi-steam\""))
    }

    @Test fun singleGameGetsALargeCoverAndDatedArtworkWithoutRemoteArt() {
        val inp = input(listOf(d(astro, "ps5", "2026-05-17", 120)))
        val stats = Replay.compute(inp)
        val html = ReplayPage.render(stats, inp)
        assertTrue(html.contains("wall fan"))
        assertTrue(html.contains("pathLength=\"100\""))
        assertTrue(html.contains(">17</text>"))
        assertTrue(html.contains("Astro Bot"))
        assertFalse(html.contains("<img "))
    }

    @Test fun anEmptyYearSaysSoAndOffersTheOthers() {
        val inp = ReplayInput(now, 2023, listOf(hades), emptyList(), years = listOf(2026))
        val html = ReplayPage.render(Replay.compute(inp), inp)
        assertTrue(html.contains("Nothing recorded for 2023."))
        assertFalse(html.contains("class=\"save\""))
        assertTrue(html.contains("href=\"/replay?y=2026\""))
        assertFalse(html.contains("game of the year"))
    }

    @Test fun theRouteNeedsTheCookieAndPassesTheYear() {
        val token = "ab".repeat(32)
        val asked = ArrayList<Int?>()
        val covers = ArrayList<Int>()
        val web = WebHooks(page = { "" }, resolve = { 0 }, replay = { y -> asked.add(y); "<html>replay $y</html>" },
            replayCover = { id -> covers.add(id); Response(200, "", "image/png", bytes = byteArrayOf(1, 2)) })
        fun get(path: String, cookie: String?): Response {
            val raw = "GET $path HTTP/1.1\r\nHost: h:8473\r\n" + (if (cookie != null) "Cookie: ${ReceiverLogic.COOKIE}=$cookie\r\n" else "") + "\r\n"
            return ReceiverLogic.handle(ByteArrayInputStream(raw.toByteArray()), { token }, { IngestResult(0, 0) }, web)
        }
        assertEquals(401, get("/replay", null).status)
        assertEquals(401, get("/replay?t=$token", null).status)
        assertEquals(401, get("/replay", token).status)
        assertTrue(asked.isEmpty())
        val ok = get("/replay?y=2025", ReceiverLogic.sessionValue(token))
        assertEquals(200, ok.status); assertEquals("<html>replay 2025</html>", ok.body)
        assertNotNull(ok.headers.firstOrNull { it.first == "Content-Security-Policy" })
        assertEquals(200, get("/replay?y=junk", ReceiverLogic.sessionValue(token)).status)
        assertEquals(listOf(2025, null), asked)
        val session = ReceiverLogic.sessionValue(token)
        assertEquals(401, get("/replay/cover/9", null).status)
        for (id in listOf("0", "-2", "https://example.org", "9/other")) assertEquals(404, get("/replay/cover/$id", session).status)
        assertTrue(covers.isEmpty())
        assertEquals("image/png", get("/replay/cover/9", session).contentType)
        assertEquals(listOf(9), covers)
    }
}
