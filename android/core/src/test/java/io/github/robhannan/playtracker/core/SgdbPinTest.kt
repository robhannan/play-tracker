package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.SgdbGameIn
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.art.SgdbMatchRow
import io.github.robhannan.playtracker.core.art.SgdbPlanner
import io.github.robhannan.playtracker.core.art.SgdbRoleRow
import io.github.robhannan.playtracker.core.art.SgdbRun
import io.github.robhannan.playtracker.core.art.SgdbTask
import io.github.robhannan.playtracker.core.art.SgdbWrite
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.SgdbAttention
import io.github.robhannan.playtracker.core.report.SgdbMatchInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import io.github.robhannan.playtracker.core.art.ImageChoices
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.SgdbInfo
import org.junit.Test
import java.time.Instant

/** The manual SteamGridDB match: id/URL parsing, `POST /v1/art` bodies, planner order, the pinned 404, the attention badge and the game page form. */
class SgdbPinTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private val key = KeyRef("nintendo", "0400486024DEC000")

    // ---- id and URL ----

    @Test fun anIdOrASteamGridDbGameAddressIsParsed() {
        assertEquals(5532594L, SgdbId.parse("5532594")); assertEquals(5532594L, SgdbId.parse("  5532594 "))
        assertEquals(5532594L, SgdbId.parse("https://www.steamgriddb.com/game/5532594"))
        assertEquals(5532594L, SgdbId.parse("http://steamgriddb.com/game/5532594/"))
        assertEquals(5532594L, SgdbId.parse("www.steamgriddb.com/game/5532594/grids?x=1#y"))
        assertEquals(9_999_999_999L, SgdbId.parse("9999999999"))
        for (bad in listOf("", "0", "000", "-5", "5.5", "12345678901", "abc", "https://example.com/game/5", "https://www.steamgriddb.com/search/grids?term=5", "https://www.steamgriddb.com/game/", "https://evilsteamgriddb.com/game/5", "https://www.steamgriddb.com/game/5x"))
            assertNull(bad, SgdbId.parse(bad))
    }

    @Test fun thePageScriptUsesTheSameRules() {
        assertTrue(Html.JS.contains(SgdbId.JS))
        assertTrue(SgdbId.JS.contains("""/^\d{1,10}$/""") && SgdbId.JS.contains("""steamgriddb\.com\/game\/(\d{1,10})"""))
        assertTrue(scriptHas(Html.JS, "a==='sgpin'") && scriptHas(Html.JS, "sgdbId:n"))
    }

    @Test fun linksAreBuiltForTheGameAndTheSearch() {
        assertEquals("https://www.steamgriddb.com/game/5532594", SgdbId.gameUrl(5532594))
        assertEquals("https://www.steamgriddb.com/search/grids?term=Zelda%3A%20Ocarina%20%26%20Time", SgdbId.searchUrl("Zelda: Ocarina & Time"))
    }

    // ---- POST /v1/art ----

    private val keys = """"keys":[{"source":"nintendo","source_game_id":"0400486024DEC000"}]"""

    @Test fun parseArtTakesAnOptionalValidatedSgdbId() {
        assertNull(Resolve.parseArt("""{"use":"sgdb",$keys}""").sgdbId)
        assertEquals(5532594L, Resolve.parseArt("""{"use":"sgdb","sgdbId":5532594,$keys}""").sgdbId)
        assertEquals(5532594L, Resolve.parseArt("""{"use":"sgdb","sgdbId":"https://www.steamgriddb.com/game/5532594",$keys}""").sgdbId)
        val c = Resolve.parseArt("""{"use":"sgdb","sgdbId":7,$keys}""")
        assertFalse(c.usePlatform); assertEquals(listOf(key), c.keys)
        for (bad in listOf("0", "-1", "1.5", "12345678901", "true", "null", "\"abc\"", "\"\"", "[1]", "{}", "99999999999999999999"))
            try { Resolve.parseArt("""{"use":"sgdb","sgdbId":$bad,$keys}"""); fail("accepted $bad") } catch (e: InvalidObservation) { }
        try { Resolve.parseArt("""{"use":"platform","sgdbId":5,$keys}"""); fail("platform with an id") } catch (e: InvalidObservation) { }
    }

    // ---- planner ----

    private fun game(id: String, last: String?, m: SgdbMatchRow?, roles: Map<ArtRole, SgdbRoleRow> = emptyMap()) = SgdbGameIn(KeyRef("psn", id), id, null, last, m, roles)
    private fun desc(p: List<SgdbTask>) = p.map { t -> (if (t is SgdbTask.Fetch) t.role.wire else "resolve") + ":" + t.game.key.sourceGameId }

    @Test fun pinnedAndUnfetchedGamesComeFirstAndAUserRowIsNeverMatchedAgain() {
        val pin = SgdbMatchRow(ArtStatus.OK, 5532594, null, 0, "2026-12-16T11:59:00Z", "user")
        val games = listOf(
            game("new", "2026-12-15", null),
            game("auto", "2026-12-15", SgdbMatchRow(ArtStatus.OK, 9, "A", how = "exact")),
            game("pin", "2020-01-01", pin),                                         // played long ago: still gets all three roles, and first
            game("badpin", "2026-12-15", SgdbMatchRow(ArtStatus.FAILED, 5, null, 1, null, "user")),
            game("cleared", "2026-12-15", SgdbMatchRow(ArtStatus.CLEARED, 5, null, how = "user")),
            game("ambiguous", "2026-12-15", SgdbMatchRow(ArtStatus.NONE, null, null, 0, "2026-12-01T00:00:00Z", "ambiguous")),
        )
        val p = desc(SgdbPlanner.plan(games, now))
        assertEquals(listOf("poster:pin", "logo:pin", "backdrop:pin"), p.take(3))
        assertEquals("then matched games' images before any matching", listOf("poster:auto", "logo:auto", "backdrop:auto"), p.drop(3).take(3))
        assertTrue(p.drop(6).first() == "resolve:new" || p.drop(6).contains("resolve:ambiguous"))
        assertFalse("a user row is never resolved", p.contains("resolve:pin"))
        assertTrue("a failed pin is left alone until the user changes it", p.none { it.endsWith(":badpin") })
        assertTrue(p.none { it.endsWith(":cleared") })
    }

    @Test fun aPinnedRowThatIsNotDueYetIsStillFetchedAndOneWithImagesIsNot() {
        val pin = SgdbMatchRow(ArtStatus.OK, 5, null, 0, null, "user")
        val done = mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK), ArtRole.LOGO to SgdbRoleRow(ArtStatus.OK), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.OK), ArtRole.ICON to SgdbRoleRow(ArtStatus.OK), ArtRole.LANDSCAPE to SgdbRoleRow(ArtStatus.OK))
        assertTrue(SgdbPlanner.plan(listOf(game("p", null, pin, done)), now).isEmpty())
        assertEquals(listOf("poster:p", "logo:p", "backdrop:p", "icon:p", "landscape:p"), desc(SgdbPlanner.plan(listOf(game("p", null, pin)), now)))
    }

    // ---- the run: a 404 for a pinned id ----

    private class Fake(val replies: (String) -> HttpResult) : Http {
        val urls = ArrayList<String>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); return replies(req.url) }
    }

    @Test fun aPinnedIdThatSteamGridDbDoesNotKnowIsMarkedFailedOnceAndNotAskedAgain() {
        val g = game("pin", "2026-12-15", SgdbMatchRow(ArtStatus.OK, 5532594, null, 0, null, "user"))
        val http = Fake { HttpResult.Failure(404, """{"success":false,"errors":["Game not found"]}""") }
        val out = SgdbRun.run(http, "K", SgdbPlanner.plan(listOf(g), now), now)
        assertEquals("one request, the other roles are skipped", 1, http.urls.size)
        val w = out.writes.single() as SgdbWrite.Match
        assertEquals(ArtStatus.FAILED, w.status); assertEquals("user", w.how); assertEquals(5532594L, w.sgdbId)
        // As stored, the next plan has nothing for it.
        assertTrue(SgdbPlanner.plan(listOf(g.copy(match = SgdbMatchRow(w.status, w.sgdbId, w.name, w.tries, w.nextTry, w.how))), now).isEmpty())
    }

    // ---- attention badge ----

    private fun mi(status: ArtStatus, how: String?, id: Long? = null, source: String = "nintendo") = SgdbMatchInfo(source, "1", status, id, null, how)

    @Test fun onlyAnAmbiguousMatchOrAFailedPinNeedsAttention() {
        fun att(vararg m: SgdbMatchInfo) = ArtPick.choose(emptyList(), m.toList()).attention
        assertEquals(SgdbAttention.AMBIGUOUS, att(mi(ArtStatus.NONE, "ambiguous")))
        assertEquals(SgdbAttention.FAILED_PIN, att(mi(ArtStatus.FAILED, "user", 5)))
        assertNull("no match at all", att(mi(ArtStatus.NONE, "none")))
        assertNull("use platform art", att(mi(ArtStatus.CLEARED, "user", 5)))
        assertNull("a transient failure", att(mi(ArtStatus.FAILED, "failed")))
        assertNull("pinned and fetched", att(mi(ArtStatus.OK, "user", 5)))
        assertNull("another key is matched", att(mi(ArtStatus.NONE, "ambiguous"), mi(ArtStatus.OK, "exact", 9, "psn")))
        assertNull(GameArt().attention)
        assertEquals("a user's pin wins over an automatic match on another key", 5L,
            ArtPick.choose(emptyList(), listOf(mi(ArtStatus.OK, "exact", 9, "steam"), mi(ArtStatus.OK, "user", 5, "psn"))).sgdb!!.id)
    }

    private fun data(art: Map<Int, GameArt>) = ReportData(
        Instant.parse("2026-12-15T21:10:00Z"), listOf(ReportGame(1, "Zelda", listOf(ReportKey("steam", "1", "exact")))), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(),
        listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), emptyList(), emptyList(), art,
    )

    private fun detail(art: GameArt?) = GameDetail(
        Instant.parse("2026-12-16T12:00:00Z"), ReportGame(1, "Zelda: Ocarina of Time", listOf(ReportKey("steam", "1", "exact"))),
        listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(), 0, emptyList(), art,
    )

    @Test fun theBadgeShowsOnTheCardsTheWeekRowsAndTheGameHeader() {
        val amb = GameArt(attention = SgdbAttention.AMBIGUOUS, match = mi(ArtStatus.NONE, "ambiguous"))
        val label = "SteamGridDB has more than one match: pick one on the game page"
        val r = Html.render(data(mapOf(1 to amb)), "c")
        assertTrue(r.contains("title=\"$label\" aria-label=\"$label\"><svg viewBox="))
        assertTrue("card and week row", Regex("class=\"warn\"").findAll(r).count() >= 2)
        assertTrue(GamePage.render(detail(amb), "c").contains("aria-label=\"$label\""))
        val failed = GameArt(attention = SgdbAttention.FAILED_PIN, match = mi(ArtStatus.FAILED, "user", 5))
        assertTrue(GamePage.render(detail(failed), "c").contains("title=\"SteamGridDB doesn't know that ID\"".replace("'", "&#39;")) || GamePage.render(detail(failed), "c").contains("SteamGridDB doesn't know that ID"))
        // Over a poster too, and nowhere when nothing needs attention.
        val withPoster = Html.render(data(mapOf(1 to amb.copy(poster = io.github.robhannan.playtracker.core.report.ArtRef("https://cdn2.steamgriddb.com/thumb/a.jpg", 600, 900)))), "c")
        assertTrue(withPoster.contains("</b><i class=\"warn\""))
        assertFalse(Html.render(data(mapOf(1 to GameArt())), "c").contains("class=\"warn\""))
        assertFalse(GamePage.render(detail(null), "c").contains("class=\"warn\""))
    }

    // ---- the game page form ----

    @Test fun theGamePageShowsTheMatchTheSearchLinkAndTheForm() {
        val amb = GamePage.render(detail(GameArt(attention = SgdbAttention.AMBIGUOUS, match = mi(ArtStatus.NONE, "ambiguous"))), "c")
        assertTrue(amb.contains("id=\"art\"") && amb.contains("ambiguous"))
        assertTrue(amb.contains("<a href=\"https://www.steamgriddb.com/search/grids?term=Zelda%3A%20Ocarina%20of%20Time\" target=\"_blank\" rel=\"noopener noreferrer\""))
        assertTrue(amb.contains("<label for=\"sgid\">SteamGridDB game</label><input id=\"sgid\" type=\"text\""))
        assertTrue(amb.contains("data-act=\"sgpin\" data-keys=\"[&quot;steam|1&quot;]\">Use this</button>"))
        val pinned = GamePage.render(detail(GameArt(sgdb = io.github.robhannan.playtracker.core.report.SgdbInfo(5532594, null, false), match = mi(ArtStatus.OK, "user", 5532594))), "c")
        assertTrue(pinned.contains("<a href=\"https://www.steamgriddb.com/game/5532594\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">5532594</a>") && pinned.contains("set by you"))
        for ((how, text) in listOf("exact" to "matched by name", "near" to "close name", "steam" to "Steam id")) {
            assertTrue(how, GamePage.render(detail(GameArt(sgdb = io.github.robhannan.playtracker.core.report.SgdbInfo(9, "N", false), match = mi(ArtStatus.OK, how, 9))), "c").contains(text))
        }
        assertTrue(GamePage.render(detail(GameArt(attention = SgdbAttention.FAILED_PIN, match = mi(ArtStatus.FAILED, "user", 5))), "c").contains("SteamGridDB has no game with this id"))
        assertTrue("with nothing known the form is still there", GamePage.render(detail(null), "c").contains("data-act=\"sgpin\""))
        assertFalse(amb.contains("<script src") || amb.replace(Favicon.LINK, "").contains("<link "))
    }

    @Test fun thumbnailIsIndependentOfOtherArtworkAndBoundToTheMatch() {
        val url = "https://cdn2.steamgriddb.com/thumb/abc.jpg"
        fun choice(image: String) = Resolve.parseArt("""{"use":"thumbnail","sgdbId":42,"image":"$image","keys":[{"source":"steam","source_game_id":"1"}]}""")
        val picks = ImageChoices()
        fun select(image: String) {
            val c = choice(image)
            picks.add(c.imageChoice!!.observations(c.keys, now).single().payload)
        }
        val art = GameArt(sgdb = SgdbInfo(42, null, false), match = mi(ArtStatus.OK, "user", 42, "steam"),
            landscape = ArtRef("automatic", 920, 430), backdrop = ArtRef("hero", 1920, 620))
        select(url)
        val selected = picks.applyTo(art)
        assertEquals(art.copy(thumbnail = url, customRoles = setOf(ArtRole.LANDSCAPE)), selected)
        assertEquals(listOf(url, "automatic", "hero"), selected.wideImages)
        val page = GamePage.render(detail(selected), "c")
        assertTrue(page.contains("Choose thumbnail") && page.contains("Use automatic") && page.contains(url))
        assertEquals("auto", picks.applyTo(art.copy(sgdb = SgdbInfo(43, null, false))).thumbnail)
        assertEquals("auto", picks.applyTo(art.copy(sgdb = SgdbInfo(42, null, true))).thumbnail)
        select("backdrop")
        assertEquals(listOf("hero", "automatic"), picks.applyTo(art).wideImages)
        select("auto")
        assertEquals(art, picks.applyTo(art))
        for (bad in listOf("https://other.example/thumb/a.jpg", "$url?token=bad", "javascript:alert(1)", "")) {
            org.junit.Assert.assertThrows(InvalidObservation::class.java) { choice(bad) }
        }
    }

    @Test fun pickerUsesOneRequestAndOnlyShowsDistinctSafeLandscapeGrids() {
        val g = game("pin", null, SgdbMatchRow(ArtStatus.OK, 42, null))
        val url = "https://cdn2.steamgriddb.com/thumb/a.jpg"
        val grid = """{"url":"$url","width":920,"height":430}"""
        val http = Fake { HttpResult.Ok(200, """{"success":true,"data":[$grid,$grid,${grid.replace("920","600")},${grid.replace("a.jpg","b.jpg").replace("{","{\"nsfw\":true,")}]}""", emptyMap()) }
        var images = emptyList<String>()
        SgdbRun.run(http, "K", listOf(SgdbTask.Fetch(g, ArtRole.LANDSCAPE)), now) { images = it.map { choice -> choice.ref!!.src } }
        assertEquals(listOf(url), images)
        assertEquals(1, http.urls.size)
    }
}
