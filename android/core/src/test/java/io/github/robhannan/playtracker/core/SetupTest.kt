package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.setup.NintendoSignIn
import io.github.robhannan.playtracker.core.setup.Setup
import io.github.robhannan.playtracker.core.setup.SetupActions
import io.github.robhannan.playtracker.core.setup.SetupStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64

/** Settings, Accounts and keys: the setup fields, their checks and masks, `POST /v1/setup`, and the Nintendo sign-in. No real API is called. */
class SetupTest {
    private val t0 = Instant.parse("2026-12-21T12:00:00Z")
    private val steamKey = "0123456789ABCDEF0123456789abcdef"
    private val npsso = "a".repeat(60) + "Z9y8"

    private class MapStore(val m: MutableMap<String, String> = mutableMapOf()) : SetupStore {
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
    }
    private class Script(val results: List<HttpResult>) : Http {
        val reqs = ArrayList<HttpRequest>()
        override fun request(req: HttpRequest): HttpResult { reqs.add(req); return results[reqs.size - 1] }
    }
    private fun body(key: String, value: String) = JSONObject().put("key", key).put("value", value).toString()
    private fun refused(f: () -> Unit): String = try { f(); "accepted" } catch (e: InvalidObservation) { e.message!! }

    @Test fun secretsAreMaskedToTheirLastFourAndPlainValuesShownWhole() {
        assertEquals("••••cdef", Setup.shown("steam.apikey", steamKey))
        assertEquals("••••", Setup.mask("short-secret"))
        assertEquals("76561198000000000", Setup.shown(Setup.STEAM_ID, "76561198000000000"))
        assertEquals("shield.tail1234.ts.net", Setup.shown("tailscale.host", "shield.tail1234.ts.net"))
        assertEquals("abcdefghij0123456789abcdefghij", Setup.shown("igdb.clientid", "abcdefghij0123456789abcdefghij"))
        assertEquals("••••Z9y8", Setup.shown("psn.npsso", npsso))
        assertEquals("••••", Setup.shown(NintendoSignIn.KEY, "x".repeat(10)))
        assertNull(Setup.shown("steam.apikey", null)); assertNull(Setup.shown("steam.apikey", ""))
        // Every field the page shows is either plain or masked; nothing else is in the list.
        assertEquals(setOf("steam.id", "steam.apikey", "psn.npsso", "xbox.openxbl", "igdb.clientid", "igdb.secret", "steamgriddb.apikey", "tailscale.host", "nintendo.session"), Setup.SHOWN_KEYS)
    }

    @Test fun eachFieldChecksItsShapeAndErrorsNeverQuoteTheValue() {
        assertEquals("steam.apikey", Setup.parse(body("steam.apikey", "  $steamKey\n")).field.key)
        assertEquals(steamKey, Setup.parse(body("steam.apikey", "  $steamKey\n")).value)
        assertEquals("shield.tail1234.ts.net", Setup.parse(body("tailscale.host", "Shield.Tail1234.ts.net.")).value)
        val bad = listOf(
            body("steam.apikey", "nothex-nothex-nothex-nothex-xxxx"), body("steam.id", "12345"), body("psn.npsso", "short"),
            body("tailscale.host", "evil.example.com"), body("xbox.openxbl", "has space inside"), body("receiver.token", "f".repeat(64)),
            body("psn.refresh", "x".repeat(40)), body("igdb.token", "x".repeat(30)), """{"key":"steam.apikey"}""", """{"key":"steam.apikey","value":1}""",
            """{"key":"steam.apikey","value":"$steamKey","x":1}""", "not json",
        )
        for (b in bad) {
            val msg = refused { Setup.parse(b) }
            assertFalse(b, msg == "accepted")
            assertFalse(msg, msg.contains("nothex") || msg.contains("evil") || msg.contains("has space"))
        }
        assertEquals("unknown setting", refused { Setup.parse(body("receiver.token", "f".repeat(64))) })
    }

    @Test fun savingKeepsTheValueClearsStaleTokensAndAnswersOnlyTheMask() {
        val store = MapStore(mutableMapOf("psn.refresh" to "OLD", "igdb.token" to "T", "igdb.token.expires" to "1", "phone.token" to "P"))
        val heard = mutableListOf<String>()
        val a = SetupActions(store, Script(emptyList()), { t0 }, changed = { heard += it })
        val r = JSONObject(a.save(body("psn.npsso", npsso)))
        assertEquals(1, r.getInt("stored")); assertEquals("••••Z9y8", r.getString("shown")); assertFalse(r.toString().contains(npsso))
        assertEquals(npsso, store.m["psn.npsso"]); assertNull(store.m["psn.refresh"])
        a.save(body("igdb.secret", "s".repeat(30)))
        assertNull(store.m["igdb.token"]); assertNull(store.m["igdb.token.expires"])
        assertEquals("P", store.m["phone.token"])
        assertEquals(listOf("psn.npsso", "igdb.secret"), heard)
    }

    @Test fun nintendoSignInStartsWithPkceAndFinishesWithTheSelectThisAccountLink() {
        val store = MapStore()
        val token = "eyJhbGciOiJIUzI1NiJ9." + "x".repeat(40) + ".sig"
        val http = Script(listOf(HttpResult.Ok(200, JSONObject().put("session_token", token).put("code", "SESSION").toString(), emptyMap())))
        var now = t0
        val a = SetupActions(store, http, { now })
        assertEquals("No Nintendo sign-in is waiting: start it again", refused { a.nintendo("""{"action":"finish","link":"x"}""") })

        val url = JSONObject(a.nintendo("""{"action":"start"}""")).getString("url")
        assertTrue(url.startsWith("https://accounts.nintendo.com/connect/1.0.0/authorize?"))
        val q = URI(url).rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        assertEquals("54789befb391a838", q["client_id"]); assertEquals("S256", q["session_token_code_challenge_method"])
        assertEquals(NintendoSignIn.REDIRECT_URI, q["redirect_uri"]); assertTrue(q["scope"]!!.contains("moonDailySummary"))
        val state = q["state"]!!
        assertTrue(http.reqs.isEmpty())

        assertTrue(refused { a.nintendo(JSONObject().put("action", "finish").put("link", "https://example.com/#state=$state&session_token_code=C").toString()) }.startsWith("That is not"))
        assertTrue(refused { a.nintendo(JSONObject().put("action", "finish").put("link", "${NintendoSignIn.REDIRECT_URI}#state=other&session_token_code=C").toString()) }.contains("another sign-in"))
        assertTrue(refused { a.nintendo(JSONObject().put("action", "finish").put("link", "${NintendoSignIn.REDIRECT_URI}#state=$state").toString()) }.contains("no sign-in code"))

        now = t0.plusSeconds(60)
        val done = JSONObject(a.nintendo(JSONObject().put("action", "finish").put("link", "${NintendoSignIn.REDIRECT_URI}#session_state=s&session_token_code=THECODE&state=$state").toString()))
        assertEquals(1, done.getInt("stored")); assertFalse(done.toString().contains(token))
        assertEquals(token, store.m[NintendoSignIn.KEY])
        val req = http.reqs.single()
        assertEquals("POST", req.method); assertEquals("https://accounts.nintendo.com/connect/1.0.0/api/session_token", req.url)
        val form = String(req.body!!).split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        assertEquals("THECODE", form["session_token_code"])
        // The verifier sent is the one whose S256 hash went in the authorize address.
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(form["session_token_code_verifier"]!!.toByteArray()))
        assertEquals(q["session_token_code_challenge"], challenge)
        assertTrue(req.minSpacingMs >= 1000)
        // Used once: a second finish needs a new start.
        assertTrue(refused { a.nintendo(JSONObject().put("action", "finish").put("link", "${NintendoSignIn.REDIRECT_URI}#session_token_code=C&state=$state").toString()) }.startsWith("No Nintendo sign-in"))
    }

    @Test fun nintendoRefusalsAndOldSignInsSayWhatToDo() {
        val store = MapStore()
        var now = t0
        val a = SetupActions(store, Script(listOf(HttpResult.Failure(400, """{"error":"invalid_grant","session_token_code":"C"}"""))), { now })
        val state = URI(JSONObject(a.nintendo("""{"action":"start"}""")).getString("url")).rawQuery.split('&').first { it.startsWith("state=") }.substringAfter('=')
        val link = JSONObject().put("action", "finish").put("link", "${NintendoSignIn.REDIRECT_URI}#session_token_code=C&state=$state").toString()
        val msg = refused { a.nintendo(link) }
        assertTrue(msg.contains("HTTP 400") && !msg.contains("invalid_grant")); assertTrue(store.m.isEmpty())
        now = t0.plusSeconds(16 * 60)
        assertTrue(refused { a.nintendo(link) }.contains("too old"))
    }

    // ---- the routes ----
    private val receiverToken = "r".repeat(64)
    private fun req(path: String, body: String, cookie: Boolean = true, csrf: String? = ReceiverLogic.csrfValue(receiverToken), origin: String? = "http://x"): ByteArray {
        val b = body.toByteArray()
        val h = buildString {
            append("POST $path HTTP/1.1\r\nHost: x\r\n")
            if (cookie) append("Cookie: ${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(receiverToken)}\r\n")
            if (csrf != null) append("X-CSRF: $csrf\r\n")
            if (origin != null) append("Origin: $origin\r\n")
            append("Content-Length: ${b.size}\r\n\r\n")
        }
        return h.toByteArray() + b
    }

    @Test fun setupRoutesNeedThePageSessionAndCsrf() {
        val store = MapStore()
        val a = SetupActions(store, Script(emptyList()), { t0 })
        val web = WebHooks({ "<html/>" }, { 0 }, setup = a::save, nintendoSignIn = a::nintendo)
        fun handle(raw: ByteArray) = ReceiverLogic.handle(ByteArrayInputStream(raw), { receiverToken }, { IngestResult(0, 0) }, web)
        val ok = handle(req("/v1/setup", body("steam.apikey", steamKey)))
        assertEquals(ok.body, 200, ok.status); assertEquals("••••cdef", JSONObject(ok.body).getString("shown")); assertFalse(ok.body.contains(steamKey))
        assertEquals(steamKey, store.m["steam.apikey"])
        assertEquals(401, handle(req("/v1/setup", body("steam.apikey", steamKey), cookie = false)).status)
        assertEquals(403, handle(req("/v1/setup", body("steam.apikey", steamKey), csrf = null)).status)
        assertEquals(403, handle(req("/v1/setup", body("steam.apikey", steamKey), origin = "http://evil.example")).status)
        val bad = handle(req("/v1/setup", body("steam.apikey", "nope")))
        assertEquals(400, bad.status); assertTrue(bad.body.contains("32 hexadecimal"))
        assertEquals(200, handle(req("/v1/setup/nintendo", """{"action":"start"}""")).status)
        assertEquals(403, handle(req("/v1/setup/nintendo", """{"action":"start"}""", csrf = "wrong")).status)
    }

    // ---- the page ----
    private fun data(sources: List<ReportSource> = emptyList()) = ReportData(t0, emptyList(), emptyList(), emptyList(), emptyList(), sources, emptyList())
    private fun run(name: String, ok: Boolean, error: String? = null) = ReportSource(name, "2026-12-21T11:00:00Z", "2026-12-21T11:00:00Z", ok, error, 0)

    @Test fun settingsCardsPrefillPlainValuesAndShowSecretsOnlyMasked() {
        val shown = mapOf<String, String?>(
            "steam.id" to "76561198000000000", "steam.apikey" to "••••cdef", "psn.npsso" to "••••Z9y8", "xbox.openxbl" to null,
            "igdb.clientid" to "abcdefghij0123456789abcdefghij", "igdb.secret" to null, "steamgriddb.apikey" to "••••9999",
            "tailscale.host" to "shield.tail1234.ts.net", "nintendo.session" to "••••abcd",
        )
        val d = data(listOf(run("steam", true), run("psn", false, "PSN needs a new NPSSO")))
        val html = Html.render(d, "c", setup = shown).substringAfter("<h3>Accounts and keys</h3>")
        assertTrue(html.contains("""name="steam.id" autocomplete="off" autocapitalize="off" spellcheck="false" data-secret="false" placeholder="Not set" value="76561198000000000""""))
        assertTrue(html.contains("""name="steam.apikey" autocomplete="off" autocapitalize="off" spellcheck="false" data-secret="true" placeholder="Saved ••••cdef (type to replace)""""))
        assertTrue(html.contains("""value="shield.tail1234.ts.net""""))
        val steam = html.substringAfter("id=\"setup-steam\"").substringBefore("id=\"setup-psn\"")
        assertTrue(steam.contains(">working<"))
        val psn = html.substringAfter("id=\"setup-psn\"").substringBefore("id=\"setup-xbox\"")
        assertTrue(psn.contains("needs attention") && psn.contains("Last run: PSN needs a new NPSSO"))
        assertTrue(html.substringAfter("id=\"setup-xbox\"").substringBefore("id=\"setup-nintendo\"").contains(">not set<"))
        assertTrue(html.substringAfter("id=\"setup-igdb\"").substringBefore("id=\"setup-sgdb\"").contains(">not set<"))
        val nintendo = html.substringAfter("id=\"setup-nintendo\"").substringBefore("id=\"setup-igdb\"")
        assertTrue(nintendo.contains("saved ••••abcd") && nintendo.contains("data-nintendo-start") && nintendo.contains(">saved<"))
        assertTrue(Html.render(d, "c", setup = shown).contains("data-nintendo-finish"))
        // Without the setup map (bench, other pages) there are no setup cards and no settings script.
        assertFalse(Html.render(d, "c").contains("id=\"setup-steam\""))
    }
}
