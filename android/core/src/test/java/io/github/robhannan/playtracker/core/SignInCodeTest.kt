package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.setup.SignInCode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant

class SignInCodeTest {
    private class MapStore : SignInCode.Store {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
    }

    private val now = Instant.parse("2026-12-22T14:00:00Z")

    @Test fun aCodeIsTwoGroupsOfFourFromTheUnambiguousAlphabetAndOnlyItsHashIsKept() {
        val store = MapStore()
        val code = SignInCode.issue(store, now)
        assertTrue(code, Regex("[${SignInCode.ALPHABET}]{4}-[${SignInCode.ALPHABET}]{4}").matches(code))
        for (c in "ILO01") assertFalse(SignInCode.ALPHABET.contains(c))
        val kept = store.get(SignInCode.KEY)!!
        assertFalse(kept.contains(code.replace("-", "")))
        assertEquals(now.plus(SignInCode.VALID).toEpochMilli(), JSONObject(kept).getLong("expires"))
    }

    @Test fun theRightCodeWorksOnceForgivingCaseSpacesAndDashes() {
        val store = MapStore()
        val code = SignInCode.issue(store, now)
        val typed = " " + code.lowercase().replace("-", " ") + " "
        assertEquals(SignInCode.Result.Ok(first = true), SignInCode.redeem(store, typed, now.plusSeconds(60)))
        assertNull("a used code is gone", store.get(SignInCode.KEY))
        assertEquals(SignInCode.Result.Refused, SignInCode.redeem(store, code, now.plusSeconds(61)))
        val again = SignInCode.issue(store, now)
        assertEquals("the token is shown only after the first sign-in ever", SignInCode.Result.Ok(first = false), SignInCode.redeem(store, again, now))
    }

    @Test fun fiveWrongTriesUseTheCodeUp() {
        val store = MapStore()
        val code = SignInCode.issue(store, now)
        repeat(SignInCode.MAX_TRIES) { assertEquals(SignInCode.Result.Refused, SignInCode.redeem(store, "AAAA-AAAA", now)) }
        assertNull(store.get(SignInCode.KEY))
        assertEquals(SignInCode.Result.Refused, SignInCode.redeem(store, code, now))
    }

    @Test fun anExpiredCodeIsRefusedAndRemovedAndANewOneReplacesTheOld() {
        val store = MapStore()
        val old = SignInCode.issue(store, now)
        val code = SignInCode.issue(store, now)
        if (old != code) assertEquals(SignInCode.Result.Refused, SignInCode.redeem(store, old, now))
        assertEquals(SignInCode.Result.Refused, SignInCode.redeem(store, code, now.plus(SignInCode.VALID)))
        assertNull(store.get(SignInCode.KEY))
        assertEquals(SignInCode.Result.Refused, SignInCode.redeem(MapStore(), code, now))
    }

    // ---- the receiver ----

    private val token = "ab".repeat(32)
    private val web = WebHooks({ "REPORT" }, { 0 })
    private val store = MapStore()
    private val signIn: (String) -> SignInCode.Result = { SignInCode.redeem(store, it, now) }

    private fun call(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null, codes: Boolean = true): Response {
        val b = body?.toByteArray() ?: ByteArray(0)
        val raw = ("$method $path HTTP/1.1\r\nHost: 192.168.1.50:8473\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
            (if (body != null) "Content-Length: ${b.size}\r\n" else "") + "\r\n").toByteArray() + b
        return ReceiverLogic.handle(ByteArrayInputStream(raw), { token }, { IngestResult(0, 0) }, web, signIn = if (codes) signIn else null)
    }

    private val sameOrigin = mapOf("Origin" to "http://192.168.1.50:8473")

    @Test fun withoutCodesTheShieldKeepsItsAccessLinkPageAndHasNoRoute() {
        val page = call("GET", "/", codes = false)
        assertEquals(401, page.status); assertTrue(page.body.contains("access link")); assertFalse(page.body.contains("data-sign-in"))
        assertEquals(404, call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, """{"code":"x"}""", codes = false).status)
    }

    @Test fun aBrowserWithoutTheCookieGetsTheCodeFormOnEveryPage() {
        for (path in listOf("/", "/game/steam%7C1", "/replay")) {
            val r = call("GET", path)
            assertEquals(path, 401, r.status); assertTrue(path, r.body.contains("data-sign-in")); assertTrue(r.body.contains("playd setup-code"))
            assertFalse("no token or report in the page", r.body.contains(token) || r.body.contains("REPORT"))
        }
        assertTrue(Html.signIn().contains("<script>"))
        val withCookie = call("GET", "/", mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}"))
        assertEquals(200, withCookie.status); assertEquals("REPORT", withCookie.body)
    }

    @Test fun theRightCodeSetsTheCookieAndShowsTheTokenOnlyTheFirstTime() {
        val code = SignInCode.issue(store, now)
        val r = call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, JSONObject().put("code", code).toString())
        assertEquals(200, r.status)
        val j = JSONObject(r.body)
        assertTrue(j.getBoolean("first")); assertEquals(token, j.getString("token"))
        val cookie = r.headers.single { it.first == "Set-Cookie" }.second
        assertTrue(cookie.startsWith("${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)};") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax"))

        val later = call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, JSONObject().put("code", SignInCode.issue(store, now)).toString())
        assertEquals(200, later.status)
        assertFalse(JSONObject(later.body).getBoolean("first")); assertFalse(later.body.contains(token))
    }

    @Test fun aWrongCodeACrossSiteRequestOrABadBodyIsRefused() {
        val code = SignInCode.issue(store, now)
        val body = JSONObject().put("code", code).toString()
        assertEquals("another site's page cannot sign a browser in", 403, call("POST", ReceiverLogic.SIGN_IN_PATH, mapOf("Origin" to "http://evil.example"), body).status)
        assertEquals(403, call("POST", ReceiverLogic.SIGN_IN_PATH, emptyMap(), body).status)
        val wrong = call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, """{"code":"AAAA-AAAA"}""")
        assertEquals(403, wrong.status); assertFalse(wrong.headers.any { it.first == "Set-Cookie" })
        assertEquals(400, call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, "nope").status)
        assertEquals(411, call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin).status)
        assertEquals(413, call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, "x".repeat(ReceiverLogic.SIGN_IN_MAX_BODY + 1)).status)
        assertEquals("the right code still works after one wrong try", 200, call("POST", ReceiverLogic.SIGN_IN_PATH, sameOrigin, body).status)
    }

    @Test fun beforeThereIsATokenNothingSignsIn() {
        val raw = ("POST ${ReceiverLogic.SIGN_IN_PATH} HTTP/1.1\r\nHost: h:1\r\nOrigin: http://h:1\r\nContent-Length: 2\r\n\r\n{}").toByteArray()
        assertEquals(503, ReceiverLogic.handle(ByteArrayInputStream(raw), { null }, { IngestResult(0, 0) }, web, signIn = signIn).status)
        assertTrue(Duration.ofMinutes(15) == SignInCode.VALID)
    }
}
