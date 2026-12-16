package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.HeatPlay
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.Heatmap
import io.github.robhannan.playtracker.core.report.ReportGame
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
        assertTrue(html.contains("<i class=\"l2 tod\" title=\"Mon 29 Mar: 45 m \u2014 Unknown game (45 m)\"></i>"))
        assertTrue(html.contains("title=\"Sun 28 Mar: 45 m \u2014 Unknown game (45 m)\""))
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

    @Test fun importOnlyDaysLookLikeTrackedPlay() {
        val html = pageImp(mapOf("2026-07-11" to 130, "2026-12-10" to 45), "2026-12-14" to 125)
        assertTrue(html.contains("<i class=\"l3\" title=\"Sat 11 Jul: 2 h 10 m\"></i>"))
        // an imported day can sit inside the tracked window too, when nothing was tracked that day
        assertTrue(html.contains("<i class=\"l2\" title=\"Thu 10 Dec: 45 m\"></i>"))
        // the rest of the time before tracking stays "no data"
        assertTrue(html.contains("<i class=\"n\" title=\"Sun 12 Jul: no data (before tracking began)\"></i>"))
        assertFalse(html.contains("approx.")); assertFalse(html.contains("class=\"a\""))
    }

    @Test fun aDayWithTrackedAndImportedPlayCountsAsTracked() {
        val html = pageImp(mapOf("2026-12-14" to 500), "2026-12-14" to 125)
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertFalse(html.contains("approx."))
    }

    @Test fun captionCountsImportedDaysWithoutMarkingThem() {
        val withImp = pageImp(mapOf("2026-07-11" to 130, "2026-07-12" to 60, "2026-12-14" to 9), "2026-12-14" to 125, "2026-12-15" to 20)
        assertTrue(withImp.contains("4 days played in the last 12 months<"))
        assertFalse(withImp.contains("Sony data"))
        // imported days outside the 12-month window are not counted
        assertTrue(pageImp(mapOf("2024-01-01" to 60), "2026-12-14" to 125).contains("1 day played in the last 12 months<"))
    }

    // --- per-game breakdown, time-unknown days, cursor ---

    private val games = listOf(ReportGame(1, "Destiny 2", emptyList()), ReportGame(2, "Balatro", emptyList()), ReportGame(3, "Halo 4", emptyList()), ReportGame(4, "Celeste <1> & \"co\"", emptyList()))

    private fun page2(daily: Map<String, Int> = emptyMap(), imp: Map<String, Int> = emptyMap(), plays: Map<String, List<HeatPlay>> = emptyMap(), unk: Map<String, List<HeatUnk>> = emptyMap(), since: String? = "2026-12-01"): String =
        Html.render(ReportData(Instant.parse("2026-12-15T21:10:00Z"), games, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            daily = daily.mapKeys { d(it.key) }, trackedSince = since, importedDaily = imp.mapKeys { d(it.key) }, dayGames = plays.mapKeys { d(it.key) }, unknownDays = unk.mapKeys { d(it.key) }), "c")

    @Test fun captionBreaksADownByGameBusiestFirstUnknownLast() {
        val html = page2(daily = mapOf("2026-12-14" to 161), plays = mapOf("2026-12-14" to listOf(HeatPlay(2, 31, true), HeatPlay(1, 130, true), HeatPlay(3, 0, false))), since = "2026-12-01")
        assertTrue(html, html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 41 m \u2014 Destiny 2 (2 h 10 m), Balatro (31 m), Halo 4 (time unknown)\"></i>"))
    }

    @Test fun importedDayBreakdownAndTrackedWinsOverImport() {
        val html = page2(imp = mapOf("2026-12-10" to 45, "2026-12-14" to 500), daily = mapOf("2026-12-14" to 20),
            plays = mapOf("2026-12-10" to listOf(HeatPlay(1, 45, true, true)), "2026-12-14" to listOf(HeatPlay(2, 20, true), HeatPlay(1, 500, true, true))))
        assertTrue(html.contains("title=\"Thu 10 Dec: 45 m \u2014 Destiny 2 (45 m)\""))
        assertTrue(html.contains("title=\"Mon 14 Dec: 20 m \u2014 Balatro (20 m)\""))
    }

    @Test fun timeUnknownDayIsHatchedAndListsGames() {
        val html = page2(unk = mapOf("2026-12-03" to listOf(HeatUnk(3, 3), HeatUnk(4, 0, true), HeatUnk(1, 1, true))), since = "2026-12-09")
        // before tracking began, still hatched; achievements first, then by name
        assertTrue(html, html.contains("<i class=\"a\" title=\"Thu 3 Dec: played, time unknown \u2014 Halo 4 (3 achievements), Destiny 2 (1 achievement, last played), Celeste &lt;1&gt; &amp; &quot;co&quot; (last played)\"></i>"))
        assertTrue(html.contains("0 days played in the last 12 months, 1 more with time unknown<"))
        assertTrue(html.contains("<i class=\"a\"></i> played, time unknown"))
        assertFalse(html.contains("Celeste <1>"))
    }

    @Test fun timeUnknownGameOnADayWithOtherPlayKeepsColourAndJoinsCaption() {
        val html = page2(daily = mapOf("2026-12-14" to 95), plays = mapOf("2026-12-14" to listOf(HeatPlay(1, 95, true))),
            unk = mapOf("2026-12-14" to listOf(HeatUnk(1, 0, true), HeatUnk(2, 0, true))))
        assertTrue(html, html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 1 h 35 m \u2014 Destiny 2 (1 h 35 m), Balatro (time unknown, last played)\"></i>"))
        assertFalse(html.contains("more with time unknown"))   // a played day is not counted as time-unknown-only
        assertFalse(html.contains("class=\"a\""))
    }

    @Test fun noEvidenceNoHatchNoLegendAndOldTextsUnchanged() {
        val html = page2(daily = mapOf("2026-12-14" to 125))
        assertFalse(html.contains("class=\"a\"")); assertFalse(html.contains("time unknown<"))
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertTrue(html.contains("<i title=\"Fri 11 Dec: no play\"></i>"))
    }

    @Test fun longDayListIsCapped() {
        val unk = (1..9).map { HeatUnk(it, it) }
        val t = Heatmap.dayText(d("2026-12-03"), 'a', 0, unk = unk, names = (1..9).associateWith { "G$it" })
        assertEquals("Thu 3 Dec: played, time unknown \u2014 G9 (9 achievements), G8 (8 achievements), G7 (7 achievements), G6 (6 achievements), G5 (5 achievements), G4 (4 achievements), +3 more", t)
    }

    @Test fun everyDayCellIsClickableCursor() {
        assertTrue(Heatmap.CSS.contains(".hm-y i[title]{cursor:pointer}"))
        assertTrue(Heatmap.CSS.contains(".hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient"))
    }

    @Test fun hoursBecomeLondonDaysAcrossDst() {
        // BST starts 28 Mar 2027 01:00 UTC: 23:00 UTC on the 27th is still the 27th (GMT), 23:00 UTC on 28 Jun is already the 29th.
        val m = Heatmap.unknownDays(
            listOf(Heatmap.HourRow(1, "2027-03-27T23", 2), Heatmap.HourRow(1, "2027-03-28T00", 1), Heatmap.HourRow(1, "2027-06-28T23", 4), Heatmap.HourRow(2, "garbage", 1), Heatmap.HourRow(1, "2026-12-14T23", 1)),
            listOf(Heatmap.HourRow(1, "2026-12-14T23"), Heatmap.HourRow(3, "2026-12-14T10")),
        )
        assertEquals(2, m[d("2027-03-27")]!![0].achievements)   // 23:00 GMT is the 27th; 00:00 UTC on the 28th is still GMT, the 28th
        assertEquals(1, m[d("2027-03-28")]!![0].achievements)
        assertEquals(4, m[d("2027-06-29")]!![0].achievements)
        assertEquals(setOf(1, 3), m[d("2026-12-14")]!!.map { it.gameId }.toSet())
        val g1 = m[d("2026-12-14")]!!.first { it.gameId == 1 }
        assertTrue(g1.lastPlayed); assertEquals(1, g1.achievements)
        assertEquals(4, m.size)
    }

    @Test fun breakdownPageWeightStaysSmall() {
        val rnd = java.util.Random(4)
        val ids = (1..40).associateWith { "Sample game $it" }
        val plays = HashMap<LocalDate, List<HeatPlay>>(); val daily = HashMap<LocalDate, Int>()
        for (i in 0 until Heatmap.WINDOW_DAYS) if (rnd.nextInt(100) < 65) {
            val l = (0..rnd.nextInt(3)).map { HeatPlay(1 + rnd.nextInt(40), 10 + rnd.nextInt(200), true) }.distinctBy { it.gameId }
            plays[today.minusDays(i.toLong())] = l; daily[today.minusDays(i.toLong())] = l.sumOf { it.minutes }
        }
        val mk = { withPlays: Boolean -> StringBuilder().also { Heatmap.render(it, ReportData(Instant.parse("2026-12-15T21:10:00Z"), ids.map { ReportGame(it.key, it.value, emptyList()) }, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = daily, dayGames = if (withPlays) plays else emptyMap()), today) }.length }
        System.err.println("heatmap chars without/with breakdown: ${mk(false)} / ${mk(true)}")
        assertTrue(mk(true) < 45_000)
    }
}
