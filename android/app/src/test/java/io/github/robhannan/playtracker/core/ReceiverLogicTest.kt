package io.github.robhannan.playtracker.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ReceiverLogicTest {
    private val token = "0123abcd"

    private fun obs(source: String, key: String?) = Observation(
        source, Kind.SESSION, "2026-12-15T10:00:00Z", null, null, null, JSONObject().put("start", "2026-12-15T09:00:00Z"), key,
    )

    private fun req(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method $path HTTP/1.1\r\nHost: x\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (b != null && headers.keys.none { it.equals("content-length", true) }) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    /** A sink that remembers keys: stored on first sight, duplicate afterwards. */
    private class Store {
        val keys = HashSet<String>()
        fun sink(list: List<Observation>): IngestResult {
            var s = 0
            list.forEach { if (keys.add(it.dedupeKey!!)) s++ }
            return IngestResult(s, list.size - s)
        }
    }

    private fun handle(raw: ByteArray, store: Store = Store(), tok: String? = token) =
        ReceiverLogic.handle(ByteArrayInputStream(raw), { tok }, store::sink)

    private val auth = mapOf("Authorization" to "Bearer $token")
    private fun batch(vararg o: Observation) = Observation.toJsonArray(o.toList()).toString()

    @Test fun idleConnectionGetsNoReply() {
        // A browser preconnect that never sends a byte must not be answered (the browser would read the reply as the
        // response to its next request on that socket): found 2026-12-15 as "Failed: bad request" on the page's Reset button.
        assertTrue(handle(ByteArray(0)).isNone)
        val timesOut = object : java.io.InputStream() { override fun read(): Int = throw java.net.SocketTimeoutException() }
        assertTrue(ReceiverLogic.handle(timesOut, { token }, Store()::sink).isNone)
        assertEquals(400, handle("GET / HT".toByteArray()).status)
    }

    @Test fun health() {
        val r = handle(req("GET", "/v1/health"))
        assertEquals(200, r.status); assertEquals("""{"ok":true}""", r.body)
        assertEquals(200, handle(req("GET", "/v1/health?x=1")).status)
    }

    @Test fun otherRoutesAre404() {
        assertEquals(404, handle(req("GET", "/")).status)
        assertEquals(404, handle(req("GET", "/v1/observations", auth)).status)
        assertEquals(404, handle(req("POST", "/v1/health", auth, "[]")).status)
        assertEquals(404, handle(req("POST", "/v1/export", auth, "[]")).status)
    }

    @Test fun storesThenCountsDuplicates() {
        val store = Store()
        val body = batch(obs("mac", "a"), obs("tv", "b"))
        val r1 = handle(req("POST", "/v1/observations", auth, body), store)
        assertEquals(200, r1.status); assertEquals("""{"stored":2,"duplicates":0}""", r1.body)
        val r2 = handle(req("POST", "/v1/observations", auth, batch(obs("mac", "a"), obs("mac", "c"))), store)
        assertEquals("""{"stored":1,"duplicates":1}""", r2.body)
    }

    @Test fun wrongOrMissingTokenIs401() {
        val body = batch(obs("mac", "a"))
        assertEquals(401, handle(req("POST", "/v1/observations", mapOf("Authorization" to "Bearer nope"), body)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", emptyMap(), body)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", mapOf("Authorization" to "Basic $token"), body)).status)
        assertEquals(401, handle(req("POST", "/v1/observations", auth, body), tok = null).status)
    }

    @Test fun validationFailuresAre400() {
        assertEquals(400, handle(req("POST", "/v1/observations", auth, batch(obs("steam", "a")))).status)
        assertEquals(400, handle(req("POST", "/v1/observations", auth, batch(obs("mac", null)))).status)
        assertEquals(400, handle(req("POST", "/v1/observations", auth, "not json")).status)
        assertEquals(400, handle("garbage\r\n\r\n".toByteArray()).status)
    }

    @Test fun oversizeBodyIs413AndNeedsLength() {
        val big = req("POST", "/v1/observations", auth + ("Content-Length" to "${ReceiverLogic.MAX_BODY + 1}"))
        assertEquals(413, handle(big).status)
        assertEquals(411, handle(req("POST", "/v1/observations", auth)).status)
        assertEquals(411, handle(req("POST", "/v1/observations", auth + ("Transfer-Encoding" to "chunked"))).status)
        // exactly at the limit is read (and then fails as bad JSON, not 413)
        val atLimit = req("POST", "/v1/observations", auth + ("Content-Length" to "${ReceiverLogic.MAX_BODY}")) + ByteArray(ReceiverLogic.MAX_BODY) { ' '.code.toByte() }
        assertEquals(400, handle(atLimit).status)
    }

    @Test fun truncatedBodyIs400() {
        val raw = req("POST", "/v1/observations", auth + ("Content-Length" to "100"), "[]")
        assertEquals(400, handle(raw).status)
    }

    @Test fun importTotalsAndDailyAreStoredOnceAndOtherImportKindsRefused() {
        fun imp(kind: Kind, key: String) = Observation(
            "import:switch-play-activity", kind, "2026-12-15T12:00:00Z", "title:x", "X", "switch",
            JSONObject().put("minutes", 60).put("last_played", JSONObject.NULL).put("first_played", JSONObject.NULL).put("at_least", true), key,
        )
        val store = Store()
        val ok = batch(imp(Kind.TOTAL, "i1"), imp(Kind.TOTAL, "i2"))
        assertEquals("""{"stored":2,"duplicates":0}""", handle(req("POST", "/v1/observations", auth, ok), store).body)
        assertEquals("""{"stored":0,"duplicates":2}""", handle(req("POST", "/v1/observations", auth, ok), store).body)
        val daily = Observation("import:psn-gdpr", Kind.DAILY, "2026-12-16T12:00:00Z", "title:x", "X", "ps", JSONObject().put("date", "2024-01-02").put("minutes", 60), "i3")
        assertEquals("""{"stored":1,"duplicates":0}""", handle(req("POST", "/v1/observations", auth, batch(daily)), store).body)
        assertEquals("""{"stored":0,"duplicates":1}""", handle(req("POST", "/v1/observations", auth, batch(daily)), store).body)
        assertEquals(400, handle(req("POST", "/v1/observations", auth, batch(imp(Kind.SESSION, "i4"))), store).status)
        assertEquals(401, handle(req("POST", "/v1/observations", emptyMap(), ok), store).status)
    }

    @Test fun sinkFailureIs500() {
        val r = ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/observations", auth, batch(obs("mac", "a")))), { token }, { error("db") })
        assertEquals(500, r.status)
    }

    @Test fun bearerParsing() {
        assertEquals("abc", ReceiverLogic.bearer("Bearer abc"))
        assertEquals("abc", ReceiverLogic.bearer("bearer   abc "))
        assertNull(ReceiverLogic.bearer("Bearer "))
        assertNull(ReceiverLogic.bearer("Bearerabc"))
        assertNull(ReceiverLogic.bearer(null))
    }

    @Test fun tokenCompare() {
        assertTrue(ReceiverLogic.tokenMatches("abc", "abc"))
        assertFalse(ReceiverLogic.tokenMatches("abc", "abd"))
        assertFalse(ReceiverLogic.tokenMatches("abc", "abcd"))
        assertFalse(ReceiverLogic.tokenMatches("abc", null))
        assertFalse(ReceiverLogic.tokenMatches(null, "abc"))
        assertFalse(ReceiverLogic.tokenMatches("", ""))
    }

    @Test fun headParsing() {
        val h = ReceiverLogic.readHead(ByteArrayInputStream("POST /a?b=1 HTTP/1.1\r\nHost: x\r\nX-Y:  z \r\n\r\nbody".toByteArray()))!!
        assertEquals("POST", h.method); assertEquals("/a", h.path); assertEquals("z", h.headers["x-y"])
        assertNull(ReceiverLogic.readHead(ByteArrayInputStream("GET / HTTP/1.1\r\n".toByteArray()))) // never ends
        assertNull(ReceiverLogic.readHead(ByteArrayInputStream(ByteArray(ReceiverLogic.MAX_HEAD + 10) { 'a'.code.toByte() })))
        assertNull(ReceiverLogic.readHead(ByteArrayInputStream("GET /\r\n\r\n".toByteArray())))
    }

    @Test fun responseSerialisation() {
        val s = String(Response(401, """{"error":"unauthorized"}""").serialize())
        assertTrue(s.startsWith("HTTP/1.1 401 Unauthorized\r\n"))
        assertTrue(s.contains("Content-Length: 24\r\n"))
        assertTrue(s.endsWith("\r\n\r\n{\"error\":\"unauthorized\"}"))
    }
}
