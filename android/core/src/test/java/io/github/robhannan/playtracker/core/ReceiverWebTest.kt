package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ReportLink
import io.github.robhannan.playtracker.core.report.ResolveAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URI

class ReceiverWebTest {
    private val token = "ab".repeat(32)
    private val session = ReceiverLogic.sessionValue(token)
    private val csrf = ReceiverLogic.csrfValue(token)
    private val resolved = ArrayList<List<ResolveAction>>()
    private var pageCsrf: String? = null
    private val web = WebHooks(
        page = { c -> pageCsrf = c; "<html>report</html>" },
        resolve = { a -> resolved.add(a); a.size },
    )

    private fun req(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method $path HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (b != null) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    private fun handle(raw: ByteArray, tok: String? = token, w: WebHooks? = web) =
        ReceiverLogic.handle(ByteArrayInputStream(raw), { tok }, { IngestResult(0, 0) }, w)

    private fun header(r: Response, name: String) = r.headers.firstOrNull { it.first.equals(name, true) }?.second
    private val action = """{"action":"split","a":{"source":"psn","source_game_id":"A"}}"""
    private val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=$session")
    private val sameOrigin = mapOf("Origin" to "http://192.168.1.40:8473", "X-CSRF" to csrf)

    @Test fun thumbnailLookupRequiresAuthAndAValidGameId() {
        val ids = mutableListOf<Long>()
        val hooks = WebHooks(web.page, web.resolve, artOptions = { id, role ->
            ids.add(id)
            listOf(io.github.robhannan.playtracker.core.art.ImageChoice(id, role, io.github.robhannan.playtracker.core.report.ArtRef("grid", 920, 430)))
        })
        fun lookup(headers: Map<String, String>, body: String = "42") =
            handle(req("POST", "/v1/thumbnails", headers, body), w = hooks)
        assertEquals(401, lookup(emptyMap()).status)
        assertEquals(403, lookup(cookie).status)
        assertEquals(400, lookup(cookie + sameOrigin, "0").status)
        assertEquals("grid", org.json.JSONObject(lookup(cookie + sameOrigin).body).getJSONArray("images").getString(0))
        fun options(role: String) = handle(req("POST", "/v1/art-options", cookie + sameOrigin,
            """{"sgdbId":42,"role":"$role"}"""), w = hooks)
        assertEquals(400, options("invalid").status)
        val option = org.json.JSONObject(options("poster").body).getJSONArray("images").getJSONObject(0)
        assertEquals("poster", option.getString("role"))
        assertEquals(920, option.getInt("width"))
        assertEquals(listOf(42L, 42L), ids)
    }

    @Test fun discoverRequiresReportAuthenticationAndCsrfBeforeReadingOrDismissing() {
        val calls = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, discover = { calls.add(it); "<h3>Popular now</h3>" })
        val body = """{"dismiss":19}"""
        fun post(headers: Map<String, String>) = handle(req("POST", "/v1/discover", headers, body), w = hooks)
        assertEquals(401, post(emptyMap()).status)
        assertEquals(403, post(cookie).status)
        assertTrue(calls.isEmpty())
        assertEquals("<h3>Popular now</h3>", org.json.JSONObject(post(cookie + sameOrigin).body).getString("html"))
        assertEquals(listOf(body), calls)
    }

    @Test fun bulkPlayedRequiresAuthAndSameOrigin() {
        val calls = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, bulkPlayed = { calls.add(it); """{"stored":2}""" })
        val body = """{"save":[{"id":7,"platforms":[8]}]}"""
        fun post(headers: Map<String, String>) = handle(req("POST", "/v1/played/bulk", headers, body), w = hooks)
        assertEquals(401, post(emptyMap()).status)
        assertEquals(403, post(cookie).status)
        assertTrue(calls.isEmpty())
        val ok = post(cookie + sameOrigin)
        assertEquals(200, ok.status)
        assertEquals(2, org.json.JSONObject(ok.body).getInt("stored"))
        assertEquals(listOf(body), calls)
    }

    @Test fun toolbarSearchRequiresAuthAndValidatesTitles() {
        val terms = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, gameSearch = { terms.add(it); "<button>Hit</button>" })
        fun post(headers: Map<String, String>, title: String = " Game ") =
            handle(req("POST", "/v1/search", headers, """{"title":"$title"}"""), w = hooks)
        assertEquals(401, post(emptyMap()).status)
        assertEquals(403, post(cookie).status)
        assertEquals(400, post(cookie + sameOrigin, " ").status)
        assertTrue(terms.isEmpty())
        assertEquals("<button>Hit</button>", org.json.JSONObject(post(cookie + sameOrigin).body).getString("html"))
        assertEquals(listOf("Game"), terms)
    }

    @Test fun searchChecksAuthBeforeCallingIgdbAndEscapesResults() {
        val terms = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, wantSearch = {
            terms.add(it)
            listOf(io.github.robhannan.playtracker.core.igdb.IgdbCandidate(7, "<img onerror=bad>", 2001, emptySet(), 0, true, "co7"))
        })
        fun post(headers: Map<String, String>, title: String = " Game ") =
            handle(req("POST", "/v1/want/search", headers, """{"title":"$title"}"""), w = hooks)
        assertEquals(401, post(emptyMap()).status)
        assertEquals(403, post(cookie).status)
        assertEquals(400, post(cookie + sameOrigin, " ").status)
        val response = post(cookie + sameOrigin)
        assertEquals(200, response.status)
        val html = org.json.JSONObject(response.body).getString("html")
        assertTrue(html.contains("&lt;img onerror=bad&gt;"))
        assertFalse(html.contains("<img onerror=bad>"))
        assertTrue(html.contains("co7.jpg"))
        assertTrue(html.contains("data-choice="))
        assertEquals(listOf("Game"), terms)
    }

    @Test fun continuePlayingRequiresAnAuthenticatedGameDecision() {
        val saved = mutableListOf<Boolean>()
        val hooks = WebHooks(web.page, web.resolve, continueChoice = { saved.add(it.drop) })
        fun post(headers: Map<String, String>, game: String = "/game/steam%7C1") =
            handle(req("POST", "/v1/continue", headers, """{"game":"$game","drop":true}"""), w = hooks).status
        assertEquals(401, post(emptyMap()))
        assertEquals(403, post(cookie))
        assertEquals(400, post(cookie + sameOrigin, "/game/invalid"))
        assertEquals(200, post(cookie + sameOrigin))
        assertEquals(listOf(true), saved)
    }

    @Test fun movingSavedGamesRequiresAuthenticationAndAnExplicitDestination() {
        val edits = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, wantMove = { edits.add(it.move) })
        fun post(headers: Map<String, String>, body: String = """{"move":"14","before":null}""") =
            handle(req("POST", "/v1/want/move", headers, body), w = hooks).status
        assertEquals(401, post(emptyMap()))
        assertEquals(403, post(cookie))
        assertEquals(400, post(cookie + sameOrigin, """{"move":"14"}"""))
        assertEquals(400, post(cookie + sameOrigin, """{"move":"14","before":"14"}"""))
        assertEquals(200, post(cookie + sameOrigin))
        assertEquals(listOf("14"), edits)
    }

    @Test fun wantToPlayRequiresAnAuthenticatedWriteAndValidTitle() {
        val edits = mutableListOf<String>()
        val hooks = WebHooks(web.page, web.resolve, wantChoice = { edits.add(it.title) })
        fun post(headers: Map<String, String>, title: String = "Hades") =
            handle(req("POST", "/v1/want", headers, """{"title":"$title","add":true}"""), w = hooks).status
        assertEquals(401, post(emptyMap()))
        assertEquals(403, post(cookie))
        assertEquals(400, post(cookie + sameOrigin, " "))
        assertEquals(200, post(cookie + sameOrigin))
        assertEquals(listOf("Hades"), edits)
    }

    @Test fun withoutAnyTokenThePageIs401AndHasNoData() {
        val r = handle(req("GET", "/"))
        assertEquals(401, r.status)
        assertTrue(r.contentType.startsWith("text/html"))
        assertTrue(r.body.contains("access link"))
        assertFalse(r.body.contains("<html>report</html>"))
        assertNull(pageCsrf)
        assertNull(header(r, "Set-Cookie"))
    }

    @Test fun tailscaleQrSignsInAndRedirectsToTheReportOnTheSameHost() {
        val host = ReportLink.tailscaleHost("shield.example.ts.net")!!
        val link = URI(QrDecoder.decode(ReportLink.qr(host, 8473, token)!!))
        val login = handle("GET /?${link.rawQuery} HTTP/1.1\r\nHost: ${link.authority}\r\n\r\n".toByteArray())
        assertEquals(303, login.status)
        assertEquals("/", header(login, "Location"))
        val setCookie = header(login, "Set-Cookie")!!
        assertFalse(setCookie.contains("Domain=", ignoreCase = true))
        val request = "GET / HTTP/1.1\r\nHost: ${link.authority}\r\nCookie: ${setCookie.substringBefore(';')}\r\n\r\n"
        assertEquals("<html>report</html>", handle(request.toByteArray()).body)
    }

    @Test fun aWrongTokenIs401AndSetsNoCookie() {
        val r = handle(req("GET", "/?t=" + "cd".repeat(32)))
        assertEquals(401, r.status)
        assertNull(header(r, "Set-Cookie")); assertNull(pageCsrf)
        assertEquals(401, handle(req("GET", "/?t=")).status)
        assertEquals(401, handle(req("GET", "/?x=$token")).status)
    }

    @Test fun theRightTokenSetsAnHttpOnlyStrictCookieAndRedirectsToACleanAddress() {
        val r = handle(req("GET", "/?t=$token"))
        assertEquals(303, r.status)
        assertEquals("/", header(r, "Location"))
        val c = header(r, "Set-Cookie")!!
        assertTrue(c.startsWith("${ReceiverLogic.COOKIE}=$session"))
        assertTrue(c.contains("HttpOnly") && c.contains("SameSite=Lax") && c.contains("Path=/"))
        assertFalse("the cookie is not the token", c.contains(token))
        assertFalse(r.body.contains(token))
        assertNull("the page is not served on the token URL", pageCsrf)
    }

    @Test fun theCookieOpensThePageAndGivesItsCsrfValue() {
        val r = handle(req("GET", "/", cookie))
        assertEquals(200, r.status)
        assertEquals("<html>report</html>", r.body)
        assertEquals(csrf, pageCsrf)
        assertTrue(header(r, "Content-Security-Policy")!!.contains("default-src 'none'"))
        assertEquals(401, handle(req("GET", "/", mapOf("Cookie" to "${ReceiverLogic.COOKIE}=nope"))).status)
        assertEquals("a cookie from before a token change stops working", 401, handle(req("GET", "/", cookie), tok = "ff".repeat(32)).status)
        assertEquals("the raw token is not a session", 401, handle(req("GET", "/", mapOf("Cookie" to "${ReceiverLogic.COOKIE}=$token"))).status)
    }

    @Test fun theTokenInTheUrlIsIgnoredWhenTheCookieIsGoodAndTheTokenIsStale() {
        assertEquals(200, handle(req("GET", "/?t=old", cookie)).status)
    }

    @Test fun withoutWebHooksSlashIsStill404() {
        assertEquals(404, handle(req("GET", "/"), w = null).status)
        assertEquals(404, handle(req("POST", "/v1/resolve", body = "{}"), w = null).status)
    }

    @Test fun resolveWithABearerTokenNeedsNoCsrf() {
        val r = handle(req("POST", "/v1/resolve", mapOf("Authorization" to "Bearer $token"), action))
        assertEquals(200, r.status); assertEquals("""{"stored":1}""", r.body)
        assertEquals(listOf(ResolveAction.Split(listOf(io.github.robhannan.playtracker.core.report.KeyRef("psn", "A")), true)), resolved.single())
    }

    @Test fun resolveWithTheCookieNeedsSameOriginAndTheCsrfValue() {
        val ok = handle(req("POST", "/v1/resolve", cookie + sameOrigin, action))
        assertEquals(200, ok.status)
        assertEquals(1, resolved.size)

        fun rejected(extra: Map<String, String>) {
            val before = resolved.size
            val r = handle(req("POST", "/v1/resolve", cookie + extra, action))
            assertEquals(403, r.status)
            assertEquals(before, resolved.size)
        }
        rejected(mapOf("Origin" to "http://192.168.1.40:8473"))                                    // no CSRF value
        rejected(mapOf("Origin" to "http://192.168.1.40:8473", "X-CSRF" to "wrong"))
        rejected(mapOf("Origin" to "http://evil.example", "X-CSRF" to csrf))                      // another site
        rejected(mapOf("Origin" to "http://192.168.1.40:9999", "X-CSRF" to csrf))                  // another port
        rejected(mapOf("Origin" to "null", "X-CSRF" to csrf))
        rejected(mapOf("X-CSRF" to csrf))                                                          // neither Origin nor Referer
        // a same-origin Referer is enough when there's no Origin
        assertEquals(200, handle(req("POST", "/v1/resolve", cookie + mapOf("Referer" to "http://192.168.1.40:8473/", "X-CSRF" to csrf), action)).status)
    }

    @Test fun resolveWithoutAuthIs401() {
        assertEquals(401, handle(req("POST", "/v1/resolve", emptyMap(), action)).status)
        assertEquals(401, handle(req("POST", "/v1/resolve", mapOf("Authorization" to "Bearer nope"), action)).status)
        assertEquals(401, handle(req("POST", "/v1/resolve", sameOrigin, action)).status)   // CSRF value alone is not a credential
        assertEquals(0, resolved.size)
    }

    @Test fun badResolveBodiesAre400WithAMessage() {
        val auth = mapOf("Authorization" to "Bearer $token")
        val r = handle(req("POST", "/v1/resolve", auth, """{"action":"explode"}"""))
        assertEquals(400, r.status); assertTrue(r.body.contains("action must be"))
        assertEquals(400, handle(req("POST", "/v1/resolve", auth, "nope")).status)
        val big = handle("POST /v1/resolve HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\nContent-Length: 999999\r\n\r\nx".toByteArray())
        assertEquals(413, big.status)
        assertEquals(411, handle(req("POST", "/v1/resolve", auth)).status)
        assertEquals(0, resolved.size)
    }

    @Test fun anInvalidKeyFromTheHookIs400() {
        val w = WebHooks({ "" }, { throw InvalidObservation("unknown game key") })
        val r = handle(req("POST", "/v1/resolve", mapOf("Authorization" to "Bearer $token"), action), w = w)
        assertEquals(400, r.status); assertTrue(r.body.contains("unknown game key"))
    }

    // ---- GET /game/<key> ----

    private val asked = ArrayList<io.github.robhannan.playtracker.core.report.KeyRef>()
    private val gameWeb = WebHooks(
        page = { "<html>report</html>" }, resolve = { 0 },
        achievements = { k -> if (k.sourceGameId == "1") "list" else null },
        game = { k, c -> asked.add(k); pageCsrf = c; if (k.sourceGameId == "1") "<html>game</html>" else null },
    )

    @Test fun achievementPageUsesTheGameSessionAndKey() {
        val path = "/game/steam%7C1/achievements"
        assertEquals(401, handle(req("GET", path), w = gameWeb).status)
        val ok = handle(req("GET", path, cookie), w = gameWeb)
        assertEquals(200, ok.status)
        assertEquals("list", ok.body)
        assertNotNull(header(ok, "Content-Security-Policy"))
        assertEquals(404, handle(req("GET", "/game/steam%7C404/achievements", cookie), w = gameWeb).status)
    }

    @Test fun theGamePageNeedsTheCookieAndAnswers401WithoutOne() {
        val path = "/game/steam%7C1"
        val ok = handle(req("GET", path, cookie), w = gameWeb)
        assertEquals(200, ok.status); assertEquals("<html>game</html>", ok.body)
        assertEquals(listOf(io.github.robhannan.playtracker.core.report.KeyRef("steam", "1")), asked)
        assertEquals(csrf, pageCsrf)
        assertTrue(ok.contentType.startsWith("text/html"))
        assertTrue(header(ok, "Content-Security-Policy")!!.contains("default-src 'none'"))
        assertEquals("nosniff", header(ok, "X-Content-Type-Options")); assertEquals("DENY", header(ok, "X-Frame-Options"))
        assertEquals("no-referrer", header(ok, "Referrer-Policy"))
        asked.clear()
        for (h in listOf(emptyMap(), mapOf("Cookie" to "${ReceiverLogic.COOKIE}=nope"), mapOf("Cookie" to "${ReceiverLogic.COOKIE}=$token"))) {
            val r = handle(req("GET", path, h), w = gameWeb)
            assertEquals(401, r.status); assertFalse(r.body.contains("game")); assertNull(header(r, "Set-Cookie"))
        }
        // the token in the address is not a credential here (the report's own link sets the cookie)
        assertEquals(401, handle(req("GET", "$path?t=$token"), w = gameWeb).status)
        assertEquals("a cookie from before a token change", 401, handle(req("GET", path, cookie), tok = "ff".repeat(32), w = gameWeb).status)
        assertEquals(401, handle(req("GET", "/game/nonsense"), w = gameWeb).status)   // unauthenticated: same page for any address
        assertTrue("no data lookup without auth", asked.isEmpty())
    }

    @Test fun anUnknownOrMalformedGameKeyIsA404PageWithALinkBackAndNoData() {
        for (p in listOf("/game/steam%7C404", "/game/", "/game/steam", "/game/steam%7C", "/game/%zz", "/game/a%7C1/b", "/game/steam%7C%C3")) {
            val r = handle(req("GET", p, cookie), w = gameWeb)
            assertEquals(p, 404, r.status)
            assertTrue(r.contentType.startsWith("text/html"))
            assertTrue(r.body.contains("href=\"/\"") && r.body.contains("Back to report"))
            assertFalse(r.body.contains("<html>game</html>"))
            assertNotNull(header(r, "Content-Security-Policy"))
        }
        assertEquals(404, handle(req("GET", "/game/steam%7C1", cookie), w = web).status)   // hooks without a game page
        assertEquals(404, handle(req("GET", "/game/steam%7C1", cookie), w = null).status)
        assertEquals(404, handle(req("POST", "/game/steam%7C1", cookie + sameOrigin, "{}"), w = gameWeb).status)
    }

    @Test fun cookieAndQueryParsing() {
        assertEquals("v", ReceiverLogic.cookie("a=1; b=v; c=3", "b"))
        assertNull(ReceiverLogic.cookie("a=1", "b")); assertNull(ReceiverLogic.cookie(null, "b"))
        assertEquals("x y", ReceiverLogic.queryParam("/?t=x%20y&u=1", "t"))
        assertNull(ReceiverLogic.queryParam("/?tt=1", "t")); assertNull(ReceiverLogic.queryParam("/", "t"))
    }

    @Test fun theOtherEndpointsAreUnchanged() {
        assertEquals(200, handle(req("GET", "/v1/health")).status)
        assertEquals(404, handle(req("GET", "/nope", cookie)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", emptyMap(), "[]")).status)
    }

    @Test fun theResponseCarriesItsHeaders() {
        val text = String(handle(req("GET", "/?t=$token")).serialize(), Charsets.ISO_8859_1)
        assertTrue(text.startsWith("HTTP/1.1 303 See Other\r\n"))
        assertTrue(text.contains("Location: /\r\n") && text.contains("Cache-Control: no-store\r\n"))
    }

    // ---- favicon ----

    @Test fun theFaviconIsServedToAnyoneWithNoDataAndACacheHeader() {
        for (r in listOf(handle(req("GET", "/favicon.svg")), handle(req("GET", "/favicon.svg"), tok = null), handle(req("GET", "/favicon.svg", mapOf("Cookie" to "${ReceiverLogic.COOKIE}=wrong"))))) {
            assertEquals(200, r.status)
            assertEquals("image/svg+xml", r.contentType)
            assertEquals("public, max-age=604800", r.cacheControl)
            assertEquals("nosniff", header(r, "X-Content-Type-Options")); assertEquals("no-referrer", header(r, "Referrer-Policy"))
            assertTrue(header(r, "Content-Security-Policy")!!.startsWith("default-src 'none'"))
            assertNull(header(r, "Set-Cookie"))
            assertTrue(r.body.startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\">") && r.body.endsWith("</svg>"))
            assertFalse("a constant, nothing of ours in it", r.body.contains(token) || r.body.contains(session) || r.body.contains("<script") || r.body.contains("href"))
            assertTrue(String(r.serialize(), Charsets.UTF_8).contains("Content-Type: image/svg+xml\r\n"))
        }
    }

    @Test fun onlyAGetOfTheExactPathServesTheFaviconAndOnlyWhereThePagesAre() {
        assertEquals(404, handle(req("POST", "/favicon.svg", body = "{}")).status)
        assertEquals(404, handle(req("GET", "/favicon.ico")).status)
        assertEquals(404, handle(req("GET", "/favicon.svg/x")).status)
        assertEquals(404, handle(req("GET", "/favicon.svg"), w = null).status)
    }

    @Test fun everyPageThePageServerBuildsLinksTheFavicon() {
        val link = "<link rel=\"icon\" type=\"image/svg+xml\" href=\"/favicon.svg\"><link rel=\"manifest\" href=\"/manifest.webmanifest\">"
        assertEquals(link, io.github.robhannan.playtracker.core.report.Favicon.LINK)
        assertTrue(io.github.robhannan.playtracker.core.report.Html.unauthorized().contains(link))
        assertTrue(io.github.robhannan.playtracker.core.report.Html.notFound().contains(link))
        // the 401 page the receiver sends, with the page's CSP: its own origin is allowed for images, so the icon loads
        val r = handle(req("GET", "/"))
        assertTrue(r.body.contains(link))
        assertTrue(header(r, "Content-Security-Policy")!!.contains("img-src https://cdn2.steamgriddb.com") && header(r, "Content-Security-Policy")!!.contains("'self'"))
    }

    @Test fun theFaviconMatchesTheBrandMarkAndReadsOnLightAndDarkTabBars() {
        val svg = io.github.robhannan.playtracker.core.report.Favicon.SVG
        val brand = java.io.File("../../brand/playd-icon.svg").takeIf { it.isFile } ?: java.io.File("../brand/playd-icon.svg").takeIf { it.isFile }
        if (brand != null) {
            // the same shapes as the brand file (the paths and circles), only the colours moved into classes
            for (d in Regex(" d=\"([^\"]+)\"").findAll(brand.readText()).map { it.groupValues[1] }) assertTrue(d, svg.contains(" d=\"$d\""))
        }
        assertTrue(svg.contains("fill:#5135a4") && svg.contains("@media (prefers-color-scheme:dark)") && svg.contains("fill:#a08efe"))
        assertFalse(svg.contains("var(--"))
    }

    // ---- web app manifest ----

    @Test fun theManifestIsServedToAnyoneAndMakesTheReportInstallable() {
        for (r in listOf(handle(req("GET", "/manifest.webmanifest")), handle(req("GET", "/manifest.webmanifest"), tok = null))) {
            assertEquals(200, r.status)
            assertEquals("application/manifest+json", r.contentType)
            assertEquals("public, max-age=86400", r.cacheControl)
            assertEquals("nosniff", header(r, "X-Content-Type-Options"))
            assertNull(header(r, "Set-Cookie"))
            assertFalse(r.body.contains(token) || r.body.contains(session))
            val m = org.json.JSONObject(r.body)
            assertEquals("Playd", m.getString("name")); assertEquals("/", m.getString("start_url")); assertEquals("standalone", m.getString("display"))
            val icons = m.getJSONArray("icons")
            assertEquals(listOf("192x192 any", "192x192 maskable", "512x512 any", "512x512 maskable"),
                (0 until icons.length()).map { icons.getJSONObject(it).let { i -> i.getString("sizes") + " " + i.getString("purpose") } })
            for (i in 0 until icons.length()) assertEquals(200, handle(req("GET", icons.getJSONObject(i).getString("src")), tok = null).status)
        }
        // the pages' policy lets the browser fetch it
        assertTrue(header(handle(req("GET", "/")), "Content-Security-Policy")!!.contains("manifest-src 'self'"))
    }

    @Test fun platformLogosAreBundledAndOnlyServedOnExactGetPaths() {
        val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }.newDocumentBuilder()
        for (path in io.github.robhannan.playtracker.core.report.PlayedPlatforms.logoPaths) {
            val response = handle(req("GET", path), tok = null)
            assertEquals(path, 200, response.status)
            if (path.endsWith(".png")) {
                assertEquals("image/png", response.contentType)
                assertEquals("PNG", String(response.bytes!!, 1, 3))
            } else {
                assertEquals("image/svg+xml", response.contentType)
                val root = xml.parse(response.body.byteInputStream()).documentElement
                assertEquals(path, "svg", root.localName)
                assertFalse(response.body.contains("<script"))
            }
            assertTrue(header(response, "Content-Security-Policy")!!.contains("default-src 'none'"))
            assertEquals("nosniff", header(response, "X-Content-Type-Options"))
        }
        assertEquals(404, handle(req("GET", "/platforms/404.svg")).status)
        assertEquals(404, handle(req("GET", "/platforms/41.svg"), w = null).status)
        assertEquals(404, handle(req("POST", "/platforms/41.svg", body = "{}")).status)
    }

    @Test fun theManifestIconsArePngsOfTheSizesItStates() {
        for ((path, size) in listOf("/app-icon-192.png" to 192, "/app-icon-512.png" to 512, "/app-icon-maskable-192.png" to 192, "/app-icon-maskable-512.png" to 512)) {
            val r = handle(req("GET", path), tok = null)
            assertEquals(200, r.status); assertEquals("image/png", r.contentType); assertNull(header(r, "Set-Cookie"))
            val b = r.bytes!!
            assertEquals("PNG signature", listOf(0x89, 0x50, 0x4e, 0x47), b.take(4).map { it.toInt() and 0xff })
            val w = java.nio.ByteBuffer.wrap(b, 16, 8)
            assertEquals(size, w.int); assertEquals(size, w.int)
        }
    }

    @Test fun onlyAGetOfTheExactPathsServesTheManifestAndIconsAndOnlyWhereThePagesAre() {
        assertEquals(404, handle(req("POST", "/manifest.webmanifest", body = "{}")).status)
        assertEquals(404, handle(req("GET", "/manifest.json")).status)
        assertEquals(404, handle(req("GET", "/app-icon-256.png")).status)
        assertEquals(404, handle(req("GET", "/app-icon-192.png/x")).status)
        assertEquals(404, handle(req("GET", "/manifest.webmanifest"), w = null).status)
    }
}
