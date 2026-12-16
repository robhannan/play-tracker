package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Heatmap
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class HeatmapTest {
    private fun d(s: String) = LocalDate.parse(s)
    private val today = d("2026-12-15")

    @Test fun levelThresholdsAreFixed() {
        assertEquals(0, Heatmap.level(0, false))
        assertEquals(1, Heatmap.level(0, true)); assertEquals(1, Heatmap.level(29, true))
        assertEquals(2, Heatmap.level(30, true)); assertEquals(2, Heatmap.level(89, true))
        assertEquals(3, Heatmap.level(90, true)); assertEquals(3, Heatmap.level(179, true))
        assertEquals(4, Heatmap.level(180, true)); assertEquals(4, Heatmap.level(1000, true))
    }

    private fun page(vararg ds: Pair<String, Int>, since: String? = null, at: String = "2026-12-15T21:10:00Z"): String =
        Html.render(ReportData(Instant.parse(at), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = ds.associate { d(it.first) to it.second }, trackedSince = since), "c")

    private fun cells(html: String) = Regex("<i( class=\"[^\"]*\")?( title=\"[^\"]*\")?></i>").findAll(html.substringAfter("id=\"hm\">").substringBefore("</div>")).toList()

    @Test fun streakCardAndCalendarAreGone() {
        val html = page("2026-12-14" to 125, "2026-12-15" to 20, since = "2026-12-09")
        for (s in listOf("streak", "Streak", "sk-", "id=\"skc\"", "Dropped this month", "Active days")) assertFalse(s, html.contains(s))
    }

    @Test fun oneCellPerDayInMondayFirstWeekColumns() {
        val html = page("2026-12-14" to 125, since = "2026-12-09")
        // 15 Dec 2026 is a Tuesday: a year back is Tue 16 Dec 2025, so the grid starts on Mon 15 Dec 2025 and ends on Sun 20 Dec 2026: 53 weeks.
        assertTrue(html.contains("style=\"--w:53\""))
        val c = cells(html)
        assertEquals(53 * 7, c.size)
        assertTrue(c.first().groupValues[2].contains("Mon 15 Dec: no data"))
        assertEquals(5, c.count { it.groupValues[1] == " class=\"f\"" || it.value == "<i class=\"f\"></i>" })   // Wed 16 to Sun 20 Dec: spacers
    }

    @Test fun perDayTitlesAndLevels() {
        val html = page("2026-12-14" to 125, "2026-12-15" to 20, since = "2026-12-09")
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertTrue(html.contains("<i class=\"l1 tod\" title=\"Tue 15 Dec: 20 m\"></i>"))
        assertTrue(html.contains("<i title=\"Fri 11 Dec: no play\"></i>"))
        assertTrue(html.contains("<i class=\"n\" title=\"Tue 8 Dec: no data (before tracking began)\"></i>"))
        assertTrue(html.contains("aria-label=\"Daily play, last 12 months. 2 days played in the last 12 months.\""))
        assertTrue(html.contains("<span class=\"muted\">Last 12 months</span>") && html.contains("no data</span>"))
    }

    @Test fun unknownMinutesIsLevelOne() {
        val html = page("2026-12-14" to 0, since = "2026-12-09")
        assertTrue(html.contains("<i class=\"l1\" title=\"Mon 14 Dec: played, time unknown\"></i>"))
    }

    @Test fun noDataAnywhereIsAllNoData() {
        val html = page()
        assertTrue(html.contains("0 days played"))
        assertFalse(html.contains("l1\" title"))
        assertTrue(cells(html).filter { it.groupValues[2].isNotEmpty() }.all { it.groupValues[1].contains("n") || it.groupValues[2].contains("no data") })
    }

    @Test fun monthLabelsDoNotCrowd() {
        val html = page("2026-12-14" to 60, since = "2026-01-01")
        val labels = Regex("<em style=\"grid-column:(\\d+)\">([A-Z][a-z]{2})</em>").findAll(html).map { it.groupValues[1].toInt() to it.groupValues[2] }.toList()
        assertTrue(labels.size in 10..13)
        assertTrue(labels.zipWithNext().all { (a, b) -> b.first - a.first >= 4 })
        assertTrue(labels.all { it.first <= 51 })
        assertEquals("Dec", labels.last().second)
    }

    @Test fun oneScriptAndTapCaption() {
        val html = page("2026-12-14" to 60)
        assertEquals(1, Regex("<script").findAll(html).count())
        assertTrue(html.contains("id=\"hmd\"") && html.contains("getElementById('hmd')"))
    }

    @Test fun dayBoundaryFollowsLondonAcrossTheClockChange() {
        // 29 Mar 2027 00:30 BST is 28 Mar 23:30 UTC: today is the 29th, the cell for it carries the minutes and is today's.
        val html = Html.render(ReportData(Instant.parse("2027-03-28T23:30:00Z"), emptyList(),
            listOf("2027-03-27", "2027-03-28", "2027-03-29").map { ReportDay(1, "steam", it, 45, true) }, emptyList(), emptyList(), emptyList(), emptyList()), "c")
        assertTrue(html.contains("<i class=\"l2 tod\" title=\"Mon 29 Mar: 45 m\"></i>"))
        assertTrue(html.contains("title=\"Sun 28 Mar: 45 m\""))
    }

    @Test fun yearRenderIsQuickAndSmall() {
        val rnd = java.util.Random(3)
        val daily = HashMap<LocalDate, Int>()
        for (i in 0 until Heatmap.WINDOW_DAYS) if (rnd.nextInt(100) < 65) daily[today.minusDays(i.toLong())] = rnd.nextInt(300)
        val data = ReportData(Instant.parse("2026-12-15T21:10:00Z"), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = daily)
        val times = (1..3).map { val t0 = System.nanoTime(); val sb = StringBuilder(); Heatmap.render(sb, data, today); Pair((System.nanoTime() - t0) / 1000, sb.length) }
        System.err.println("heatmap render (cold, warm, warm) us: ${times.map { it.first }}, ${times[0].second} chars")
        assertTrue(times.all { it.first < 50_000 })
        assertTrue(times[0].second < 30_000)
    }

    private fun pageImp(imp: Map<String, Int>, vararg ds: Pair<String, Int>, since: String? = "2026-12-09"): String =
        Html.render(ReportData(Instant.parse("2026-12-15T21:10:00Z"), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            daily = ds.associate { d(it.first) to it.second }, trackedSince = since, importedDaily = imp.mapKeys { d(it.key) }), "c")

    @Test fun importOnlyDaysGetTheApproxStyleAndTitle() {
        val html = pageImp(mapOf("2026-07-11" to 130, "2026-12-10" to 45), "2026-12-14" to 125)
        assertTrue(html.contains("<i class=\"a\" title=\"Sat 11 Jul: 2 h 10 m (Sony data report, approx.)\"></i>"))
        // an imported day can sit inside the tracked window too, when nothing was tracked that day
        assertTrue(html.contains("<i class=\"a\" title=\"Thu 10 Dec: 45 m (Sony data report, approx.)\"></i>"))
        // the rest of the time before tracking stays "no data"
        assertTrue(html.contains("<i class=\"n\" title=\"Sun 12 Jul: no data (before tracking began)\"></i>"))
    }

    @Test fun aDayWithTrackedAndImportedPlayCountsAsTracked() {
        val html = pageImp(mapOf("2026-12-14" to 500), "2026-12-14" to 125)
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertFalse(html.contains("approx."))
    }

    @Test fun captionAndLegendMentionImportedDaysOnlyWhenThereAreSome() {
        val withImp = pageImp(mapOf("2026-07-11" to 130, "2026-07-12" to 60, "2026-12-14" to 9), "2026-12-14" to 125, "2026-12-15" to 20)
        assertTrue(withImp.contains("4 days played in the last 12 months (2 from Sony data, approx.)"))
        assertTrue(withImp.contains("<i class=\"a\"></i> Sony data, approx."))
        val without = pageImp(emptyMap(), "2026-12-14" to 125)
        assertFalse(without.contains("approx.")); assertFalse(without.contains("<i class=\"a\""))
        // imported days outside the 12-month window are not counted or shown in the legend
        val old = pageImp(mapOf("2024-01-01" to 60), "2026-12-14" to 125)
        assertFalse(old.contains("approx."))
    }
}
