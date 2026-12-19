package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtDecision
import io.github.robhannan.playtracker.core.art.ArtDecisions
import io.github.robhannan.playtracker.core.art.SgdbUserRow
import io.github.robhannan.playtracker.core.art.StoredArt
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.Resolve
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant

/** Art choices and SteamGridDB pins as `art` observations (WP10): they are backed up and restored, replayed into the tables, and invisible to derive. */
class ArtDecisionTest {
    private val token = "ab12cd34"
    private val t0 = Instant.parse("2026-12-16T10:00:00Z")
    private val psn = KeyRef("psn", "PPSA1")
    private val steam = KeyRef("steam", "620")

    private var n = 0
    private fun id() = "id${n++}"

    /** The tables' side of the story, as Db.replayArt does it: the applied marker, and per key the pin / "platform" choice. */
    private class Tables {
        var applied = 0L
        val pin = HashMap<KeyRef, Long>()
        val platform = HashSet<KeyRef>()
        val applyLog = ArrayList<KeyRef>()
        fun replay(store: ExportRestoreTest.MemStore): Int {
            val rows = store.rows.filter { it.kind == "art" }.mapNotNull { r -> ArtDecisions.parse(JSONObject(r.payload))?.let { StoredArt(r.id, r.observedAt, it) } }
            val top = rows.maxOfOrNull { it.id } ?: return 0
            if (top <= applied) return 0
            val todo = ArtDecisions.pending(rows, applied)
            for (d in todo) {
                applyLog.add(d.key)
                if (d.sgdbId != null) { pin[d.key] = d.sgdbId; platform.remove(d.key) }
                else if (d.usePlatform) platform.add(d.key) else platform.remove(d.key)
            }
            applied = top
            return todo.size
        }
    }

    @Test fun eachKeyGetsItsOwnObservationWithANewDedupeKeyEveryTime() {
        val c = Resolve.ArtChoice(listOf(psn, steam), usePlatform = false, sgdbId = 4242)
        val a = ArtDecisions.toObservations(c, t0, ::id)
        val b = ArtDecisions.toObservations(c, t0.plusSeconds(10), ::id)
        assertEquals(2, a.size)
        assertTrue(a.all { it.source == "manual" && it.kind == Kind.ART && it.sourceGameId == null && it.dedupeKey!!.startsWith("art:") })
        assertEquals(4, (a + b).map { it.dedupeKey }.toSet().size)
        assertEquals(listOf("2026-12-16T10:00:00Z", "2026-12-16T10:00:01Z"), a.map { it.observedAt })
        assertEquals(ArtDecision(psn, false, 4242), ArtDecisions.parse(a[0].payload))
        assertEquals(ArtDecision(steam, true, null), ArtDecisions.parse(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(steam), true), t0, ::id)[0].payload))
        assertNull(ArtDecisions.parse(JSONObject("""{"key":{"source":"psn","source_game_id":"A"},"use":"platform","sgdb_id":5}""")))
        assertNull(ArtDecisions.parse(JSONObject("""{"use":"sgdb"}""")))
    }

    @Test fun theLatestDecisionPerKeyWinsAndOnlyNewerOnesArePending() {
        fun s(id: Long, at: Int, d: ArtDecision) = StoredArt(id, t0.plusSeconds(at.toLong()).toString(), d)
        val all = listOf(
            s(1, 0, ArtDecision(psn, false, 7)), s(2, 1, ArtDecision(psn, true, null)), s(3, 2, ArtDecision(steam, false, 9)),
        )
        assertEquals(listOf(ArtDecision(psn, true, null), ArtDecision(steam, false, 9)), ArtDecisions.pending(all, 0))
        assertEquals(listOf(ArtDecision(steam, false, 9)), ArtDecisions.pending(all, 2))
        assertTrue(ArtDecisions.pending(all, 3).isEmpty())
        // an older decision restored later (higher id, earlier time) does not override the newer one already applied
        val restoredOld = all + s(4, -5, ArtDecision(psn, false, 1))
        assertTrue(ArtDecisions.pending(restoredOld, 3).isEmpty())
    }

    @Test fun aPinAndAnArtChoiceSurviveExportRestoreIntoAnEmptyStoreAndReplay() {
        val src = ExportRestoreTest.MemStore()
        src.insert(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn, steam), false, 4242), t0, ::id))
        src.insert(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(KeyRef("xbox", "T1")), true), t0.plusSeconds(60), ::id))
        src.insert(ArtDecisions.toObservations(Resolve.ArtChoice(listOf(steam), false, 99), t0.plusSeconds(120), ::id))  // re-pin: latest wins
        val thumbnail = io.github.robhannan.playtracker.core.art.ImageChoice(99, io.github.robhannan.playtracker.core.art.ArtRole.LANDSCAPE, io.github.robhannan.playtracker.core.report.ArtRef("https://cdn2.steamgriddb.com/thumb/grid.jpg", 920, 430))
        src.insert(thumbnail.observations(listOf(steam), t0.plusSeconds(180)))
        val live = Tables().also { it.replay(src) }
        assertEquals(mapOf(psn to 4242L, steam to 99L), live.pin)
        assertEquals(setOf(KeyRef("xbox", "T1")), live.platform)

        // export it all (small pages), restore into an empty store through /v1/restore, replay into empty tables
        val lines = ArrayList<String>()
        var since = 0L
        while (true) {
            val r = ReceiverLogic.handle(ByteArrayInputStream(req("GET", "/v1/export?since=$since&limit=2")), { token }, { IngestResult(0, 0) }, null, { s, l -> Export.page(src, s, l) })
            val text = String(r.serialize()).substringAfter("\r\n\r\n")
            lines += text.lines().filter { it.isNotEmpty() }
            since = r.headers.first { it.first == "X-Last-Id" }.second.toLong()
            if (r.headers.first { it.first == "X-More" }.second != "1") break
        }
        assertEquals(5, lines.size)
        val dst = ExportRestoreTest.MemStore()
        val resp = ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/restore", "[" + lines.joinToString(",") + "]")), { token }, dst::insert)
        assertEquals(200, resp.status)
        val restored = Tables()
        assertEquals(3, restored.replay(dst))            // psn, xbox, steam: one decision per key
        assertEquals(live.pin, restored.pin)
        assertEquals(live.platform, restored.platform)
        // idempotent: nothing newer than what is applied, so a second replay (and a second restore) changes nothing and applies nothing
        assertEquals(0, restored.replay(dst))
        ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/restore", "[" + lines.joinToString(",") + "]")), { token }, dst::insert)
        assertEquals(5, dst.rows.size)
        assertEquals(thumbnail, io.github.robhannan.playtracker.core.art.ImageChoice.parse(JSONObject(dst.rows.last().payload)))
        assertEquals(0, restored.replay(dst))
        assertEquals(3, restored.applyLog.size)
    }

    @Test fun deriveIgnoresArtObservations() {
        assertFalse(Kind.ART in Derive.KINDS)
        val base = listOf(
            Observation("psn", Kind.TOTAL, "2026-12-01T10:00:00Z", "PPSA1", "Astro", "ps5", JSONObject("""{"minutes":600,"last_played":"2026-11-30T20:00:00Z","first_played":null}"""), "a"),
            Observation("steam", Kind.TOTAL, "2026-12-01T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"minutes":120,"last_played":"2026-11-20T20:00:00Z","first_played":null}"""), "b"),
            Observation("steam", Kind.DAILY, "2026-12-02T10:00:00Z", "620", "Portal 2", "steam", JSONObject("""{"date":"2026-12-02","minutes":30}"""), "c"),
        )
        val art = ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn, steam, KeyRef("nope", "x")), false, 4242), t0, ::id) +
            ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn), true), t0.plusSeconds(60), ::id)
        assertEquals(Derive.run(base), Derive.run(base + art))
        assertEquals(Derive.run(base), Derive.run(art + base))
    }

    @Test fun theMigrationMakesExactlyOneObservationPerExistingUserRow() {
        val rows = listOf(
            SgdbUserRow("steam", "620", 1001, "user", "ok"),          // 4 pins
            SgdbUserRow("psn", "PPSA1", 1002, "user", "ok"),
            SgdbUserRow("xbox", "T1", 1003, "user", "ok"),
            SgdbUserRow("nintendo", "APP1", 1004, "user", "ok"),
            SgdbUserRow("steam", "10", 2001, "user", "cleared"),      // 3 cleared after a pin (how stays user): a platform choice, once
            SgdbUserRow("steam", "11", null, "user", "cleared"),      // cleared with no match
            SgdbUserRow("psn", "PPSA2", 2002, "exact", "cleared"),    // cleared over an automatic match
            SgdbUserRow("steam", "12", 3001, "steam", "ok"),          // automatic matches and misses are not user rows
            SgdbUserRow("steam", "13", null, "none", "none"),
            SgdbUserRow("psn", "PPSA3", 3002, "near", "ok"),
        )
        val obs = ArtDecisions.fromExistingRows(rows, t0)
        assertEquals(7, obs.size)
        assertEquals(7, obs.map { it.dedupeKey }.toSet().size)
        assertEquals(rows.take(7).map { KeyRef(it.source, it.sourceGameId) }, obs.map { ArtDecisions.parse(it.payload)!!.key })
        assertEquals(listOf(1001L, 1002L, 1003L, 1004L), obs.take(4).map { ArtDecisions.parse(it.payload)!!.sgdbId })
        assertTrue(obs.drop(4).all { ArtDecisions.parse(it.payload)!!.usePlatform })
        // running it again (same rows) gives the same dedupe keys: a second run stores nothing new
        assertEquals(obs.map { it.dedupeKey }, ArtDecisions.fromExistingRows(rows, t0.plusSeconds(500)).map { it.dedupeKey })
        assertTrue(obs.all { it.source == "manual" && it.kind == Kind.ART })
    }

    @Test fun theOrdinaryReceiverRouteStillRefusesArtObservations() {
        val o = ArtDecisions.toObservations(Resolve.ArtChoice(listOf(psn), true), t0, ::id)
        val r = ReceiverLogic.handle(ByteArrayInputStream(req("POST", "/v1/observations", Observation.toJsonArray(o).toString())), { token }, { IngestResult(1, 0) })
        assertEquals(400, r.status)
        assertNotEquals(200, r.status)
    }

    private fun req(method: String, path: String, body: String? = null): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method $path HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\n")
            if (b != null) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }
}
