package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** WP10 backup: `GET /v1/export` pages, `POST /v1/restore`, and the round trip export -> restore into an empty store -> same derive output. */
class ExportRestoreTest {
    private val token = "ab12cd34"

    /** An in-memory observations table: ids from 1, INSERT OR IGNORE on a non-null dedupe_key. */
    internal class MemStore : ExportSource {
        val rows = ArrayList<StoredRow>()
        private var next = 1L
        fun insert(list: List<Observation>): IngestResult {
            var stored = 0
            for (o in list) {
                if (o.dedupeKey != null && rows.any { it.dedupeKey == o.dedupeKey }) continue
                rows.add(StoredRow(next++, o.source, o.kind.wire, o.observedAt, o.sourceGameId, o.title, o.platform, o.payload.toString(), o.dedupeKey))
                stored++
            }
            return IngestResult(stored, list.size - stored)
        }
        override fun sizes(since: Long, n: Int): RowSizes {
            val r = rows.filter { it.id > since }.take(n)
            return RowSizes(r.map { it.id }.toLongArray(), r.map { it.source.length + it.kind.length + it.observedAt.length + (it.title?.length ?: 0) + it.payload.length }.toIntArray())
        }
        override fun forEachRow(since: Long, upTo: Long, each: (StoredRow) -> Unit) { rows.filter { it.id in (since + 1)..upTo }.forEach(each) }
        fun observations(): List<Observation> = rows.map { Observation.fromJson(JSONObject(Export.line(it))) }
    }

    private fun req(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method $path HTTP/1.1\r\nHost: x\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (b != null) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    private val auth = mapOf("Authorization" to "Bearer $token")
    private fun header(r: Response, n: String) = r.headers.firstOrNull { it.first.equals(n, true) }?.second
    private fun body(r: Response) = String(r.serialize().let { b -> b.copyOfRange(indexOfBody(b), b.size) }, Charsets.UTF_8)
    private fun indexOfBody(b: ByteArray): Int { for (i in 0 until b.size - 3) if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() && b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()) return i + 4; return 0 }

    private fun export(store: MemStore, target: String, headers: Map<String, String> = auth, web: WebHooks? = null) =
        ReceiverLogic.handle(ByteArrayInputStream(req("GET", target, headers)), { token }, { IngestResult(0, 0) }, web, { s, l -> Export.page(store, s, l) })

    private fun restore(store: MemStore, jsonArray: String, headers: Map<String, String> = auth) =
        ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/restore", headers, jsonArray)), { token }, store::insert)

    private fun ob(source: String, kind: Kind, at: String, gid: String?, title: String?, platform: String?, payload: JSONObject, key: String?) =
        Observation(source, kind, at, gid, title, platform, payload, key)

    /** Every kind and source the app stores, including the manual decisions, an import, a row without a key and unicode/escapes in text. */
    private fun sample(): List<Observation> = listOf(
        ob("psn", Kind.TOTAL, "2026-12-01T10:00:00Z", "PPSA1", "Astro \"Bot\" é™", "ps5", JSONObject("""{"minutes":600,"last_played":"2026-11-30T20:00:00Z","first_played":null,"category":"ps5_native_game","concept_id":42}"""), "psn:PPSA1:600:a"),
        ob("psn", Kind.TOTAL, "2026-12-08T10:00:00Z", "PPSA1", "Astro Bot", "ps5", JSONObject("""{"minutes":690,"last_played":"2026-12-07T20:00:00Z","first_played":null}"""), "psn:PPSA1:690:b"),
        ob("steam", Kind.TOTAL, "2026-12-01T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"minutes":120,"last_played":"2026-11-20T20:00:00Z","first_played":null}"""), "steam:620:120"),
        ob("steam", Kind.TOTAL, "2026-12-09T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"minutes":180,"last_played":"2026-12-08T20:00:00Z","first_played":null}"""), "steam:620:180"),
        ob("xbox", Kind.DAILY, "2026-12-10T23:00:00Z", "T1", "Halo", "xbox", JSONObject("""{"date":"2026-12-10","minutes":45}"""), "xbox:T1:10"),
        ob("nintendo", Kind.DAILY, "2026-12-11T09:00:00Z", "APP1", "Zelda", "switch2", JSONObject("""{"date":"2026-12-10","minutes":95}"""), "nintendo:APP1:10"),
        ob("mac", Kind.SESSION, "2026-12-12T21:06:00Z", "com.example.hades", "Hades", "mac", JSONObject("""{"start":"2026-12-12T21:00:00Z","end":"2026-12-12T21:06:00Z","via":"steam"}"""), "mac:u1"),
        ob("tv", Kind.CONSOLE_ON, "2026-12-12T20:00:00Z", null, null, null, JSONObject("""{"device":"PS5","input":"hdmi2","start":"2026-12-12T19:00:00Z","end":"2026-12-12T20:00:00Z"}"""), "tv:ps5:1"),
        ob("import:switch-play-activity", Kind.TOTAL, "2026-12-15T12:00:00Z", "title:zelda", "Zelda", "switch2", JSONObject("""{"minutes":3600,"last_played":null,"first_played":null,"at_least":true}"""), "import:switch-play-activity:zelda:switch2:3600:2026-12-15"),
        ob("manual", Kind.ALIAS, "2026-12-14T08:00:00Z", null, null, null, JSONObject("""{"action":"merge","a":{"source":"psn","source_game_id":"PPSA1"},"b":{"source":"steam","source_game_id":"620"}}"""), "resolve:1"),
        ob("manual", Kind.ASSIGN, "2026-12-14T08:00:01Z", null, null, null, JSONObject("""{"interval":{"device":"PS5","start":"2026-12-12T19:00:00Z"},"game":{"source":"psn","source_game_id":"PPSA1"}}"""), "resolve:2"),
        ob("steam", Kind.TOTAL, "2026-12-09T11:00:00Z", "999", "No Key", "steam", JSONObject("""{"minutes":10,"last_played":null,"first_played":null}"""), null),
    )

    private fun pull(src: MemStore, limit: Int): Pair<List<String>, Int> {
        var since = 0L
        val lines = ArrayList<String>()
        var pages = 0
        while (true) {
            val r = export(src, "/v1/export?since=$since&limit=$limit")
            assertEquals(200, r.status)
            pages++
            lines += body(r).lines().filter { it.isNotEmpty() }
            since = header(r, "X-Last-Id")!!.toLong()
            if (header(r, "X-More") != "1") break
        }
        return lines to pages
    }

    @Test fun exportPagesInIdOrderWithFullRowsAndMoreHeaders() {
        val src = MemStore().also { it.insert(sample()) }
        val r = export(src, "/v1/export?since=0&limit=5")
        assertEquals(200, r.status)
        assertEquals("1", header(r, "X-More")); assertEquals("5", header(r, "X-Last-Id")); assertEquals("5", header(r, "X-Count"))
        val lines = body(r).lines().filter { it.isNotEmpty() }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), lines.map { JSONObject(it).getLong("id") })
        val first = JSONObject(lines[0])
        assertEquals(setOf("id", "source", "kind", "observed_at", "source_game_id", "title", "platform", "payload", "dedupe_key"), first.keys().asSequence().toSet())
        assertEquals(600, first.getJSONObject("payload").getInt("minutes"))
        assertEquals("psn:PPSA1:600:a", first.getString("dedupe_key"))
        val last = export(src, "/v1/export?since=10&limit=5")
        assertEquals("0", header(last, "X-More")); assertEquals("12", header(last, "X-Last-Id"))
        assertEquals(2, body(last).lines().count { it.isNotEmpty() })
        val none = export(src, "/v1/export?since=12")
        assertEquals("0", header(none, "X-More")); assertEquals("12", header(none, "X-Last-Id")); assertEquals("", body(none))
        val beyond = export(src, "/v1/export?since=500")
        assertEquals("500", header(beyond, "X-Last-Id")); assertEquals("0", header(beyond, "X-More"))
    }

    @Test fun pagesAreCutByBytesToo() {
        val src = MemStore().also { it.insert(sample()) }
        val p = Export.page(src, 0, 5000, maxBytes = 1)  // always at least one row, then the byte cap stops it
        assertEquals(1, p.count); assertTrue(p.more); assertEquals(1L, p.lastId)
        val q = Export.page(src, 0, 5000, maxBytes = 700)
        assertTrue(q.count in 2..5); assertTrue(q.more)
        assertEquals(12, Export.page(src, 0, 99999).count)  // limit is clamped to MAX_ROWS, then there are only 12
    }

    @Test fun exportNeedsTheBearerTokenAndIgnoresCookies() {
        val src = MemStore().also { it.insert(sample()) }
        assertEquals(401, export(src, "/v1/export?since=0", headers = emptyMap()).status)
        assertEquals(401, export(src, "/v1/export?since=0", headers = mapOf("Authorization" to "Bearer nope")).status)
        val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}", "Origin" to "http://x", "X-CSRF" to ReceiverLogic.csrfValue(token))
        assertEquals(401, export(src, "/v1/export?since=0", headers = cookie).status)
        assertEquals(401, export(src, "/v1/export?t=$token", headers = emptyMap()).status)
        assertEquals(400, export(src, "/v1/export?since=abc").status)
        assertEquals(400, export(src, "/v1/export?limit=0").status)
        assertNull(header(export(src, "/v1/export?since=0", headers = emptyMap()), "X-Last-Id"))
    }

    @Test fun roundTripGivesTheSameDeriveOutputAndRestoreIsIdempotent() {
        val a = MemStore().also { it.insert(sample()) }
        val (lines, pages) = pull(a, limit = 5)
        assertEquals(12, lines.size); assertEquals(3, pages)

        val b = MemStore()
        // restore in chunks of 4, ids dropped, every line as written
        for (chunk in lines.chunked(4)) {
            val r = restore(b, "[" + chunk.joinToString(",") + "]")
            assertEquals(body(r), 200, r.status)
        }
        assertEquals(a.rows.size, b.rows.size)
        // identical rows, including the one stored without a dedupe_key (it gets a stable restore key)
        fun norm(s: MemStore) = s.rows.map { listOf(it.source, it.kind, it.observedAt, it.sourceGameId, it.title, it.platform, JSONObject(it.payload).toString()) }
        assertEquals(norm(a), norm(b))
        assertTrue(b.rows.last().dedupeKey!!.startsWith("restore:"))
        assertEquals(Derive.run(a.observations()), Derive.run(b.observations()))
        assertTrue(Derive.run(b.observations()).playDays.isNotEmpty())

        // a second run changes nothing, and restoring into the store the rows came from changes nothing either
        for (chunk in lines.chunked(4)) assertTrue(body(restore(b, "[" + chunk.joinToString(",") + "]")).contains("\"stored\":0"))
        assertEquals(12, b.rows.size)
        // (the row stored without a key is the one that would be stored again in the source store: it has no key there to match)
        assertTrue(body(restore(a, "[" + lines.joinToString(",") + "]")).contains("\"duplicates\":11"))
        assertEquals(13, a.rows.size)
    }

    @Test fun restoreAcceptsEveryStoredKindAndSourceThatTheReceiverRoutesRefuse() {
        for (o in sample()) {
            val one = "[" + Export.line(StoredRow(1, o.source, o.kind.wire, o.observedAt, o.sourceGameId, o.title, o.platform, o.payload.toString(), o.dedupeKey)) + "]"
            assertEquals("restore ${o.source}/${o.kind}", 200, restore(MemStore(), one).status)
        }
        // the ordinary route does refuse them (psn totals, manual decisions, import sessions): why /v1/restore exists
        val psn = "[" + Export.line(StoredRow(1, "psn", "total", "2026-12-01T10:00:00Z", "A", "A", "ps5", """{"minutes":1}""", "k")) + "]"
        val r = ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/observations", auth, psn)), { token }, { IngestResult(1, 0) })
        assertEquals(400, r.status)
    }

    @Test fun restoreIsBearerOnlyAndValidates() {
        val s = MemStore()
        val row = Export.line(StoredRow(1, "psn", "total", "2026-12-01T10:00:00Z", "A", "A", "ps5", """{"minutes":1}""", "k"))
        assertEquals(401, restore(s, "[$row]", emptyMap()).status)
        val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}", "Origin" to "http://x", "X-CSRF" to ReceiverLogic.csrfValue(token))
        assertEquals(401, restore(s, "[$row]", cookie).status)
        assertEquals(400, restore(s, "[" + row.replace("\"psn\"", "\"evil\"") + "]").status)
        assertEquals(400, restore(s, "[" + row.replace("\"total\"", "\"nonsense\"") + "]").status)
        assertEquals(400, restore(s, "[" + row.replace("2026-12-01T10:00:00Z", "yesterday") + "]").status)
        assertEquals(400, restore(s, "{}").status)
        assertTrue(s.rows.isEmpty())
        assertEquals(200, restore(s, "[$row]").status)
        assertFalse(s.rows.isEmpty())
    }

    @Test fun aStreamedResponseWritesNoContentLengthAndSerializeStillGivesOne() {
        val src = MemStore().also { it.insert(sample()) }
        val r = export(src, "/v1/export?since=0")
        val out = java.io.ByteArrayOutputStream()
        r.writeTo(out)
        val text = out.toString("UTF-8")
        assertFalse(text.contains("Content-Length"))
        assertTrue(text.startsWith("HTTP/1.1 200 OK"))
        assertTrue(String(r.serialize(), Charsets.UTF_8).contains("Content-Length"))
    }
}
