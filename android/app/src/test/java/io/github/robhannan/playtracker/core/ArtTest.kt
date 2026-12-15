package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtBudget
import io.github.robhannan.playtracker.core.art.ArtCache
import io.github.robhannan.playtracker.core.art.ArtFileInfo
import io.github.robhannan.playtracker.core.art.ArtFiles
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtJobRow
import io.github.robhannan.playtracker.core.art.ArtMath
import io.github.robhannan.playtracker.core.art.ArtPlanner
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtRow
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtSink
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.ArtRoute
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
import java.time.Duration
import java.time.Instant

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

    @Test fun onlyPublicImageHostsAndUnsignedUrlsAreKept() {
        assertEquals("https://store-images.s-microsoft.com/image/apps.1", ArtUrls.normalize("http://store-images.s-microsoft.com/image/apps.1"))
        assertEquals("https://image.api.playstation.com/a/b.png?x=1", ArtUrls.normalize(" https://IMAGE.api.playstation.com/a/b.png?x=1#frag "))
        for (bad in listOf("https://evil.example.com/a.png", "https://playstation.com.evil.com/a.png", "ftp://image.api.playstation.com/a.png", "file:///etc/passwd",
            "https://user:pw@image.api.playstation.com/a.png", "https://image.api.playstation.com:8443/a.png", "javascript:alert(1)", "", "https://image.api.playstation.com/a.png?X-Amz-Signature=abc",
            "https://img-eshop.cdn.nintendo.net/i/a.jpg?token=zzz", "https://img-eshop.cdn.nintendo.net/i/a.jpg?Expires=1&Signature=2", "https://image.api.playstation.com/" + "a".repeat(600))) {
            assertNull(bad, ArtUrls.normalize(bad))
        }
        assertNull(ArtUrls.normalize(null))
    }

    @Test fun resizingHostsAskForTheRolesWidthAndOthersAreFetchedAsTheyAre() {
        assertEquals("${psn}a.png?w=300", ArtUrls.downloadUrl(psn + "a.png", ArtRole.POSTER))
        assertEquals("${psn}a.png?w=640", ArtUrls.downloadUrl(psn + "a.png", ArtRole.BACKDROP))
        assertEquals("https://store-images.s-microsoft.com/image/apps.1?w=400", ArtUrls.downloadUrl("https://store-images.s-microsoft.com/image/apps.1", ArtRole.LOGO))
        val steam = "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg"
        assertEquals(steam, ArtUrls.downloadUrl(steam, ArtRole.POSTER))
        assertEquals("${psn}a.png?x=1", ArtUrls.downloadUrl(psn + "a.png?x=1", ArtRole.POSTER))
    }

    @Test fun redirectsMustStayOnImageHosts() {
        assertEquals("https://image.api.playstation.com/b.png", ArtUrls.redirectTarget("https://image.api.playstation.com/a.png", "/b.png"))
        assertNull(ArtUrls.redirectTarget("https://image.api.playstation.com/a.png", "https://evil.example.com/b.png"))
        assertNull(ArtUrls.redirectTarget("https://image.api.playstation.com/a.png", null))
    }

    @Test fun sinkKeepsTheLastHintPerKeyAndRoleAndDropsBadUrls() {
        val s = ArtSink()
        s.add(ArtHint("steam", "1", ArtRole.POSTER, "https://cdn.cloudflare.steamstatic.com/a.jpg", ArtShape.PORTRAIT))
        s.add(ArtHint("steam", "1", ArtRole.POSTER, "https://cdn.cloudflare.steamstatic.com/b.jpg", ArtShape.PORTRAIT))
        s.add(ArtHint("steam", "1", ArtRole.LOGO, "https://evil.example.com/l.png", ArtShape.LANDSCAPE))
        val out = s.drain()
        assertEquals(1, out.size); assertTrue(out[0].url.endsWith("b.jpg")); assertEquals(0, s.size)
    }

    @Test fun fileNamesAreStableHashesWithTheRolesExtension() {
        val a = ArtFiles.fileName("steam", "1", ArtRole.POSTER)
        assertEquals(a, ArtFiles.fileName("steam", "1", ArtRole.POSTER))
        assertTrue(Regex("[0-9a-f]{20}-poster\\.jpg").matches(a))
        assertTrue(ArtFiles.fileName("steam", "1", ArtRole.LOGO).endsWith("-logo.png"))
        assertTrue(a != ArtFiles.fileName("steam", "2", ArtRole.POSTER) && a != ArtFiles.fileName("psn", "1", ArtRole.POSTER))
        assertFalse(a.contains("steam"))
    }

    @Test fun imageMath() {
        assertEquals(1, ArtMath.sampleSize(300, 300)); assertEquals(1, ArtMath.sampleSize(500, 300)); assertEquals(2, ArtMath.sampleSize(600, 300))
        assertEquals(8, ArtMath.sampleSize(3840, 400)); assertEquals(1, ArtMath.sampleSize(100, 300))
        assertEquals(300 to 450, ArtMath.target(600, 900, 300)); assertEquals(200 to 100, ArtMath.target(200, 100, 300))
        assertEquals(ArtShape.PORTRAIT, ArtShape.of(300, 450)); assertEquals(ArtShape.SQUARE, ArtShape.of(370, 370)); assertEquals(ArtShape.LANDSCAPE, ArtShape.of(460, 215))
        assertEquals(ArtShape.SQUARE, ArtShape.of(0, 0))
    }

    // ---- choosing art for a merged game ----

    private fun row(src: String, id: String, role: ArtRole, shape: ArtShape, w: Int = 300, h: Int = 450, v: Long = 1) = ArtRow(src, id, role, shape, w, h, v)

    @Test fun mergedGamePrefersPortraitThenSteamThenPsn() {
        val rows = listOf(
            row("psn", "P1", ArtRole.POSTER, ArtShape.SQUARE, 370, 370), row("psn", "P2", ArtRole.POSTER, ArtShape.PORTRAIT, 370, 555),
            row("steam", "5", ArtRole.POSTER, ArtShape.PORTRAIT), row("xbox", "9", ArtRole.POSTER, ArtShape.PORTRAIT),
            row("psn", "P1", ArtRole.BACKDROP, ArtShape.LANDSCAPE, 764, 430), row("steam", "5", ArtRole.BACKDROP, ArtShape.LANDSCAPE, 460, 215),
            row("psn", "P1", ArtRole.LOGO, ArtShape.LANDSCAPE, 370, 98), row("steam", "5", ArtRole.LOGO, ArtShape.LANDSCAPE, 300, 100),
        )
        val a = ArtPick.choose(rows)
        assertTrue(a.poster!!.src.startsWith("/art/steam%7C5/poster.jpg?v="))
        assertTrue("the wider backdrop wins", a.backdrop!!.src.startsWith("/art/psn%7CP1/backdrop.jpg"))
        assertTrue("logos: Steam first", a.logo!!.src.startsWith("/art/steam%7C5/logo.png"))
        assertEquals(a.poster, a.tile)
        // Without a portrait the square wins over a landscape.
        assertTrue(ArtPick.choose(rows.filter { it.shape != ArtShape.PORTRAIT }).poster!!.src.contains("psn%7CP1/poster"))
        // Only a backdrop: the tile uses it.
        val only = ArtPick.choose(listOf(row("steam", "5", ArtRole.BACKDROP, ArtShape.LANDSCAPE, 460, 215)))
        assertNull(only.poster); assertEquals(only.backdrop, only.tile)
        assertNull(ArtPick.choose(emptyList()).tile)
    }

    @Test fun artRoutesRoundTripAndRejectMismatches() {
        val href = ArtRoute.href("psn", "PPSA01230_00", ArtRole.LOGO, 42)
        assertEquals("/art/psn%7CPPSA01230_00/logo.png?v=42", href)
        assertEquals(KeyRef("psn", "PPSA01230_00") to ArtRole.LOGO, ArtRoute.parsePath(href.substringBefore('?')))
        assertEquals(KeyRef("steam", "1") to ArtRole.POSTER, ArtRoute.parsePath("/art/steam|1/poster.jpg"))
        for (bad in listOf("/art/", "/art/steam%7C1", "/art/steam%7C1/", "/art/steam%7C1/poster.png", "/art/steam%7C1/logo.jpg", "/art/steam%7C1/other.jpg", "/art/steam%7C1/poster.jpg/x",
            "/art/%7C1/poster.jpg", "/art/steam%7C%zz/poster.jpg", "/art/steam%7C1/..%2Fx.jpg", "/arts/steam%7C1/poster.jpg")) assertNull(bad, ArtRoute.parsePath(bad))
    }

    // ---- planner ----

    private fun job(id: String, role: ArtRole = ArtRole.POSTER, last: String? = null, status: ArtStatus = ArtStatus.PENDING, tries: Int = 0, next: String? = null, src: String = "steam") =
        ArtJobRow(src, id, role, "https://cdn.cloudflare.steamstatic.com/$id", status, tries, next, last)

    @Test fun plannerOrdersRecentPostersFirstThenRecentLogosAndBackdropsThenOlderPosters() {
        val rows = listOf(
            job("old-poster", last = "2026-01-01"), job("recent-backdrop", ArtRole.BACKDROP, "2026-12-14"), job("recent-logo", ArtRole.LOGO, "2026-12-10"),
            job("recent-poster-b", last = "2026-12-01"), job("recent-poster-a", last = "2026-12-14"), job("never", last = null),
            job("active-logo", ArtRole.LOGO, "2026-06-01"),
        )
        val p = ArtPlanner.plan(rows, now, 20).map { it.sourceGameId }
        assertEquals(listOf("recent-poster-a", "recent-poster-b", "recent-logo", "recent-backdrop", "old-poster", "never", "active-logo"), p)
    }

    @Test fun plannerHonoursTheCountAndLeavesDormantGamesWithPostersOnly() {
        val rows = (1..20).map { job("g$it", last = "2026-12-%02d".format(it)) } + job("dormant-logo", ArtRole.LOGO, "2024-01-01") + job("dormant-backdrop", ArtRole.BACKDROP, null)
        val p = ArtPlanner.plan(rows, now, 8)
        assertEquals(8, p.size); assertEquals("g13", p.last().sourceGameId)
        assertTrue(ArtPlanner.plan(rows, now, 100).none { it.sourceGameId.startsWith("dormant") })
    }

    @Test fun plannerSkipsDownloadedWaitingAndBackedOffRowsAndFullCachesOnlyTakeRecentGames() {
        val rows = listOf(
            job("ok", status = ArtStatus.OK, last = "2026-12-14"),
            job("waiting", status = ArtStatus.FAILED, tries = 2, next = "2026-12-15T22:00:00Z", last = "2026-12-14"),
            job("retry-due", status = ArtStatus.FAILED, tries = 2, next = "2026-12-15T20:00:00Z", last = "2026-12-14"),
            job("none-wait", status = ArtStatus.NONE, next = "2027-01-01T00:00:00Z", last = "2026-12-14"),
            job("old", last = "2026-02-01"),
        )
        assertEquals(listOf("retry-due", "old"), ArtPlanner.plan(rows, now, 10).map { it.sourceGameId })
        assertEquals(listOf("retry-due"), ArtPlanner.plan(rows, now, 10, cacheFull = true).map { it.sourceGameId })
    }

    @Test fun backoffDoublesAndIsCappedAndNoneWaitsAMonth() {
        assertEquals(Duration.ofHours(2), ArtPlanner.backoff(1)); assertEquals(Duration.ofHours(4), ArtPlanner.backoff(2)); assertEquals(Duration.ofHours(16), ArtPlanner.backoff(4))
        assertEquals(Duration.ofDays(7), ArtPlanner.backoff(12)); assertEquals(Duration.ofDays(7), ArtPlanner.backoff(100))
        val r = job("x", tries = 2)
        val (st, tries, next) = ArtPlanner.afterFailure(r, false, now)
        assertEquals(ArtStatus.FAILED, st); assertEquals(3, tries); assertEquals(now.plus(Duration.ofHours(8)).toString(), next)
        val (st2, t2, n2) = ArtPlanner.afterFailure(r, true, now)
        assertEquals(ArtStatus.NONE, st2); assertEquals(0, t2); assertEquals(now.plus(Duration.ofDays(30)).toString(), n2)
    }

    @Test fun budgetStopsAtTheImageCountOrTheByteCapAndShrinksWithTheRunsOwnTraffic() {
        val b = ArtBudget()
        assertTrue(b.allows(0, 0)); assertTrue(b.allows(7, 399_999)); assertFalse(b.allows(8, 0)); assertFalse(b.allows(3, 400_000))
        assertEquals(400_000, b.forRun(0).maxBytes)
        assertEquals(150_000, b.forRun(750_000).maxBytes)     // a PSN fetch run
        assertEquals(0, b.forRun(2_000_000).maxBytes)
        assertEquals(400_000, b.forRun(-1).maxBytes)
        // Worst case a run stays under 1 MB: sources 750 KB + art cap 150 KB.
        assertTrue(750_000 + b.forRun(750_000).maxBytes <= 1_000_000)
    }

    // ---- cache eviction ----

    private fun f(n: String, bytes: Long, mtime: Long, recent: Boolean = false) = ArtFileInfo(n, bytes, mtime, recent)

    @Test fun evictionDropsLeastRecentlyShownFirstAndNeverRecentGames() {
        val files = listOf(f("a", 10, 100), f("b", 10, 50), f("c", 10, 10, recent = true), f("d", 10, 200), f("e", 10, 75))
        assertTrue("under the cap nothing goes", ArtCache.evict(files, 50).isEmpty())
        // Cap 40: 50 bytes total, target 80% = 32 -> drop until <= 32: b (50), e (75) leave 30.
        assertEquals(listOf("b", "e"), ArtCache.evict(files, 40).map { it.name })
        // Recent files alone over the cap: nothing evictable.
        assertTrue(ArtCache.evict(listOf(f("r1", 30, 1, true), f("r2", 30, 2, true)), 40).isEmpty())
        assertTrue(ArtCache.isFull(ArtCache.CAP_BYTES) && !ArtCache.isFull(ArtCache.CAP_BYTES / 2))
    }

    @Test fun recentMeansPlayedWithin30Days() {
        assertTrue(ArtPlanner.isRecent("2026-11-16", now)); assertFalse(ArtPlanner.isRecent("2026-11-01", now)); assertFalse(ArtPlanner.isRecent(null, now)); assertFalse(ArtPlanner.isRecent("junk", now))
    }

    // ---- the route ----

    private val token = "ab".repeat(32)
    private val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}")
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
    private val asked = ArrayList<Pair<KeyRef, ArtRole>>()
    private val web = WebHooks(
        page = { "<html>report</html>" }, resolve = { 0 },
        art = { k, r -> asked.add(k to r); if (k.sourceGameId == "1" && r == ArtRole.POSTER) ArtBlob(jpeg, r.contentType) else null },
    )

    private fun get(path: String, headers: Map<String, String> = emptyMap(), w: WebHooks? = web): Response {
        val raw = buildString { append("GET $path HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n"); headers.forEach { (k, v) -> append("$k: $v\r\n") }; append("\r\n") }
        return ReceiverLogic.handle(ByteArrayInputStream(raw.toByteArray()), { token }, { IngestResult(0, 0) }, w)
    }

    @Test fun artNeedsTheSessionCookieAndNeverTheTokenInTheAddress() {
        assertEquals(401, get("/art/steam%7C1/poster.jpg").status)
        assertEquals(401, get("/art/steam%7C1/poster.jpg?t=$token").status)
        assertEquals(401, get("/art/steam%7C1/poster.jpg", mapOf("Cookie" to "${ReceiverLogic.COOKIE}=nope")).status)
        assertEquals(401, get("/art/steam%7C1/poster.jpg", mapOf("Authorization" to "Bearer $token")).status)
        assertTrue("no lookup before auth", asked.isEmpty())
    }

    @Test fun artIsServedAsBytesWithPrivateDayLongCaching() {
        val r = get("/art/steam%7C1/poster.jpg?v=5", cookie)
        assertEquals(200, r.status); assertEquals("image/jpeg", r.contentType)
        val wire = r.serialize()
        val head = String(wire, 0, wire.size - jpeg.size, Charsets.ISO_8859_1)
        assertTrue(head, head.contains("Cache-Control: private, max-age=86400"))
        assertTrue(head.contains("Content-Length: ${jpeg.size}") && head.contains("X-Content-Type-Options: nosniff"))
        assertTrue(wire.copyOfRange(wire.size - jpeg.size, wire.size).contentEquals(jpeg))
        assertEquals(KeyRef("steam", "1") to ArtRole.POSTER, asked.single())
    }

    @Test fun missingOrMalformedArtIs404() {
        assertEquals(404, get("/art/steam%7C2/poster.jpg", cookie).status)       // no file
        assertEquals(404, get("/art/steam%7C1/logo.png", cookie).status)        // no such role stored
        assertEquals(404, get("/art/steam%7C1/poster.png", cookie).status)       // wrong extension
        assertEquals(404, get("/art/nonsense", cookie).status)
        assertEquals(404, get("/art/steam%7C1/poster.jpg", cookie, WebHooks(page = { "" }, resolve = { 0 })).status)   // art not wired in
        assertEquals(404, get("/art/steam%7C1/poster.jpg", cookie, null).status)
    }

    @Test fun pagesAllowOnlyOwnImagesAndNothingElse() {
        val csp = get("/", cookie).headers.first { it.first == "Content-Security-Policy" }.second
        assertTrue(csp, csp.contains("img-src 'self'") && csp.contains("default-src 'none'"))
        assertFalse(csp.contains("img-src *") || csp.contains("data:") || csp.contains("http"))
        val g = ReceiverLogic.handle(ByteArrayInputStream("GET /game/steam%7C1 HTTP/1.1\r\nHost: x\r\nCookie: ${cookie["Cookie"]}\r\n\r\n".toByteArray()), { token }, { IngestResult(0, 0) },
            WebHooks(page = { "" }, resolve = { 0 }, game = { _, _ -> "<html>g</html>" }))
        assertTrue(g.headers.first { it.first == "Content-Security-Policy" }.second.contains("img-src 'self'"))
    }

    // ---- pages ----

    private val posterRef = ArtRef("/art/steam%7C1/poster.jpg?v=1", 300, 450)
    private fun reportData(art: Map<Int, GameArt>): ReportData {
        val g = ReportGame(1, "Hades <II>", listOf(ReportKey("steam", "1", "exact")))
        return ReportData(
            Instant.parse("2026-12-15T21:10:00Z"), listOf(g), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(),
            listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), emptyList(), emptyList(), art,
        )
    }

    @Test fun reportShowsPostersWhenCachedAndMonogramsOtherwise() {
        val with = Html.render(reportData(mapOf(1 to GameArt(poster = posterRef))), "c")
        assertTrue(with.contains("<img class=\"tile art steam\" src=\"/art/steam%7C1/poster.jpg?v=1\" width=\"42\" height=\"62\" loading=\"lazy\""))
        assertTrue("alt is the escaped name", with.contains("alt=\"Hades &lt;II&gt;\""))
        assertEquals("a row and a card", 2, Regex("<img class=\"tile art").findAll(with).count())
        assertFalse(with.contains("aria-hidden=\"true\">H</span>"))
        val without = Html.render(reportData(emptyMap()), "c")
        assertFalse(without.contains("<img class=\"tile")); assertTrue(without.contains("class=\"tile steam\" aria-hidden=\"true\">H"))
        // Without a poster the wide image is the tile.
        val wide = Html.render(reportData(mapOf(1 to GameArt(backdrop = ArtRef("/art/steam%7C1/backdrop.jpg?v=1", 460, 215)))), "c")
        assertTrue(wide.contains("backdrop.jpg"))
        assertFalse("logos are not used on the report", Html.render(reportData(mapOf(1 to GameArt(logo = ArtRef("/art/steam%7C1/logo.png?v=1", 300, 100)))), "c").contains("logo.png"))
        assertFalse("nothing external", with.contains("http://") || Regex("src=\"https?:").containsMatchIn(with))
    }

    private fun detail(art: GameArt?) = GameDetail(
        Instant.parse("2026-12-16T12:00:00Z"), ReportGame(1, "Hades II", listOf(ReportKey("steam", "1", "exact"))),
        listOf(ReportTotal(1, "steam", 100, 60, null, "2026-12-15", "2026-12-01")), listOf(ReportDay(1, "steam", "2026-12-15", 60, true)), emptyList(), 0, emptyList(), art,
    )

    @Test fun detailHeaderUsesBackdropPosterAndLogoWhenAvailable() {
        val full = GamePage.render(detail(GameArt(posterRef, ArtRef("/art/steam%7C1/backdrop.jpg?v=1", 460, 215), ArtRef("/art/steam%7C1/logo.png?v=1", 300, 100))), "c")
        assertTrue(full.contains("class=\"band steam hasbd\""))
        assertTrue(full.contains("<img class=\"bdimg\" src=\"/art/steam%7C1/backdrop.jpg?v=1\" width=\"460\" height=\"215\" alt=\"\" aria-hidden=\"true\" loading=\"lazy\""))
        assertTrue(full.contains("<img class=\"tile art big steam\" src=\"/art/steam%7C1/poster.jpg?v=1\" width=\"120\" height=\"180\""))
        assertTrue("the logo is the heading, named by alt", full.contains("<h1 class=\"logoh\"><img class=\"logo\" src=\"/art/steam%7C1/logo.png?v=1\"") && full.contains("alt=\"Hades II\"></h1>"))
        assertFalse(full.contains("<h1>Hades II</h1>"))
        assertTrue("the page title stays", full.contains("<title>Hades II - Play Tracker</title>"))
    }

    @Test fun detailHeaderFallsBackToTextTitleAndMonogram() {
        val none = GamePage.render(detail(null), "c")
        assertTrue(none.contains("<h1>Hades II</h1>") && none.contains("class=\"tile big steam\" aria-hidden=\"true\">H"))
        assertFalse(none.contains("<img")); assertFalse(none.contains("class=\"band steam hasbd\""))
        // A logo without a backdrop still gets the dark band and the poster falls back to the monogram.
        val logoOnly = GamePage.render(detail(GameArt(logo = ArtRef("/art/steam%7C1/logo.png?v=1", 300, 100))), "c")
        assertTrue(logoOnly.contains("class=\"band steam hasbd\"") && !logoOnly.contains("bdimg\" src") && logoOnly.contains("aria-hidden=\"true\">H"))
        // A square poster keeps its own shape rather than being stretched to 2:3.
        val sq = GamePage.render(detail(GameArt(poster = ArtRef("/art/steam%7C1/poster.jpg?v=1", 370, 370))), "c")
        assertTrue(sq.contains("width=\"150\" height=\"150\""))
        assertNotNull(sq)
    }
}
