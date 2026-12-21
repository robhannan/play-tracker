package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.art.ArtDecisions
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.igdb.IgdbId
import io.github.robhannan.playtracker.core.igdb.IgdbInfo
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import io.github.robhannan.playtracker.core.igdb.IgdbPin
import io.github.robhannan.playtracker.core.igdb.IgdbPins
import io.github.robhannan.playtracker.core.igdb.IgdbRef
import io.github.robhannan.playtracker.core.igdb.IgdbRelated
import io.github.robhannan.playtracker.core.igdb.IgdbTrailer
import io.github.robhannan.playtracker.core.igdb.IgdbTtb
import io.github.robhannan.playtracker.core.igdb.StoredIgdbPin
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.report.IgdbMatchInfo
import io.github.robhannan.playtracker.core.report.IgdbPick
import io.github.robhannan.playtracker.core.report.IgdbView
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.SgdbAttention
import io.github.robhannan.playtracker.core.report.SgdbMatchInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant

/** IGDB on the pages: the About section and the pick box on a game page, the one warning badge, the Games list's genre filter and release sort, and pins as observations. */
class IgdbPageTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private fun res(n: String) = javaClass.getResource("/igdb/$n")!!.readText()

    /** Portal 2 as stored: the real answer, trimmed, with its time to beat. */
    private fun portal(): IgdbInfo {
        val g = IgdbParse.games(res("games.json"))!!.first { it.optLong("id") == 72L }
        return IgdbMeta.parse(IgdbMeta.trim(g, IgdbParse.timeToBeat(res("ttb.json"))!![72]).toString())!!
    }

    private fun mi(status: ArtStatus, how: String?, id: Long? = null, name: String? = null, source: String = "steam") = IgdbMatchInfo(source, "620", status, id, name, how)
    private fun ig(info: IgdbInfo?, match: IgdbMatchInfo? = mi(ArtStatus.OK, "steam", 72, "Portal 2"), library: Map<Long, KeyRef> = emptyMap()) = IgdbDetail(match, info, library, listOfNotNull(match))

    private fun detail(igdb: IgdbDetail?, art: GameArt? = null, name: String = "Portal 2") = GameDetail(
        now, ReportGame(1, name, listOf(ReportKey("steam", "620", "exact"))),
        listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(), 0, emptyList(), art, igdb = igdb,
    )

    private fun header(html: String) = html.substringAfter("<section class=\"band", "").substringBefore("</section>")
    private fun about(html: String) = html.substringAfter("<section class=\"about\"", "").substringBefore("</section>")

    // ---- About ----

    @Test fun theAboutSectionShowsTheSummaryTheFactsAndTheLinks() {
        val html = GamePage.render(detail(ig(portal())), "c")
        val a = about(html)
        assertTrue(a.isNotEmpty())
        assertTrue("under the header band, above the stats", html.indexOf("class=\"band") < html.indexOf("class=\"about\"") && html.indexOf("class=\"about\"") < html.indexOf("class=\"hero stats\""))
        assertTrue(a.contains("<h2>About <span class=\"sub\">details from IGDB</span></h2>"))
        assertTrue(a.contains("<dt>Released</dt><dd><details class=\"rd\"><summary title=\"Dates by platform\">18 Apr 2011</summary>"))
        assertTrue("per platform", a.contains("<span>Xbox 360</span> 22 Apr 2011") || a.contains("<span>PS3</span> 20 Apr 2011"))
        assertTrue(a.contains("<span>Switch</span> 28 Jun 2022") && a.contains("<span>Linux</span> 26 Feb 2014"))
        assertTrue(a.contains("<dt>Developer</dt><dd>Valve</dd>") && a.contains("<dt>Publisher</dt><dd>Valve, Electronic Arts</dd>"))
        assertTrue(a.contains("<dt>Genres</dt><dd>Platform, Puzzle, Adventure</dd>") && a.contains("<dt>Themes</dt><dd>Action, Science fiction, Comedy</dd>"))
        assertTrue(a.contains("<dt>Modes</dt><dd>Single player, Multiplayer, Co-operative, Split screen</dd>") && a.contains("<dt>Perspective</dt><dd>First person</dd>") && a.contains("<dt>Series</dt><dd>Portal</dd>"))
        assertTrue(a.contains("Critics <b>92</b>/100 <span class=\"muted\">(9 reviews)</span><br>Users <b>91</b>/100 <span class=\"muted\">(4,571 ratings)</span>"))
        assertTrue("main, main + extras, completionist", a.contains("4.5 h · 10 h · 27 h") && a.contains("(37 players)"))
        // links: plain, new tab, no referrer; trailers are YouTube links, not embeds
        for (label in listOf("IGDB", "Official site", "Steam", "Wikipedia")) assertTrue(label, a.contains(">$label</a>"))
        assertTrue(a.contains("href=\"https://www.igdb.com/games/portal-2\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">IGDB</a>"))
        assertTrue(a.contains("href=\"https://www.youtube.com/watch?v=mC_u9ZwlIUc\"") && a.contains("▶ Trailer</a>"))
        assertEquals("every link in it opens in a new tab with noopener", Regex("<a ").findAll(a).count(), Regex("<a [^>]*target=\"_blank\" rel=\"noopener noreferrer\"").findAll(a).count())
        assertFalse(a.contains("<iframe") || a.contains("<img") || a.contains("<script") || a.contains("src=") || a.contains("<link "))
        assertTrue(a.contains("<b>Expansions &amp; DLC</b> Portal 2: Peer Review · Portal 2: In Motion") && a.contains("<b>Similar games</b> Human: Fall Flat"))
        assertTrue(header(html).contains("Developed by <b>Valve</b>"))
        assertTrue(header(html).contains("2011 · Platform · Puzzle"))
        assertTrue(header(html).contains("aria-label=\"Watch trailer\""))
    }

    @Test fun similarGamesAndDlcLinkOnlyWhenTheyAreInTheLibrary() {
        val lib = mapOf(16992L to KeyRef("steam", "477160"), 114140L to KeyRef("psn", "A B"))
        val a = about(GamePage.render(detail(ig(portal(), library = lib)), "c"))
        assertTrue(a.contains("<a class=\"gl2\" href=\"/game/steam%7C477160\">Human: Fall Flat</a>"))
        assertTrue(a.contains("<a class=\"gl2\" href=\"/game/psn%7CA%20B\">Portal 2: Peer Review</a>"))
        assertTrue("not in the library: plain text", a.contains("The Turing Test") && !a.contains(">The Turing Test</a>") && !a.contains(">Portal 2: In Motion</a>"))
        assertEquals(2, Regex("class=\"gl2\"").findAll(a).count())
    }

    @Test fun aLongSummaryIsClampedWithAMoreToggleAndAShortOneIsNot() {
        val long = portal().copy(summary = "A long summary. ".repeat(40))
        val a = header(GamePage.render(detail(ig(long)), "c"))
        assertTrue(a.contains("<input type=\"checkbox\" id=\"sumt\" class=\"sumt\"") && a.contains("<p class=\"sum\">A long summary.") && a.contains("<label for=\"sumt\" class=\"sumb\"></label>"))
        val css = IgdbView.CSS
        assertTrue(css.contains("-webkit-line-clamp:4") && css.contains(".sumt:checked~.sum") && css.contains("content:\"More\"") && css.contains("content:\"Less\""))
        val short = header(GamePage.render(detail(ig(portal().copy(summary = "Short."))), "c"))
        assertTrue(short.contains("<p class=\"sum1\">Short.</p>") && !short.contains("sumt"))
    }

    @Test fun everythingFromIgdbIsEscapedAndUnsafeLinksAreNotLinks() {
        val evil = portal().copy(
            name = "<script>alert(1)</script>", summary = "\"><img src=x onerror=alert(1)>", developers = listOf("<b>Dev</b>"), genres = listOf("A&B"), series = listOf("\"quoted\""),
            officialUrl = "javascript:alert(1)", steamUrl = "https://store.steampowered.com/app/1?a=1&b=\"2\"", wikiUrl = null, igdbUrl = null,
            trailers = listOf(IgdbTrailer("abc_DEF-123", "<i>Trailer</i>")), similar = listOf(IgdbRelated(1, "<u>x</u>")), addons = emptyList(),
        )
        val html = GamePage.render(detail(ig(evil), name = "Name"), "c")
        assertTrue(header(html).contains("&lt;img src=x") && header(html).contains("&lt;b&gt;Dev&lt;/b&gt;"))
        val a = about(html)
        assertFalse(a.contains("<script") || a.contains("<img") || a.contains("<b>Dev") || a.contains("<i>Trailer") || a.contains("<u>x"))
        assertTrue(a.contains("&lt;b&gt;Dev&lt;/b&gt;") && a.contains("A&amp;B") && a.contains("&quot;quoted&quot;") && a.contains("&lt;u&gt;x&lt;/u&gt;"))
        assertFalse("a javascript: address is not shown as a link", a.contains("javascript:"))
        assertTrue(a.contains("href=\"https://store.steampowered.com/app/1?a=1&amp;b=&quot;2&quot;\""))
        assertFalse(html.contains("<script>alert"))
    }

    @Test fun nothingShowsWhenThereAreNoDetails() {
        for (d in listOf(null, ig(null), ig(null, match = null), IgdbDetail(mi(ArtStatus.NONE, "ambiguous"), null), ig(IgdbMeta.parse("""{"n":"Only a name"}""")))) {
            val html = GamePage.render(detail(d), "c")
            assertFalse(html.contains("id=\"about\"") || html.contains("class=\"about\"") || html.contains("<dl class=\"facts\"") || html.contains("details from IGDB"))
        }
        // only the parts that have data
        val i = IgdbMeta.parse("""{"n":"X","g":["RPG"],"ttb":{"n":7200}}""")!!
        val a = about(GamePage.render(detail(ig(i)), "c"))
        assertTrue(a.contains("<dt>Genres</dt>") && a.contains("<dt>Time to beat</dt>") && a.contains("– · 2 h · –"))
        assertFalse(a.contains("<dt>Released") || a.contains("<dt>Developer") || a.contains("<dt>Rating") || a.contains("lnks") || a.contains("class=\"rel\"") || a.contains("<p class=\"sum"))
    }

    @Test fun thePageLoadsNothingFromOutsideBecauseOfIgdb() {
        val html = GamePage.render(detail(ig(portal(), library = mapOf(16992L to KeyRef("steam", "1")))), "c")
        assertFalse(Regex("(src|action)=\"(https?:)?//", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(html.replace(buildString { PlayedPlatforms.trackedLogos(this, listOf("steam")) }, "").contains("<img") || html.replace(Favicon.LINK, "").contains("<link ") || html.contains("@import") || html.contains("url("))
        for (m in Regex("href=\"(https?://[^\"]+)\"").findAll(html)) assertTrue(m.groupValues[1], m.groupValues[1].let { it.startsWith("https://www.igdb.com") || it.startsWith("https://www.youtube.com/watch?v=") || it.startsWith("https://store.steampowered.com/") || it.startsWith("https://en.wikipedia.org/") || it.startsWith("http://www.thinkwithportals.com/") || it.startsWith("https://www.steamgriddb.com/") })
        assertTrue("both widths and both schemes still styled", html.contains("prefers-color-scheme:dark") && html.contains("max-width:640px") && IgdbView.CSS.contains("@media (max-width:640px)"))
    }

    // ---- the box ----

    @Test fun theGamePageHasAnIgdbBoxWithTheMatchTheSearchLinkAndTheForm() {
        val plain = GamePage.render(detail(null, name = "Zelda: Ocarina of Time"), "c")
        assertTrue(plain.contains("<section id=\"igdb\"><h2>Game details</h2>") && plain.contains("no IGDB match yet"))
        assertTrue(plain.contains("<label for=\"igid\">IGDB game</label><input id=\"igid\" type=\"text\""))
        assertTrue(plain.contains("data-act=\"igpin\" data-keys=\"[&quot;steam|620&quot;]\">Use this</button>"))
        assertTrue(plain.contains("href=\"https://www.igdb.com/search?type=1&amp;q=Zelda%3A%20Ocarina%20of%20Time\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">Search on IGDB</a>"))
        assertTrue("the attribution", plain.contains(">IGDB.com</a>") && plain.contains("non-commercial"))
        val cases = listOf(
            mi(ArtStatus.OK, "steam", 72) to "matched by Steam id", mi(ArtStatus.OK, "psn", 72) to "matched by PlayStation id", mi(ArtStatus.OK, "xbox", 72) to "Xbox 360 title id",
            mi(ArtStatus.OK, "exact", 72) to "matched by name", mi(ArtStatus.OK, "near", 72) to "close name", mi(ArtStatus.OK, "user", 72) to "set by you",
            mi(ArtStatus.NONE, "ambiguous") to "several IGDB games have this name", mi(ArtStatus.NONE, "none") to "no IGDB match", mi(ArtStatus.FAILED, "failed") to "lookup failed",
            mi(ArtStatus.FAILED, "user", 5) to "IGDB has no game with this id", mi(ArtStatus.FAILED, "user", null, "nope") to "IGDB has no game with this address",
            mi(ArtStatus.OK, "user", null, "portal-2") to "looked up on the next run",
        )
        for ((m, text) in cases) assertTrue(text, GamePage.render(detail(IgdbDetail(m, null, emptyMap(), listOf(m))), "c").contains(text))
        val linked = GamePage.render(detail(ig(portal())), "c")
        assertTrue(linked.contains("<a href=\"https://www.igdb.com/games/portal-2\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">72</a> · Portal 2 · matched by Steam id"))
        assertTrue(scriptHas(Html.JS, IgdbId.JS) && scriptHas(Html.JS, "a==='igpin'") && scriptHas(Html.JS, "use:'igdb',igdbId:tx"))
    }

    @Test fun theAdvancedBoxOpensWhenTheBadgeIsOn() {
        assertFalse(GamePage.render(detail(null), "c").contains("<details class=\"adv\" id=\"advanced\" open>"))
        assertTrue(GamePage.render(detail(null, GameArt(attention = SgdbAttention.IGDB_AMBIGUOUS)), "c").contains("<details class=\"adv\" id=\"advanced\" open>"))
    }

    @Test fun theIdOrAddressRulesMatchOnThePageAndTheServer() {
        assertEquals(IgdbRef.Id(72), IgdbId.parse("72")); assertEquals(IgdbRef.Id(72), IgdbId.parse(" 72 "))
        assertEquals(IgdbRef.Slug("portal-2"), IgdbId.parse("https://www.igdb.com/games/portal-2"))
        assertEquals(IgdbRef.Slug("portal-2"), IgdbId.parse("igdb.com/games/Portal-2/"))
        assertEquals(IgdbRef.Slug("the-legend-of-zelda-ocarina-of-time"), IgdbId.parse("http://igdb.com/games/the-legend-of-zelda-ocarina-of-time?x=1#y"))
        for (bad in listOf("", "0", "-5", "5.5", "12345678901", "abc", "portal-2", "https://example.com/games/portal-2", "https://www.igdb.com/games/", "https://evilIgdb.com/games/x", "https://www.igdb.com/search?q=x", "https://www.igdb.com/g/72", "javascript:1"))
            assertNull(bad, IgdbId.parse(bad))
        assertTrue(IgdbId.JS.contains("""/^\d{1,10}$/""") && IgdbId.JS.contains("""igdb\.com\/games\/([A-Za-z0-9][A-Za-z0-9-]{0,99})"""))
        assertTrue(IgdbId.validSlug("ps4--1") && !IgdbId.validSlug("Portal") && !IgdbId.validSlug("a b") && !IgdbId.validSlug("-x"))
        assertEquals("https://www.igdb.com/search?type=1&q=Zelda%3A%20Ocarina%20%26%20Time", IgdbId.searchUrl("Zelda: Ocarina & Time™"))
    }

    // ---- POST /v1/art ----

    private val keys = """"keys":[{"source":"steam","source_game_id":"620"}]"""

    @Test fun parseArtTakesAnIgdbIdOrAddressAndNothingElse() {
        assertEquals(IgdbRef.Id(72), Resolve.parseArt("""{"use":"igdb","igdbId":72,$keys}""").igdb)
        assertEquals(IgdbRef.Id(72), Resolve.parseArt("""{"use":"igdb","igdbId":"72",$keys}""").igdb)
        assertEquals(IgdbRef.Slug("portal-2"), Resolve.parseArt("""{"use":"igdb","igdbId":"https://www.igdb.com/games/portal-2",$keys}""").igdb)
        val c = Resolve.parseArt("""{"use":"igdb","igdbId":72,$keys}""")
        assertFalse(c.usePlatform); assertNull(c.sgdbId); assertEquals(listOf(KeyRef("steam", "620")), c.keys)
        for (bad in listOf("0", "-1", "1.5", "12345678901", "true", "null", "\"portal-2\"", "\"\"", "[1]", "{}"))
            try { Resolve.parseArt("""{"use":"igdb","igdbId":$bad,$keys}"""); org.junit.Assert.fail("accepted $bad") } catch (e: InvalidObservation) { }
        for (body in listOf("""{"use":"igdb",$keys}""", """{"use":"sgdb","igdbId":5,$keys}""", """{"use":"platform","igdbId":5,$keys}""", """{"use":"igdb","igdbId":5,"sgdbId":5,$keys}""", """{"use":"x",$keys}"""))
            try { Resolve.parseArt(body); org.junit.Assert.fail("accepted $body") } catch (e: InvalidObservation) { }
        assertEquals("the SteamGridDB forms still work", 5L, Resolve.parseArt("""{"use":"sgdb","sgdbId":5,$keys}""").sgdbId)
    }

    // ---- the one badge ----

    private fun att(vararg m: IgdbMatchInfo) = IgdbPick.attention(m.toList())

    @Test fun anAmbiguousOrFailedIgdbMatchNeedsAttentionAndTheBadgeNamesTheSource() {
        assertEquals(SgdbAttention.IGDB_AMBIGUOUS, att(mi(ArtStatus.NONE, "ambiguous")))
        assertEquals(SgdbAttention.IGDB_FAILED_PIN, att(mi(ArtStatus.FAILED, "user", 5)))
        assertEquals("a slug that did not resolve", SgdbAttention.IGDB_FAILED_PIN, att(mi(ArtStatus.FAILED, "user", null, "nope")))
        assertNull(att(mi(ArtStatus.NONE, "none"))); assertNull(att(mi(ArtStatus.FAILED, "failed"))); assertNull(att(mi(ArtStatus.OK, "user", 5))); assertNull(att(mi(ArtStatus.OK, "user", null, "portal-2")))
        assertNull("another key is matched", att(mi(ArtStatus.NONE, "ambiguous"), mi(ArtStatus.OK, "psn", 9, source = "psn")))
        assertNull(att())
        assertEquals(SgdbAttention.AMBIGUOUS, SgdbAttention.combine(SgdbAttention.AMBIGUOUS, null)); assertEquals(SgdbAttention.IGDB_FAILED_PIN, SgdbAttention.combine(null, SgdbAttention.IGDB_FAILED_PIN))
        assertEquals(SgdbAttention.BOTH, SgdbAttention.combine(SgdbAttention.AMBIGUOUS, SgdbAttention.IGDB_AMBIGUOUS)); assertNull(SgdbAttention.combine(null, null))
        // the titles say which source needs a pick
        assertTrue(SgdbAttention.AMBIGUOUS.label.startsWith("SteamGridDB") && SgdbAttention.FAILED_PIN.label.startsWith("SteamGridDB"))
        assertTrue(SgdbAttention.IGDB_AMBIGUOUS.label.startsWith("IGDB") && SgdbAttention.IGDB_FAILED_PIN.label.startsWith("IGDB"))
        assertTrue(SgdbAttention.BOTH.label.contains("SteamGridDB") && SgdbAttention.BOTH.label.contains("IGDB"))
        // still one badge on a card, a week row and the header, whatever the source
        val art = GameArt(attention = SgdbAttention.IGDB_AMBIGUOUS)
        val data = ReportData(
            now, listOf(ReportGame(1, "Zelda", listOf(ReportKey("steam", "1", "exact")))), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(),
            listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), emptyList(), emptyList(), mapOf(1 to art),
        )
        val label = "IGDB has more than one match: pick one on the game page"
        val r = Html.render(data, "c")
        assertTrue(r.contains("title=\"$label\" aria-label=\"$label\">⚠️</i>"))
        assertEquals("one badge each on the day row and game card", 2, Regex("class=\"warn\"").findAll(r).count())
        assertEquals(1, Regex("class=\"warn\"").findAll(GamePage.render(detail(null, art), "c")).count())
        // the art code still reads its own matches the old way
        assertNull(ArtPick.choose(emptyList(), listOf(SgdbMatchInfo("steam", "1", ArtStatus.OK, 5, "A", "user"))).attention)
    }

    @Test fun theMatchInUseIsTheUsersPinThenAnyMatchThenAFailedPin() {
        val auto = mi(ArtStatus.OK, "exact", 1, source = "psn"); val pin = mi(ArtStatus.OK, "user", 2, source = "xbox"); val bad = mi(ArtStatus.FAILED, "user", 3, source = "steam"); val none = mi(ArtStatus.NONE, "none", source = "steam")
        assertEquals(pin, IgdbPick.select(listOf(auto, pin, bad)))
        assertEquals(auto, IgdbPick.select(listOf(none, auto, bad)))
        assertEquals(bad, IgdbPick.select(listOf(none, bad)))
        assertEquals(none, IgdbPick.select(listOf(none))); assertNull(IgdbPick.select(emptyList()))
    }

    // ---- the Games list: genre filter and release sort ----

    private fun data(brief: Map<Int, IgdbBrief>): ReportData {
        val games = listOf(ReportGame(1, "Portal 2", listOf(ReportKey("steam", "620", "exact"))), ReportGame(2, "Hades", listOf(ReportKey("steam", "1145360", "exact"))), ReportGame(3, "No Data", listOf(ReportKey("steam", "3", "exact"))))
        return ReportData(
            now, games, emptyList(), emptyList(), games.map { ReportTotal(it.id, "steam", 100, 60, null, "2026-12-15", "2026-12-01") }, emptyList(), emptyList(), emptyMap(), emptyMap(), igdb = brief,
        )
    }

    @Test fun cardsCarryGenreAndReleaseAttributesAndTheControlsOfferThem() {
        val brief = mapOf(1 to IgdbBrief(listOf("Platform", "Puzzle"), "2011-04-18"), 2 to IgdbBrief(listOf("Role-playing (RPG)", "Hack and slash/Beat 'em up", "Indie"), "2020-09-17"))
        val html = Html.render(data(brief), "c")
        val card = { n: String -> html.substringAfter("data-n=\"$n\"").substringBefore(">") }
        assertTrue(card("portal 2").contains("data-g=\"platform puzzle\"") && card("portal 2").contains("data-r=\"2011-04-18\""))
        assertTrue(card("hades").contains("data-g=\"role-playing-rpg hack-and-slash-beat-em-up indie\"") && card("hades").contains("data-r=\"2020-09-17\""))
        assertFalse("a game without details has neither", card("no data").contains("data-g=") || card("no data").contains("data-r="))
        assertTrue(html.contains("<label class=\"fl\"><span>Genre</span><select id=\"gg\"><option value=\"\">All</option>"))
        for (opt in listOf("hack-and-slash-beat-em-up\">Hack and slash/Beat &#39;em up</option>", "platform\">Platform</option>", "role-playing-rpg\">Role-playing (RPG)</option>")) assertTrue(opt, html.contains("<option value=\"$opt"))
        assertEquals("a genre is listed once however many games have it", 1, Regex("<option value=\"platform\"").findAll(html).count())
        assertTrue("sorted by name", html.indexOf("value=\"hack-and-slash") < html.indexOf("value=\"indie\"") && html.indexOf("value=\"indie\"") < html.indexOf("value=\"platform\""))
        assertTrue(html.contains("<option value=\"release\">Release date</option>"))
        val js = io.github.robhannan.playtracker.core.report.GameFilter.JS
        assertTrue(scriptHas(js, "release:'r'") && scriptHas(js, "c.g.indexOf(' '+gg.value+' ')") && scriptHas(js, "a.push('g='+gg.value)") && scriptHas(js, "o.g||''"))
    }

    @Test fun withoutIgdbDataTheListLooksAsBefore() {
        val html = Html.render(data(emptyMap()), "c")
        for (x in listOf("id=\"gg\"", "Release date", "data-r=")) assertFalse(x, html.contains(x))
        assertFalse(Regex("<article class=\"gc[^>]*data-g=").containsMatchIn(html))
        assertTrue(html.contains("<select id=\"gs\">") && html.contains("Days played"))
        assertFalse("a game with data but no release date: no sort option", Html.render(data(mapOf(1 to IgdbBrief(listOf("Puzzle"), null))), "c").contains("Release date"))
    }

    @Test fun theCardAttributesCostNoMoreThanALookupPerGame() {
        // The list reads genres and dates from two columns (one query, no JSON parsing); the page code only does a map lookup per card.
        val db = File("src/main/java/io/github/robhannan/playtracker/android/Db.kt").readText()
        assertEquals(1, Regex("FROM igdb_game g JOIN igdb_meta m ON m.id = g.igdb_id").findAll(db).count())
        val q = File("src/main/java/io/github/robhannan/playtracker/android/ReportQueries.kt").readText()
        assertTrue(q.contains("Db.igdbBriefs(db)") && Regex("igdbBriefs").findAll(q).count() == 1)
        assertFalse(File("src/main/java/io/github/robhannan/playtracker/core/report/Html.kt").readText().contains("IgdbMeta.parse"))
    }

    // ---- pins as observations ----

    private var n = 0
    private fun id() = "id${n++}"
    private val t0 = Instant.parse("2026-12-16T10:00:00Z")
    private val psn = KeyRef("psn", "PPSA1")
    private val steam = KeyRef("steam", "620")

    private class Tables {
        var applied = 0L
        val pin = HashMap<KeyRef, IgdbRef>()
        fun replay(store: ExportRestoreTest.MemStore): Int {
            val rows = store.rows.filter { it.kind == "art" }.mapNotNull { r -> IgdbPins.parse(JSONObject(r.payload))?.let { StoredIgdbPin(r.id, r.observedAt, it) } }
            val top = rows.maxOfOrNull { it.id } ?: return 0
            if (top <= applied) return 0
            val todo = IgdbPins.pending(rows, applied)
            for (p in todo) pin[p.key] = p.ref
            applied = top
            return todo.size
        }
    }

    @Test fun aPinIsAnArtObservationWithItsOwnShapeThatTheArtCodeIgnores() {
        val a = IgdbPins.toObservations(listOf(psn, steam), IgdbRef.Id(72), t0, ::id)
        val b = IgdbPins.toObservations(listOf(psn), IgdbRef.Slug("portal-2"), t0.plusSeconds(10), ::id)
        assertTrue(a.all { it.source == "manual" && it.kind == Kind.ART && it.sourceGameId == null && it.dedupeKey!!.startsWith("art:") })
        assertEquals("a new dedupe key every time", 3, (a + b).map { it.dedupeKey }.toSet().size)
        assertEquals(listOf("2026-12-16T10:00:00Z", "2026-12-16T10:00:01Z"), a.map { it.observedAt })
        assertEquals("igdb", a[0].payload.getString("use")); assertEquals(72L, a[0].payload.getLong("igdb_id")); assertEquals("PPSA1", a[0].payload.getJSONObject("key").getString("source_game_id"))
        assertEquals(IgdbPin(psn, IgdbRef.Id(72)), IgdbPins.parse(a[0].payload)); assertEquals(IgdbPin(psn, IgdbRef.Slug("portal-2")), IgdbPins.parse(b[0].payload))
        assertNull("the art code does not read a pin", ArtDecisions.parse(a[0].payload))
        assertNull("and the pin code does not read an art choice", IgdbPins.parse(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn), false, 5), t0, ::id)[0].payload))
        assertNull(IgdbPins.parse(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn), true), t0, ::id)[0].payload))
        for (bad in listOf("""{"use":"igdb"}""", """{"use":"igdb","key":{"source":"a","source_game_id":"b"}}""", """{"use":"igdb","key":{"source":"a","source_game_id":"b"},"igdb_id":0}""",
            """{"use":"igdb","key":{"source":"a","source_game_id":"b"},"igdb_id":"7"}""", """{"use":"igdb","key":{"source":"a","source_game_id":"b"},"igdb_slug":"Bad Slug"}""", """{"use":"igdb","key":{"source":"","source_game_id":"b"},"igdb_id":1}"""))
            assertNull(bad, IgdbPins.parse(JSONObject(bad)))
    }

    @Test fun theLatestPinPerKeyWinsAndOnlyNewerOnesArePending() {
        fun s(id: Long, at: Int, k: KeyRef, ref: IgdbRef) = StoredIgdbPin(id, t0.plusSeconds(at.toLong()).toString(), IgdbPin(k, ref))
        val all = listOf(s(1, 0, psn, IgdbRef.Id(7)), s(2, 1, psn, IgdbRef.Id(8)), s(3, 2, steam, IgdbRef.Slug("portal-2")))
        assertEquals(listOf(IgdbPin(psn, IgdbRef.Id(8)), IgdbPin(steam, IgdbRef.Slug("portal-2"))), IgdbPins.pending(all, 0))
        assertEquals(listOf(IgdbPin(steam, IgdbRef.Slug("portal-2"))), IgdbPins.pending(all, 2)); assertTrue(IgdbPins.pending(all, 3).isEmpty())
        assertTrue("an older pin restored later does not override", IgdbPins.pending(all + s(4, -5, psn, IgdbRef.Id(1)), 3).isEmpty())
    }

    private val token = "ab12cd34"
    private fun req(method: String, path: String, body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString { append("$method $path HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\n"); if (b != null) append("Content-Length: ${b.size}\r\n"); append("\r\n") }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    @Test fun pinsSurviveExportRestoreAndReplayNextToArtChoices() {
        val src = ExportRestoreTest.MemStore()
        src.insert(IgdbPins.toObservations(listOf(psn, steam), IgdbRef.Id(72), t0, ::id))
        src.insert(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(KeyRef("xbox", "T1")), true), t0.plusSeconds(30), ::id))     // an art choice in between
        src.insert(IgdbPins.toObservations(listOf(steam), IgdbRef.Slug("portal-2"), t0.plusSeconds(60), ::id))                         // re-pin: latest wins
        val live = Tables().also { it.replay(src) }
        assertEquals(mapOf(psn to IgdbRef.Id(72), steam to IgdbRef.Slug("portal-2")), live.pin)

        val lines = ArrayList<String>()
        var since = 0L
        while (true) {
            val r = ReceiverLogic.handle(ByteArrayInputStream(req("GET", "/v1/export?since=$since&limit=2")), { token }, { IngestResult(0, 0) }, null, { s, l -> Export.page(src, s, l) })
            lines += String(r.serialize()).substringAfter("\r\n\r\n").lines().filter { it.isNotEmpty() }
            since = r.headers.first { it.first == "X-Last-Id" }.second.toLong()
            if (r.headers.first { it.first == "X-More" }.second != "1") break
        }
        assertEquals(4, lines.size)
        val dst = ExportRestoreTest.MemStore()
        assertEquals(200, ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/restore", "[" + lines.joinToString(",") + "]")), { token }, dst::insert).status)
        val restored = Tables()
        assertEquals(2, restored.replay(dst))
        assertEquals(live.pin, restored.pin)
        assertEquals("idempotent", 0, restored.replay(dst))
        ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/restore", "[" + lines.joinToString(",") + "]")), { token }, dst::insert)
        assertEquals(4, dst.rows.size); assertEquals(0, restored.replay(dst))
    }

    @Test fun deriveIgnoresIgdbPins() {
        val base = listOf(
            Observation("steam", Kind.TOTAL, "2026-12-01T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"minutes":120,"last_played":"2026-11-20T20:00:00Z","first_played":null}"""), "b"),
            Observation("steam", Kind.DAILY, "2026-12-02T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"date":"2026-12-02","minutes":30}"""), "c"),
        )
        val pins = IgdbPins.toObservations(listOf(steam, KeyRef("nope", "x")), IgdbRef.Id(72), t0, ::id)
        assertEquals(Derive.run(base), Derive.run(base + pins)); assertEquals(Derive.run(base), Derive.run(pins + base))
    }

    // ---- storage and wiring (source checks: the Android classes cannot run here) ----

    private fun src(path: String) = File("src/main/java/io/github/robhannan/playtracker/$path").readText()

    @Test fun theSchemaIsVersion12WithTheTwoTablesAndReplayCoversPins() {
        val db = src("android/Db.kt")
        assertTrue(db.contains("ALTER TABLE igdb_meta ADD COLUMN cover_id TEXT"))
        assertTrue(db.contains("DELETE FROM igdb_game WHERE source = 'android' AND how IS NOT 'user'"))
        assertTrue(db.contains("const val VERSION = 19") && db.contains("12 to { db -> MIGRATION_V12_SQL.forEach(db::execSQL) }"))
        for (col in listOf("CREATE TABLE IF NOT EXISTS igdb_game", "igdb_id INTEGER, name TEXT, how TEXT", "CREATE TABLE IF NOT EXISTS igdb_meta", "id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL", "genres TEXT, released TEXT"))
            assertTrue(col, db.contains(col))
        assertTrue("replay also applies pins, with its own marker", db.contains("IgdbPins.parse(o)") && db.contains("IGDB_APPLIED") && db.contains("pinIgdb(listOf(p.key), p.ref)"))
        assertTrue("a pin goes through the art route and is stored as observations", db.contains("IgdbPins.toObservations(choice.keys, choice.igdb, start)"))
        assertTrue("an automatic match never overwrites the user's", db.contains("if (oldHow == \"user\" && w.how != \"user\") continue"))
        val receiver = src("android/Receiver.kt")
        assertTrue(receiver.contains("Kind.ART }) db.replayArt()"))
    }

    @Test fun theJobRunsIgdbAfterSteamGridDbAndTheKeysStayInTheSecretStore() {
        val job = src("android/CollectJob.kt")
        assertTrue(job.indexOf("SgdbPhase.run(") in 1 until job.indexOf("IgdbPhase.run("))
        assertTrue("details still due book the 10-minute catch-up run", job.contains("""onSuccess { due -> if (due > 0) catchUp(c, due, jobId, "igdb details:"""))
        val phase = src("android/IgdbPhase.kt")
        assertTrue(phase.contains("secrets.get(\"igdb.clientid\")") && phase.contains("secrets.get(\"igdb.secret\")"))
        assertTrue("without keys: no database read, no request, no run row", phase.indexOf("if (id.isEmpty() || secret.isEmpty()) return") < phase.indexOf("Db.get(c)"))
        assertTrue(phase.contains("STATE = \"igdb\"") && phase.contains("block_until") && phase.contains("IgdbLimits.bytesFor(rxSoFar)"))
        val logged = Regex("Journal\\.log\\(([^\\n]*)").findAll(phase).map { it.groupValues[1] }.joinToString("\n")
        assertFalse("nothing secret reaches the journal", Regex("secret|token|\\bid\\b|creds").containsMatchIn(logged.replace("igdb:", "")))
        val core = src("core/igdb/IgdbRun.kt")
        assertTrue(core.contains("const val TOKEN = \"igdb.token\"") && core.contains("const val TOKEN_EXPIRES = \"igdb.token.expires\""))
        assertEquals("the token is stored only through the secret store, with its end time", 2, Regex("secrets\\.put\\(").findAll(core).count())
    }
}
