package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtSink
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.ArtRow
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.IgdbMatchInfo
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.SgdbInfo
import io.github.robhannan.playtracker.core.report.SgdbMatchInfo
import io.github.robhannan.playtracker.core.sources.NintendoDevicePlays
import io.github.robhannan.playtracker.core.sources.NintendoParse
import io.github.robhannan.playtracker.core.sources.PsnParse
import io.github.robhannan.playtracker.core.sources.SteamGame
import io.github.robhannan.playtracker.core.sources.SteamParse
import io.github.robhannan.playtracker.core.sources.XboxParse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant

/** Platform artwork URLs (fallback), the URL allow-list, choosing art per game, the pages' markup, CSP and the `/v1/art` route. SteamGridDB itself is in SgdbTest. */
class ArtTest {
    private val now = Instant.parse("2026-12-15T21:00:00Z")
    private val psn = "https://image.api.playstation.com/vulcan/ap/rnd/202611/2619/"

    // ---- URL extraction per source (synthetic URLs) ----

    private fun psnTitle(images: String, extra: String = "") =
        """{"titles":[{"titleId":"PPSA00001_00","name":"Game","category":"ps5_native_game","playDuration":"PT1H","imageUrl":"${psn}master.png"$extra,
            "media":{"images":[$images]}}]}"""

    private fun img(type: String, file: String) = """{"url":"$psn$file.png","format":"UNKNOWN","type":"$type"}"""

    @Test fun psnPicksPortraitPosterBackgroundBackdropAndLogo() {
        val body = psnTitle(listOf(img("GAMEHUB_COVER_ART", "cover"), img("MASTER", "master"), img("PORTRAIT_BANNER", "portrait"), img("BACKGROUND_LAYER_ART", "bg"),
            img("SIXTEEN_BY_NINE_BANNER", "wide"), img("LOGO", "logo"), img("SCREENSHOT", "shot")).joinToString(","))
        val t = PsnParse.parsePage(body).titles.single()
        assertEquals(ArtShape.PORTRAIT, t.art.poster!!.shape); assertEquals(psn + "portrait.png", t.art.poster!!.url)
        assertEquals(psn + "bg.png", t.art.backdrop!!.url)
        assertEquals(psn + "logo.png", t.art.logo)
        val hints = PsnParse.artHints(listOf(t))
        assertEquals(setOf(ArtRole.POSTER, ArtRole.BACKDROP, ArtRole.LOGO), hints.map { it.role }.toSet())
        assertTrue(hints.all { it.source == "psn" && it.sourceGameId == "PPSA00001_00" })
    }

    @Test fun psnFallsBackToSquareMasterAndTheWideCoverAndHasNoLogoWhenAbsent() {
        val t = PsnParse.parsePage(psnTitle(listOf(img("GAMEHUB_COVER_ART", "cover"), img("MASTER", "master")).joinToString(","))).titles.single()
        assertEquals(psn + "master.png", t.art.poster!!.url); assertEquals(ArtShape.SQUARE, t.art.poster!!.shape)
        assertEquals(psn + "cover.png", t.art.backdrop!!.url)
        assertNull(t.art.logo)
        // No media at all: the title's imageUrl (the PS4 icon0) is the poster.
        val bare = PsnParse.parsePage("""{"titles":[{"titleId":"CUSA1_00","name":"Old","category":"ps4_game","playDuration":"PT1H","imageUrl":"${psn}icon.png"}]}""").titles.single()
        assertEquals(psn + "icon.png", bare.art.poster!!.url); assertNull(bare.art.backdrop); assertNull(bare.art.logo)
        // media only under concept.
        val c = PsnParse.parsePage("""{"titles":[{"titleId":"X","name":"C","category":"ps4_game","playDuration":"PT1H","concept":{"id":5,"media":{"images":[${img("LOGO", "l")}]}}}]}""").titles.single()
        assertEquals(psn + "l.png", c.art.logo)
    }

    @Test fun steamUsesTheCdnPatternsAndSkipsNeverPlayedGames() {
        val games = listOf(SteamGame(1158310, "CK3", 120, 0, 0, 1_700_000_000L), SteamGame(5, "Unplayed", 0, null, null, null), SteamGame(7, "Only lp", 0, null, null, 1_700_000_000L))
        val hints = SteamParse.artHints(games)
        assertEquals(6, hints.size)
        val ck = hints.filter { it.sourceGameId == "1158310" }.associateBy { it.role }
        assertEquals("https://cdn.cloudflare.steamstatic.com/steam/apps/1158310/library_600x900.jpg", ck[ArtRole.POSTER]!!.url)
        assertEquals("https://cdn.cloudflare.steamstatic.com/steam/apps/1158310/header.jpg", ck[ArtRole.BACKDROP]!!.url)
        assertEquals("https://cdn.cloudflare.steamstatic.com/steam/apps/1158310/logo.png", ck[ArtRole.LOGO]!!.url)
        assertEquals(ArtShape.PORTRAIT, ck[ArtRole.POSTER]!!.shape)
        assertTrue(hints.none { it.sourceGameId == "5" })
        assertTrue(hints.all { ArtUrls.normalize(it.url) == it.url })
    }

    @Test fun xboxUsesDisplayImageAndTypedImagesWhenPresent() {
        val body = """{"content":{"titles":[
          {"titleId":"1","name":"A","type":"Game","displayImage":"http://store-images.s-microsoft.com/image/apps.1","images":null,"titleHistory":{"lastTimePlayed":"2026-06-06T20:21:41.5620969Z"}},
          {"titleId":"2","name":"B","type":"Game","displayImage":"https://images-eds-ssl.xboxlive.com/image?url=x","images":[
             {"url":"https://store-images.s-microsoft.com/image/apps.poster","type":"Poster"},{"url":"https://store-images.s-microsoft.com/image/apps.hero","type":"SuperHeroArt"},
             {"url":"https://store-images.s-microsoft.com/image/apps.logo","type":"Logo"}],"titleHistory":{"lastTimePlayed":"2026-06-06T20:21:41Z"}},
          {"titleId":"3","name":"C","type":"Game","displayImage":null,"images":null,"titleHistory":{"lastTimePlayed":"2026-06-06T20:21:41Z"}}]}}"""
        val titles = XboxParse.parseTitles(body)
        val a = titles.first { it.id == "1" }.art
        assertEquals("http://store-images.s-microsoft.com/image/apps.1", a.poster!!.url); assertEquals(ArtShape.SQUARE, a.poster!!.shape)
        assertNull(a.backdrop); assertNull(a.logo)
        val b = titles.first { it.id == "2" }.art
        assertEquals("https://store-images.s-microsoft.com/image/apps.poster", b.poster!!.url); assertEquals(ArtShape.PORTRAIT, b.poster!!.shape)
        assertEquals("https://store-images.s-microsoft.com/image/apps.hero", b.backdrop!!.url)
        assertNull("Xbox's Logo is a small tile, not a title logo", b.logo)
        assertNull(titles.first { it.id == "3" }.art.poster)
        val hints = XboxParse.artHints(titles)
        assertEquals(1 + 2, hints.size)
        // The stored URL is https.
        val sink = ArtSink(); hints.forEach(sink::add)
        assertTrue(sink.drain().all { it.url.startsWith("https://") })
    }

    @Test fun nintendoUsesTheMetaImageUri() {
        val body = """{"dailySummaries":[{"date":"2026-12-14","players":[{"playedGames":[
            {"meta":{"applicationId":"0100AAAA","title":"Kart","imageUri":"https://img-eshop.cdn.nintendo.net/i/abc.jpg"},"playingTime":30},
            {"meta":{"applicationId":"0100BBBB","title":"NoImage"},"playingTime":10}]}]}]}"""
        val plays = NintendoParse.parseDaily(body)
        assertEquals("https://img-eshop.cdn.nintendo.net/i/abc.jpg", plays.first { it.applicationId == "0100AAAA" }.imageUri)
        val hints = NintendoParse.artHints(listOf(NintendoDevicePlays("switch2", plays)))
        assertEquals(1, hints.size)
        assertEquals(ArtHint("nintendo", "0100AAAA", ArtRole.POSTER, "https://img-eshop.cdn.nintendo.net/i/abc.jpg", ArtShape.SQUARE), hints[0])
    }

    // ---- URLs ----

    @Test fun onlyListedImageHostsAndUnsignedUrlsAreKept() {
        assertEquals("https://store-images.s-microsoft.com/image/apps.1", ArtUrls.normalize("http://store-images.s-microsoft.com/image/apps.1"))
        assertEquals("https://image.api.playstation.com/a/b.png?x=1", ArtUrls.normalize(" https://IMAGE.api.playstation.com/a/b.png?x=1#frag "))
        assertEquals("https://cdn2.steamgriddb.com/thumb/abc.jpg", ArtUrls.normalize("https://cdn2.steamgriddb.com/thumb/abc.jpg"))
        assertEquals("https://cdn2.steamgriddb.com/logo_thumb/abc.png", ArtUrls.normalize("http://cdn2.steamgriddb.com/logo_thumb/abc.png"))
        for (bad in listOf("https://evil.example.com/a.png", "https://playstation.com.evil.com/a.png", "ftp://image.api.playstation.com/a.png", "file:///etc/passwd",
            "https://user:pw@image.api.playstation.com/a.png", "https://image.api.playstation.com:8443/a.png", "javascript:alert(1)", "", "https://image.api.playstation.com/a.png?X-Amz-Signature=abc",
            "https://img-eshop.cdn.nintendo.net/i/a.jpg?token=zzz", "https://img-eshop.cdn.nintendo.net/i/a.jpg?Expires=1&Signature=2", "https://image.api.playstation.com/" + "a".repeat(600),
            "https://www.steamgriddb.com/api/v2/games/steam/620", "https://steamgriddb.com/a.png", "https://cdn2.steamgriddb.com.evil.com/a.png", "https://evilsteamgriddb.com/a.png",
            "https://gs2-sec.ww.prod.dl.playstation.net/a.png", "https://cdn3.steamgriddb.com/thumb/a.jpg", "https://cdn2.steamgriddb.com/thumb/a.jpg?token=1")) {
            assertNull(bad, ArtUrls.normalize(bad))
        }
        assertNull(ArtUrls.normalize(null))
    }

    @Test fun displayUrlsAskResizingHostsForTheRolesWidth() {
        assertEquals("${psn}a.png?w=300", ArtUrls.displayUrl(psn + "a.png", ArtRole.POSTER))
        assertEquals("${psn}a.png?w=640", ArtUrls.displayUrl(psn + "a.png", ArtRole.BACKDROP))
        assertEquals("https://store-images.s-microsoft.com/image/apps.1?w=400", ArtUrls.displayUrl("https://store-images.s-microsoft.com/image/apps.1", ArtRole.LOGO))
        val steam = "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg"
        assertEquals(steam, ArtUrls.displayUrl(steam, ArtRole.POSTER))
        val sg = "https://cdn2.steamgriddb.com/thumb/abc.jpg"
        assertEquals(sg, ArtUrls.displayUrl(sg, ArtRole.POSTER))
        assertEquals("${psn}a.png?x=1", ArtUrls.displayUrl(psn + "a.png?x=1", ArtRole.POSTER))
    }

    @Test fun theBigPosterAsksForASharperCopyWhereTheHostHasOne() {
        assertEquals("${psn}a.png?w=720", ArtUrls.largeUrl(psn + "a.png", ArtRole.POSTER))
        assertEquals("https://store-images.s-microsoft.com/image/apps.1?w=720", ArtUrls.largeUrl("https://store-images.s-microsoft.com/image/apps.1", ArtRole.POSTER))
        assertEquals("https://images.igdb.com/igdb/image/upload/t_cover_big_2x/co1.jpg", ArtUrls.largeUrl("https://images.igdb.com/igdb/image/upload/t_cover_big/co1.jpg", ArtRole.POSTER))
        assertNull("Steam's 600x900 is enough", ArtUrls.largeUrl("https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg", ArtRole.POSTER))
        assertNull("an address with its own query is left alone", ArtUrls.largeUrl(psn + "a.png?x=1", ArtRole.POSTER))
        assertNull("posters only", ArtUrls.largeUrl(psn + "a.png", ArtRole.BACKDROP))
        // The chooser: a SteamGridDB poster's full image (never one off the allow-list), a platform poster's bigger size, tiles unchanged.
        val sgRow = ArtRow("steam", "620", ArtRole.POSTER, ArtOrigin.SGDB, "https://cdn2.steamgriddb.com/thumb/a.jpg", ArtShape.PORTRAIT, 600, 900, "https://cdn2.steamgriddb.com/grid/a.png")
        val sgPick = ArtPick.choose(listOf(sgRow), listOf(m("steam", "620"))).poster!!
        assertEquals("https://cdn2.steamgriddb.com/thumb/a.jpg", sgPick.src); assertEquals("https://cdn2.steamgriddb.com/grid/a.png", sgPick.large)
        assertNull(ArtPick.choose(listOf(sgRow.copy(full = "https://evil.example.com/a.png")), listOf(m("steam", "620"))).poster!!.large)
        assertNull("not stored yet: the thumb is all there is", ArtPick.choose(listOf(sgRow.copy(full = null)), listOf(m("steam", "620"))).poster!!.large)
        val psnPick = ArtPick.choose(listOf(ArtRow("psn", "P1", ArtRole.POSTER, ArtOrigin.PLATFORM, psn + "p.png", ArtShape.PORTRAIT))).poster!!
        assertEquals("${psn}p.png?w=300", psnPick.src); assertEquals("${psn}p.png?w=720", psnPick.large)
    }

    @Test fun theCspListsExactlyTheNormalizedHosts() {
        val csp = ArtUrls.CSP_IMG_SRC
        for (h in ArtUrls.IMG_HOSTS) assertTrue(h, csp.contains("https://$h"))
        assertTrue(csp.contains("https://cdn2.steamgriddb.com") && csp.contains("https://image.api.playstation.com"))
        assertFalse(csp.contains("*.steamgriddb") || csp.contains("https://*.playstation") || csp.contains("data:") || csp.contains("'self'") || csp.contains(" *"))
    }

    @Test fun sinkKeepsTheLastHintPerKeyAndRoleAndDropsBadUrls() {
        val s = ArtSink()
        s.add(ArtHint("steam", "1", ArtRole.POSTER, "https://cdn.cloudflare.steamstatic.com/a.jpg", ArtShape.PORTRAIT))
        s.add(ArtHint("steam", "1", ArtRole.POSTER, "https://cdn.cloudflare.steamstatic.com/b.jpg", ArtShape.PORTRAIT))
        s.add(ArtHint("steam", "1", ArtRole.LOGO, "https://evil.example.com/l.png", ArtShape.LANDSCAPE))
        val out = s.drain()
        assertEquals(1, out.size); assertTrue(out[0].url.endsWith("b.jpg")); assertEquals(0, s.size)
    }

    // ---- choosing art for a merged game ----

    private fun row(src: String, id: String, role: ArtRole, shape: ArtShape, origin: ArtOrigin = ArtOrigin.PLATFORM, url: String = "https://cdn.cloudflare.steamstatic.com/$src/$id/${role.wire}", w: Int = 0, h: Int = 0) =
        ArtRow(src, id, role, origin, url, shape, w, h)

    private fun sg(src: String, id: String, role: ArtRole, shape: ArtShape, w: Int, h: Int) =
        row(src, id, role, shape, ArtOrigin.SGDB, "https://cdn2.steamgriddb.com/${role.wire}/$src$id.jpg", w, h)

    private fun m(src: String, id: String, status: ArtStatus = ArtStatus.OK, sgId: Long? = 17830, name: String? = "Portal 2") = SgdbMatchInfo(src, id, status, sgId, name)

    @Test fun mergedGamePrefersPortraitThenSteamThenPsnWithoutSteamGridDb() {
        val rows = listOf(
            row("psn", "P1", ArtRole.POSTER, ArtShape.SQUARE, url = "https://image.api.playstation.com/p1.png"), row("psn", "P2", ArtRole.POSTER, ArtShape.PORTRAIT, url = "https://image.api.playstation.com/p2.png"),
            row("steam", "5", ArtRole.POSTER, ArtShape.PORTRAIT), row("xbox", "9", ArtRole.POSTER, ArtShape.PORTRAIT, url = "https://store-images.s-microsoft.com/9"),
            row("psn", "P1", ArtRole.BACKDROP, ArtShape.LANDSCAPE, url = "https://image.api.playstation.com/bd.png"), row("steam", "5", ArtRole.BACKDROP, ArtShape.LANDSCAPE),
            row("psn", "P1", ArtRole.LOGO, ArtShape.LANDSCAPE, url = "https://image.api.playstation.com/logo.png"), row("steam", "5", ArtRole.LOGO, ArtShape.LANDSCAPE),
        )
        val a = ArtPick.choose(rows)
        assertTrue(a.poster!!.src.endsWith("steam/5/poster")); assertEquals(300 to 450, a.poster!!.width to a.poster!!.height)
        assertTrue("equal shapes: Steam first", a.backdrop!!.src.endsWith("steam/5/backdrop"))
        assertTrue("logos: Steam first", a.logo!!.src.endsWith("steam/5/logo"))
        assertEquals(a.poster, a.tile); assertNull(a.sgdb)
        // Without a portrait the square wins over a landscape; PSN URLs get the width asked for.
        assertEquals("https://image.api.playstation.com/p1.png?w=300", ArtPick.choose(rows.filter { it.shape != ArtShape.PORTRAIT }).poster!!.src)
        // Only a backdrop: the tile uses it.
        val only = ArtPick.choose(listOf(row("steam", "5", ArtRole.BACKDROP, ArtShape.LANDSCAPE)))
        assertNull(only.poster); assertEquals(only.backdrop, only.tile)
        assertNull(ArtPick.choose(emptyList()).tile)
        // A stored URL that is no longer allowed is not shown.
        assertNull(ArtPick.choose(listOf(row("steam", "5", ArtRole.POSTER, ArtShape.PORTRAIT, url = "https://evil.example.com/a.png"))).poster)
    }

    @Test fun steamGridDbArtComesFirstPerRoleAndThePlatformFillsTheGaps() {
        val rows = listOf(
            row("steam", "620", ArtRole.POSTER, ArtShape.PORTRAIT), row("steam", "620", ArtRole.BACKDROP, ArtShape.LANDSCAPE), row("steam", "620", ArtRole.LOGO, ArtShape.LANDSCAPE),
            sg("steam", "620", ArtRole.POSTER, ArtShape.PORTRAIT, 600, 900), sg("steam", "620", ArtRole.LOGO, ArtShape.LANDSCAPE, 5710, 1713),
        )
        val a = ArtPick.choose(rows, listOf(m("steam", "620")))
        assertEquals(ArtRef("https://cdn2.steamgriddb.com/poster/steam620.jpg", 600, 900), a.poster)
        assertEquals(ArtRef("https://cdn2.steamgriddb.com/logo/steam620.jpg", 5710, 1713), a.logo)
        assertTrue("no SteamGridDB backdrop: the platform's", a.backdrop!!.src.endsWith("steam/620/backdrop"))
        assertEquals(SgdbInfo(17830, "Portal 2", false), a.sgdb)
        // Images of a key without an ok match are not used (the match was dropped or changed).
        assertTrue(ArtPick.choose(rows, emptyList()).poster!!.src.endsWith("steam/620/poster"))
        assertTrue(ArtPick.choose(rows, listOf(m("steam", "620", ArtStatus.NONE, null, null))).poster!!.src.endsWith("steam/620/poster"))
        // A merged game: the best matched key's images (Steam before PSN).
        val merged = rows + sg("psn", "P1", ArtRole.POSTER, ArtShape.PORTRAIT, 600, 900)
        assertTrue(ArtPick.choose(merged, listOf(m("psn", "P1", sgId = 5), m("steam", "620"))).poster!!.src.contains("steam620"))
        assertTrue(ArtPick.choose(merged, listOf(m("psn", "P1", sgId = 5))).poster!!.src.contains("psnP1"))
    }

    @Test fun choosingPlatformArtHidesSteamGridDbAndKeepsTheMatchForTheWayBack() {
        val rows = listOf(row("steam", "620", ArtRole.POSTER, ArtShape.PORTRAIT), sg("steam", "620", ArtRole.POSTER, ArtShape.PORTRAIT, 600, 900))
        val a = ArtPick.choose(rows, listOf(m("steam", "620", ArtStatus.CLEARED), m("psn", "P1")))
        assertTrue("cleared on any key wins", a.poster!!.src.endsWith("steam/620/poster"))
        assertEquals(SgdbInfo(17830, "Portal 2", true), a.sgdb)
    }

    // ---- the receiver: CSP, referrer policy, the art route ----

    private val token = "ab".repeat(32)
    private val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}")
    private val chosen = ArrayList<Resolve.ArtChoice>()
    private val web = WebHooks(page = { "<html>report</html>" }, resolve = { 0 }, game = { _, _ -> "<html>g</html>" }, artChoice = { chosen.add(it); it.keys.size })

    private fun get(path: String, headers: Map<String, String> = emptyMap(), w: WebHooks? = web): Response {
        val raw = buildString { append("GET $path HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n"); headers.forEach { (k, v) -> append("$k: $v\r\n") }; append("\r\n") }
        return ReceiverLogic.handle(ByteArrayInputStream(raw.toByteArray()), { token }, { IngestResult(0, 0) }, w)
    }

    private fun post(path: String, body: String, headers: Map<String, String>): Response {
        val raw = buildString {
            append("POST $path HTTP/1.1\r\nHost: 192.168.1.40:8473\r\nContent-Length: ${body.toByteArray().size}\r\n"); headers.forEach { (k, v) -> append("$k: $v\r\n") }; append("\r\n"); append(body)
        }
        return ReceiverLogic.handle(ByteArrayInputStream(raw.toByteArray()), { token }, { IngestResult(0, 0) }, web)
    }

    @Test fun pagesAllowImagesOnlyFromTheListedHostsAndSendNoReferrer() {
        for (r in listOf(get("/", cookie), get("/game/steam%7C1", cookie), get("/", mapOf("Cookie" to "x")))) {
            val csp = r.headers.first { it.first == "Content-Security-Policy" }.second
            assertTrue(csp, csp.contains(ArtUrls.CSP_IMG_SRC) && csp.contains("default-src 'none'"))
            assertTrue(csp.contains("https://cdn2.steamgriddb.com"))
            assertFalse(csp.contains("img-src *") || csp.contains("data:") || csp.contains("http:"))
            assertTrue("script and style stay inline only, no outside origin", csp.contains("script-src 'unsafe-inline'") && csp.contains("style-src 'unsafe-inline'") && csp.contains("connect-src 'self'"))
            assertEquals("no-referrer", r.headers.first { it.first == "Referrer-Policy" }.second)
        }
        // The first visit (token in the address) answers with a redirect that also carries the policy: the token never reaches an image host.
        val first = get("/?t=$token")
        assertEquals(303, first.status); assertEquals("/", first.headers.first { it.first == "Location" }.second)
        assertEquals("no-referrer", first.headers.first { it.first == "Referrer-Policy" }.second)
    }

    @Test fun thereIsNoArtRouteAnyMore() {
        assertEquals(404, get("/art/steam%7C1/poster.jpg", cookie).status)
        assertEquals(404, get("/art/steam%7C1/poster.jpg?t=$token").status)
    }

    @Test fun artChoiceNeedsAuthSameOriginAndCsrfLikeResolve() {
        val body = """{"use":"platform","keys":[{"source":"steam","source_game_id":"620"}]}"""
        assertEquals(401, post("/v1/art", body, emptyMap()).status)
        assertEquals(403, post("/v1/art", body, cookie).status)
        assertEquals(403, post("/v1/art", body, cookie + mapOf("Origin" to "http://evil.example", "X-CSRF" to ReceiverLogic.csrfValue(token))).status)
        assertTrue(chosen.isEmpty())
        val ok = post("/v1/art", body, cookie + mapOf("Origin" to "http://192.168.1.40:8473", "X-CSRF" to ReceiverLogic.csrfValue(token)))
        assertEquals(200, ok.status); assertEquals("""{"changed":1}""", ok.body)
        assertEquals(Resolve.ArtChoice(listOf(KeyRef("steam", "620")), true), chosen.single())
        val bearer = post("/v1/art", """{"use":"sgdb","keys":[{"source":"steam","source_game_id":"620"}]}""", mapOf("Authorization" to "Bearer $token"))
        assertEquals(200, bearer.status); assertFalse(chosen.last().usePlatform)
        assertEquals(400, post("/v1/art", """{"use":"both","keys":[{"source":"steam","source_game_id":"620"}]}""", mapOf("Authorization" to "Bearer $token")).status)
        assertEquals(400, post("/v1/art", """{"use":"platform"}""", mapOf("Authorization" to "Bearer $token")).status)
    }

    // ---- pages ----

    private val posterRef = ArtRef("https://cdn2.steamgriddb.com/thumb/abc.jpg", 600, 900)
    private fun reportData(art: Map<Int, GameArt>): ReportData {
        val g = ReportGame(1, "Hades <II>", listOf(ReportKey("steam", "1", "exact")))
        return ReportData(
            Instant.parse("2026-12-15T21:10:00Z"), listOf(g), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(),
            listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), emptyList(), emptyList(), art,
        )
    }

    @Test fun reportLoadsPostersFromTheArtHostWithAFallbackToTheMonogram() {
        val with = Html.render(reportData(mapOf(1 to GameArt(poster = posterRef))), "c")
        assertTrue(with, with.contains("<span class=\"tile art steam\" style=\"--w:42px;--h:62px\"><img src=\"https://cdn2.steamgriddb.com/thumb/abc.jpg\" width=\"42\" height=\"62\" loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\""))
        assertTrue("alt is the escaped name", with.contains("alt=\"Hades &lt;II&gt;\""))
        assertTrue("the monogram sits under the image and shows when it fails", with.contains("<b aria-hidden=\"true\">HI</b></span>") && with.contains("classList.add('na')"))
        assertEquals("a day row and a game card", 2, Regex("<span class=\"tile art").findAll(with).count())
        val lazyImages = Regex("<img [^>]*referrerpolicy=\"no-referrer\"[^>]*loading=\"lazy\"|<img [^>]*loading=\"lazy\"[^>]*referrerpolicy=\"no-referrer\"")
        assertEquals("day, library card and blurred banner use lazy loading and no referrer", 3, lazyImages.findAll(with).count())
        val platforms = io.github.robhannan.playtracker.core.report.PlayedPlatforms
        assertEquals("platform logos use lazy loading and no referrer", platforms.logoPaths.size, lazyImages.findAll(platforms.dialog()).count())
        assertEquals(Regex("<img ").findAll(with).count(), Regex("<img [^>]*onerror=").findAll(with).count())
        val without = Html.render(reportData(emptyMap()), "c")
        assertFalse(without.contains("<img src=")); assertTrue(without.contains("class=\"tile steam\" aria-hidden=\"true\">H"))
        val wide = Html.render(reportData(mapOf(1 to GameArt(backdrop = ArtRef("https://cdn2.steamgriddb.com/hero_thumb/b.jpg", 1920, 620)))), "c")
        assertTrue(wide.contains("hero_thumb/b.jpg"))
        val logoOnly = Html.render(reportData(mapOf(1 to GameArt(logo = ArtRef("https://cdn2.steamgriddb.com/logo_thumb/l.png", 300, 100)))), "c")
        assertFalse(logoOnly.substringBefore("<section id=\"games\">").contains("logo_thumb"))
        assertTrue("the library can show the logo without a backdrop", logoOnly.substringAfter("class=\"library-spotlight\"").contains("logo_thumb/l.png"))
    }

    @Test fun theFooterNamesTheImageHostsAndOnlyThose() {
        val want = "Game artwork loads from SteamGridDB, IGDB and the platforms' image servers."
        val r = Html.render(reportData(emptyMap()), "c")
        assertTrue(r.contains(want)); assertFalse(r.contains("Nothing on this page leaves your network"))
        assertTrue(GamePage.render(detail(null), "c").contains(want))
        // Whatever the pages load from outside is an image from an allow-listed host: no script, style, font or frame source, no link tag.
        val html = GamePage.render(detail(GameArt(posterRef, ArtRef("https://cdn2.steamgriddb.com/hero_thumb/b.jpg", 1920, 620), ArtRef("https://cdn2.steamgriddb.com/logo_thumb/l.png", 500, 150))), "c")
        for (src in Regex("(?:src|href)=\"(https?://[^\"]+)\"").findAll(html).map { it.groupValues[1] }) {
            if (src.startsWith("https://www.steamgriddb.com/") || src.startsWith("https://www.igdb.com")) continue   // a plain link the user may follow, not loaded
            assertNotNull(src, ArtUrls.normalize(src))
        }
        assertFalse(html.contains("<script src") || html.replace(Favicon.LINK, "").contains("<link ") || html.contains("@import") || html.contains("url(http"))
    }

    private fun detail(art: GameArt?) = GameDetail(
        Instant.parse("2026-12-16T12:00:00Z"), ReportGame(1, "Hades II", listOf(ReportKey("steam", "1", "exact"))),
        listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(), 0, emptyList(), art,
    )

    @Test fun detailHeaderUsesBackdropPosterAndLogoWithFallbacks() {
        val full = GamePage.render(detail(GameArt(posterRef, ArtRef("https://cdn2.steamgriddb.com/hero_thumb/b.jpg", 1920, 620), ArtRef("https://cdn2.steamgriddb.com/logo_thumb/l.png", 500, 150))), "c")
        assertTrue(full.contains("class=\"band steam hasbd\""))
        assertTrue(full.contains("<img class=\"bdimg\" src=\"https://cdn2.steamgriddb.com/hero_thumb/b.jpg\" width=\"1920\" height=\"620\" alt=\"\" aria-hidden=\"true\" loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"this.remove()\">"))
        assertTrue(full.contains("<span class=\"tile art big steam\" style=\"--w:120px;--h:180px\"><img src=\"https://cdn2.steamgriddb.com/thumb/abc.jpg\" width=\"120\" height=\"180\""))
        assertTrue("the logo is the heading, named by alt, and turns back into text if it fails",
            full.contains("<h1 class=\"logoh\"><img class=\"logo\" src=\"https://cdn2.steamgriddb.com/logo_thumb/l.png\"") && full.contains("onerror=\"var h=this.parentNode;h.className='';h.textContent=this.alt\" alt=\"Hades II\"></h1>"))
        assertFalse(full.contains("<h1>Hades II</h1>"))
        assertTrue("the page title stays", full.contains("<title>Hades II - Playd</title>"))
        assertTrue(full.contains("<meta name=\"referrer\" content=\"no-referrer\">"))
        // No art at all: text title and monogram, only the local platform logo.
        val none = GamePage.render(detail(null), "c")
        assertTrue(none.contains("<h1>Hades II</h1>") && none.contains("class=\"tile big steam\" aria-hidden=\"true\">H"))
        assertFalse(none.replace(buildString { PlayedPlatforms.trackedLogos(this, listOf("steam")) }, "").contains("<img")); assertFalse(none.contains("class=\"band steam hasbd\""))
        // A logo without a backdrop still gets the dark band; the poster falls back to the monogram.
        val logoOnly = GamePage.render(detail(GameArt(logo = ArtRef("https://cdn2.steamgriddb.com/logo_thumb/l.png", 500, 150))), "c")
        assertTrue(logoOnly.contains("class=\"band steam hasbd\"") && !logoOnly.contains("bdimg\" src") && logoOnly.contains("aria-hidden=\"true\">H"))
        // A square poster keeps its own shape rather than being stretched to 2:3.
        val sq = GamePage.render(detail(GameArt(poster = ArtRef("https://image.api.playstation.com/a.png?w=300", 370, 370))), "c")
        assertTrue(sq.contains("width=\"150\" height=\"150\""))
    }

    @Test fun theBigPosterLoadsTheSharperCopyAndFallsBackToTheTile() {
        val big = ArtRef("https://cdn2.steamgriddb.com/thumb/abc.jpg", 600, 900, "https://cdn2.steamgriddb.com/grid/abc.png")
        val html = GamePage.render(detail(GameArt(poster = big)), "c")
        assertTrue(html.contains("<span class=\"tile art big steam\" style=\"--w:120px;--h:180px\"><img src=\"https://cdn2.steamgriddb.com/grid/abc.png\" data-src=\"https://cdn2.steamgriddb.com/thumb/abc.jpg\" width=\"120\" height=\"180\""))
        assertTrue(html.contains("onerror=\"${Html.ON_ERROR_LARGE}\""))
        assertFalse("the handler fits in a double-quoted attribute", Html.ON_ERROR_LARGE.contains('"'))
        // Small tiles keep the thumb.
        val sb = StringBuilder(); Html.tile(sb, "Portal 2", "steam", art = big)
        assertTrue(sb.contains("src=\"https://cdn2.steamgriddb.com/thumb/abc.jpg\"") && !sb.contains("grid/abc.png") && !sb.contains("data-src"))
    }

    @Test fun detailPageSaysWhereTheArtCameFromAndOffersTheWayBack() {
        val matched = GamePage.render(detail(GameArt(posterRef, sgdb = SgdbInfo(17830, "Portal <2>", false))), "c")
        assertTrue(matched, matched.contains("Art: SteamGridDB</p>"))
        assertTrue(matched.contains("data-act=\"artplat\"") && matched.contains("Use platform art") && matched.contains("data-keys=\"[&quot;steam|1&quot;]\""))
        val cleared = GamePage.render(detail(GameArt(posterRef, sgdb = SgdbInfo(17830, "Portal 2", true))), "c")
        assertTrue(cleared.contains("the platforms' images (you chose these)") && cleared.contains("data-act=\"artsgdb\"") && cleared.contains("Use SteamGridDB art"))
        val noMatch = GamePage.render(detail(GameArt(posterRef)), "c")
        assertTrue(noMatch.contains("no SteamGridDB art") && !noMatch.contains("data-act=\"artplat") && !noMatch.contains("data-act=\"artsgdb"))
        assertTrue("the page script posts to /v1/art", scriptHas(Html.JS, "'/v1/art'") && scriptHas(Html.JS, "a==='artplat'"))
    }

    @Test fun migrationToVersion7KeepsUrlsDropsFilesAndAddsTheMatchTable() {
        val sql = io.github.robhannan.playtracker.android.Db.MIGRATION_V7_SQL.joinToString("\n")
        assertTrue(sql.contains("CREATE TABLE art_v7") && sql.contains("ALTER TABLE art_v7 RENAME TO art") && sql.contains("DROP TABLE art"))
        assertTrue("old URLs kept as platform rows", sql.contains("INSERT INTO art_v7(source, source_game_id, role, origin, url, shape, status) SELECT source, source_game_id, role, 'platform', url, shape, 'ok' FROM art"))
        val create = sql.substringAfter("CREATE TABLE art_v7").substringBefore(")\"\"\"").substringBefore("INSERT INTO")
        assertFalse("no file, bytes or fetched_at columns any more", create.contains("file") || create.contains("bytes") || create.contains("fetched_at"))
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS sgdb_game") && sql.contains("PRIMARY KEY (source, source_game_id, role, origin)"))
        // The source: version 7, the cache directory deleted on upgrade from an older version, and nothing left that writes files.
        val db = source("android/Db.kt")
        assertTrue(db.contains("const val VERSION = 19") && db.contains("7 to { db -> MIGRATION_V7_SQL.forEach(db::execSQL) }"))
        assertTrue(db.contains("if (oldVersion < 7) runCatching { File(appContext.filesDir, \"art\").deleteRecursively() }"))
        for (gone in listOf("ArtFetcher", "ArtStore", "ArtImage")) assertFalse(gone, File("src/main/java/io/github/robhannan/playtracker/android/$gone.kt").exists() || File("app/src/main/java/io/github/robhannan/playtracker/android/$gone.kt").exists())
    }

    private fun source(rel: String): String {
        val f = listOf("src/main/java", "app/src/main/java").map { File("$it/io/github/robhannan/playtracker/$rel") }.firstOrNull { it.exists() }
        assertNotNull(rel, f)
        return f!!.readText()
    }

    @Test fun noDownloadCodeIsLeft() {
        val http = source("android/Http.kt") + source("android/SgdbPhase.kt") + source("android/CollectJob.kt")
        assertFalse(http.contains("BitmapFactory") || http.contains("inSampleSize") || http.contains("files/art"))
        val rx = source("core/ReceiverHttp.kt")
        assertFalse(rx.contains("ArtRoute") || rx.contains("/art/") || rx.contains("ArtBlob"))
    }

    @Test fun onlyMatchedAndroidGamesUseIgdbBehindExistingPosters() {
        val match = IgdbMatchInfo("android", "app.id", ArtStatus.OK, 42, "Example", "android", "co123")
        val art = ArtPick.choose(emptyList(), igdb = listOf(match))
        assertEquals("https://images.igdb.com/igdb/image/upload/t_cover_big/co123.jpg", art.tile?.src)
        assertTrue(GamePage.render(detail(art), "c").contains("Cover from IGDB"))
        assertTrue(Html.render(reportData(mapOf(1 to art)), "c").contains(art.tile!!.src))
        for (bad in listOf(match.copy(status = ArtStatus.FAILED), match.copy(source = "steam"), match.copy(coverId = null))) {
            assertNull(ArtPick.choose(emptyList(), igdb = listOf(bad)).poster)
        }
        val platform = row("steam", "620", ArtRole.POSTER, ArtShape.PORTRAIT)
        assertEquals(platform.url, ArtPick.choose(listOf(platform), igdb = listOf(match)).poster?.src)
        val grid = sg("android", "app.id", ArtRole.POSTER, ArtShape.PORTRAIT, 600, 900)
        assertEquals(grid.url, ArtPick.choose(listOf(grid), listOf(m("android", "app.id")), listOf(match)).poster?.src)
    }

    @Test fun phoneIconIsLastResortAndNeverReplacesExistingTileArt() {
        val image = GameArt().withPhoneIcon("com.example.game")
        assertEquals(ArtRef("/v1/android-icon/com.example.game", 144, 144), image.tile)
        assertEquals(image.tile, image.icon)
        assertTrue(GamePage.render(detail(image), "c").contains("App icon from your Android phone"))
        assertTrue(Html.render(reportData(mapOf(1 to image)), "c").contains(image.tile!!.src))
        for (art in listOf(GameArt(poster = posterRef), GameArt(backdrop = posterRef))) {
            assertEquals(art, art.withPhoneIcon("com.example.game"))
        }
        assertNull(GameArt().withPhoneIcon(null).tile)
    }
}
