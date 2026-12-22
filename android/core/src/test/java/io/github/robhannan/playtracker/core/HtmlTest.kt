package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.report.Fixes
import io.github.robhannan.playtracker.core.report.PlatformIcons
import io.github.robhannan.playtracker.core.report.Fmt
import io.github.robhannan.playtracker.core.report.HiddenGame
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportCandidate
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportFact
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportItem
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Weeks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class HtmlTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")  // a Wednesday

    @Test fun hiddenGamesCanBeRestoredEvenWhenTheLibraryIsEmpty() {
        val hidden = HiddenGame("Mothership <app>", listOf(KeyRef("android", "app.companion")))
        val html = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), hiddenGames = listOf(hidden)), "csrf")
        assertTrue(html.contains("Hidden games (1)"))
        assertTrue(html.contains("Mothership &lt;app&gt;"))
        assertTrue(html.contains("""data-act="restore" data-keys="[&quot;android|app.companion&quot;]""""))
    }

    private fun game(id: Int, name: String, vararg keys: ReportKey) = ReportGame(id, name, keys.toList())
    private fun key(src: String, id: String, how: String = "exact") = ReportKey(src, id, how)
    private fun data(
        games: List<ReportGame> = emptyList(), days: List<ReportDay> = emptyList(), sessions: List<ReportSession> = emptyList(),
        totals: List<ReportTotal> = emptyList(), sources: List<ReportSource> = emptyList(), items: List<ReportItem> = emptyList(), at: Instant = now,
    ) = ReportData(at, games, days, sessions, totals, sources, items)

    @Test fun overviewUsesTheLatestTrackedOrReportedDayForDisplayAndSorting() {
        val reported = requireNotNull(ReportFact.lastPlayedDay("""{"last_played":"2024-06-10T23:30:00Z"}"""))
        assertEquals(LocalDate.parse("2024-06-11"), reported)
        val games = listOf(game(1, "Destiny 2"), game(2, "Tracked"), game(3, "Older"))
        val totals = listOf(
            ReportTotal(1, "steam", 100, 0, null, null, null),
            ReportTotal(2, "steam", 100, 10, null, "2024-06-12", null),
            ReportTotal(3, "steam", 100, 10, null, "2024-06-09", null),
        )
        val report = ReportData(now, games, emptyList(), emptyList(), totals, emptyList(), emptyList(),
            reportedLast = games.associate { it.id to reported })
        val cards = Html.render(report, "c").split("<article class=\"gc\"").drop(1).map { it.substringBefore("</article>") }
        assertEquals(3, cards.size)
        assertTrue(cards[0].contains("data-l=\"2024-06-12\""))
        assertTrue(cards[2].contains("Destiny 2"))
        for (card in cards.drop(1)) {
            assertTrue(card.contains("data-l=\"2024-06-11\""))
            assertTrue(card.contains("Last played " + Fmt.dateLabel(reported)))
            assertFalse(card.contains("No tracked date"))
        }
    }

    @Test fun weeklyPlayKeepsDailyDetailsWithoutPosterCarousels() {
        val games = listOf(game(1, "A & B", key("steam", "1")), game(2, "Other", key("psn", "2")))
        val rows = listOf(
            ReportDay(1, "deck", "2026-12-14", 40, true),
            ReportDay(1, "steam", "2026-12-15", 30, true),
            ReportDay(1, "pc", "2026-12-16", 0, false),
            ReportDay(2, "ps4", "2026-12-15", 60, true),
            ReportDay(2, "ps4", "2026-12-12", 0, false),
        )
        val html = Html.render(data(games, rows), "c")
        val weekly = html.substringAfter("""<details class="breakdown">""").substringBefore("</details>")
        assertTrue(weekly.startsWith("""<summary class="play-week">"""))
        assertTrue(weekly.indexOf("week-toggle") > weekly.indexOf("</summary>"))
        assertFalse(weekly.contains("""class="shelf""""))
        assertFalse(weekly.contains("""class="cover""""))
        assertTrue(weekly.contains("""href="/game/steam%7C1"""") && weekly.contains("A &amp; B"))
        assertTrue(weekly.contains("pi-steam") && weekly.contains("pi-deck") && weekly.contains("pi-pc"))
        val summaries = weekly.split("""<span class="week-count" """).drop(1).map { it.substringBefore("</summary>") }
        assertEquals(2, summaries.size)
        assertTrue(summaries[0].contains("Played 3 of 7 days"))
        assertTrue(summaries[1].contains("Played 1 of 7 days"))
        assertTrue(summaries[0].contains("aria-current=\"date\""))
        assertFalse(summaries[1].contains("aria-current"))
        assertEquals(4, Regex("Upcoming").findAll(summaries[0]).count())
        assertTrue(html.contains("played, time unknown"))
    }

    @Test fun dailyBreakdownShowsNewestDaysFirstAndOmitsFutureDays() {
        val html = Html.render(data(), "c")
        assertEquals(2, Regex("Played 0 of 7 days").findAll(html).count())
        val weeks = listOf("this-week", "last-week").map { html.substringAfter("""<section id="$it">""").substringBefore("</section>") }
        val headings = Regex("""<div class="day[^"]*"><h3>([^<]+)""")
        val days = weeks.map { week ->
            headings.findAll(week).map { it.groupValues[1].trim() }.toList()
        }
        assertEquals(listOf("Wed 16 Dec", "Tue 15 Dec", "Mon 14 Dec"), days[0])
        assertEquals(listOf("Sun 13 Dec", "Sat 12 Dec", "Fri 11 Dec", "Thu 10 Dec", "Wed 9 Dec", "Tue 8 Dec", "Mon 7 Dec"), days[1])
    }

    @Test fun minutesAreWrittenAsHoursAndMinutes() {
        assertEquals("1 h 25 m", Fmt.minutes(85)); assertEquals("2 h", Fmt.minutes(120)); assertEquals("40 m", Fmt.minutes(40))
        assertEquals("0 m", Fmt.minutes(0)); assertEquals("0 m", Fmt.minutes(-5)); assertEquals("30 h 1 m", Fmt.minutes(1801))
    }

    @Test fun textFromOutsideIsEscapedEverywhere() {
        val evil = "<script>alert(1)</script> & \"q\" 'x'"
        val g = game(1, evil, key("steam", "<i>1", "name"), key("psn", "\"><b>", "name"))
        val html = Html.render(
            data(
                games = listOf(g),
                days = listOf(ReportDay(1, "steam", "2026-12-16", 30, true)),
                totals = listOf(ReportTotal(1, "steam", 10, 30, null, "2026-12-16", "2026-12-16")),
                sources = listOf(ReportSource("steam", null, "2026-12-16T11:00:00Z", false, "<b>boom</b>", null)),
                items = listOf(ReportItem("PS<5", "2026-12-15T19:00:00Z", null, listOf(ReportCandidate("<c>", KeyRef("a\"b", "<id>"))))),
            ),
            "csrf<",
        )
        assertFalse(html.contains("<script>alert"))
        assertFalse(html.contains("<b>boom"))
        assertFalse(html.contains("<i>1"))
        assertFalse(html.contains("\"><b>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;q&quot; &#39;x&#39;"))
        assertTrue(html.contains("&lt;b&gt;boom&lt;/b&gt;"))
        // exactly our own script element (the page's inline JS) is present
        assertEquals(1, Regex("<script").findAll(html).count())
    }

    @Test fun settingsShowsSourceStatusAndKeepsDirectLinks() {
        val okA = ReportSource("steam", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 3)
        val okB = ReportSource("xbox", "2026-12-16T10:00:00Z", "2026-12-16T10:00:00Z", true, null, 0)
        val fine = Html.render(data(sources = listOf(okA, okB)), "c")
        assertTrue(fine, fine.contains("<details id=\"sources\" class=\"quietsrc\"><summary class=\"muted small\">All 2 sources ok · last run"))
        assertTrue(fine.contains("""<section id="settings"><h2>Settings</h2><h3>Sources</h3>"""))
        assertTrue(fine.contains("""href="#settings" aria-label="Settings" """))
        assertTrue(fine.contains("href=\"#sources\" class=\"sync ready\""))
        val bad = Html.render(data(sources = listOf(okA, okB.copy(lastRunOk = false, error = "xbox network error"))), "c")
        assertTrue(bad, bad.contains("<details id=\"sources\" class=\"quietsrc\" open><summary class=\"muted small\"><span class=\"err\">1 source needs attention</span> · last run"))
        assertTrue(bad.indexOf("id=\"sources\"") > bad.indexOf("id=\"games\""))
        assertTrue(Html.render(data(sources = emptyList()), "c").contains("<details id=\"sources\" class=\"quietsrc\" open><summary class=\"muted small\">No source has run yet"))
        assertTrue(bad.contains("class=\"sync warning\"") && bad.contains("1 source needs attention"))
    }

    @Test fun thePhonesCardShowsItsLastSend() {
        val phone = ReportSource("android", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 2)
        val steam = ReportSource("steam", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 3)
        val gpg = ReportSource("gpg", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 1)
        val html = Html.render(data(sources = listOf(phone, steam, gpg)), "c")
        assertTrue(html.contains("<h3>Android phone <span class=\"pill ok\">ok</span></h3><p>Last send: "))
        // the Mac's Google Play Games push (WP14 part B) is a send too
        assertTrue(html.contains("<h3>Google Play Games <span class=\"pill ok\">ok</span></h3><p>Last send: "))
        assertTrue(html.contains("<h3>Steam <span class=\"pill ok\">ok</span></h3><p>Last good run: "))
    }

    @Test fun theEmptyPageHasEveryEmptyState() {
        val html = Html.render(data(), "c")
        assertFalse("no items: no resolve section", html.contains("id=\"resolve\""))
        assertTrue(html.contains("No games yet."))
        assertTrue(html.contains("No source has run yet."))
        assertTrue(html.contains("This week"))
        assertTrue(html.contains("Last week"))
        assertTrue(html.contains("No play recorded."))
        assertTrue(html.contains("<meta name=\"viewport\""))
    }

    @Test fun thePageIsSelfContained() {
        val html = Html.render(
            data(games = listOf(game(1, "A", key("steam", "1"))), days = listOf(ReportDay(1, "steam", "2026-12-16", 5, true))), "c",
        )
        assertFalse(Regex("(src|href|action)=\"(https?:)?//", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(html.contains("url("))
        assertFalse(html.contains("@import"))
        assertFalse("only the page's own icon is a link", html.replace(Favicon.LINK, "").contains("<link"))
        for (img in Regex("<img [^>]+>").findAll(html)) {
            assertTrue(img.value.contains("""src="/platforms/"""))
        }
        assertTrue(html.contains("prefers-color-scheme:dark"))
        assertTrue(html.contains("max-width:640px"))
    }

    @Test fun steamRemainderAndXboxPcAreBothPcAndTheirLabelNamesTheSourceOnlyWhenAGameHasBoth() {
        assertEquals("PC", Fmt.platform("steam")); assertEquals("PC", Fmt.platform("pc"))
        assertEquals("PC (Steam)", Fmt.platform("steam", true)); assertEquals("PC (Xbox)", Fmt.platform("pc", true))
        assertEquals("Steam Deck", Fmt.platform("deck", true)); assertEquals("Mac", Fmt.platform("mac", true))
        assertEquals("Switch", Fmt.platform("switch")); assertEquals("Switch 2", Fmt.platform("switch2"))
        assertTrue(Fmt.pcBoth(listOf("steam", "pc", "deck"))); assertFalse(Fmt.pcBoth(listOf("steam", "deck"))); assertFalse(Fmt.pcBoth(listOf("pc")))
        val both = game(1, "Both", key("steam", "1"), key("xbox", "X", "name"))
        val steamOnly = game(2, "SteamOnly", key("steam", "2"))
        val pcOnly = game(3, "PcOnly", key("xbox", "Y"))
        val html = Html.render(data(
            games = listOf(both, steamOnly, pcOnly),
            days = listOf(ReportDay(1, "steam", "2026-12-16", 10, true), ReportDay(2, "steam", "2026-12-16", 10, true), ReportDay(3, "pc", "2026-12-16", 10, true)),
            // game 1's pc platform appears only in its lifetime totals, not on the day shown: the label is still per game
            totals = listOf(ReportTotal(1, "steam", 10, 10, null, null, null), ReportTotal(1, "pc", 50, 0, null, null, null), ReportTotal(2, "steam", 10, 10, null, null, null), ReportTotal(3, "pc", 10, 10, null, null, null)),
        ), "c")
        // ids and classes unchanged, labels differ
        assertTrue(html.contains("<span class=\"chip steam\">" + PlatformIcons.use("steam") + "PC (Steam)</span>"))
        assertTrue(html.contains("<span class=\"chip steam\">" + PlatformIcons.use("steam") + "PC</span>"))
        assertTrue(html.contains("<span class=\"chip pc\">" + PlatformIcons.use("pc") + "PC</span>"))
        assertTrue(html.contains("aria-label=\"PC (Steam): "))
        assertTrue(html.contains("aria-label=\"PC (Xbox): "))
        val rows = html.replace(Regex("<template class=\"ptt\">.*?</template>"), "")   // the Games tracked tooltips label platforms library-wide
        assertFalse(rows.contains("<span class=\"chip pc\">" + PlatformIcons.use("pc") + "PC (Xbox)</span>"))  // no pc day for the game that has both
        assertFalse(html.substringBefore("</main>").contains(">Steam</span>")); assertFalse(html.contains("</i>Steam "))
        assertTrue(html.contains(".steam{--pf:#af92ff") && html.contains(".xbox{--pf:#b2dc75"))
    }

    @Test fun platformFillsKeepReadableTextAndDistinctHues() {
        val html = Html.render(data(), "c")
        fun lum(h: String): Double { val c = (0..2).map { h.substring(1 + it * 2, 3 + it * 2).toInt(16) / 255.0 }.map { if (it <= .03928) it / 12.92 else Math.pow((it + .055) / 1.055, 2.4) }; return .2126 * c[0] + .7152 * c[1] + .0722 * c[2] }
        val fills = HashMap<String, String>()
        for (m in Regex("\\.(\\w+)\\{--pf:(#[0-9a-f]{6});--pt:(#[0-9a-f]{3,6})\\}").findAll(html)) {
            var fg = m.groupValues[3]; if (fg.length == 4) fg = "#" + fg[1] + fg[1] + fg[2] + fg[2] + fg[3] + fg[3]
            val (a, b) = listOf(lum(m.groupValues[2]), lum(fg)).sortedDescending()
            assertTrue(m.groupValues[1], (a + .05) / (b + .05) >= 4.5)
            fills[m.groupValues[1]] = m.groupValues[2]
        }
        assertEquals(12, fills.size)
        assertEquals(fills.size, fills.values.toSet().size)
    }

    @Test fun platformsGetTheirOwnColourClassAndOnlyKnownOnesBecomeClasses() {
        val ps = listOf("steam", "deck", "mac", "ps5", "ps4", "switch2", "switch", "xbox", "pc", "ea", "android")
        val games = ps.mapIndexed { i, p -> game(i + 1, "Game $p", key(p, "$i")) }
        val days = ps.mapIndexed { i, p -> ReportDay(i + 1, p, "2026-12-16", 10, true) }
        val html = Html.render(data(games = games, days = days), "c")
        for (p in ps) assertTrue(p, html.contains("<span class=\"chip $p\">"))
        // an unknown platform id never reaches a class attribute
        val odd = Html.render(data(games = listOf(game(1, "X", key("steam", "1"))), days = listOf(ReportDay(1, "\"><i x=", "2026-12-16", 10, true))), "c")
        assertTrue(odd.contains("<span class=\"chip px\">"))
        assertFalse(odd.contains("<span class=\"chip px\"><svg"))  // no icon for a platform without one
        assertFalse(odd.contains("class=\"chip \"><i"))
        assertFalse(odd.contains("<i x="))
    }

    @Test fun heroShowsWeekComparison() {
        val g = game(1, "Alpha", key("steam", "1"))
        val days = listOf(
            ReportDay(1, "steam", "2026-12-14", 60, true), ReportDay(1, "steam", "2026-12-15", 30, true),   // Mon, Tue
            ReportDay(1, "steam", "2026-12-12", 20, true),                                                   // last Sat
        )
        val html = Html.render(data(games = listOf(g), days = days), "c")   // Wednesday with no play yet
        assertTrue(html.contains("<strong>1 h 30 m</strong>"))
        assertTrue(html.contains("↗&#xfe0e; 1 h 10 m</span> vs last week"))
        val down = Html.render(data(games = listOf(g), days = days.takeLast(1)), "c")
        assertTrue(down.contains("↘&#xfe0e; 20 m</span> vs last week"))
        val equal = Html.render(data(games = listOf(g), days = listOf(days.first(), days.last().copy(minutes = 60))), "c")
        assertTrue(equal.contains("Same as last week"))
        assertTrue(html.contains("id=\"heat\"") && !html.contains("streak"))
    }

    @Test fun gamesGetMonogramTilesAndAPerPlatformBar() {
        val g = game(1, "the witcher 3", key("steam", "1"))
        val html = Html.render(data(games = listOf(g), totals = listOf(ReportTotal(1, "steam", 100, 20, null, "2026-12-01", "2026-11-20"), ReportTotal(1, "ps5", 0, 30, null, null, null))), "c")
        assertTrue(html.contains(">TW</span>"))
        assertTrue(html.contains("<div class=\"bar ptb\"") && html.contains("style=\"flex:120\"") && html.contains("style=\"flex:30\""))
        assertTrue(html.contains("2 weeks ago"))
    }

    @Test fun gameCardsCarryNoMergeOrKeyMachinery() {
        val g = game(1, "HELLDIVERS", key("steam", "553850"), key("psn", "PPSA1", "name"), key("psn", "CUSA1", "name"), key("steam", "9", "user"))
        val html = Html.render(
            data(games = listOf(g), days = listOf(ReportDay(1, "ps5", "2026-12-16", 85, true)),
                totals = listOf(ReportTotal(1, "ps5", 60, 85, null, "2026-12-16", "2026-12-16"))),
            "c",
        )
        for (s in listOf("merged by name", "edited by you", "data-act=\"split\"", "data-act=\"reset\"", "choose keys", "Split selected", "psn|PPSA1"))
            assertFalse("report page must not contain: $s", html.contains(s))
        assertTrue("the hand-merge tool stays, collapsed", html.contains("<details class=\"merge\">"))
    }

    @Test fun gameNamesInWeekRowsAndGameCardsLinkToTheirDetailPage() {
        val g = game(1, "Hades <II>", key("steam", "1145350"), key("psn", "A&B", "name"))
        val keyless = game(2, "Orphan")
        val html = Html.render(data(
            games = listOf(g, keyless),
            days = listOf(ReportDay(1, "steam", "2026-12-16", 30, true), ReportDay(2, "steam", "2026-12-16", 10, true)),
            totals = listOf(ReportTotal(1, "steam", 10, 30, null, "2026-12-16", "2026-12-16")),
        ), "c")
        val href = "href=\"/game/psn%7CA%26B\""
        assertEquals("a link in the week row and in the games card", 2, Regex("<a class=\"gl\" $href>Hades &lt;II&gt;</a>").findAll(html).count())
        assertFalse(html.contains("<a class=\"gl\" href=\"/game/\""))
        assertTrue("a game with no keys stays plain text", html.contains(">Orphan<") && !html.contains(">Orphan</a>"))
        assertFalse(Regex("(src|href|action)=\"(https?:)?//").containsMatchIn(html))
    }

    @Test fun weekBoundariesAreMondayToSundayInLondonTime() {
        assertEquals(LocalDate.parse("2026-12-14"), Weeks.monday(LocalDate.parse("2026-12-20")))   // Sunday belongs to the week before
        assertEquals(LocalDate.parse("2026-12-21"), Weeks.monday(LocalDate.parse("2026-12-21")))
        assertEquals(LocalDate.parse("2026-12-14"), Weeks.monday(LocalDate.parse("2026-12-14")))
        // 23:30 UTC on Sunday 14 June 2026 is already Monday 15 June in London (BST)
        val bst = Instant.parse("2026-06-14T23:30:00Z")
        assertEquals(LocalDate.parse("2026-06-15"), Weeks.today(bst))
        // and 00:30 UTC on a winter Monday is still Monday
        assertEquals(LocalDate.parse("2026-12-14"), Weeks.today(Instant.parse("2026-12-14T00:30:00Z")))
        // 23:30 UTC on winter Sunday is Sunday
        assertEquals(LocalDate.parse("2026-12-13"), Weeks.today(Instant.parse("2026-12-13T23:30:00Z")))
    }

    @Test fun playGoesIntoTheRightWeekAndDay() {
        val g = game(1, "Alpha", key("steam", "1"))
        val days = listOf(
            ReportDay(1, "steam", "2026-12-13", 11, true),   // Sunday: last week
            ReportDay(1, "steam", "2026-12-14", 22, true),   // Monday: this week
            ReportDay(1, "steam", "2026-12-16", 33, true),   // Wednesday (today)
            ReportDay(1, "steam", "2026-12-06", 44, true),   // the Sunday before last week: neither
        )
        val html = Html.render(data(games = listOf(g), days = days), "c")
        val thisWeek = html.substringAfter("<section id=\"this-week\">").substringBefore("</section>")
        val lastWeek = html.substringAfter("<section id=\"last-week\">").substringBefore("</section>")
        assertTrue(thisWeek.contains("Mon 14 Dec to Sun 20 Dec"))
        assertTrue(thisWeek.contains("55 m"))   // 22 + 33 in the heading total
        assertTrue(thisWeek.contains("Wed 16 Dec") && thisWeek.contains("today"))
        assertFalse("days after today are not listed", thisWeek.substringAfter("</summary>").contains("Thu 17 Dec"))
        assertTrue(lastWeek.contains("Mon 7 Dec to Sun 13 Dec") && lastWeek.contains("Sun 13 Dec") && lastWeek.contains("11 m"))
        assertFalse(lastWeek.contains("44 m") || thisWeek.contains("44 m"))
        assertTrue(lastWeek.contains("Sat 12 Dec"))   // a whole last week is listed, empty days included
    }

    @Test fun sessionTimesAreShownInLocalTimeWhereKnown() {
        val g = game(1, "Alpha", key("mac", "com.x"))
        val html = Html.render(
            data(
                games = listOf(g),
                days = listOf(ReportDay(1, "mac", "2026-06-15", 130, true)),
                sessions = listOf(ReportSession(1, "mac", "2026-06-15T18:40:00Z", "2026-06-15T20:50:00Z", "exact")),
                at = Instant.parse("2026-06-15T22:00:00Z"),
            ),
            "c",
        )
        assertTrue(html.contains("19:40–21:50"))   // BST
        assertTrue(html.contains("2 h 10 m"))
    }

    @Test fun lowerBoundTotalsGetAPlusAndUnknownOnesSayALittleWhile() {
        fun t(p: String, life: Int?, tracked: Int, atLeast: Boolean) = ReportTotal(1, p, life, tracked, null, null, null, atLeast)
        assertEquals("31 h+", Fmt.minutes(1860, true)); assertEquals("31 h", Fmt.minutes(1860, false))
        assertEquals("31 h+", Fmt.total(listOf(t("switch", 1860, 0, true))))
        assertEquals("31 h 30 m+", Fmt.total(listOf(t("switch", 1860, 30, true))))
        assertEquals("4 h+", Fmt.total(listOf(t("switch", 120, 0, true), t("steam", 100, 20, false))))   // known minutes sum, any lower bound marks the sum
        assertEquals("2 h", Fmt.total(listOf(t("steam", 100, 20, false))))
        assertEquals("played a little while", Fmt.total(listOf(t("switch", null, 0, true))))
        assertEquals("30 m+", Fmt.total(listOf(t("switch", null, 30, true))))
        assertEquals("played a little while", Fmt.lifetime(listOf(t("switch", null, 0, true))))
        assertEquals("Switch Play Activity", Fmt.source("import:switch-play-activity"))
    }

    @Test fun reportCardsShowPlusAndALittleWhile() {
        val g1 = game(1, "Mario Kart 8 Deluxe", key("import:switch-play-activity", "title:mk8", "name"), key("nintendo", "01"))
        val g2 = game(2, "Virtual Boy", key("import:switch-play-activity", "title:vb"))
        val html = Html.render(
            data(
                games = listOf(g1, g2),
                totals = listOf(ReportTotal(1, "switch", 2400, 0, null, null, null, true), ReportTotal(2, "switch", null, 0, null, null, null, true)),
            ),
            "c",
        )
        assertTrue(html.contains("<span class=\"gt\">40 h+</span>"))
        assertTrue(html.contains("Before tracking 40 h+"))
        assertTrue(html.contains("aria-label=\"Switch: 40 h+\""))
        assertTrue(html.contains("<span class=\"gt\">played a little while</span>"))
        assertTrue(html.contains("aria-label=\"Switch: played a little while\""))
    }

    @Test fun unknownMinutesSaySo() {
        val html = Html.render(data(games = listOf(game(1, "X", key("xbox", "1"))), days = listOf(ReportDay(1, "xbox", "2026-12-16", 0, false))), "c")
        assertTrue(html.contains("played, time unknown"))
    }

    @Test fun totalsShowLifetimeTrackedAndCombined() {
        val g = game(1, "Dual", key("psn", "A"), key("steam", "1"))
        val html = Html.render(
            data(
                games = listOf(g),
                totals = listOf(
                    ReportTotal(1, "ps5", 600, 90, "2020-01-01T00:00:00Z", "2026-12-15", "2026-12-10"),
                    ReportTotal(1, "steam", 60, 0, null, null, null),
                ),
            ),
            "c",
        )
        val row = html.substringAfter("id=\"totals\"").substringBefore("</section>")
        assertTrue(row.contains("12 h 30 m"))    // 600+90+60 = 750 combined
        assertTrue(row.contains("Before tracking 11 h"))   // 660 before tracking
        assertTrue(row.contains("Tracked 1 h 30 m"))       // tracked
        assertTrue(row.contains("aria-label=\"PS5: 11 h 30 m\"") && row.contains("aria-label=\"PC: 1 h\""))
        assertTrue(row.contains("15 Dec 2026") && row.contains("yesterday"))
    }

    @Test fun sourcesShowLastGoodRunTheErrorAndTheFix() {
        val html = Html.render(
            data(
                sources = listOf(
                    ReportSource("psn", "2026-12-14T10:00:00Z", "2026-12-16T11:00:00Z", false, "PSN needs a new NPSSO", null),
                    ReportSource("steam", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 3),
                    ReportSource("xbox", null, null, null, null, null),
                ),
            ),
            "c",
        )
        assertTrue(html.contains("1 source needs attention"))
        assertTrue(html.contains("PSN needs a new NPSSO"))
        assertTrue(html.contains("get a new NPSSO, then save it in Settings, Accounts and keys."))
        assertTrue(html.contains("Last good run: Mon 14 Dec 10:00"))
        assertTrue(html.contains("not run yet"))
        assertTrue(html.contains("Last good run: <span class=\"muted\">never</span>"))
    }

    @Test fun fixesForKnownErrors() {
        assertTrue(Fixes.forError("steam", "steam.apikey not set")!!.contains("Settings, Accounts and keys (steam.apikey)"))
        assertTrue(Fixes.forError("xbox", "xbox.openxbl not set")!!.contains("Settings, Accounts and keys (xbox.openxbl)"))
        assertTrue(Fixes.forError("psn", "PSN needs a new NPSSO")!!.contains("playstation.com"))
        assertTrue(Fixes.forError("psn", "psn rate limited (429)")!!.contains("temporary"))
        assertNull(Fixes.forError("steam", "SomethingOdd"))
        assertNull(Fixes.forError("steam", null))
    }

    @Test fun itemsToResolveRenderWithTheAssignAction() {
        val html = Html.render(
            data(
                games = listOf(game(1, "Alpha", key("psn", "A"))),
                items = listOf(ReportItem("ps5", "2026-12-15T19:00:00Z", "2026-12-15T21:00:00Z", listOf(ReportCandidate("Alpha", KeyRef("psn", "A"))))),
            ),
            "c",
        )
        assertTrue(html.contains("1 item to resolve"))
        assertTrue(html.contains("data-act=\"assign\""))
        assertTrue(html.contains("data-start=\"2026-12-15T19:00:00Z\""))
        assertFalse(html.contains("Nothing to resolve."))
    }

    @Test fun theMergeFormListsEveryGameOnce() {
        val html = Html.render(data(games = listOf(game(1, "B", key("steam", "1")), game(2, "A", key("steam", "2")))), "c")
        val select = html.substringAfter("id=\"ma\"").substringBefore("</select>")
        assertTrue(select.indexOf(">A<") < select.indexOf(">B<"))
        assertTrue(html.contains("data-act=\"merge\""))
    }

    @Test fun theCsrfValueIsEmbedded() {
        assertTrue(Html.render(data(), "abc123").contains("<meta name=\"csrf\" content=\"abc123\">"))
    }

    @Test fun aYearOfGamesRendersQuicklyAndNotHuge() {
        val games = (1..300).map { game(it, "Game $it", key("steam", "$it")) }
        val totals = games.map { ReportTotal(it.id, "steam", 100, 20, null, "2026-12-0${1 + it.id % 9}", "2026-12-01") }
        val days = games.take(60).flatMap { g -> (14..16).map { ReportDay(g.id, "steam", "2026-12-$it", 30, true) } }
        val t0 = System.nanoTime()
        val html = Html.render(data(games = games, totals = totals, days = days), "c")
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1000)
        assertTrue(html.length < 600 * 1024)
    }

    @Test fun totalPlaytimeTileSumsEveryGameAndReplacesLastWeek() {
        val totals = listOf(
            ReportTotal(1, "ps5", 90_000, 120, null, null, null),            // 1,502 h
            ReportTotal(2, "steam", 600, 30, null, null, null),              // 10 h 30 m
            ReportTotal(3, "switch", 2400, 0, null, null, null, lifetimeAtLeast = true),
            ReportTotal(4, "xbox", null, 0, null, null, null),               // unknown length
        )
        val html = Html.render(data(games = (1..4).map { game(it, "g$it", key("steam", "$it")) }, totals = totals), "c")
        val tile = html.substringAfter("<span class=\"muted\">Total playtime</span>").substringBefore("</div>")
        assertTrue(tile, tile.contains("<strong>Over 1,552 hours</strong>"))         // 93,150 m = 1,552 h 30 m, whole hours, a lower bound because of the Switch figure
        assertTrue(tile, tile.contains("about 64 days · plus 1 game of unknown length"))
        assertFalse(html.contains("<span class=\"muted\">Last week</span>"))
    }
}
