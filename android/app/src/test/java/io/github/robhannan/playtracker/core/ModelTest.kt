package io.github.robhannan.playtracker.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ModelTest {
    private fun obs(source: String = "mac", key: String? = "k1") = Observation(
        source, Kind.SESSION, "2026-12-15T10:00:00Z", "com.example.game", "Game", "mac",
        JSONObject().put("start", "2026-12-15T09:00:00Z").put("end", JSONObject.NULL), key,
    )

    @Test fun roundTrip() {
        val o = obs()
        val j = o.toJson()
        assertEquals("session", j.getString("kind"))
        assertEquals("k1", j.getString("dedupe_key"))
        val back = Observation.fromJson(JSONObject(j.toString()))
        // JSONObject has no value equality, so compare the payload by its text.
        val empty = JSONObject()
        assertEquals(o.copy(payload = empty), back.copy(payload = empty))
        assertEquals(o.payload.getString("start"), back.payload.getString("start"))
        assertTrue(back.payload.isNull("end"))
    }

    @Test fun nullsAreWrittenAndReadBack() {
        val o = obs().copy(sourceGameId = null, title = null, platform = null, dedupeKey = null)
        val j = o.toJson()
        assertTrue(j.has("title") && j.isNull("title"))
        val back = Observation.fromJson(j)
        assertNull(back.title); assertNull(back.sourceGameId); assertNull(back.platform); assertNull(back.dedupeKey)
    }

    @Test fun everyKindRoundTrips() {
        for (k in Kind.entries) assertEquals(k, Kind.parse(k.wire))
        assertEquals("console_on", Kind.CONSOLE_ON.wire)
        assertNull(Kind.parse("SESSION"))
    }

    @Test fun rejectsBadFields() {
        fun bad(mut: (JSONObject) -> Unit) {
            val j = obs().toJson().also(mut)
            assertThrows(InvalidObservation::class.java) { Observation.fromJson(j) }
        }
        bad { it.remove("source") }
        bad { it.put("kind", "bogus") }
        bad { it.put("kind", "Session") }
        bad { it.put("observed_at", "yesterday") }
        bad { it.remove("observed_at") }
        bad { it.put("payload", "not an object") }
        bad { it.put("title", 5) }
        bad { it.put("dedupe_key", "") }
        bad { it.put("title", "x".repeat(600)) }
    }

    @Test fun receiverRules() {
        obs("mac").validateForReceiver()
        obs("tv").validateForReceiver()
        assertThrows(InvalidObservation::class.java) { obs("steam").validateForReceiver() }
        assertThrows(InvalidObservation::class.java) { obs("mac", null).validateForReceiver() }
    }

    @Test fun receiverAcceptsImportTotalsAndDailyOnly() {
        fun imp(source: String, kind: Kind = Kind.TOTAL, key: String? = "k") = Observation(
            source, kind, "2026-12-15T12:00:00Z", "title:x", "X", "switch", JSONObject().put("minutes", 60).put("at_least", true), key,
        )
        imp("import:switch-play-activity").validateForReceiver()
        imp("import:a").validateForReceiver()
        imp("import:" + "a".repeat(32)).validateForReceiver()
        for (bad in listOf("import:", "import:" + "a".repeat(33), "import:Upper", "import:a_b", "import:a b", "import:a:b", "import", "xximport:a", "import:a\n"))
            assertThrows(bad, InvalidObservation::class.java) { imp(bad).validateForReceiver() }
        imp("import:psn-gdpr", Kind.DAILY).validateForReceiver()
        for (k in listOf(Kind.SESSION, Kind.CONSOLE_ON, Kind.ALIAS, Kind.ASSIGN))
            assertThrows(k.name, InvalidObservation::class.java) { imp("import:switch-play-activity", k).validateForReceiver() }
        assertThrows(InvalidObservation::class.java) { imp("import:switch-play-activity", key = null).validateForReceiver() }
        // mac and tv are unchanged: any kind
        obs("mac").validateForReceiver()
        assertThrows(InvalidObservation::class.java) { imp("manual").validateForReceiver() }
    }

    @Test fun parseArrayForReceiver() {
        val body = Observation.toJsonArray(listOf(obs(key = "a"), obs("tv", "b"))).toString()
        assertEquals(2, Observation.parseArray(body, forReceiver = true).size)
        val e = assertThrows(InvalidObservation::class.java) {
            Observation.parseArray(Observation.toJsonArray(listOf(obs(), obs("psn"))).toString(), forReceiver = true)
        }
        assertTrue(e.message!!.startsWith("observation 1:"))
        // the same batch is fine when not checking for the receiver
        assertEquals(2, Observation.parseArray(Observation.toJsonArray(listOf(obs(), obs("psn"))).toString(), forReceiver = false).size)
        assertThrows(InvalidObservation::class.java) { Observation.parseArray("{}", true) }
        assertThrows(InvalidObservation::class.java) { Observation.parseArray("[1]", true) }
        assertEquals(0, Observation.parseArray(JSONArray().toString(), true).size)
    }

    @Test fun isoIsSecondPrecision() {
        assertEquals("2026-12-15T10:00:00Z", Instant.parse("2026-12-15T10:00:00.123456Z").iso())
    }
}
