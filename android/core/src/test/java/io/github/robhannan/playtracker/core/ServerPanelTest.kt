package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.host.Host
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.host.ServerActions
import io.github.robhannan.playtracker.core.host.ServerInfo
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.PhonePair
import io.github.robhannan.playtracker.core.report.Qr
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ServerPanel
import io.github.robhannan.playtracker.core.report.ServerStatus
import io.github.robhannan.playtracker.core.setup.SignInCode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant

/** WP15 step 6: the home server's part of Settings, `PLAYD_URL`, and the sign-in and pairing codes it shows. */
class ServerPanelTest {
    private val now = Instant.parse("2026-12-22T14:00:00Z")
    private val phoneToken = "cd".repeat(32)
    private val receiverToken = "ab".repeat(32)

    private class MapSecrets : SecretStore {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun has(key: String) = key in m
        override fun remove(key: String) { m.remove(key) }
    }

    private val secrets = MapSecrets().apply { put(SecretStore.PHONE_TOKEN, phoneToken); put(SecretStore.RECEIVER_TOKEN, receiverToken) }

    private val host = object : Host {
        override val db: Db get() = throw UnsupportedOperationException()
        override val secrets: SecretStore = this@ServerPanelTest.secrets
        override val filesDir = File(".")
        override val debug = false
        override val buildSteamId = ""
        override fun bookSoon(why: String) {}
        override fun bookRefresh(console: Refresh.Console): Instant = now
        override fun reencodeIcon(bytes: ByteArray): ByteArray? = null
    }

    private fun info(vararg urls: String) = object : ServerInfo {
        override val urls = urls.toList()
        override fun lastRun(): Instant? = null
        override fun nextRun(): Instant? = null
        override fun dbBytes() = 0L
        override fun log() = emptyList<String>()
        override val defaultZone: java.time.ZoneId = java.time.ZoneId.of("America/New_York")
    }

    private fun act(info: ServerInfo, action: String, origin: String?) =
        JSONObject(ServerActions.handle(host, info, JSONObject().put("action", action).put("origin", origin ?: JSONObject.NULL).toString(), now))

    @Test fun anAddressIsOnlySchemeHostAndPort() {
        assertEquals("http://192.168.1.20:8473", ServerPanel.baseUrl(" HTTP://192.168.1.20:8473/ "))
        assertEquals("https://playd.home.example", ServerPanel.baseUrl("https://playd.home.example"))
        assertEquals("https://playd.tail1234.ts.net", ServerPanel.baseUrl("https://playd.tail1234.ts.net/"))
        for (bad in listOf("", "192.168.1.20:8473", "ftp://h", "http://h/report", "http://h?x=1", "http://u@h", "http://h:0", "http://h:65536", "http://h:08473",
            "http://-h", "http://a..b", "javascript:alert(1)", "http://h#x", "http://[::1]:8473")) {
            assertNull(bad, ServerPanel.baseUrl(bad))
        }
        assertEquals(listOf("http://192.168.1.20:8473", "https://playd.example"), ServerPanel.baseUrls("http://192.168.1.20:8473, https://playd.example  http://192.168.1.20:8473"))
        assertEquals(emptyList<String>(), ServerPanel.baseUrls(null))
        val e = assertThrows(IllegalArgumentException::class.java) { ServerPanel.baseUrls("http://ok:1 nope") }
        assertTrue(e.message!!.contains("\"nope\""))
    }

    @Test fun thePhonePairsOnlyOverPlainHttpToAPrivateAddress() {
        val expected = PhonePair.qr("192.168.1.20", 8473, phoneToken, null)!!
        assertEquals(ServerPanel.svg(expected), ServerPanel.svg(ServerPanel.pairQr("http://192.168.1.20:8473", phoneToken, null)!!))
        assertNotNull("port 80 when none is given", ServerPanel.pairQr("http://10.0.0.2", phoneToken, null))
        for (no in listOf("https://192.168.1.20", "http://playd.local:8473", "http://8.8.8.8:8473", "http://172.15.0.1:8473")) assertNull(no, ServerPanel.pairQr(no, phoneToken, null))
    }

    @Test fun theSvgIsTheCodesModulesBlackOnWhite() {
        val code = Qr.encode("http://192.168.1.20:8473/?code=ABCDEFGH")
        val svg = ServerPanel.svg(code)
        assertTrue(svg.startsWith("<svg") && svg.contains("""fill="#fff"""") && svg.contains("""fill="#000""""))
        val n = code.size + 8
        assertTrue(svg.contains("viewBox=\"0 0 $n $n\""))
        val dark = (0 until code.size).sumOf { y -> (0 until code.size).count { x -> code.dark(x, y) } }
        val drawn = Regex("""h(\d+)v1""").findAll(svg).sumOf { it.groupValues[1].toInt() }
        assertEquals(dark, drawn)
    }

    @Test fun signInMakesAOneTimeCodeAndALinkToTheSignInPage() {
        val logged = ArrayList<String>()
        Journal.sink = { logged.add(it) }
        try {
            val j = act(info(), "sign-in", "http://192.168.1.20:8473")
            val code = j.getString("code")
            assertEquals("http://192.168.1.20:8473/?code=" + SignInCode.normalise(code), j.getString("link"))
            assertTrue(j.getString("svg").startsWith("<svg")); assertEquals(15, j.getInt("minutes"))
            assertTrue("the code is the one the sign-in page takes", SignInCode.redeem(adapter(), code, now) is SignInCode.Result.Ok)
            assertTrue("PLAYD_URL wins over the browser's address", act(info("https://playd.example"), "sign-in", "http://192.168.1.20:8473").getString("link").startsWith("https://playd.example/?code="))
            assertFalse("never the receiver token", j.toString().contains(receiverToken))
            assertEquals(listOf("settings: sign-in code made", "settings: sign-in code made"), logged)
            assertThrows(InvalidObservation::class.java) { act(info(), "sign-in", null) }
        } finally {
            Journal.sink = {}
        }
    }

    @Test fun pairShowsThePhoneTokenForTheFirstAddressThePhoneCanUse() {
        secrets.put("tailscale.host", "playd.tail1234.ts.net")
        val j = act(info("https://playd.example", "http://192.168.1.20:8473"), "pair", "http://10.0.0.9:8473")
        assertEquals("192.168.1.20:8473", j.getString("address"))
        assertEquals(ServerPanel.svg(PhonePair.qr("192.168.1.20", 8473, phoneToken, "playd.tail1234.ts.net")!!), j.getString("svg"))
        assertFalse(j.toString().contains(receiverToken))
        assertEquals("the browser's address without PLAYD_URL", "10.0.0.9:8473", act(info(), "pair", "http://10.0.0.9:8473").getString("address"))
        val e = assertThrows(InvalidObservation::class.java) { act(info("https://playd.example"), "pair", "https://playd.example") }
        assertTrue(e.message!!.contains("PLAYD_URL"))
        assertThrows(InvalidObservation::class.java) { act(info(), "nope", null) }
        assertThrows(InvalidObservation::class.java) { ServerActions.handle(host, info(), "not json", now) }
        secrets.remove(SecretStore.PHONE_TOKEN)
        assertThrows(InvalidObservation::class.java) { act(info(), "pair", "http://10.0.0.9:8473") }
    }

    @Test fun theRouteNeedsTheCookieAndCsrfAndIsAbsentOnTheShield() {
        val hooks = WebHooks({ "REPORT" }, { 0 }, server = { body -> ServerActions.handle(host, info(), body, now) })
        fun call(web: WebHooks, headers: Map<String, String>): Response {
            val b = """{"action":"sign-in","origin":"http://192.168.1.50:8473"}""".toByteArray()
            val raw = ("POST ${ServerPanel.PATH} HTTP/1.1\r\nHost: 192.168.1.50:8473\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
                "Content-Length: ${b.size}\r\n\r\n").toByteArray() + b
            return ReceiverLogic.handle(ByteArrayInputStream(raw), { receiverToken }, { IngestResult(0, 0) }, web)
        }
        val signedIn = mapOf("Origin" to "http://192.168.1.50:8473", "Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(receiverToken)}",
            "X-CSRF" to ReceiverLogic.csrfValue(receiverToken))
        val ok = call(hooks, signedIn)
        assertEquals(200, ok.status); assertTrue(JSONObject(ok.body).has("code"))
        assertEquals(401, call(hooks, signedIn - "Cookie").status)
        assertEquals(403, call(hooks, signedIn - "X-CSRF").status)
        assertEquals(403, call(hooks, signedIn + ("Origin" to "http://evil.example")).status)
        assertEquals("the SHIELD has no such route", 404, call(WebHooks({ "REPORT" }, { 0 }), signedIn).status)
    }

    @Test fun settingsShowsTheServerOnlyWhenThereIsOne() {
        val data = ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertFalse(Html.render(data, "csrf", setup = emptyMap()).contains("This server"))
        val status = ServerStatus(listOf("http://192.168.1.20:8473"), now.minusSeconds(600), now.plusSeconds(3000), 1976, 12_345_678,
            listOf("2026-12-22 13:50:00 first <b>", "2026-12-22 13:51:00 second"))
        val html = Html.render(data, "csrf", setup = emptyMap(), server = status)
        assertTrue(html.contains("This server") && html.contains("http://192.168.1.20:8473") && html.contains("1,976") && html.contains("12.3 MB"))
        assertTrue(html.contains("data-server-action=\"pair\"") && html.contains("data-server-action=\"sign-in\""))
        assertTrue("the log is escaped, newest first", html.contains("13:51:00 second\n2026-12-22 13:50:00 first &lt;b&gt;"))
        assertFalse("no token or code in the page", html.contains(phoneToken) || html.contains(receiverToken))
        val unset = Html.render(data, "csrf", setup = emptyMap(), server = ServerStatus(emptyList(), null, null, 0, 0, emptyList()))
        assertTrue(unset.contains("PLAYD_URL") && unset.contains("not yet") && unset.contains("not booked") && unset.contains("Nothing logged yet"))
    }

    @Test fun aTimeZoneIsARegionNameAndTheDefaultsFollowIt() {
        assertEquals("Europe/Paris", LocalZone.parse(" Europe/Paris ")!!.id)
        assertEquals("UTC", LocalZone.parse("UTC")!!.id)
        for (bad in listOf(null, "", "+02:00", "Z", "Nowhere/Place", "x".repeat(65))) assertNull(bad, LocalZone.parse(bad))
        assertEquals("the SHIELD's signature is unchanged", "v2:1:2", LocalZone.signature("v2:1:2", LocalZone.LONDON))
        assertEquals("v2:1:2|tz=Asia/Tokyo", LocalZone.signature("v2:1:2", java.time.ZoneId.of("Asia/Tokyo")))
        val late = Instant.parse("2026-12-22T20:00:00Z")
        try {
            assertEquals("2026-12-22", io.github.robhannan.playtracker.core.derive.Totals.date(late))
            LocalZone.current = java.time.ZoneId.of("Asia/Tokyo")
            assertEquals("a default zone parameter reads the current zone", "2026-12-23", io.github.robhannan.playtracker.core.derive.Totals.date(late))
            assertEquals(java.time.LocalDate.parse("2026-12-23"), io.github.robhannan.playtracker.core.report.Weeks.today(late))
        } finally {
            LocalZone.current = LocalZone.LONDON
        }
    }

    @Test fun settingsSetsTheZoneOrGoesBackToTheMachines() {
        val paris = java.time.ZoneId.of("Europe/Paris")
        val ny = java.time.ZoneId.of("America/New_York")
        try {
            LocalZone.current = paris
            val j = JSONObject(ServerActions.handle(host, info(), """{"action":"time-zone","zone":"Europe/Paris"}""", now))
            assertEquals("Europe/Paris", j.getString("zone")); assertFalse("unchanged, so no rebuild", j.getBoolean("rebuilt"))
            assertEquals("Europe/Paris", secrets.get(LocalZone.KEY))
            assertEquals(paris, ServerActions.startZone(host, info()))
            assertThrows(InvalidObservation::class.java) { ServerActions.handle(host, info(), """{"action":"time-zone","zone":"+01:00"}""", now) }
            assertEquals("a refused value changes nothing", paris, LocalZone.current)
            secrets.remove(LocalZone.KEY)
            assertEquals("without Settings, the machine's", ny, ServerActions.startZone(host, info()))
            val html = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), "csrf", setup = emptyMap(),
                server = ServerStatus(emptyList(), null, null, 0, 0, emptyList(), paris, true, ny))
            assertTrue(html.contains("<strong>Europe/Paris</strong> (chosen here)") && html.contains("data-server-zone") && html.contains("<option value=\"Asia/Tokyo\">"))
            assertTrue("the footer names the zone", html.contains("Days are local (Europe/Paris)"))
        } finally {
            LocalZone.current = LocalZone.LONDON
        }
    }

    private fun adapter() = object : SignInCode.Store {
        override fun get(key: String) = secrets.get(key)
        override fun put(key: String, value: String) = secrets.put(key, value)
        override fun remove(key: String) = secrets.remove(key)
    }
}
