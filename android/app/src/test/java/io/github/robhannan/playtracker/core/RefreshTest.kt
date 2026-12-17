package io.github.robhannan.playtracker.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant

class RefreshTest {
    private val t0 = Instant.parse("2026-12-17T20:00:00Z")
    private fun min(m: Long) = t0.plusSeconds(m * 60)

    @Test fun parsesTheConsoles() {
        assertEquals(Refresh.Console.PS5, Refresh.parseBody("""{"console":"ps5"}"""))
        assertEquals(Refresh.Console.XBOX, Refresh.parseBody("""{"console":"xbox","why":"input changed"}"""))
        assertEquals(Refresh.Console.SWITCH, Refresh.parseBody("""{"console":"switch"}"""))
        for (bad in listOf("""{"console":"PS5"}""", """{"console":"wii"}""", "{}", "[]", "nope", "")) {
            try { Refresh.parseBody(bad); fail(bad) } catch (e: InvalidObservation) { }
        }
    }

    @Test fun runsAfterTheDelayAndNeverInsideTheCooldown() {
        assertEquals(min(3), Refresh.runAt(t0, null))
        // The last early run started 2 minutes ago: the next waits until 10 minutes after it.
        assertEquals(min(8), Refresh.runAt(t0, min(-2)))
        // Long ago: just the delay.
        assertEquals(min(3), Refresh.runAt(t0, min(-60)))
    }

    @Test fun forcesPsnOnlyWhenTheTitlesAreNotFresh() {
        fun st(at: Instant) = JSONObject().put("titles_at", at.toString())
        assertTrue(Refresh.forcePsn(null, t0))
        assertTrue(Refresh.forcePsn(JSONObject(), t0))
        assertFalse(Refresh.forcePsn(st(min(-5)), t0))
        assertTrue(Refresh.forcePsn(st(min(-10)), t0))
        assertTrue(Refresh.forcePsn(st(min(-120)), t0))
        assertTrue(Refresh.forcePsn(st(min(30)), t0))  // clock went back
    }

    private fun req(body: String?, headers: String = "") = ByteArrayInputStream(
        ("POST /v1/refresh HTTP/1.1\r\nHost: x\r\n$headers" + (if (body != null) "Content-Length: ${body.toByteArray().size}\r\n" else "") + "\r\n" + (body ?: "")).toByteArray(),
    )

    @Test fun routeBooksWithoutAToken() {
        val booked = mutableListOf<Refresh.Console>()
        val r = ReceiverLogic.handle(req("""{"console":"ps5"}"""), { "secret" }, { IngestResult(0, 0) }, refresh = { booked += it; min(3) })
        assertEquals(200, r.status)
        assertEquals(listOf(Refresh.Console.PS5), booked)
        val j = JSONObject(r.body)
        assertEquals("ps5", j.getString("console"))
        assertEquals("2026-12-17T20:03:00Z", j.getString("run_at"))
    }

    @Test fun routeRejectsBadRequests() {
        var calls = 0
        val book: (Refresh.Console) -> Instant = { calls++; t0 }
        fun status(raw: ByteArrayInputStream) = ReceiverLogic.handle(raw, { "secret" }, { IngestResult(0, 0) }, refresh = book).status
        assertEquals(400, status(req("""{"console":"wii"}""")))
        assertEquals(411, status(req(null)))
        assertEquals(411, status(req("""{"console":"ps5"}""", "Transfer-Encoding: chunked\r\n")))
        assertEquals(413, status(req("{\"console\":\"ps5\",\"pad\":\"" + "x".repeat(2000) + "\"}")))
        assertEquals(0, calls)
        // A failed booking is a 500 with no detail.
        assertEquals(500, ReceiverLogic.handle(req("""{"console":"xbox"}"""), { "secret" }, { IngestResult(0, 0) }, refresh = { throw IllegalStateException() }).status)
        // Not wired in: unknown route.
        assertEquals(404, ReceiverLogic.handle(req("""{"console":"ps5"}"""), { "secret" }, { IngestResult(0, 0) }).status)
    }
}
