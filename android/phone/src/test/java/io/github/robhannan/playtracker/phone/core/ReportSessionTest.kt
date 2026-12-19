package io.github.robhannan.playtracker.phone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSessionTest {
    private val v = "0123456789abcdef".repeat(4)
    private val lan = "http://192.168.1.40:8473"
    private val ts = "http://shield.tail1234.ts.net:8473"
    private val pairing = Pairing(listOf(lan, ts), "f".repeat(64))
    private val ok = """{"cookie":"pt_session","session":"$v","max_age":2592000}"""

    @Test fun theFirstReceiverThatAnswersDecides() {
        val asked = mutableListOf<String>()
        val home = ReportSession.open(pairing) { asked += it; HttpResult(200, ok) }
        assertEquals(ReportSession.Outcome.Signed(ReportSession.Session(lan, v, 2592000)), home)
        assertEquals(listOf("$lan/v1/report-session"), asked)

        // Away from home the LAN address gets no answer: Tailscale is used.
        val away = ReportSession.open(pairing) { if (it.startsWith(lan)) null else HttpResult(200, ok) }
        assertEquals(ts, (away as ReportSession.Outcome.Signed).session.origin)
        assertEquals("pt_session=$v; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000", away.session.setCookie)

        assertEquals(ReportSession.Outcome.Unreachable, ReportSession.open(pairing) { null })
        // An answer, even a refusal, is not passed over for the next receiver.
        assertEquals(ReportSession.Outcome.Refused(lan), ReportSession.open(pairing) { HttpResult(401, "{}") })
        assertEquals(ReportSession.Outcome.Failed(lan, 404), ReportSession.open(pairing) { HttpResult(404, "{}") })
        assertEquals(ReportSession.Outcome.Failed(lan, 200), ReportSession.open(pairing) { HttpResult(200, "<html>") })
    }

    @Test fun onlyTheExpectedBodyIsASession() {
        for (bad in listOf(
            """{"cookie":"other","session":"$v","max_age":1}""",
            """{"cookie":"pt_session","session":"${v.uppercase()}","max_age":1}""",
            """{"cookie":"pt_session","session":"$v; Path=/evil","max_age":1}""",
            """{"cookie":"pt_session","session":"${v.drop(1)}","max_age":1}""",
            """{"cookie":"pt_session","session":"$v","max_age":0}""",
            """{"cookie":"pt_session","session":"$v","max_age":"1"}""",
            """{"cookie":"pt_session","session":"$v"}""",
            "[]", "", "not json",
        )) assertNull(bad, ReportSession.parse(lan, bad))
    }

    @Test fun onlyTheSameSchemeHostAndPortStayInTheReport() {
        val o = ts
        assertTrue(ReportSession.sameOrigin(o, "$o/"))
        assertTrue(ReportSession.sameOrigin(o, "$o/game/steam%7C620"))
        assertFalse(ReportSession.sameOrigin(o, "https://shield.tail1234.ts.net:8473/"))
        assertFalse(ReportSession.sameOrigin(o, "http://shield.tail1234.ts.net:8474/"))
        assertFalse(ReportSession.sameOrigin(o, "http://shield.tail1234.ts.net.evil.com:8473/"))
        assertFalse(ReportSession.sameOrigin(o, "http://x@shield.tail1234.ts.net:8473/"))
        assertFalse(ReportSession.sameOrigin(o, "https://store.steampowered.com/app/620"))
        assertFalse(ReportSession.sameOrigin(o, "javascript:alert(1)"))
    }
}
