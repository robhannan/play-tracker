package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.HeatPlay
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.Heatmap
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.GameKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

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
        assertEquals("<i class=\"n\"></i>", c.first().value)   // no title: the script writes "Mon 15 Dec: no data (before tracking began)" from the date
        assertEquals(5, c.count { it.groupValues[1] == " class=\"f\"" || it.value == "<i class=\"f\"></i>" })   // Wed 16 to Sun 20 Dec: spacers
    }

    @Test fun perDayTitlesAndLevels() {
        val html = page("2026-12-14" to 125, "2026-12-15" to 20, since = "2026-12-09")
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertTrue(html.contains("<i class=\"l1 tod\" title=\"Tue 15 Dec: 20 m\"></i>"))
        val grid = html.substringAfter("id=\"hm\">").substringBefore("<div class=\"hm-tip\"")
        assertTrue("empty days carry no title (the script adds it)", grid.contains("<i></i>") && !grid.contains("no play"))
        assertTrue(grid.contains("<i class=\"n\"></i>") && !grid.contains("before tracking began"))
        assertTrue(scriptHas(Heatmap.JS, "'no play'") && scriptHas(Heatmap.JS, "'no data (before tracking began)'"))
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
        assertTrue(cells(html).filter { it.groupValues[2].isNotEmpty() }.isEmpty())   // every day is "no data": no titles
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
        assertEquals("the day data is a template, not a second script", 1, Regex("<script").findAll(html).count())
        assertTrue("the caption is plain text now, not rewritten on hover", html.contains("id=\"hmd\"") && !Heatmap.JS.contains("hmd") && !html.contains("aria-live"))
    }

    @Test fun dayBoundaryFollowsLondonAcrossTheClockChange() {
        // 29 Mar 2027 00:30 BST is 28 Mar 23:30 UTC: today is the 29th, the cell for it carries the minutes and is today's.
        val html = Html.render(ReportData(Instant.parse("2027-03-28T23:30:00Z"), emptyList(),
            listOf("2027-03-27", "2027-03-28", "2027-03-29").map { ReportDay(1, "steam", it, 45, true) }, emptyList(), emptyList(), emptyList(), emptyList()), "c")
        assertTrue(html.contains("<i class=\"l2 tod\" title=\"Mon 29 Mar: 45 m, 1 game\"></i>"))
        assertTrue(html.contains("title=\"Sun 28 Mar: 45 m, 1 game\""))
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
        assertTrue(html.contains("<i class=\"n\"></i>"))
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

    // --- per-game day card (JSON + short titles), time-unknown days, cursor ---

    private val games = listOf(
        ReportGame(1, "Destiny 2", listOf(ReportKey("steam", "1085660", "exact"))), ReportGame(2, "Balatro", emptyList()), ReportGame(3, "Halo 4", emptyList()),
        ReportGame(4, "Celeste <1> & \"co\" </script><!--", emptyList()),
    )

    private fun page2(
        daily: Map<String, Int> = emptyMap(), imp: Map<String, Int> = emptyMap(), plays: Map<String, List<HeatPlay>> = emptyMap(), unk: Map<String, List<HeatUnk>> = emptyMap(),
        since: String? = "2026-12-01", art: Map<Int, GameArt> = emptyMap(),
    ): String =
        Html.render(ReportData(Instant.parse("2026-12-15T21:10:00Z"), games, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), art = art,
            daily = daily.mapKeys { d(it.key) }, trackedSince = since, importedDaily = imp.mapKeys { d(it.key) }, dayGames = plays.mapKeys { d(it.key) }, unknownDays = unk.mapKeys { d(it.key) }), "c")

    /** The embedded blob, parsed. */
    private fun blob(html: String): JSONObject {
        val m = Regex("<template id=\"hmj\">(.*?)</template>", RegexOption.DOT_MATCHES_ALL).find(html)!!
        return JSONObject(m.groupValues[1])
    }

    private fun rowsOf(j: JSONObject, idx: String): List<List<Int>> = j.getJSONObject("d").getString(idx).split(';').map { r -> r.split(',').map { it.toInt() } }
    private fun gameName(j: JSONObject, i: Int) = j.getJSONArray("g").getJSONArray(i).getString(0)

    /** Cell index of a date: days since the grid's first Monday. */
    private fun idx(date: String, today: String = "2026-12-15"): String {
        val t = d(today); val first = t.minusDays(364).let { it.minusDays((it.dayOfWeek.value - 1).toLong()) }
        return ChronoUnit.DAYS.between(first, d(date)).toString()
    }

    @Test fun titlesAreShortAndTheBreakdownIsOneJsonBlob() {
        val html = page2(daily = mapOf("2026-12-14" to 161), plays = mapOf("2026-12-14" to listOf(HeatPlay(2, 31, true, platform = "steam"), HeatPlay(1, 130, true, platform = "ps5"), HeatPlay(3, 0, false, platform = "xbox"))))
        assertTrue(html, html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 41 m, 3 games\"></i>"))
        assertFalse("no per-game text in the cell titles", html.contains("Destiny 2 (") || html.contains("2 h 10 m"))
        val j = blob(html)
        val rows = rowsOf(j, idx("2026-12-14"))
        // busiest first, the unknown-length play last
        assertEquals(listOf("Destiny 2", "Balatro", "Halo 4"), rows.map { gameName(j, it[0]) })
        assertEquals("0,1,130;1,2,31;2,3,-1", j.getJSONObject("d").getString(idx("2026-12-14")))   // game, 1 + chip, minutes
        assertEquals(listOf("ps5", "steam", "xbox"), (0 until 3).map { j.getJSONArray("p").getJSONArray(it).getString(0) })
        assertEquals("/game/steam%7C1085660", "/game/" + j.getJSONArray("g").getJSONArray(0).getString(1))
        assertEquals("PS5", j.getJSONArray("p").getJSONArray(0).getString(1))
        assertTrue(html.contains("<div class=\"hm-tip\" id=\"hmt\" role=\"tooltip\" hidden></div>"))
        assertTrue(html.contains("data-first=\"2025-12-15\""))
        assertEquals(1, Regex("id=\"hmj\"").findAll(html).count())
    }

    @Test fun theSameGameOnTwoPlatformsGetsARowEachAndPcLabelsNameTheSource() {
        val both = listOf(ReportDay(1, "steam", "2026-12-14", 30, true), ReportDay(1, "pc", "2026-12-14", 20, true))
        val html = Html.render(ReportData(Instant.parse("2026-12-15T21:10:00Z"), games, both, emptyList(), listOf(io.github.robhannan.playtracker.core.report.ReportTotal(1, "steam", 1, 30, null, null, null), io.github.robhannan.playtracker.core.report.ReportTotal(1, "pc", 1, 20, null, null, null)), emptyList(), emptyList(), trackedSince = "2026-12-01"), "c")
        val j = blob(html)
        assertEquals(2, rowsOf(j, idx("2026-12-14")).size)
        assertTrue(html.contains("Mon 14 Dec: 50 m, 1 game\""))
        val labels = (0 until j.getJSONArray("p").length()).map { j.getJSONArray("p").getJSONArray(it).getString(1) }
        assertEquals(setOf("PC (Steam)", "PC (Xbox)"), labels.toSet())
    }

    @Test fun importedDayBreakdownAndTrackedWinsOverImport() {
        val html = page2(imp = mapOf("2026-12-10" to 45, "2026-12-14" to 500), daily = mapOf("2026-12-14" to 20),
            plays = mapOf("2026-12-10" to listOf(HeatPlay(1, 45, true, true, "ps4")), "2026-12-14" to listOf(HeatPlay(2, 20, true, platform = "mac"), HeatPlay(1, 500, true, true, "ps4"))))
        assertTrue(html.contains("title=\"Thu 10 Dec: 45 m, 1 game\""))
        assertTrue(html.contains("title=\"Mon 14 Dec: 20 m, 1 game\""))
        val j = blob(html)
        assertEquals(1, rowsOf(j, idx("2026-12-14")).size)
        assertEquals("ps4", j.getJSONArray("p").getJSONArray(rowsOf(j, idx("2026-12-10"))[0][1] - 1).getString(0))
    }

    @Test fun timeUnknownDayIsHatchedAndItsCardRowsCarryTheEvidence() {
        val html = page2(unk = mapOf("2026-12-03" to listOf(HeatUnk(3, 3), HeatUnk(4, 0, true), HeatUnk(1, 1, true))), since = "2026-12-09")
        // before tracking began, still hatched
        assertTrue(html, html.contains("<i class=\"a\" title=\"Thu 3 Dec: played, time unknown, 3 games\"></i>"))
        assertTrue(html.contains("0 days played in the last 12 months, 1 more with time unknown<"))
        assertTrue(html.contains("<i class=\"a\"></i> played, time unknown"))
        val j = blob(html)
        assertEquals("0,0,-1,3,0;1,0,-1,1,1;2,0,-1,0,1", j.getJSONObject("d").getString(idx("2026-12-03")))   // Halo 4 (3 achievements), Destiny 2 (1 + last played), Celeste (last played)
        assertEquals(listOf("Halo 4", "Destiny 2", "Celeste <1> & \"co\" </script><!--"), (0..2).map { gameName(j, it) })
    }

    @Test fun timeUnknownGameOnADayWithOtherPlayKeepsColourAndJoinsTheCard() {
        val html = page2(daily = mapOf("2026-12-14" to 95), plays = mapOf("2026-12-14" to listOf(HeatPlay(1, 95, true, platform = "steam"))),
            unk = mapOf("2026-12-14" to listOf(HeatUnk(1, 0, true), HeatUnk(2, 0, true))))
        assertTrue(html, html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 1 h 35 m, 2 games\"></i>"))
        assertFalse(html.contains("more with time unknown"))   // a played day is not counted as time-unknown-only
        assertFalse(html.contains("class=\"a\""))
        assertEquals("0,1,95;1,0,-1,0,1", blob(html).getJSONObject("d").getString(idx("2026-12-14")))   // Destiny 2 is not listed twice; Balatro joins with its evidence
    }

    @Test fun noEvidenceNoHatchNoLegendAndOldShortTextsUnchanged() {
        val html = page2(daily = mapOf("2026-12-14" to 125))
        assertFalse(html.contains("class=\"a\"")); assertFalse(html.contains("time unknown<"))
        assertTrue(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"))
        assertTrue(html.contains("<i></i>"))
        assertEquals(0, blob(html).getJSONObject("d").length())
    }

    @Test fun dayTitleTexts() {
        val day = d("2026-12-03")
        assertEquals("Thu 3 Dec: 2 h 41 m, 2 games", Heatmap.dayTitle(day, '3', 161, 2))
        assertEquals("Thu 3 Dec: 20 m, 1 game", Heatmap.dayTitle(day, '1', 20, 1))
        assertEquals("Thu 3 Dec: played, time unknown", Heatmap.dayTitle(day, '1', 0, 0))
        assertEquals("Thu 3 Dec: played, time unknown, 2 games", Heatmap.dayTitle(day, 'a', 0, 2))
        assertEquals("Thu 3 Dec: no play", Heatmap.dayTitle(day, '0', 0, 0))
        assertEquals("Thu 3 Dec: no data (before tracking began)", Heatmap.dayTitle(day, 'n', 0, 0))
    }

    @Test fun cardRowsAreOrderedKnownThenUnknownLengthThenEvidenceWithTiesByName() {
        val names = mapOf(1 to "B", 2 to "A", 3 to "C", 4 to "D")
        val rows = Heatmap.tipRows(listOf(HeatPlay(1, 30, true, platform = "x"), HeatPlay(2, 30, true, platform = "x"), HeatPlay(3, 0, false, platform = "x")), listOf(HeatUnk(4, 2)), names::getValue)
        assertEquals(listOf(2, 1, 3, 4), rows.map { it.gameId })
        assertEquals(listOf(30, 30, -1, -1), rows.map { it.minutes })
    }

    @Test fun jsonCannotBreakOutOfTheScript() {
        val html = page2(daily = mapOf("2026-12-14" to 10), plays = mapOf("2026-12-14" to listOf(HeatPlay(4, 10, true, platform = "steam"))))
        val raw = html.substringAfter("id=\"hmj\">").substringBefore("</template>")
        assertFalse(raw.contains("<") || raw.contains(">") || raw.contains("&") || raw.contains("\u2028"))
        assertEquals("a name cannot close the template or the script", 1, Regex("</script>").findAll(html).count())
        // and the name comes back intact
        assertEquals("Celeste <1> & \"co\" </script><!--", blob(html).getJSONArray("g").getJSONArray(0).getString(0))
        assertFalse(html.contains("Celeste <1>"))
    }

    @Test fun cardGameTableUsesIconThenTileThenNothing() {
        val html = page2(
            daily = mapOf("2026-12-14" to 60), plays = mapOf("2026-12-14" to listOf(HeatPlay(1, 20, true, platform = "steam"), HeatPlay(2, 20, true, platform = "steam"), HeatPlay(3, 20, true, platform = "steam"))),
            art = mapOf(
                1 to GameArt(poster = ArtRef("https://cdn2.steamgriddb.com/thumb/p1.jpg", 267, 400), icon = ArtRef("https://cdn2.steamgriddb.com/icon/i1.png", 64, 64)),
                2 to GameArt(poster = ArtRef("https://cdn2.steamgriddb.com/thumb/p2.jpg", 267, 400)),
            ),
        )
        val g = blob(html).getJSONArray("g")
        fun row(name: String) = (0 until g.length()).map { g.getJSONArray(it) }.first { it.getString(0) == name }
        assertEquals("steam%7C1085660", row("Destiny 2").getString(1))
        assertEquals("/icon/i1.png", row("Destiny 2").getString(2)); assertEquals(0, row("Destiny 2").getInt(3)); assertEquals("D2", row("Destiny 2").getString(4))   // the CDN host is put back by the script
        assertEquals("/thumb/p2.jpg", row("Balatro").getString(2)); assertEquals(1, row("Balatro").getInt(3))
        assertEquals("", row("Halo 4").getString(2)); assertEquals("H4", row("Halo 4").getString(4))
    }

    @Test fun cardScriptAndStylesHandleHoverTapFocusAndEscape() {
        val js = Heatmap.JS
        for (s in listOf("mouseover", "mouseleave", "'click'", "focusin", "focusout", "'Escape'", "ArrowDown", "aria-describedby", "removeAttribute('title')", "textContent", "createElementNS")) assertTrue(s, scriptHas(js, s))
        assertTrue("rows are capped", scriptHas(js, "slice(0,D.max)") && scriptHas(js, "' more'"))
        assertFalse("nothing from the data goes in as markup", js.contains("innerHTML") || js.contains("insertAdjacent") || js.contains("document.write"))
        assertTrue(scriptHas(js, "D.cdn+u"))   // the host and the other constants are in the card's data (tipJson)
        val j = JSONObject(Heatmap.tipJson(JSONArray(), JSONArray(), JSONObject()))
        assertEquals("https://cdn2.steamgriddb.com", j.getString("cdn")); assertEquals(GameKey.PREFIX, j.getString("pre")); assertEquals(Heatmap.MAX_LISTED, j.getInt("max"))
        assertFalse("no document-wide handler that traps the page", js.contains("preventDefault();return false") || js.contains("stopPropagation"))
        assertTrue(scriptHas(js, "innerWidth<=640"))   // phone: the card takes the tile's width
        val css = Heatmap.CSS
        assertTrue(css.contains(".hm-tip{position:absolute") && css.contains("var(--raised)") && css.contains("var(--border)") && css.contains("var(--r)"))
        assertTrue(css.contains(".hm-tip{") && css.contains("pointer-events:none") && css.contains(".hm-tip.pin{pointer-events:auto}"))
        assertTrue(css.contains(".hm-y i[title]{cursor:pointer}") && css.contains(".hm-y i[role=button]{cursor:pointer}"))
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
            val l = (0..rnd.nextInt(3)).map { HeatPlay(1 + rnd.nextInt(40), 10 + rnd.nextInt(200), true, platform = listOf("steam", "ps5", "switch")[rnd.nextInt(3)]) }.distinctBy { it.gameId }
            plays[today.minusDays(i.toLong())] = l; daily[today.minusDays(i.toLong())] = l.sumOf { it.minutes }
        }
        val mk = { withPlays: Boolean -> StringBuilder().also { Heatmap.render(it, ReportData(Instant.parse("2026-12-15T21:10:00Z"), ids.map { ReportGame(it.key, it.value, emptyList()) }, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), daily = daily, dayGames = if (withPlays) plays else emptyMap()), today) }.length }
        System.err.println("heatmap chars without/with breakdown: ${mk(false)} / ${mk(true)}")
        assertTrue(mk(true) < 30_000)   // 40 games over a year (the 0bb6c06 per-title breakdown was 28.9 KB for the same data)
    }
}
