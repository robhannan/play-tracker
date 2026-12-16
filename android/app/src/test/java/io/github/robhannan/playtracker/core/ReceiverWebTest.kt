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
        game = { k, c -> asked.add(k); pageCsrf = c; if (k.sourceGameId == "1") "<html>game</html>" else null },
    )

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
}
