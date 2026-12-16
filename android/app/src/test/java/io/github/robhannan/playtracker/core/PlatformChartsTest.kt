package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.PlatformCharts
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportTotal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PlatformChartsTest {
    private val now = Instant.parse("2026-12-15T21:00:00Z")  // Tuesday 15 Dec

    private fun g(id: Int, name: String = "G$id") = ReportGame(id, name, emptyList())
    private fun t(id: Int, p: String) = ReportTotal(id, p, 10, 0, null, null, null)
    private fun day(id: Int, p: String, date: String, m: Int, known: Boolean = true) = ReportDay(id, p, date, m, known)
    private fun page(games: List<ReportGame>, totals: List<ReportTotal>, days: List<ReportDay> = emptyList()) =
        Html.render(ReportData(now, games, days, emptyList(), totals, emptyList(), emptyList()), "c")

    private fun tile(html: String): String {
        val a = html.indexOf("<div class=\"stat plat\">")
        val end = html.indexOf("</template></div>", a)
        return if (end >= 0) html.substring(a, end + 17) else html.substring(a, html.indexOf("</div></div>", a) + 12)
    }

    @Test fun gamesAreCountedOncePerPlatform() {
        val html = page(listOf(g(1), g(2), g(3)), listOf(t(1, "ps5"), t(1, "ps4"), t(2, "ps5"), t(3, "switch2")))
        val s = tile(html)
        assertTrue(s.contains("aria-label=\"PS5: 2 games\""))
        assertTrue(s.contains("aria-label=\"PS4: 1 game\""))
        assertTrue(s.contains("aria-label=\"Switch 2: 1 game\""))
        assertTrue(s.contains("add up to more than 3"))
        assertTrue(s.indexOf("PS5: 2") < s.indexOf("PS4: 1") && s.indexOf("PS4: 1") < s.indexOf("Switch 2: 1"))
    }

    @Test fun pcIsLabelledBySourceWhenBothExist() {
        val s = tile(page(listOf(g(1), g(2)), listOf(t(1, "steam"), t(2, "pc"))))
        assertTrue(s.contains("PC (Steam): 1 game")); assertTrue(s.contains("PC (Xbox): 1 game"))
        val one = tile(page(listOf(g(1)), listOf(t(1, "steam"))))
        assertTrue(one.contains("aria-label=\"PC: 1 game\""))
    }

    @Test fun segmentsCarryATooltipTemplateInsteadOfALegend() {
        val s = tile(page(listOf(g(1), g(2)), listOf(t(1, "ps5"), t(2, "ps5"), t(2, "xbox"))))
        assertFalse(s.contains("class=\"plats\"")); assertFalse(s.contains("<details"))
        assertTrue(s.contains("data-pt=\"0\"") && s.contains("data-pt=\"1\"") && s.contains("tabindex=\"0\""))
        assertTrue(s.contains("<div class=\"ptip\" role=\"tooltip\" hidden></div>"))
        val tpl = Regex("<template class=\"ptt\">(.*?)</template>").findAll(s).map { it.groupValues[1] }.toList()
        assertEquals(2, tpl.size)   // in segment order: PS5 then Xbox
        assertTrue(tpl[0].startsWith("<span class=\"chip ps5\">") && tpl[0].endsWith("<span>2 games</span>"))
        assertTrue(tpl[1].startsWith("<span class=\"chip xbox\">") && tpl[1].endsWith("<span>1 game</span>"))
        assertTrue(page(listOf(g(1)), listOf(t(1, "ps5"))).contains(PlatformCharts.JS.trim().take(40)))
    }

    @Test fun noGamesNoBar() {
        val s = page(emptyList(), emptyList())
        assertTrue(s.contains("Games tracked")); assertFalse(s.contains("class=\"ptip\""))
    }

    private fun sparkOf(html: String): String { val a = html.indexOf("<div class=\"spark\""); return html.substring(a, html.indexOf("<div class=\"day", a)) }

    @Test fun dayBarsAreStackedInPlatformOrderWithBreakdownTitles() {
        val days = listOf(
            day(1, "steam", "2026-12-15", 100), day(2, "switch2", "2026-12-15", 70), day(3, "switch2", "2026-12-15", 0, false),
            day(1, "steam", "2026-12-14", 60),
            day(4, "xbox", "2026-12-13", 0, false),
        )
        val html = page(listOf(g(1), g(2), g(3), g(4)), listOf(t(1, "steam"), t(2, "switch2"), t(3, "switch2"), t(4, "xbox")), days)
        val s = sparkOf(html)
        // Tuesday: Switch 2 (first in the order) at the bottom, then Steam; proportions are the minutes.
        assertTrue(s, s.contains("title=\"Tue 15 Dec: 2 h 50 m — Switch 2 1 h 10 m, PC 1 h 40 m; time unknown on Switch 2\""))
        assertTrue(s.contains("class=\"switch2\" style=\"flex:70\"></i><i class=\"steam\" style=\"flex:100\""))
        // Tuesday is the busiest day: full height, today ringed; Monday scaled to it.
        assertTrue(s.contains("class=\"sb now\" style=\"height:100%\""))
        assertTrue(s.contains("class=\"sb\" style=\"height:35%\""))
        // Sunday of last week is outside; Wednesday (future, empty) is a quiet stub with just its date.
        assertFalse(s.contains("Wed 16 Dec"))
        assertTrue(s.contains("class=\"sb idle\" style=\"height:3%\""))
        // Tuesday's unknown marker adds no height but is named.
        assertTrue(s.contains("time unknown on Switch 2"))
    }

    @Test fun unknownOnlyDayGetsAHatchedStub() {
        val html = page(listOf(g(1), g(2)), listOf(t(1, "steam"), t(2, "xbox")),
            listOf(day(1, "steam", "2026-12-14", 30), day(2, "xbox", "2026-12-15", 0, false)))
        val s = sparkOf(html)
        assertTrue(s.contains("title=\"Tue 15 Dec: time unknown\""))
        assertTrue(s.contains("class=\"sb now unk\" style=\"height:12%\""))
        assertTrue(s.contains("title=\"Mon 14 Dec: 30 m — PC 30 m\""))
    }

    @Test fun emptyWeekHasNoChartAndPastEmptyDayIsNoPlay() {
        assertFalse(page(listOf(g(1)), listOf(t(1, "steam"))).contains("class=\"spark\""))
        val s = sparkOf(page(listOf(g(1)), listOf(t(1, "steam")), listOf(day(1, "steam", "2026-12-15", 20))))
        assertTrue(s.contains("title=\"Mon 14 Dec: no play\""))
    }

    @Test fun pcBothLabelsAndEscapingInDayTitles() {
        val s = sparkOf(page(listOf(g(1), g(2)), listOf(t(1, "steam"), t(2, "pc")),
            listOf(day(1, "steam", "2026-12-15", 20), day(2, "pc", "2026-12-15", 30))))
        assertTrue(s.contains("PC (Steam) 20 m, PC (Xbox) 30 m")); assertFalse(s.contains("<script"))
        // Unknown platform ids get the neutral class and are escaped.
        val e = sparkOf(page(listOf(g(1)), listOf(t(1, "<b>x")), listOf(day(1, "<b>x", "2026-12-15", 20))))
        assertTrue(e.contains("class=\"px\"")); assertTrue(e.contains("&lt;b&gt;x 20 m")); assertFalse(e.contains("<b>x"))
    }

    @Test fun markupStaysSmallAndNoNewScript() {
        val days = (0..13).flatMap { d -> listOf("ps5", "steam", "switch2", "xbox").map { p -> day(1, p, "2026-12-%02d".format(2 + d), 30) } }
        val html = page(listOf(g(1)), listOf(t(1, "ps5")), days)
        val spark = sparkOf(html).length
        assertTrue("spark markup $spark", spark < 2500)
        assertEquals(1, Regex("<script").findAll(html).count())
        assertEquals(1, Regex("<script").findAll(page(listOf(g(1)), emptyList())).count())
    }

    /** Writes a sample page (made-up data) when REPORT_CHARTS_SAMPLE_OUT names a file. */
    @Test fun writeSample() {
        val out = System.getenv("REPORT_CHARTS_SAMPLE_OUT")
        org.junit.Assume.assumeTrue(out != null)
        val ps = listOf("ps5", "ps4", "switch2", "switch", "xbox", "steam", "pc", "deck", "mac")
        val games = (1..40).map { g(it) }
        val totals = games.flatMap { gm -> listOf(ps[gm.id % 9], ps[(gm.id * 3) % 9]).distinct().map { t(gm.id, it) } }
        val days = ArrayList<ReportDay>()
        for ((i, d) in listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10", "2026-12-11", "2026-12-12", "2026-12-13", "2026-12-14", "2026-12-15").withIndex()) {
            days.add(day(1 + i, ps[i % 9], d, 40 + i * 17)); days.add(day(2 + i, ps[(i + 2) % 9], d, 25 + i * 9))
            if (i % 3 == 0) days.add(day(3 + i, ps[(i + 5) % 9], d, 30))
        }
        days.add(day(30, "xbox", "2026-12-09", 0, false))
        days.removeAll { it.date == "2026-12-12" }; days.add(day(31, "xbox", "2026-12-12", 0, false))
        java.io.File(out!!).writeText(page(games, totals, days))
    }
}
