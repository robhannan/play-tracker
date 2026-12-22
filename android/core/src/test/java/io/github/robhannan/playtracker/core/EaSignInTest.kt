package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.sources.EaSignIn
import io.github.robhannan.playtracker.core.sources.EaSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant

/** The phone app's EA sign-in on the SHIELD: `POST /v1/ea-session`, its checks with EA, and the Settings card. */
class EaSignInTest {
    private val receiverToken = "r".repeat(64)
    private val phoneToken = "0123456789abcdef".repeat(4)
    private val jar = """{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"""
    private val t0 = Instant.parse("2026-12-21T10:00:00Z")

    private fun fixture(n: String) = javaClass.getResource("/ea/$n")!!.readText()
    private class Script(val results: List<HttpResult>) : Http {
        val reqs = ArrayList<HttpRequest>()
        override fun request(req: HttpRequest): HttpResult { reqs.add(req); return results[reqs.size - 1] }
    }
    private val noSecrets = object : Secrets {
        override fun get(key: String): String? = null
        override fun put(key: String, value: String) = fail("accept must not store anything itself")
    }
    private fun ctx(vararg r: HttpResult) = SourceContext(Script(r.toList()), noSecrets, {}, { t0 })

    private fun req(method: String, path: String, auth: String?, body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method $path HTTP/1.1\r\nHost: x\r\n")
            if (auth != null) append("Authorization: Bearer $auth\r\n")
            if (b != null) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    private fun handle(raw: ByteArray, web: WebHooks? = null, store: ((String) -> Unit)?) =
        ReceiverLogic.handle(ByteArrayInputStream(raw), { receiverToken }, { IngestResult(0, 0) }, web, null, { phoneToken }, eaSession = store)

    @Test fun parseTakesOnlyTheThreeCookiesAsStrings() {
        assertEquals(JSONObject(jar).toString(), EaSignIn.parse(jar).toString())
        assertEquals("""{"remid":"R"}""", EaSignIn.parse("""{"remid":"R","sid":""}""").toString())
        for (bad in listOf("[]", "nope", """{"remid":1}""", """{"remid":"R","other":"x"}""", """{"_nx_mpcid":"M"}""", """{"sid":"a;b"}""", "{}")) {
            try { EaSignIn.parse(bad); fail(bad) } catch (e: InvalidObservation) { assertFalse(e.message!!.contains("a;b")) }
        }
    }

    @Test fun acceptTriesTheCookiesWithEaAndKeepsItsRotation() {
        val c = ctx(HttpResult.Ok(200, fixture("token.json"), emptyMap(), listOf("remid=REM2; Max-Age=100")))
        val stored = EaSignIn.accept(jar, c)
        assertEquals("REM2", stored.getString("remid")); assertEquals("SID1", stored.getString("sid"))
        val sent = (c.http as Script).reqs.single()
        assertEquals(EaSource.AUTH_URL, sent.url); assertEquals("sid=SID1; remid=REM1; _nx_mpcid=MP1", sent.headers["Cookie"])
        try { EaSignIn.accept(jar, ctx(HttpResult.Ok(200, fixture("login-required.json"), emptyMap()))); fail() } catch (e: SourceException) {
            assertEquals(422 to """{"error":"EA did not accept this sign-in"}""", EaSignIn.refusal(e))
        }
        try { EaSignIn.accept(jar, ctx(HttpResult.NetworkError("UnknownHostException"))); fail() } catch (e: SourceException) {
            assertEquals(502, EaSignIn.refusal(e).first); assertFalse(EaSignIn.refusal(e).second.contains("SID1"))
        }
    }

    @Test fun routeTakesThePhoneTokenOnlyAndNeverEchoesTheCookies() {
        val got = mutableListOf<String>()
        val ok = handle(req("POST", EaSignIn.PATH, phoneToken, jar)) { got.add(it) }
        assertEquals(200, ok.status); assertEquals("""{"stored":1}""", ok.body); assertEquals(listOf(jar), got)

        assertEquals(401, handle(req("POST", EaSignIn.PATH, receiverToken, jar)) { got.add(it) }.status)
        assertEquals(401, handle(req("POST", EaSignIn.PATH, null, jar)) { got.add(it) }.status)
        assertEquals(401, handle(req("POST", EaSignIn.PATH, "x".repeat(64), jar)) { got.add(it) }.status)
        assertEquals(413, handle(req("POST", EaSignIn.PATH, phoneToken, "{\"sid\":\"${"a".repeat(5000)}\"}")) { got.add(it) }.status)
        assertEquals(411, handle(req("POST", EaSignIn.PATH, phoneToken)) { got.add(it) }.status)
        assertEquals(1, got.size)

        val bad = handle(req("POST", EaSignIn.PATH, phoneToken, """{"sid":"SID1","x":"y"}""")) { EaSignIn.parse(it) }
        assertEquals(400, bad.status); assertFalse(bad.body.contains("SID1"))
        val refused = handle(req("POST", EaSignIn.PATH, phoneToken, jar)) { throw SourceException(EaSource.LOGIN) }
        assertEquals(422, refused.status); assertFalse(refused.body.contains("SID1"))
        val broken = handle(req("POST", EaSignIn.PATH, phoneToken, jar)) { throw IllegalStateException("SID1") }
        assertEquals(500, broken.status); assertFalse(broken.body.contains("SID1"))
        // Not wired in: no route. GET is not it.
        assertEquals(404, handle(req("POST", EaSignIn.PATH, phoneToken, jar), store = null).status)
        assertEquals(404, handle(req("GET", EaSignIn.PATH, phoneToken)) { got.add(it) }.status)
    }

    @Test fun browsersGetAHelpPageWithNoData() {
        val web = WebHooks({ "<html>report</html>" }, { 0 })
        val r = handle(req("GET", EaSignIn.PAGE, null), web, null)
        assertEquals(200, r.status)
        assertTrue(r.body.contains("Playd app on your phone") && r.body.contains("tools/auth-ea.swift"))
        assertFalse(r.body.contains("report</html>"))
    }

    private fun data(sources: List<ReportSource>) = ReportData(t0, emptyList(), emptyList(), emptyList(), emptyList(), sources, emptyList())
    private fun ea(ok: Boolean?, error: String? = null, lastOk: String? = "2026-12-21T09:00:00Z") = ReportSource("ea", lastOk, "2026-12-21T09:00:00Z", ok, error, null)

    @Test fun settingsShowTheEaAccountStateAndASignInLink() {
        assertEquals(Html.EaState.NONE, Html.eaState(data(emptyList())))
        assertEquals(Html.EaState.OK, Html.eaState(data(listOf(ea(true)))))
        assertEquals(Html.EaState.OK, Html.eaState(data(listOf(ea(false, "EA HTTP 503")))))
        assertEquals(Html.EaState.EXPIRED, Html.eaState(data(listOf(ea(false, EaSource.LOGIN)))))
        assertEquals(Html.EaState.NONE, Html.eaState(data(listOf(ea(null, lastOk = null)))))

        val none = Html.render(data(emptyList()), "c").substringAfter("id=\"settings\"")
        assertTrue(none.contains("id=\"account-ea\"") && none.contains("not signed in") && none.contains("href=\"${EaSignIn.PAGE}\">Sign in to EA</a>"))
        val expired = Html.render(data(listOf(ea(false, EaSource.LOGIN))), "c").substringAfter("id=\"account-ea\"")
        assertTrue(expired.contains("needs a new sign-in") && expired.contains(">Sign in again</a>"))
    }
}
