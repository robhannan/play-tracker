package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.PhonePair
import io.github.robhannan.playtracker.core.report.Qr
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * WP14 part A on the SHIELD side: the phone app's batch, its phone-only token, and the pairing link. [PHONE_BATCH] is byte for byte what
 * `phone/core/Wire.batch` writes (the phone module's WireTest checks the same text), so the two sides cannot drift apart unnoticed.
 */
class PhoneAppTest {
    private val receiverToken = "r".repeat(64)
    private val phoneToken = "0123456789abcdef".repeat(4)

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

    private fun handle(raw: ByteArray, stored: MutableList<Observation> = mutableListOf()) =
        ReceiverLogic.handle(ByteArrayInputStream(raw), { receiverToken }, { l -> stored.addAll(l); IngestResult(l.size, 0) }, null, null, { phoneToken })

    @Test fun receiverAcceptsThePhoneBatchAndDeriveCountsTheSessions() {
        val obs = Observation.parseArray(PHONE_BATCH, forReceiver = true)
        assertEquals(2, obs.size)
        assertTrue(obs.all { it.kind == Kind.SESSION && it.source == "android" && it.platform == "android" && it.dedupeKey!!.startsWith("android:") })
        assertEquals("com.example.puzzle", obs[0].sourceGameId)
        assertEquals("Puzzle \"Quest\"", obs[0].title)
        assertEquals(setOf("start", "end"), obs[0].payload.keys().asSequence().toSet())
        val r = Derive.run(obs, { })
        assertEquals(listOf(6, 30), r.playDays.sortedBy { it.minutes }.map { it.minutes })
        assertTrue(r.playDays.all { it.basis == "sessions" && it.platform == "android" && it.date == "2026-12-15" })
    }

    @Test fun phoneTokenGetsTheReportCookieAndNothingMore() {
        val web = WebHooks({ "<html>report</html>" }, { 0 })
        fun session(auth: String?, phone: String? = phoneToken, token: String? = receiverToken) = ReceiverLogic.handle(
            ByteArrayInputStream(req("POST", "/v1/report-session", auth)), { token }, { IngestResult(0, 0) }, web, null, { phone },
        )
        val ok = session(phoneToken)
        assertEquals(200, ok.status)
        assertEquals("no-store", ok.cacheControl)
        val o = JSONObject(ok.body)
        assertEquals(ReceiverLogic.COOKIE, o.getString("cookie"))
        assertEquals(ReceiverLogic.sessionValue(receiverToken), o.getString("session"))
        assertEquals(ReceiverLogic.COOKIE_MAX_AGE, o.getInt("max_age"))
        assertTrue(!ok.body.contains(receiverToken) && !ok.body.contains(phoneToken))
        // The value opens the report page as the report link's cookie does.
        val page = ReceiverLogic.handle(
            ByteArrayInputStream("GET / HTTP/1.1\r\nHost: x\r\nCookie: ${ReceiverLogic.COOKIE}=${o.getString("session")}\r\n\r\n".toByteArray()),
            { receiverToken }, { IngestResult(0, 0) }, web,
        )
        assertEquals(200, page.status)
        // Only the phone token: the receiver token, a wrong one, none, or no phone token yet all get the same 401.
        assertEquals(401, session(receiverToken).status)
        assertEquals(401, session("f".repeat(64)).status)
        assertEquals(401, session(null).status)
        assertEquals(401, session(phoneToken, phone = null).status)
        assertEquals(401, session(phoneToken, token = null).status)
        // Without the report wired in, the route does not exist; GET is not it.
        assertEquals(404, handle(req("POST", "/v1/report-session", phoneToken)).status)
        val get = ReceiverLogic.handle(ByteArrayInputStream(req("GET", "/v1/report-session", phoneToken)), { receiverToken }, { IngestResult(0, 0) }, web, null, { phoneToken })
        assertEquals(404, get.status)
    }

    @Test fun phoneTokenMayOnlySendAndroidSessions() {
        val stored = mutableListOf<Observation>()
        val ok = handle(req("POST", "/v1/observations", phoneToken, PHONE_BATCH), stored)
        assertEquals(200, ok.status)
        assertEquals(2, stored.size)

        val mac = Observation("mac", Kind.SESSION, "2026-12-15T20:06:00Z", "com.x", "X", "mac", JSONObject().put("start", "2026-12-15T20:00:00Z").put("end", "2026-12-15T20:06:00Z"), "mac:1")
        val macBody = Observation.toJsonArray(listOf(mac)).toString()
        assertEquals(403, handle(req("POST", "/v1/observations", phoneToken, macBody)).status)
        val total = mac.copy(source = "android", kind = Kind.TOTAL, platform = "android", dedupeKey = "android:t")
        assertEquals(403, handle(req("POST", "/v1/observations", phoneToken, Observation.toJsonArray(listOf(total)).toString())).status)
        // The receiver token still may send anything the receiver accepts, android included.
        assertEquals(200, handle(req("POST", "/v1/observations", receiverToken, macBody)).status)
        assertEquals(200, handle(req("POST", "/v1/observations", receiverToken, PHONE_BATCH)).status)
        // Everything else is closed to the phone token.
        assertEquals(401, handle(req("POST", "/v1/restore", phoneToken, PHONE_BATCH)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", "f".repeat(64), PHONE_BATCH)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", null, PHONE_BATCH)).status)
        // No phone token yet: nothing matches it.
        val none = ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/observations", phoneToken, PHONE_BATCH)), { receiverToken }, { IngestResult(0, 0) }, null, null, { null })
        assertEquals(401, none.status)
    }

    @Test fun restoreKeepsAndroidAndGpgRows() {
        val gpg = Observation("gpg", Kind.TOTAL, "2026-12-15T20:00:00Z", "com.example.puzzle", "Puzzle", "android", JSONObject().put("minutes", 90), "gpg:1")
        val rows = Observation.parseRestore(Observation.toJsonArray(Observation.parseArray(PHONE_BATCH, false) + gpg).toString())
        assertEquals(listOf("android", "android", "gpg"), rows.map { it.source })
    }

    @Test fun pairingLinkHoldsOnlyCheckedHostsAndThePhoneToken() {
        assertEquals("playd-pair://pair?h=192.168.1.20&p=8473&t=$phoneToken", PhonePair.link("192.168.1.20", 8473, phoneToken))
        assertEquals(
            "playd-pair://pair?h=10.0.0.5&p=8473&ts=shield.tail1234.ts.net&t=$phoneToken",
            PhonePair.link("10.0.0.5", 8473, phoneToken, "Shield.tail1234.ts.net."),
        )
        // A bad Tailscale name is left out; a public or malformed address, a bad port or a token that is not 64 hex characters gives no link.
        assertEquals("playd-pair://pair?h=172.16.0.9&p=8473&t=$phoneToken", PhonePair.link("172.16.0.9", 8473, phoneToken, "evil.com/x?"))
        for (bad in listOf("8.8.8.8", "172.32.0.1", "192.168.1", "192.168.01.2", "192.168.1.256", "host", "")) assertNull(bad, PhonePair.link(bad, 8473, phoneToken))
        assertNull(PhonePair.link("192.168.1.20", 0, phoneToken))
        assertNull(PhonePair.link("192.168.1.20", 8473, receiverToken))
        assertNull(PhonePair.link("192.168.1.20", 8473, phoneToken.uppercase()))
        assertEquals("100.100.1.2", PhonePair.lanHost("100.100.1.2"))
        // A long but ordinary MagicDNS name fits a QR code with the longest LAN address and port.
        val ts = "android-tv-shield." + "tail" + "0".repeat(20) + ".ts.net"
        val l = PhonePair.link("192.168.100.200", 65535, phoneToken, ts)!!
        assertTrue(l.contains("&ts=$ts&"))
        assertTrue(l.length <= Qr.capacity(Qr.MAX_VERSION))
        assertNotNull(PhonePair.qr("192.168.100.200", 65535, phoneToken, ts))
        // A name at the label limits does not fit: the code is made without it rather than not at all.
        val huge = "a".repeat(63) + "." + "b".repeat(63) + ".ts.net"
        assertTrue(PhonePair.link("192.168.100.200", 65535, phoneToken, huge)!!.length > Qr.capacity(Qr.MAX_VERSION))
        assertEquals(Qr.encode(PhonePair.link("192.168.100.200", 65535, phoneToken)!!).size, PhonePair.qr("192.168.100.200", 65535, phoneToken, huge)!!.size)
    }

    companion object {
        /** What the phone app POSTs for two sessions (phone/core/Wire.kt): fixed key order, whole-second UTC times, no `via`. */
        const val PHONE_BATCH = """[{"source":"android","kind":"session","observed_at":"2026-12-15T20:06:00Z","source_game_id":"com.example.puzzle","title":"Puzzle \"Quest\"","platform":"android","payload":{"start":"2026-12-15T20:00:00Z","end":"2026-12-15T20:06:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000001"},{"source":"android","kind":"session","observed_at":"2026-12-15T21:30:00Z","source_game_id":"com.example.racer","title":"Racer","platform":"android","payload":{"start":"2026-12-15T21:00:00Z","end":"2026-12-15T21:30:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000002"}]"""
    }

    @Test fun iconWritesRequirePhoneTokenAndReadsRequireReportCookie() {
        val path = "/v1/android-icon/com.example.game"
        var saved: ByteArray? = null
        val web = WebHooks({ "" }, { 0 }, readIcon = { saved }, storeIcon = { pkg, bytes ->
            assertEquals("com.example.game", pkg)
            saved = bytes
            true
        })
        fun call(request: String) = ReceiverLogic.handle(ByteArrayInputStream(request.toByteArray()), { receiverToken },
            { error("no observations") }, web, phoneToken = { phoneToken })
        fun post(auth: String, n: Int = 3, url: String = path) = call("POST $url HTTP/1.1\r\nAuthorization: Bearer $auth\r\nContent-Type: image/png\r\nContent-Length: $n\r\n\r\nabc")
        assertEquals(401, post(receiverToken).status)
        assertEquals(413, post(phoneToken, 100000).status)
        assertEquals(400, post(phoneToken, url = "$path/../x").status)
        assertNull(saved)
        assertEquals(200, post(phoneToken).status)
        assertEquals(401, call("GET $path HTTP/1.1\r\nAuthorization: Bearer $phoneToken\r\n\r\n").status)
        val get = call("GET $path HTTP/1.1\r\nCookie: pt_session=${ReceiverLogic.sessionValue(receiverToken)}\r\n\r\n")
        assertEquals("image/png", get.contentType)
        assertTrue(get.bytes!!.contentEquals("abc".toByteArray()))
    }
}
