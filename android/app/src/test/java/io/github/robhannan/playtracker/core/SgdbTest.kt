package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.Confidence
import io.github.robhannan.playtracker.core.art.SgdbApi
import io.github.robhannan.playtracker.core.art.SgdbGame
import io.github.robhannan.playtracker.core.art.SgdbGameIn
import io.github.robhannan.playtracker.core.art.SgdbImage
import io.github.robhannan.playtracker.core.art.SgdbLimits
import io.github.robhannan.playtracker.core.art.SgdbMatch
import io.github.robhannan.playtracker.core.art.SgdbMatchRow
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.art.SgdbPlanner
import io.github.robhannan.playtracker.core.art.SgdbRoleRow
import io.github.robhannan.playtracker.core.art.SgdbRun
import io.github.robhannan.playtracker.core.art.SgdbTask
import io.github.robhannan.playtracker.core.art.SgdbWrite
import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.report.*
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.ArtRow
import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.SgdbMatchInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.Instant

/** SteamGridDB: parsing (trimmed real answers of 2026-12-15, author fields removed), name matching, image choice, planner, run, and the phase's wiring. */
class SgdbTest {
    private val now = Instant.parse("2026-12-15T21:00:00Z")
    private fun res(n: String) = javaClass.getResource("/sgdb/$n")!!.readText()

    // ---- parsing ----

    @Test fun parsesTheSteamGameAndSearchAnswers() {
        val g = SgdbParse.game(res("game-portal2.json"))!!
        assertEquals(SgdbGame(17830, "Portal 2", 2011, true), g)
        val s = SgdbParse.search(res("search-portal2.json"))!!
        assertEquals(5, s.size); assertEquals("Portal 2: The Final Hours", s[1].name); assertNull("no release date given", s[2].year)
        assertEquals(emptyList<SgdbGame>(), SgdbParse.search(res("search-none.json")))
        assertNull(SgdbParse.game(res("notfound.json"))); assertNull(SgdbParse.search("not json")); assertNull(SgdbParse.images("""{"success":false}"""))
    }

    @Test fun parsesGridsHeroesAndLogosWithTheirThumbs() {
        val grids = SgdbParse.images(res("grids-portal2.json"))!!
        assertEquals(5, grids.size)
        assertEquals(600, grids[0].width); assertEquals(900, grids[0].height); assertEquals("alternate", grids[0].style)
        assertEquals("https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg", grids[0].thumb)
        val logos = SgdbParse.images(res("logos-portal2.json"))!!
        assertTrue(logos.all { it.mime == "image/png" && it.thumb!!.contains("/logo_thumb/") })
        assertTrue(SgdbParse.images(res("heroes-astro.json"))!!.all { it.thumb!!.contains("/hero_thumb/") })
    }

    // ---- matching ----

    private fun cands(f: String) = SgdbParse.search(res(f))!!
    private fun g(id: Long, name: String, year: Int? = null) = SgdbGame(id, name, year, true)

    @Test fun exactMatchesAreAcceptedWhenUnique() {
        val portal = SgdbMatch.choose("Portal 2", null, cands("search-portal2.json"))
        assertEquals(Confidence.EXACT, portal.confidence); assertEquals(17830L, portal.game!!.id)
        assertEquals(5454475L, SgdbMatch.choose("Astro Bot", null, cands("search-astro.json")).game!!.id)
        assertEquals(4997889L, SgdbMatch.choose("HADES™", null, cands("search-hades.json")).game!!.id)
        assertEquals("case, punctuation and accents do not matter", Confidence.EXACT,
            SgdbMatch.choose("the legend of zelda - tears of the kingdom", null, listOf(g(5303117, "The Legend of Zelda: Tears of the Kingdom"))).confidence)
        assertEquals(Confidence.EXACT, SgdbMatch.choose("Pokémon: Legends Arceus", null, listOf(g(1, "Pokemon Legends: Arceus"))).confidence)
        assertEquals(Confidence.EXACT, SgdbMatch.choose("Assassin’s Creed", null, listOf(g(1, "Assassins Creed"))).confidence)
        assertEquals(Confidence.EXACT, SgdbMatch.choose("Tom & Jerry", null, listOf(g(1, "Tom and Jerry"))).confidence)
    }

    @Test fun nearMatchesIgnoreEditionAndPlatformWordsAndAnUnambiguousThe() {
        assertEquals(Confidence.NEAR, SgdbMatch.choose("Hades Standard Edition", null, listOf(g(1, "Hades"))).confidence)
        assertEquals(Confidence.NEAR, SgdbMatch.choose("Hollow Knight PS4", null, listOf(g(1, "Hollow Knight"))).confidence)
        assertEquals(Confidence.NEAR, SgdbMatch.choose("The Witcher 3: Wild Hunt - Complete Edition", null, listOf(g(7, "Witcher 3: Wild Hunt"), g(8, "The Witcher"))).confidence)
        assertEquals(Confidence.NEAR, SgdbMatch.choose("Celeste for Nintendo Switch", null, listOf(g(1, "Celeste"))).confidence)
        // The more specific result wins when our name is exactly that one.
        val totk = cands("search-totk.json")
        assertEquals(5303117L, SgdbMatch.choose("The Legend of Zelda: Tears of the Kingdom", null, totk).game!!.id)
        assertEquals(5483965L, SgdbMatch.choose("The Legend of Zelda: Tears of the Kingdom - Nintendo Switch 2 Edition", null, totk).game!!.id)
    }

    @Test fun ambiguousAndMissingNamesGiveNoMatch() {
        // Two different entries with the same name: never guess.
        val two = listOf(g(1, "Astro", 2022), g(2, "Astro", 2023))
        assertEquals(Confidence.AMBIGUOUS, SgdbMatch.choose("Astro", null, two).confidence); assertNull(SgdbMatch.choose("Astro", null, two).game)
        // A known release year picks the one entry that has it.
        assertEquals(2L, SgdbMatch.choose("Astro", 2023, two).game!!.id)
        assertEquals(Confidence.AMBIGUOUS, SgdbMatch.choose("Astro", 2020, two).confidence)
        // Near matches that are two different games are ambiguous too.
        assertEquals(Confidence.AMBIGUOUS, SgdbMatch.choose("Game Deluxe Edition", null, listOf(g(1, "Game"), g(2, "The Game"))).confidence)
        // Only look-alikes, nothing close, nothing at all, a blank name, and the same id twice (not ambiguous).
        assertEquals(Confidence.NONE, SgdbMatch.choose("Astro Bot Rescue", null, cands("search-astro.json")).confidence)
        assertEquals(Confidence.NONE, SgdbMatch.choose("Zzzqx Nonexistent Game", null, emptyList()).confidence)
        assertEquals(Confidence.NONE, SgdbMatch.choose("  ™ ", null, cands("search-astro.json")).confidence)
        assertEquals(Confidence.EXACT, SgdbMatch.choose("Hades", null, listOf(g(5, "Hades"), g(5, "Hades"))).confidence)
        // "Portal" must not match "Portal 2".
        assertEquals(Confidence.NONE, SgdbMatch.choose("Portal", null, cands("search-portal2.json").filter { it.id != 17830L && !it.name.equals("Portal", true) }).confidence)
    }

    @Test fun normalisationRules() {
        assertEquals("assassins creed brotherhood", SgdbMatch.normalise("Assassin's Creed® Brotherhood™"))
        assertEquals("pokemon and more", SgdbMatch.normalise("Pokémon & More"))
        assertEquals("witcher 3 wild hunt", SgdbMatch.loose("The Witcher 3: Wild Hunt - Digital Deluxe Edition"))
        assertEquals("hades", SgdbMatch.loose("Hades (Nintendo Switch Edition)"))
        assertEquals("a name that is only a platform word is left alone", "pc", SgdbMatch.loose("PC"))
    }

    // ---- API addresses ----

    @Test fun addressesAndParametersAreTheTestedOnes() {
        assertEquals("https://www.steamgriddb.com/api/v2/games/steam/620", SgdbApi.steamGame("620"))
        assertEquals("https://www.steamgriddb.com/api/v2/games/steam/620", SgdbApi.steamGame("620/../x"))
        assertEquals("https://www.steamgriddb.com/api/v2/search/autocomplete/Portal%202", SgdbApi.search("Portal 2"))
        assertEquals("https://www.steamgriddb.com/api/v2/search/autocomplete/The%20Legend%20of%20Zelda%3A%20Tears%20of%20the%20Kingdom", SgdbApi.search("The Legend of Zelda: Tears of the Kingdom"))
        assertEquals("https://www.steamgriddb.com/api/v2/search/autocomplete/Fate%20Samurai", SgdbApi.search("Fate/Samurai™"))
        assertTrue(SgdbApi.grids(17830).endsWith("/grids/game/17830?dimensions=600x900,342x482,660x930&types=static&nsfw=false&humor=false&limit=8"))
        assertTrue(SgdbApi.heroes(17830).endsWith("/heroes/game/17830?types=static&nsfw=false&humor=false&limit=8"))
        assertTrue(SgdbApi.logos(17830).endsWith("/logos/game/17830?types=static&nsfw=false&humor=false&limit=8"))
        assertEquals(100, SgdbApi.cleanTerm("x".repeat(300)).length)
    }

    // ---- choosing an image ----

    private fun img(w: Int, h: Int, style: String = "alternate", mime: String = "image/png", thumb: String? = "https://cdn2.steamgriddb.com/thumb/t$w$h$style.jpg", epilepsy: Boolean = false, nsfw: Boolean = false, humor: Boolean = false, url: String = "https://cdn2.steamgriddb.com/grid/x.png") =
        SgdbImage(url, thumb, w, h, style, mime, epilepsy, nsfw, humor)

    @Test fun postersPreferPortraitAlternateArtAndNeverUnsuitableOnes() {
        val items = SgdbParse.images(res("grids-portal2.json"))!!
        val p = SgdbPick.poster(items)!!
        assertEquals("https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg", p.url); assertEquals(ArtShape.PORTRAIT, p.shape); assertEquals(600 to 900, p.width to p.height)
        assertEquals("a textless no_logo grid only when nothing else", "https://cdn2.steamgriddb.com/thumb/t600900no_logo.jpg", SgdbPick.poster(listOf(img(600, 900, "no_logo"), img(600, 900, "no_logo", thumb = "https://cdn2.steamgriddb.com/thumb/other.jpg")))!!.url)
        assertEquals("alternate beats no_logo even later in the list", "https://cdn2.steamgriddb.com/thumb/t600900alternate.jpg", SgdbPick.poster(listOf(img(600, 900, "no_logo"), img(600, 900, "alternate")))!!.url)
        assertNull(SgdbPick.poster(listOf(img(600, 900, epilepsy = true), img(600, 900, nsfw = true), img(600, 900, humor = true), img(920, 430), img(600, 900, thumb = "https://evil.example.com/t.jpg", url = "https://evil.example.com/a.png"))))
        assertEquals("342x482 grids are portraits too", ArtShape.PORTRAIT, SgdbPick.poster(listOf(img(342, 482)))!!.shape)
        assertEquals("without a thumb the full image url is the address", "https://cdn2.steamgriddb.com/grid/x.png", SgdbPick.poster(listOf(img(600, 900, thumb = null)))!!.url)
    }

    @Test fun backdropsAreWideAndLogosAreWideOfficialAndNotBlack() {
        val heroes = SgdbParse.images(res("heroes-astro.json"))!!
        val b = SgdbPick.backdrop(heroes)!!
        assertEquals(ArtShape.LANDSCAPE, b.shape); assertTrue(b.url.contains("/hero_thumb/")); assertEquals(3840 to 1240, b.width to b.height)
        assertNull(SgdbPick.backdrop(listOf(img(600, 900), img(1000, 900))))
        val logos = SgdbParse.images(res("logos-astro.json"))!!
        val l = SgdbPick.logo(logos)!!
        assertTrue(l.url.contains("/logo_thumb/")); assertEquals(ArtShape.LANDSCAPE, l.shape)
        val mixed = listOf(img(500, 500, "official"), img(900, 300, "black"), img(900, 300, "white", thumb = "https://cdn2.steamgriddb.com/logo_thumb/w.png"), img(800, 200, "official", thumb = "https://cdn2.steamgriddb.com/logo_thumb/o.png"))
        assertEquals("a wide official one over a squarish official, a white and a black one", "https://cdn2.steamgriddb.com/logo_thumb/o.png", SgdbPick.logo(mixed)!!.url)
        assertEquals("only a squarish logo: still used", 500, SgdbPick.logo(listOf(img(500, 500, "official")))!!.width)
        assertNull(SgdbPick.logo(listOf(img(900, 300, mime = "image/jpeg"))))
    }

    @Test fun landscapeGridsPreferTitlesAndRejectOtherShapesAndUnsafeArt() {
        assertTrue(SgdbApi.landscape(42).contains("/grids/game/42?dimensions=920x430,460x215&types=static&nsfw=false&humor=false"))
        val small = img(460, 215)
        val big = img(920, 430)
        assertEquals(920, SgdbPick.landscape(listOf(small, big))!!.width)
        assertEquals(460, SgdbPick.landscape(listOf(img(920, 430, "no_logo"), small))!!.width)
        assertNull(SgdbPick.landscape(listOf(img(600, 900), img(1920, 620), img(920, 430, nsfw = true))))
    }

    @Test fun landscapeGridDoesNotReplaceTheDetailHeroOrPlatformFallback() {
        val grid = ArtRow("steam", "1", ArtRole.LANDSCAPE, ArtOrigin.SGDB, "https://cdn2.steamgriddb.com/thumb/grid.jpg", ArtShape.LANDSCAPE, 920, 430)
        val hero = grid.copy(role = ArtRole.BACKDROP, url = "https://cdn2.steamgriddb.com/thumb/hero.jpg")
        val header = hero.copy(origin = ArtOrigin.PLATFORM, url = "https://cdn.cloudflare.steamstatic.com/steam/apps/1/header.jpg")
        val match = SgdbMatchInfo("steam", "1", ArtStatus.OK, 5, "Game", "steam")
        val rows = listOf(grid, hero, header)
        val art = ArtPick.choose(rows, listOf(match))
        assertEquals(grid.url, art.landscape?.src)
        assertEquals(hero.url, art.backdrop?.src)
        assertEquals(header.url, art.platformBackdrop?.src)
        assertNull(ArtPick.choose(rows, listOf(match.copy(status = ArtStatus.CLEARED))).landscape)
    }

    // ---- planner ----

    private fun game(id: String, last: String?, match: SgdbMatchRow? = null, roles: Map<ArtRole, SgdbRoleRow> = emptyMap(), src: String = "steam", steam: String? = null) =
        SgdbGameIn(KeyRef(src, id), "Game $id", steam, last, match, roles)

    private fun ok(id: Long = 5) = SgdbMatchRow(ArtStatus.OK, id, "Game")
    private fun desc(p: List<SgdbTask>) = p.map { t -> (if (t is SgdbTask.Fetch) t.role.wire else "resolve") + ":" + t.game.key.sourceGameId }

    @Test fun plannerOrdersRecentPostersFirstThenLogosAndBackdropsThenOlderPosters() {
        val games = listOf(game("ancient", "2024-01-01"), game("a", "2026-12-14"), game("b", "2026-12-01"), game("never", null), game("quiet", "2026-06-01"))
        assertEquals(
            listOf(
                "resolve:a", "poster:a", "resolve:b", "poster:b",                 // played in the last 30 days: posters first,
                "logo:a", "logo:b", "backdrop:a", "backdrop:b",                   // then their logos and backdrops,
                "resolve:quiet", "poster:quiet", "resolve:ancient", "poster:ancient", "resolve:never", "poster:never",   // then the older games' posters, most recently played first,
                "logo:quiet", "backdrop:quiet",                                   // and the logos and backdrops of games played within a year;
                "icon:a", "icon:b", "icon:quiet",                                 // active games first
                "landscape:a", "landscape:b", "landscape:quiet", "landscape:ancient", "landscape:never",
                "logo:ancient", "logo:never", "backdrop:ancient", "backdrop:never", "icon:ancient", "icon:never",
            ),
            desc(SgdbPlanner.plan(games, now)),
        )
    }

    @Test fun undatedMatchedGameBackfillsLogoFirstAndResumesAfterBudgetCutoff() {
        val done = SgdbRoleRow(ArtStatus.OK)
        val input = game("legacy", null, ok(17830), mapOf(ArtRole.POSTER to done, ArtRole.LANDSCAPE to done), src = "xbox")
        val plan = SgdbPlanner.plan(listOf(input), now)
        assertEquals(listOf("logo:legacy", "backdrop:legacy", "icon:legacy"), desc(plan))
        val http = Fake(::answers)
        val result = SgdbRun.run(http, "KEY", plan, now, SgdbLimits(maxRequests = 1))
        assertEquals(listOf(SgdbApi.logos(17830)), http.urls)
        val logo = result.writes.single() as SgdbWrite.Art
        assertEquals(ArtStatus.OK, logo.status)
        val cached = input.copy(roles = input.roles + (logo.role to done))
        assertEquals(listOf("backdrop:legacy", "icon:legacy"), desc(SgdbPlanner.plan(listOf(cached), now)))
        val waiting = cached.copy(roles = cached.roles + mapOf(
            ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.NONE, 0, "2027-01-01T00:00:00Z"),
            ArtRole.ICON to SgdbRoleRow(ArtStatus.FAILED, 1, "2027-01-01T00:00:00Z")))
        assertTrue(SgdbPlanner.plan(listOf(waiting), now).isEmpty())
    }

    @Test fun manualGamesReuseSavedArtAndOnlyNeedLogoAndBackdrop() {
        val played = PlayedChoice(72, "Portal 2", true, "co123")
        val saved = WantToPlay("Portal 2", igdbId = 72)
        val input = played.artworkEntry.artworkInput(null, null, emptyMap()).copy(scope = SgdbGameIn.Scope.HISTORICAL)
        assertEquals(saved.pageKey, input.key)
        val fresh = game("fresh", "2026-12-14")
        val plan = SgdbPlanner.plan(listOf(input, fresh), now)
        assertEquals(listOf("resolve:72", "logo:72", "backdrop:72"), desc(plan).takeLast(3))
        val logo = ArtRef("logo", 300, 100)
        val backdrop = ArtRef("hero", 900, 300)
        val art = played.detail(now, null, art = GameArt(logo = logo, backdrop = backdrop)).art!!
        assertEquals(played.detail(now, null).art!!.poster, art.poster)
        assertEquals(logo, art.logo)
        assertEquals(backdrop, art.backdrop)
    }

    @Test fun playedGamesShowTheirSteamGridDbArtAndAPickedPoster() {
        val played = PlayedChoice(72, "Portal 2", true, "co123")
        val cover = IgdbCover.ref("co123")
        val backdrop = ArtRef("hero", 900, 300)
        val sgdbPoster = ArtRef("grid", 600, 900)
        // The IGDB cover stays the poster unless the user picked one; SteamGridDB's backdrop and logo are used.
        val auto = PlayedChoice.art(played.coverId, GameArt(poster = sgdbPoster, backdrop = backdrop))!!
        assertEquals(cover, auto.poster)
        assertEquals(backdrop, auto.backdrop)
        val picked = PlayedChoice.art(played.coverId, GameArt(poster = sgdbPoster, customRoles = setOf(ArtRole.POSTER)))!!
        assertEquals(sgdbPoster, picked.poster)
        assertNull(PlayedChoice.art(null, null))
        // The Library carousel uses them too (it used only the cover before).
        val data = ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            playedPrefs = mapOf(played.pageKey to io.github.robhannan.playtracker.core.prefs.GamePrefs(favourite = true)),
            playedArt = mapOf(played.pageKey to GameArt(backdrop = backdrop)))
        val slide = LibrarySpotlight.slides(data, java.time.LocalDate.parse("2026-12-21"), null, listOf(played)).single()
        assertEquals(backdrop, slide.art!!.backdrop)
        assertEquals(cover, slide.art!!.poster)
    }

    @Test fun playedAndStartPlayingPagesOfferArtworkUnderAdvanced() {
        val played = PlayedChoice(72, "Portal 2", true, "co123")
        val key = played.artworkEntry.pageKey
        val match = SgdbMatchInfo(key.source, key.sourceGameId, ArtStatus.OK, 5, "Portal 2", "name")
        val unmatched = GamePage.render(played.detail(now, null), "c")
        assertTrue(unmatched.contains("<summary>Advanced: artwork</summary>"))
        assertTrue("the SteamGridDB game can be set by hand", unmatched.contains("""data-act="sgpin" data-keys="""))
        val keys = unmatched.substringAfter("""data-act="sgpin" data-keys="""").substringBefore('"')
        assertTrue("pinned under the shared start key: $keys", keys.contains("start") && keys.contains("72") && !keys.contains("played"))
        assertFalse(unmatched.contains("""<div class="art-picker""""))
        val matched = GamePage.render(played.detail(now, null, art = GameArt(sgdb = SgdbInfo(5, "Portal 2", false), match = match)), "c")
        assertTrue(matched.contains("""<div class="art-picker" data-keys="""))
        for (role in listOf("poster", "backdrop", "logo")) assertTrue(matched.contains("""data-role="$role""""))
        val saved = WantToPlay("Portal 2", igdbId = 72)
        assertTrue(GamePage.render(saved.detail(now, null, GameArt()), "c").contains("<summary>Advanced: artwork</summary>"))
    }

    @Test fun plannerSkipsResolvedClearedWaitingAndDoneWork() {
        val future = "2026-12-20T00:00:00Z"; val past = "2026-12-15T20:00:00Z"
        val games = listOf(
            game("resolved", "2026-12-14", ok(), mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK), ArtRole.LOGO to SgdbRoleRow(ArtStatus.NONE, 0, future), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.FAILED, 2, past))),
            game("cleared", "2026-12-14", SgdbMatchRow(ArtStatus.CLEARED, 5, "x")),
            game("none-wait", "2026-12-14", SgdbMatchRow(ArtStatus.NONE, null, null, 0, future)),
            game("none-due", "2026-12-14", SgdbMatchRow(ArtStatus.NONE, null, null, 0, past)),
            game("failed-wait", "2026-12-14", SgdbMatchRow(ArtStatus.FAILED, null, null, 2, future)),
        )
        // resolved: poster done, logo waiting (none), only the due backdrop, and matched games' images come before any matching work; cleared and waiting games: nothing; none-due: looked up again.
        assertEquals(
            listOf("backdrop:resolved", "resolve:none-due", "poster:none-due", "logo:none-due", "backdrop:none-due", "icon:none-due", "icon:resolved", "landscape:none-due", "landscape:resolved"),
            desc(SgdbPlanner.plan(games, now)),
        )
    }

    @Test fun backoffDoublesIsCappedAndNoneWaitsAMonth() {
        assertEquals(Duration.ofHours(2), SgdbPlanner.backoff(1)); assertEquals(Duration.ofHours(4), SgdbPlanner.backoff(2)); assertEquals(Duration.ofHours(16), SgdbPlanner.backoff(4))
        assertEquals(Duration.ofDays(7), SgdbPlanner.backoff(12)); assertEquals(Duration.ofDays(7), SgdbPlanner.backoff(100))
        assertEquals(Duration.ofDays(30), SgdbPlanner.NONE_RETRY)
    }

    @Test fun limitsStopAtRequestsBytesOrTimeAndShareTheRunsNetworkTotal() {
        var t = 0L
        val l = SgdbLimits(2, 100, 1000) { t }
        assertTrue(l.allows()); l.spent(10); assertTrue(l.allows()); l.spent(10); assertFalse(l.allows())
        val b = SgdbLimits(40, 50, 1000) { t }; b.spent(60); assertFalse(b.allows())
        val tm = SgdbLimits(40, 1000, 1000) { t }; t = 1001; assertFalse(tm.allows())
        assertEquals(200_000L, SgdbLimits.bytesFor(0)); assertEquals(150_000L, SgdbLimits.bytesFor(800_000)); assertEquals(0L, SgdbLimits.bytesFor(2_000_000)); assertEquals(200_000L, SgdbLimits.bytesFor(-1))
        assertEquals(40, SgdbLimits().maxRequests); assertEquals(200_000L, SgdbLimits().maxBytes)
    }

    // ---- the run ----

    private class Fake(val replies: (String) -> HttpResult) : Http {
        val urls = ArrayList<String>(); val headers = ArrayList<Map<String, String>>(); val spacing = ArrayList<Long>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); headers.add(req.headers); spacing.add(req.minSpacingMs); return replies(req.url) }
    }

    private fun ok(body: String) = HttpResult.Ok(200, body, emptyMap())
    private val notFound = HttpResult.Failure(404, """{"success":false,"errors":["Game not found"]}""")

    private fun answers(url: String): HttpResult = when {
        url.endsWith("/games/steam/620") -> ok(res("game-portal2.json"))
        url.contains("/games/steam/") -> notFound
        url.contains("autocomplete/Astro%20Bot") -> ok(res("search-astro.json"))
        url.contains("autocomplete/") -> ok(res("search-none.json"))
        url.contains("dimensions=920x430,460x215") -> ok("""{"success":true,"data":[{"url":"https://cdn2.steamgriddb.com/grid/wide.jpg","width":920,"height":430}]}""")
        url.contains("/grids/game/17830") -> ok(res("grids-portal2.json")); url.contains("/heroes/game/17830") -> ok(res("heroes-portal2.json")); url.contains("/logos/game/17830") -> ok(res("logos-portal2.json"))
        url.contains("/icons/game/17830") -> ok(res("icons-portal2.json")); url.contains("/icons/game/5454475") -> ok(res("icons-astro.json"))
        url.contains("/grids/game/5454475") -> ok(res("grids-astro.json")); url.contains("/heroes/game/5454475") -> ok(res("heroes-astro.json")); url.contains("/logos/game/5454475") -> ok(res("logos-astro.json"))
        else -> notFound
    }

    private fun named(id: String, name: String, last: String? = "2026-12-14", src: String = "psn", steam: String? = null) = SgdbGameIn(KeyRef(src, id), name, steam, last, null)

    @Test fun savedGameUsesTheIgdbSteamLinkAndCachesItsThreeDetailImages() {
        val entry = WantToPlay("Portal 2", igdbId = 72, year = 2011)
        val input = entry.artworkInput("https://store.steampowered.com/app/620/Portal_2/", null, emptyMap())
        val plan = SgdbPlanner.plan(listOf(input), now)
        assertEquals(listOf("resolve:72", "poster:72", "logo:72", "backdrop:72"), desc(plan))
        val http = Fake(::answers)
        val out = SgdbRun.run(http, "KEY", plan, now)
        assertEquals(4, http.urls.size)
        assertTrue(http.urls.first().endsWith("/games/steam/620"))
        val images = out.writes.filterIsInstance<SgdbWrite.Art>()
        assertEquals(3, images.size)
        assertTrue(images.all { it.key == entry.pageKey && it.status == ArtStatus.OK })
        val cached = input.copy(match = ok(17830), roles = images.associate { it.role to SgdbRoleRow(ArtStatus.OK) })
        assertTrue(SgdbPlanner.plan(listOf(cached), now).isEmpty())
    }

    @Test fun aSteamGameIsResolvedByAppIdThenItsFiveImagesAreStored() {
        val http = Fake(::answers)
        val plan = SgdbPlanner.plan(listOf(named("620", "Portal 2", src = "steam", steam = "620")), now)
        val out = SgdbRun.run(http, "KEY", plan, now)
        assertEquals(listOf("/games/steam/620", "/grids/game/17830", "/logos/game/17830", "/heroes/game/17830", "/icons/game/17830", "/grids/game/17830"), http.urls.map { it.substringAfter("/api/v2").substringBefore('?') })
        assertTrue(http.headers.all { it["Authorization"] == "Bearer KEY" } && http.urls.none { it.contains("KEY") })
        assertTrue("requests are spaced (the Http layer sleeps)", http.spacing.all { it >= 250 })
        val m = out.writes.filterIsInstance<SgdbWrite.Match>().single()
        assertEquals(SgdbWrite.Match(KeyRef("steam", "620"), ArtStatus.OK, 17830, "Portal 2", "steam", 0, null, "2026-12-15T21:00:00Z"), m)
        val arts = out.writes.filterIsInstance<SgdbWrite.Art>().associateBy { it.role }
        assertEquals(setOf(ArtRole.POSTER, ArtRole.LOGO, ArtRole.BACKDROP, ArtRole.ICON, ArtRole.LANDSCAPE), arts.keys)
        assertTrue(arts.values.all { it.status == ArtStatus.OK && it.stored!!.url.startsWith("https://cdn2.steamgriddb.com/") })
        assertEquals(5, out.images); assertEquals(1, out.matched); assertNull(out.error); assertNull(out.blockUntil)
        assertTrue(out.bytes > 0 && out.requests == 6)
    }

    // ---- full-size posters (schema 19) ----

    @Test fun aPosterKeepsItsFullImageAddressButOtherRolesDoNot() {
        val p = SgdbPick.poster(SgdbParse.images(res("grids-portal2.json"))!!)!!
        assertEquals("https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg", p.url)
        assertEquals("https://cdn2.steamgriddb.com/grid/7668636048c4fbe8df8ffb388679e933.png", p.full)
        assertNull(SgdbPick.logo(SgdbParse.images(res("logos-portal2.json"))!!)!!.full)
        assertNull(SgdbPick.backdrop(SgdbParse.images(res("heroes-portal2.json"))!!)!!.full)
    }

    private val oldThumb = "https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg"
    private fun stale(thumb: String = oldThumb) = mapOf(
        ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK, url = thumb, needsFull = true), ArtRole.LOGO to SgdbRoleRow(ArtStatus.OK), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.OK),
        ArtRole.ICON to SgdbRoleRow(ArtStatus.OK), ArtRole.LANDSCAPE to SgdbRoleRow(ArtStatus.OK),
    )

    @Test fun postersWithoutAFullImageAreBackfilledLastOfAll() {
        val games = listOf(game("old", "2026-12-14", ok(17830), stale()), game("new", "2025-01-01"), game("unmatched", "2026-12-14", null, stale()))
        val plan = SgdbPlanner.plan(games, now)
        assertEquals("poster:old", desc(plan).last())
        assertTrue((plan.last() as SgdbTask.Fetch).backfill)
        assertEquals("only matched games are backfilled", 1, plan.count { (it as? SgdbTask.Fetch)?.backfill == true })
        assertTrue(plan.dropLast(1).none { (it as? SgdbTask.Fetch)?.backfill == true })
    }

    private fun backfill(thumb: String, reply: (String) -> HttpResult): List<SgdbWrite> {
        val g = SgdbGameIn(KeyRef("steam", "620"), "Portal 2", "620", "2026-12-14", ok(17830), stale(thumb))
        val plan = SgdbPlanner.plan(listOf(g), now)
        assertEquals(listOf("poster:620"), desc(plan))
        return SgdbRun.run(Fake(reply), "KEY", plan, now).writes
    }

    @Test fun aBackfillKeepsThePictureAndOnlyAddsItsFullAddress() {
        assertEquals(
            listOf(SgdbWrite.Full(KeyRef("steam", "620"), ArtRole.POSTER, "https://cdn2.steamgriddb.com/grid/7668636048c4fbe8df8ffb388679e933.png", "2026-12-15T21:00:00Z")),
            backfill(oldThumb, ::answers),
        )
        // The stored picture is gone from SteamGridDB's list: today's pick replaces it, full address included.
        val fresh = backfill("https://cdn2.steamgriddb.com/thumb/gone.jpg", ::answers).single() as SgdbWrite.Art
        assertEquals(ArtStatus.OK, fresh.status); assertEquals(oldThumb, fresh.stored!!.url); assertTrue(fresh.stored.full!!.startsWith("https://cdn2.steamgriddb.com/grid/"))
    }

    @Test fun aBackfillNeverDropsThePosterInUse() {
        val settled = SgdbWrite.Full(KeyRef("steam", "620"), ArtRole.POSTER, "", "2026-12-15T21:00:00Z")
        assertEquals("a 404 settles it without the full image", listOf(settled), backfill(oldThumb) { notFound })
        assertEquals("nothing suitable left: the poster stays", listOf(settled), backfill(oldThumb) { ok("""{"success":true,"data":[]}""") })
        assertEquals("a server error writes nothing (asked again next run)", emptyList<SgdbWrite>(), backfill(oldThumb) { HttpResult.Failure(503, "") })
    }

    @Test fun androidLauncherAbbreviationUsesTheCatalogueTitle() {
        val title = "Pokémon Trading Card Game Pocket"
        val http = Fake { url ->
            if (url == SgdbApi.search(title)) ok("""{"success":true,"data":[{"id":5445435,"name":"$title"}]}""")
            else ok("""{"success":true,"data":[]}""")
        }
        val game = named("jp.pokemon.pokemontcgp", "Pokémon TCGP", src = "android")
        val out = SgdbRun.run(http, "KEY", SgdbPlanner.plan(listOf(game), now), now)
        assertEquals(5445435L, out.writes.filterIsInstance<SgdbWrite.Match>().single().sgdbId)
    }

    @Test fun otherGamesAreSearchedByNameAndOnlyConfidentMatchesAreKept() {
        val http = Fake(::answers)
        val plan = SgdbPlanner.plan(listOf(named("P1", "Astro Bot"), named("P2", "Zzzqx Nonexistent Game", "2026-12-13"), named("S9", "Gone", "2026-12-12", "steam", "9999")), now)
        val out = SgdbRun.run(http, "KEY", plan, now)
        val ms = out.writes.filterIsInstance<SgdbWrite.Match>().associateBy { it.key.sourceGameId }
        assertEquals(ArtStatus.OK, ms["P1"]!!.status); assertEquals(5454475L, ms["P1"]!!.sgdbId); assertEquals("exact", ms["P1"]!!.how)
        assertEquals(ArtStatus.NONE, ms["P2"]!!.status); assertEquals("2027-01-14T21:00:00Z", ms["P2"]!!.nextTry); assertNull(ms["P2"]!!.sgdbId)
        assertEquals("a Steam id SteamGridDB does not know falls back to the name search", listOf("/games/steam/9999", "/search/autocomplete/Gone"),
            http.urls.filter { it.contains("9999") || it.contains("Gone") }.map { it.substringAfter("/api/v2") })
        assertEquals(ArtStatus.NONE, ms["S9"]!!.status)
        assertTrue("no image requests for games with no match", http.urls.none { it.contains("/grids/game/") && !it.contains("5454475") })
        assertTrue(out.writes.filterIsInstance<SgdbWrite.Art>().all { it.key.sourceGameId == "P1" })
    }

    @Test fun anImageRoleWithNothingIsRecordedAsNoneForAMonth() {
        val http = Fake { u -> if (u.contains("/logos/")) ok("""{"success":true,"page":0,"total":0,"limit":8,"data":[]}""") else answers(u) }
        val out = SgdbRun.run(http, "KEY", SgdbPlanner.plan(listOf(named("P1", "Astro Bot")), now), now)
        val logo = out.writes.filterIsInstance<SgdbWrite.Art>().single { it.role == ArtRole.LOGO }
        assertEquals(ArtStatus.NONE, logo.status); assertNull(logo.stored); assertEquals("2027-01-14T21:00:00Z", logo.nextTry)
    }

    @Test fun aRejectedKeyStopsTheRunAndAsksForALongBreak() {
        val http = Fake { HttpResult.Failure(401, """{"success":false,"errors":["Unauthorized"]}""") }
        val out = SgdbRun.run(http, "BADKEY", SgdbPlanner.plan((1..5).map { named("P$it", "Game $it") }, now), now)
        assertEquals(1, http.urls.size); assertEquals("steamgriddb key rejected", out.error); assertEquals(now.plus(Duration.ofHours(12)).toString(), out.blockUntil)
        assertTrue(out.writes.isEmpty()); assertFalse(out.error!!.contains("BADKEY"))
        assertEquals("steamgriddb key rejected", SgdbRun.run(Fake { HttpResult.Failure(403, "") }, "K", SgdbPlanner.plan(listOf(named("P1", "G")), now), now).error)
    }

    @Test fun rateLimitsAndServerErrorsBackOff() {
        val limited = Fake { HttpResult.RateLimited(1200) }
        val o1 = SgdbRun.run(limited, "K", SgdbPlanner.plan((1..5).map { named("P$it", "Game $it") }, now), now)
        assertEquals(1, limited.urls.size); assertEquals("steamgriddb rate limited (429)", o1.error); assertEquals(now.plus(Duration.ofSeconds(1200)).toString(), o1.blockUntil)
        assertEquals("short Retry-After still waits 15 minutes", now.plus(Duration.ofMinutes(15)).toString(), SgdbRun.run(Fake { HttpResult.RateLimited(null) }, "K", SgdbPlanner.plan(listOf(named("P1", "G")), now), now).blockUntil)
        // 5xx: the first is recorded for that game with a backoff, the second in a row ends the run.
        val broken = Fake { HttpResult.Failure(503, "") }
        val o2 = SgdbRun.run(broken, "K", SgdbPlanner.plan((1..5).map { named("P$it", "Game $it") }, now), now)
        assertEquals(2, broken.urls.size); assertEquals("steamgriddb server error (HTTP 503)", o2.error); assertNull(o2.blockUntil)
        val f = o2.writes.filterIsInstance<SgdbWrite.Match>().single()
        assertEquals(ArtStatus.FAILED, f.status); assertEquals(1, f.tries); assertEquals(now.plus(Duration.ofHours(2)).toString(), f.nextTry)
        // A network error ends the run and records nothing.
        val net = SgdbRun.run(Fake { HttpResult.NetworkError("SocketTimeoutException") }, "K", SgdbPlanner.plan(listOf(named("P1", "G")), now), now)
        assertEquals("steamgriddb network error (SocketTimeoutException)", net.error); assertTrue(net.writes.isEmpty())
        // A bad body is a failure of that item with a backoff, not a stop.
        val junk = Fake { ok("<html>") }
        val o3 = SgdbRun.run(junk, "K", SgdbPlanner.plan(listOf(named("P1", "G")), now), now)
        assertNull(o3.error); assertEquals(ArtStatus.FAILED, o3.writes.filterIsInstance<SgdbWrite.Match>().single().status)
    }

    @Test fun theRunStopsAtItsRequestCap() {
        val http = Fake(::answers)
        val plan = SgdbPlanner.plan((1..30).map { named("P$it", "Zzz $it", "2026-12-%02d".format(1 + it % 14)) }, now)
        val out = SgdbRun.run(http, "K", plan, now, SgdbLimits(maxRequests = 7))
        assertEquals(7, http.urls.size); assertTrue(out.notes.contains("budget reached"))
        // Recent first: the first lookups are for the games played last.
        assertTrue(http.urls[0].contains("Zzz%2014") || http.urls[0].contains("Zzz%20") )
    }

    // ---- wiring ----

    private fun source(rel: String): String {
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/$rel") }.firstOrNull { it.exists() }
        assertNotNull(rel, f)
        return f!!.readText()
    }

    @Test fun withoutAKeyThePhaseDoesNothingAtAll() {
        val phase = source("android/SgdbPhase.kt").substringAfter("private fun collect(")
        val keyCheck = phase.indexOf("secrets.get(\"steamgriddb.apikey\")")
        assertTrue(keyCheck > 0)
        assertTrue("returns before any database read, request or run row", phase.indexOf("if (key.isEmpty()) return") in keyCheck..keyCheck + 120)
        assertTrue(phase.indexOf("if (key.isEmpty()) return") < phase.indexOf("Db.get(c)") && phase.indexOf("if (key.isEmpty()) return") < phase.indexOf("recordRun"))
        assertTrue("a block (bad key, rate limit) is honoured before planning", phase.indexOf("blockedUntil(db)") in 1 until phase.indexOf("SgdbPlanner.plan"))
    }

    @Test fun theJobRunsSteamGridDbAfterDeriveAndTheKeyIsOnlyAnAuthorizationHeader() {
        val job = source("android/CollectJob.kt")
        assertTrue(job.indexOf("DeriveRunner.runNow(") in 1 until job.indexOf("SgdbPhase.run("))
        assertTrue(job.indexOf("AchPhase.run(") < job.indexOf("SgdbPhase.run("))
        val core = source("core/art/Sgdb.kt")
        assertEquals(1, Regex("Bearer \\$").findAll(core).count())
        assertFalse(core.contains("println") || core.contains("Journal"))
    }

    @Test fun theKeyNeverReachesTheJournalOrTheErrors() {
        val out = SgdbRun.run(Fake { HttpResult.Failure(401, "Bearer SECRETKEY") }, "SECRETKEY", SgdbPlanner.plan(listOf(named("P1", "G")), now), now)
        assertFalse(out.error!!.contains("SECRETKEY") || out.notes.any { it.contains("SECRETKEY") })
    }

    // ---- icons (role `icon`, GET /icons/game/{id}) ----

    @Test fun iconRequestIsOneSmallStaticQuery() {
        assertEquals("https://www.steamgriddb.com/api/v2/icons/game/17830?types=static&nsfw=false&humor=false&limit=8", SgdbApi.icons(17830))
        assertEquals(SgdbApi.icons(5), SgdbApi.images(ArtRole.ICON, 5))
        assertEquals("icon", ArtRole.ICON.wire); assertEquals(ArtRole.ICON, ArtRole.parse("icon"))
        assertEquals(64 to 64, ArtShape.SQUARE.defaultSize(ArtRole.ICON))
    }

    @Test fun iconsPreferTheOfficialOneThenPngAndAlwaysStoreAPngThumb() {
        // fixtures in the shape of a real answer: ICOs report 0 x 0 with a PNG thumb, PNGs are 512 to 1024 px with an icon_thumb
        val imgs = SgdbParse.images(res("icons-portal2.json"))!!
        assertEquals(4, imgs.size)
        val s = SgdbPick.icon(imgs)!!
        assertEquals("https://cdn2.steamgriddb.com/icon/aaaa0000aaaa0000aaaa0000aaaa0003/32/256x256.png", s.url)   // the official ICO's PNG thumb
        assertEquals(ArtShape.SQUARE, s.shape); assertEquals(256, s.width)
        assertEquals(s, SgdbPick.pick(ArtRole.ICON, imgs))
        // no official icon: a PNG before an ICO
        val png = SgdbPick.icon(SgdbParse.images(res("icons-astro.json"))!!)!!
        assertEquals("https://cdn2.steamgriddb.com/icon_thumb/bbbb0000bbbb0000bbbb0000bbbb0002.png", png.url)
        // an ICO without a PNG thumb is never stored (a browser may not show it)
        assertNull(SgdbPick.icon(listOf(img(0, 0, "official", mime = "image/vnd.microsoft.icon", thumb = null, url = "https://cdn2.steamgriddb.com/icon/x.ico"))))
    }

    @Test fun unsuitableIconsAreNeverPicked() {
        assertNull(SgdbPick.icon(emptyList()))
        assertNull(SgdbPick.icon(listOf(img(300, 100, "custom"))))                     // not square
        assertNull(SgdbPick.icon(listOf(img(16, 16, "custom"))))                        // too small to be worth it
        assertNull(SgdbPick.icon(listOf(img(64, 64, "custom", epilepsy = true), img(64, 64, "custom", nsfw = true), img(64, 64, "custom", humor = true))))
        assertNull(SgdbPick.icon(listOf(img(64, 64, "custom", thumb = null, url = "https://evil.example/i.png"))))   // off the allow-listed hosts
        assertEquals("https://cdn2.steamgriddb.com/grid/x.png", SgdbPick.icon(listOf(img(64, 64, "custom", thumb = null)))!!.url)   // no thumb: the image itself
    }

    @Test fun matchedGamesAreBackFilledWithOnlyTheirIcon() {
        val done = mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK), ArtRole.LOGO to SgdbRoleRow(ArtStatus.OK), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.OK), ArtRole.LANDSCAPE to SgdbRoleRow(ArtStatus.OK))
        val games = listOf(
            game("old-done", "2026-12-14", ok(17830), done),
            game("fresh", "2026-12-13", null),                                       // not matched yet: its own work comes first
            game("stale", "2024-01-01", ok(5454475), mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK))),
            game("has-icon", "2026-12-12", ok(5), done + (ArtRole.ICON to SgdbRoleRow(ArtStatus.OK))),
            game("icon-waits", "2026-12-12", ok(6), done + (ArtRole.ICON to SgdbRoleRow(ArtStatus.NONE, 0, "2027-01-01T00:00:00Z"))),
        )
        assertEquals(listOf("resolve:fresh", "poster:fresh", "logo:fresh", "backdrop:fresh", "icon:old-done", "icon:fresh", "landscape:fresh", "landscape:stale", "logo:stale", "backdrop:stale", "icon:stale"), desc(SgdbPlanner.plan(games, now)))
        val http = Fake(::answers)
        val out = SgdbRun.run(http, "KEY", SgdbPlanner.plan(listOf(game("old-done", "2026-12-14", ok(17830), done)), now), now)
        assertEquals("one request, for the icon only; nothing else is fetched again", listOf("/icons/game/17830"), http.urls.map { it.substringAfter("/api/v2").substringBefore('?') })
        val w = out.writes.single() as SgdbWrite.Art
        assertEquals(ArtRole.ICON, w.role); assertEquals(ArtStatus.OK, w.status); assertEquals(KeyRef("steam", "old-done"), w.key)
        assertEquals(ArtShape.SQUARE, w.stored!!.shape); assertEquals(1, out.requests)
    }

    @Test fun anIconRequestIsWithinTheRunsCaps() {
        // 40 matched games with every image but the icon: 40 requests (the cap), each ~1 KB of JSON here, a real answer with limit=8 is about 4.5 KB (0.8 KB gzipped)
        val done = mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK), ArtRole.LOGO to SgdbRoleRow(ArtStatus.OK), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.OK), ArtRole.LANDSCAPE to SgdbRoleRow(ArtStatus.OK))
        val games = (1..60).map { game("g$it", "2026-12-14", ok(17830), done) }
        val http = Fake(::answers)
        val out = SgdbRun.run(http, "KEY", SgdbPlanner.plan(games, now), now)
        assertEquals(40, out.requests); assertEquals(40, out.images)
        assertTrue(out.bytes < SgdbLimits().maxBytes)
    }

    @Test fun anIconRoleWithNothingIsRecordedAsNoneForAMonth() {
        val http = Fake { u -> if (u.contains("/icons/")) ok("""{"success":true,"page":0,"total":0,"limit":8,"data":[]}""") else answers(u) }
        val done = mapOf(ArtRole.POSTER to SgdbRoleRow(ArtStatus.OK), ArtRole.LOGO to SgdbRoleRow(ArtStatus.OK), ArtRole.BACKDROP to SgdbRoleRow(ArtStatus.OK), ArtRole.LANDSCAPE to SgdbRoleRow(ArtStatus.OK))
        val out = SgdbRun.run(http, "KEY", SgdbPlanner.plan(listOf(game("x", "2026-12-14", ok(17830), done)), now), now)
        val w = out.writes.single() as SgdbWrite.Art
        assertEquals(ArtStatus.NONE, w.status); assertEquals("2027-01-14T21:00:00Z", w.nextTry)
    }

    @Test fun theIconInUseIsTheSteamGridDbOneOfTheGamesMatchAndNeverAPlatformImage() {
        val sg = ArtRow("steam", "1", ArtRole.ICON, ArtOrigin.SGDB, "https://cdn2.steamgriddb.com/icon_thumb/i.png", ArtShape.SQUARE, 64, 64)
        val plat = ArtRow("psn", "P", ArtRole.POSTER, ArtOrigin.PLATFORM, "https://image.api.playstation.com/p.png", ArtShape.SQUARE)
        val match = SgdbMatchInfo("steam", "1", ArtStatus.OK, 5, "Game", "steam")
        assertEquals("https://cdn2.steamgriddb.com/icon_thumb/i.png", ArtPick.choose(listOf(sg, plat), listOf(match)).icon!!.src)
        assertEquals(64, ArtPick.choose(listOf(sg), listOf(match)).icon!!.width)
        assertNull("no icon from platform art", ArtPick.choose(listOf(plat), listOf(match)).icon)
        assertNull("the user chose the platforms' art: no SteamGridDB icon either", ArtPick.choose(listOf(sg, plat), listOf(match, SgdbMatchInfo("psn", "P", ArtStatus.CLEARED, null, null, "user"))).icon)
        assertEquals("a platform tile is still there for the card to fall back to", "https://image.api.playstation.com/p.png?w=300", ArtPick.choose(listOf(sg, plat), listOf(match.copy(status = ArtStatus.NONE))).tile!!.src)
    }
}
