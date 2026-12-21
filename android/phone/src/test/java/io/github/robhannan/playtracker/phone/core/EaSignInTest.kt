package io.github.robhannan.playtracker.phone.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EaSignInTest {
    private val lan = "http://192.168.1.40:8473"
    private val ts = "http://shield.tail1234.ts.net:8473"
    private val pairing = Pairing(listOf(lan, ts), "f".repeat(64))

    @Test fun onlyTheReportsOwnSignInLinkOpensTheScreen() {
        assertTrue(EaSignIn.isSignInLink(lan, "$lan/ea-signin"))
        assertFalse(EaSignIn.isSignInLink(lan, "$ts/ea-signin"))
        assertFalse(EaSignIn.isSignInLink(lan, "$lan/ea-signin/x"))
        assertFalse(EaSignIn.isSignInLink(lan, "$lan/"))
        assertFalse(EaSignIn.isSignInLink(lan, "https://evil.example/ea-signin"))
    }

    @Test fun signInEndsOnWwwEaComAndStaysOnHttps() {
        assertTrue(EaSignIn.finished("https://www.ea.com/static-pages/auth.html#access_token=x"))
        assertFalse(EaSignIn.finished("https://accounts.ea.com/connect/auth?x"))
        assertFalse(EaSignIn.finished("http://www.ea.com/"))
        assertFalse(EaSignIn.finished("https://www.ea.com.evil.example/"))
        assertTrue(EaSignIn.allowed("https://signin.ea.com/p/juno/login"))
        assertTrue(EaSignIn.allowed("https://accounts.google.com/o/oauth2"))
        assertFalse(EaSignIn.allowed("http://signin.ea.com/"))
        assertFalse(EaSignIn.allowed("intent://x#Intent;end"))
    }

    @Test fun cookiesKeepOnlyTheSignInOnesAndNeedSidOrRemid() {
        assertEquals(
            JSONObject().put("sid", "S").put("remid", "R").put("_nx_mpcid", "M").toString(),
            EaSignIn.cookies("_ga=1; remid=R; sid=S; _nx_mpcid=M; other=x"),
        )
        assertEquals("""{"remid":"R"}""", EaSignIn.cookies("remid=R"))
        assertNull(EaSignIn.cookies("_nx_mpcid=M; _ga=1"))
        assertNull(EaSignIn.cookies(null))
        assertNull(EaSignIn.cookies("sid="))
        assertEquals("""{"remid":"R"}""", EaSignIn.cookies("sid=a\"b; remid=R"))
    }

    @Test fun theFirstReceiverThatAnswersDecides() {
        val asked = mutableListOf<Pair<String, String>>()
        val ok = EaSignIn.send(pairing, "{}") { u, b -> asked += u to b; HttpResult(200, """{"stored":1}""") }
        assertEquals(EaSignIn.Outcome.Stored, ok)
        assertEquals(listOf("$lan/v1/ea-session" to "{}"), asked)
        assertEquals(EaSignIn.Outcome.Stored, EaSignIn.send(pairing, "{}") { u, _ -> if (u.startsWith(lan)) null else HttpResult(200, "") })
        assertEquals(EaSignIn.Outcome.Unreachable, EaSignIn.send(pairing, "{}") { _, _ -> null })
        assertEquals(EaSignIn.Outcome.Refused, EaSignIn.send(pairing, "{}") { _, _ -> HttpResult(422, "") })
        assertEquals(EaSignIn.Outcome.Unpaired, EaSignIn.send(pairing, "{}") { _, _ -> HttpResult(401, "") })
        val old = EaSignIn.send(pairing, "{}") { _, _ -> HttpResult(404, "") }
        assertEquals(EaSignIn.Outcome.Failed(404), old); assertTrue(old.text.contains("needs updating"))
    }
}
