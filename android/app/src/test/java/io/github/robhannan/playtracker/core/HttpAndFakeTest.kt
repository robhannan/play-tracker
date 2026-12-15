package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.sources.FakeSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class HttpAndFakeTest {
    private val now = Instant.parse("2026-12-15T10:00:00Z")

    @Test fun retryAfter() {
        assertEquals(30L, parseRetryAfter("30"))
        assertEquals(0L, parseRetryAfter("-5"))
        assertEquals(90L, parseRetryAfter("Tue, 15 Dec 2026 10:01:30 GMT", now))
        assertEquals(0L, parseRetryAfter("Tue, 15 Dec 2026 09:00:00 GMT", now))
        assertNull(parseRetryAfter(null)); assertNull(parseRetryAfter("soon")); assertNull(parseRetryAfter(" "))
    }

    private val noHttp = object : Http { override fun request(req: HttpRequest) = HttpResult.NetworkError("none") }
    private val noSecrets = object : Secrets { override fun get(key: String): String? = null; override fun put(key: String, value: String) {} }

    @Test fun fakeSourceEmitsOneUniqueObservationPerRun() {
        val ctx = SourceContext(noHttp, noSecrets, {}, { now })
        val (a, s1) = FakeSource().collect(ctx, null)
        val (b, s2) = FakeSource().collect(ctx, s1)
        assertEquals(1, a.size); assertEquals(1, b.size)
        assertEquals("fake:1", a[0].dedupeKey); assertEquals("fake:2", b[0].dedupeKey)
        assertEquals(2, s2.getInt("runs"))
        // same clock, still distinct keys; and the observation is valid on the wire
        Observation.fromJson(JSONObject(a[0].toJson().toString()))
    }
}
