package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Fmt
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.TvStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class TvStatusTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")  // a Wednesday

    private fun data(days: List<ReportDay> = emptyList(), sources: List<ReportSource> = emptyList()) =
        ReportData(now, listOf(ReportGame(1, "Alpha", emptyList()), ReportGame(2, "Beta", emptyList())), days, emptyList(), emptyList(), sources, emptyList())

    @Test fun theWeekComparesWithLastWeekAndNamesTheTopGame() {
        val s = TvStatus.from(data(listOf(
            ReportDay(1, "steam", "2026-12-14", 60, true), ReportDay(2, "ps5", "2026-12-15", 25, true), ReportDay(1, "steam", "2026-12-16", 10, true),
            ReportDay(1, "steam", "2026-12-13", 500, true),   // last Sunday
        )))
        assertEquals(95, s.weekMinutes)
        assertEquals(95 - 500, s.deltaMinutes)
        assertEquals("vs last week", s.comparison)
        assertEquals("↘ 6 h 45 m", TvStatus.trend(s.deltaMinutes))
        assertEquals("Alpha", s.topGame)
        assertEquals(70, s.topMinutes)
        assertEquals("1 h 10 m", s.topTime)
        assertEquals(2, s.games)
        assertEquals(3, s.daysPlayed)
        assertEquals(listOf(60, 25, 10, 0, 0, 0, 0), s.perDay)
        assertEquals(2, s.todayIndex)
    }

    @Test fun anEmptyWeekHasNoTopGameAndCountsGames() {
        val s = TvStatus.from(data(listOf(ReportDay(2, "xbox", "2026-12-08", 0, false))))   // last week only
        assertNull(s.topGame)
        assertEquals("0 games", s.comparison)
        assertEquals(0, s.daysPlayed)
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 0), s.perDay)
        assertEquals("", TvStatus.trend(0))
    }

    @Test fun aWeekWithOnlyUnknownTimeStillNamesATopGame() {
        val s = TvStatus.from(data(listOf(
            ReportDay(1, "switch", "2026-12-14", 0, false),
            ReportDay(1, "switch", "2026-12-15", 0, true),  // known, but no minutes: still a day with this game
            ReportDay(2, "xbox", "2026-12-16", 0, false),   // played most recently
        )))
        assertEquals("Beta", s.topGame)
        assertEquals("Time unknown", s.topTime)
        assertEquals(2, s.games)
        assertEquals(3, s.daysPlayed)
        assertEquals("2 games", s.comparison)
    }

    @Test fun failingSourcesComeFirstAndTheRestKeepTheirOrder() {
        fun src(name: String, ok: Boolean?) = ReportSource(name, null, null, ok, if (ok == false) "boom" else null, null)
        val s = TvStatus.from(data(sources = listOf(src("steam", true), src("psn", false), src("xbox", null), src("nintendo", false), src("derive", true))))
        assertEquals(listOf("psn", "nintendo", "steam", "xbox", "derive").map(Fmt::source), s.sources.map { it.label })
    }

    @Test fun sourcesUseTheReportsWordingAndState() {
        val waiting = TvStatus.from(data(sources = listOf(ReportSource("steam", null, null, null, null, null))))
        assertEquals(TvStatus.State.WAITING, waiting.state)
        assertEquals("No data collected yet", waiting.updated)
        assertEquals("not run yet", waiting.sources.single().pill)
        assertEquals("Last good run: never", waiting.sources.single().detail)

        val s = TvStatus.from(data(sources = listOf(
            ReportSource("android", "2026-12-16T11:55:00Z", "2026-12-16T11:55:00Z", true, null, 3),
            ReportSource("psn", "2026-12-15T09:00:00Z", "2026-12-16T11:00:00Z", false, "PSN needs a new NPSSO", null),
        )))
        assertEquals(TvStatus.State.WARNING, s.state)
        assertEquals(1, s.attention)
        assertEquals("Updated 5 minutes ago", s.updated)
        val (psn, phone) = s.sources   // failing first
        assertEquals("Android phone", phone.label)
        assertEquals("Last send: Wed 16 Dec 11:55 (3 new)", phone.detail)
        assertEquals("needs attention", psn.pill)
        assertEquals("Failed Wed 16 Dec 11:00: PSN needs a new NPSSO", psn.error)
        assertEquals("Sign in at playstation.com, get a new NPSSO, then save it in Settings, Accounts and keys (or run tools/push-secret psn.npsso).", psn.fix)
    }
}
