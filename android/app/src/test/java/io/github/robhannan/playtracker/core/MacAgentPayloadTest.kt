package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A batch exactly as mac-agent/ (WP5) POSTs it (JSONEncoder, sorted keys): the receiver accepts it and derive reads it. */
class MacAgentPayloadTest {
    private val body = """[
{"dedupe_key":"mac:7f0c2a3e-0000-4000-8000-000000000001","kind":"session","observed_at":"2026-12-15T20:06:00Z","payload":{"end":"2026-12-15T20:06:00Z","start":"2026-12-15T20:00:00Z","via":"steam"},"platform":"mac","source":"mac","source_game_id":"com.example.hades","title":"Hades"},
{"dedupe_key":"mac:7f0c2a3e-0000-4000-8000-000000000002","kind":"session","observed_at":"2026-12-15T21:30:00Z","payload":{"end":"2026-12-15T21:30:00Z","start":"2026-12-15T21:00:00Z"},"platform":"mac","source":"mac","source_game_id":"com.example.native","title":"Native Game"}
]"""

    @Test fun receiverAcceptsTheAgentBatchAndDeriveCountsTheSessions() {
        val obs = Observation.parseArray(body, forReceiver = true)
        assertEquals(2, obs.size)
        assertTrue(obs.all { it.kind == Kind.SESSION && it.source == "mac" && it.platform == "mac" })
        assertEquals("mac:7f0c2a3e-0000-4000-8000-000000000001", obs[0].dedupeKey)
        assertEquals("steam", obs[0].payload.getString("via"))
        assertTrue(!obs[1].payload.has("via"))
        val r = Derive.run(obs, { })
        assertEquals(listOf(6, 30), r.playDays.sortedBy { it.minutes }.map { it.minutes })
        assertTrue(r.playDays.all { it.basis == "sessions" && it.platform == "mac" && it.date == "2026-12-15" })
    }
}
