package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.Streaks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class StreaksTest {
    private fun d(s: String) = LocalDate.parse(s)
    private fun days(vararg s: String, m: Int = 60) = s.associate { d(it) to m }
    private val today = d("2026-12-15")

    @Test fun currentStreakCountsTodayWhenPlayed() {
        val st = Streaks.compute(days("2026-12-13", "2026-12-14", "2026-12-15"), today)
        assertEquals(3, st.current); assertTrue(st.playedToday)
    }

    @Test fun streakStaysAliveThroughTodayWhenOnlyYesterdayPlayed() {
        val st = Streaks.compute(days("2026-12-13", "2026-12-14"), today)
        assertEquals(2, st.current); assertFalse(st.playedToday)
    }

    @Test fun twoIdleDaysEndTheStreak() {
        val st = Streaks.compute(days("2026-12-11", "2026-12-12", "2026-12-13"), today)
        assertEquals(0, st.current)
        assertEquals(3, st.previous!!.length)           // with no current streak the latest run is the previous one
    }

    @Test fun gapsPreviousAndLongest() {
        val st = Streaks.compute(days("2026-11-01", "2026-11-02", "2026-11-03", "2026-11-04", "2026-12-05", "2026-12-06", "2026-12-14", "2026-12-15"), today)
        assertEquals(2, st.current)
        assertEquals(d("2026-12-06"), st.previous!!.end); assertEquals(2, st.previous!!.length)
        assertEquals(4, st.longest!!.length); assertEquals(d("2026-11-01"), st.longest!!.start)
    }

    @Test fun noDataMeansNothing() {
        val st = Streaks.compute(emptyMap(), today)
        assertEquals(0, st.current); assertNull(st.previous); assertNull(st.longest); assertEquals(0, st.droppedThisMonth); assertEquals(0, st.activeThisMonth)
        assertEquals(15, st.daysThisMonth); assertEquals(0, st.monthPercent)
    }

    @Test fun droppedThisMonthCountsRunsOfTwoPlusThatBrokeThisMonth() {
        // 1-2 Dec (broke 3 Dec: counts), 6 Dec alone (length 1: no), 9-11 Dec (broke 12 Dec: counts); 14-15 is current.
        val st = Streaks.compute(days("2026-12-01", "2026-12-02", "2026-12-06", "2026-12-09", "2026-12-10", "2026-12-11", "2026-12-14", "2026-12-15"), today)
        assertEquals(2, st.droppedThisMonth)
        assertEquals(8, st.activeThisMonth); assertEquals(53, st.monthPercent)   // 8 of 15 days
    }

    @Test fun aRunEndingOnTheLastDayOfLastMonthDroppedOnThe1st() {
        val st = Streaks.compute(days("2026-11-29", "2026-11-30"), today)
        assertEquals(1, st.droppedThisMonth)
        assertEquals(0, Streaks.compute(days("2026-11-28", "2026-11-29"), today).droppedThisMonth)   // broke on 30 Nov
    }

    @Test fun aRunEndingYesterdayIsNotDroppedYet() {
        assertEquals(0, Streaks.compute(days("2026-12-13", "2026-12-14"), today).droppedThisMonth)
    }

    @Test fun streakRunsAcrossTheYearBoundary() {
        val t = d("2027-01-02")
        val st = Streaks.compute(days("2026-12-30", "2026-12-31", "2027-01-01", "2027-01-02"), t)
        assertEquals(4, st.current); assertEquals(2, st.activeThisYear); assertEquals(2, st.activeThisMonth)
    }

    @Test fun dayBoundaryFollowsLondonAcrossTheClockChange() {
        // 29 Mar 2027 00:30 BST is 28 Mar 23:30 UTC: today is the 29th, the streak runs 27, 28, 29 with no day lost or doubled.
        val html = Html.render(ReportData(Instant.parse("2027-03-28T23:30:00Z"), emptyList(),
            listOf("2027-03-27", "2027-03-28", "2027-03-29").map { ReportDay(1, "steam", it, 45, true) }, emptyList(), emptyList(), emptyList(), emptyList()), "c")
        assertTrue(html.contains("<strong>3-day streak</strong>"))
        assertTrue(html.contains("Mon 29 Mar: 45 m"))
        // Autumn change: 31 Oct 2027 01:30 UTC is still 31 Oct 01:30 GMT (the clocks went back at 01:00 UTC); 30 Oct 23:30 UTC is 31 Oct 00:30 BST.
        val a = Html.render(ReportData(Instant.parse("2027-10-30T23:30:00Z"), emptyList(),
            listOf("2027-10-30", "2027-10-31").map { ReportDay(1, "steam", it, 45, true) }, emptyList(), emptyList(), emptyList(), emptyList()), "c")
        assertTrue(a.contains("<strong>2-day streak</strong>"))
    }

    @Test fun levelThresholdsAreFixed() {
        assertEquals(0, Streaks.level(0, false))
        assertEquals(1, Streaks.level(0, true)); assertEquals(1, Streaks.level(29, true))
        assertEquals(2, Streaks.level(30, true)); assertEquals(2, Streaks.level(89, true))
        assertEquals(3, Streaks.level(90, true)); assertEquals(3, Streaks.level(179, true))
        assertEquals(4, Streaks.level(180, true)); assertEquals(4, Streaks.level(1000, true))
    }

    private fun page(vararg ds: Pair<String, Int>, since: String? = null, at: String = "2026-12-15T21:10:00Z"): String =
        Html.render(ReportData(Instant.parse(at), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = ds.associate { d(it.first) to it.second }, trackedSince = since), "c")

    @Test fun markupHasLabelsLegendAndWorksWithoutScript() {
        val html = page("2026-12-14" to 125, "2026-12-15" to 20, since = "2026-12-09")
        assertTrue(html.contains("<details id=\"streak\" class=\"streak\"><summary>"))
        assertTrue(html.contains("aria-label=\"Mon 14 Dec: 2 h 5 m\""))
        assertTrue(html.contains("aria-label=\"Tue 15 Dec: 20 m\""))
        assertTrue(html.contains("aria-label=\"Fri 11 Dec: no play\""))
        assertTrue(html.contains("aria-label=\"Tue 8 Dec: no data (before tracking began)\""))
        assertTrue(html.contains("aria-label=\"Wed 16 Dec: not yet\""))
        assertTrue(html.contains("Tracking since 9 Dec 2026"))
        assertTrue(html.contains("&lt; 30 m") && html.contains("3 h+") && html.contains("no data</span>"))
        assertTrue(html.contains("<strong>2-day streak</strong>") && html.contains("Played today"))
        assertTrue(html.contains("Active days this month") && html.contains("2 (13%)") && html.contains("Dropped this month"))
        // The navigation buttons stay hidden until the script runs; the month shown without it is complete (31 days).
        assertTrue(html.contains("data-sk=\"-1\" aria-label=\"Previous month\" hidden"))
        val cal = html.substringAfter("id=\"skc\">").substringBefore("</div>")
        assertEquals(31, Regex("<(button|span) (type=\"button\" )?class=\"c ").findAll(cal).count())
    }

    @Test fun beforeTrackingIsNeutralNotZero() {
        val html = page("2026-12-15" to 10, since = "2026-12-09")
        assertTrue(html.contains("class=\"c n\" title=\"Mon 7 Dec: no data"))
        assertTrue(html.contains("class=\"c l0\" title=\"Wed 9 Dec: no play\""))
        val none = page()
        assertTrue(none.contains("No play tracked yet."))
        assertTrue(none.contains("<strong>No streak</strong>"))
    }

    @Test fun embeddedDataIsCompact() {
        val html = page("2026-12-15" to 95, since = "2026-12-09")
        val l = Regex("data-l=\"([^\"]*)\"").find(html)!!.groupValues[1]
        assertEquals(Streaks.WINDOW_DAYS, l.length)
        assertTrue(l.endsWith("3")); assertTrue(l.startsWith("nnn")); assertTrue(l.contains("n0000003".takeLast(7)) || l.contains("0000003"))
        assertTrue(Regex("data-m=\"([^\"]*)\"").find(html)!!.groupValues[1].endsWith(",95"))
    }

    @Test fun fourHundredDaysComputeAndRenderQuickly() {
        val rnd = java.util.Random(3)
        val daily = HashMap<LocalDate, Int>()
        for (i in 0 until Streaks.WINDOW_DAYS) if (rnd.nextInt(100) < 65) daily[today.minusDays(i.toLong())] = rnd.nextInt(300)
        val data = ReportData(Instant.parse("2026-12-15T21:10:00Z"), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = daily)
        val times = (1..3).map { val t0 = System.nanoTime(); val sb = StringBuilder(); Streaks.render(sb, data, today); Pair((System.nanoTime() - t0) / 1000, sb.length) }
        System.err.println("streaks render (cold, warm, warm) us: ${times.map { it.first }}, ${times[0].second} chars")
        assertTrue(times.all { it.first < 50_000 })
    }
}
