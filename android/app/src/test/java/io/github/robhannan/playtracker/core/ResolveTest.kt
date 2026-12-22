package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.ResolveAction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class ResolveTest {
    private val t0 = Instant.parse("2026-12-16T12:00:00Z")
    private var n = 0
    private fun ids() = "id${n++}"
    private fun obs(actions: List<ResolveAction>, known: (KeyRef) -> Boolean = { true }, at: Instant = t0) = Resolve.toObservations(actions, at, known, ::ids)

    private fun bad(body: String) {
        try { Resolve.parse(body); fail("accepted: $body") } catch (e: InvalidObservation) { /* expected */ }
    }

    private val k1 = """{"source":"psn","source_game_id":"A"}"""
    private val k2 = """{"source":"steam","source_game_id":"1"}"""

    @Test fun hidingFollowsThePackageAcrossSyncsAndRestoreReplaysAllHistory() {
        val key = KeyRef("android", "app.companion")
        fun decision(action: String, at: Instant) = Resolve.toObservations(
            Resolve.parse("""{"action":"$action","keys":[${key.toJson()}]}"""), at,
            { it == key && action == "hide" }, isHidden = { it == key }, gameName = { "Mothership" },
        ).single()
        fun session(id: String, at: Instant) = Observation(
            "android", Kind.SESSION, at.iso(), id, "Mothership", "android",
            JSONObject().put("start", at.minusSeconds(600).iso()).put("end", at.iso()), id + at,
        )
        val play = listOf(session(key.sourceGameId, t0.minusSeconds(3600)), session(key.sourceGameId, t0.plusSeconds(3600)))
        val hide = Observation.fromJson(decision("hide", t0).toJson())
        assertEquals("Mothership", hide.title)
        assertEquals(Derive.run(emptyList()), Derive.run(play + hide))
        val other = session("another.package", t0)
        assertEquals(Derive.run(listOf(other)), Derive.run(play + hide + other))
        val restore = decision("restore", t0.plusSeconds(7200))
        assertEquals(Derive.run(play), Derive.run(listOf(restore, hide) + play))
    }

    @Test fun parsesEachAction() {
        assertEquals(ResolveAction.Merge(KeyRef("psn", "A"), KeyRef("steam", "1")), Resolve.parse("""{"action":"merge","a":$k1,"b":$k2}""").single())
        assertEquals(ResolveAction.Split(listOf(KeyRef("psn", "A")), true), Resolve.parse("""{"action":"split","a":$k1}""").single())
        assertEquals(ResolveAction.Split(listOf(KeyRef("psn", "A"), KeyRef("steam", "1")), false), Resolve.parse("""{"action":"split","keys":[$k1,$k2],"together":false}""").single())
        assertEquals(ResolveAction.Reset(listOf(KeyRef("psn", "A"))), Resolve.parse("""[{"action":"reset","keys":[$k1,$k1]}]""").single())
        assertEquals(
            ResolveAction.Assign("PS5", "2026-12-15T19:00:00Z", KeyRef("psn", "A")),
            Resolve.parse("""{"action":"assign","interval":{"device":"PS5","start":"2026-12-15T19:00:00Z"},"game":$k1}""").single(),
        )
        assertEquals(2, Resolve.parse("""[{"action":"split","a":$k1},{"action":"merge","a":$k1,"b":$k2}]""").size)
    }

    @Test fun rejectsBadBodies() {
        bad("")
        bad("not json")
        bad("[]")
        bad("""{"action":"explode"}""")
        bad("""{"action":"merge","a":$k1}""")
        bad("""{"action":"merge","a":$k1,"b":$k1}""")
        bad("""{"action":"merge","a":{"source":"psn"},"b":$k2}""")
        bad("""{"action":"merge","a":{"source":"psn","source_game_id":5},"b":$k2}""")
        bad("""{"action":"split"}""")
        bad("""{"action":"split","keys":[]}""")
        bad("""{"action":"assign","interval":{"device":"PS5","start":"yesterday"},"game":$k1}""")
        bad("""{"action":"assign","interval":{"start":"2026-12-15T19:00:00Z"},"game":$k1}""")
        bad("""{"action":"assign","game":$k1}""")
        bad("[" + (1..33).joinToString(",") { """{"action":"split","a":$k1}""" } + "]")
        bad("""{"action":"split","a":{"source":"${"x".repeat(201)}","source_game_id":"1"}}""")
        bad("[1]")
    }

    @Test fun unknownKeysAreRejectedNotSilentlyIgnored() {
        try { obs(Resolve.parse("""{"action":"merge","a":$k1,"b":$k2}"""), known = { it.source == "psn" }); fail() } catch (e: InvalidObservation) { /* expected */ }
    }

    @Test fun decisionsAreStoredAsAliasObservationsWithUniqueKeysAndRisingTimes() {
        val list = obs(Resolve.parse("""{"action":"split","keys":[$k1,$k2]}"""))
        // two splits, then one merge to keep the detached keys together
        assertEquals(listOf("split", "split", "merge"), list.map { it.payload.getString("action") })
        assertEquals(listOf("2026-12-16T12:00:00Z", "2026-12-16T12:00:01Z", "2026-12-16T12:00:02Z"), list.map { it.observedAt })
        assertEquals(3, list.map { it.dedupeKey }.toSet().size)
        assertTrue(list.all { it.kind == Kind.ALIAS && it.source == "manual" && it.sourceGameId == null && it.dedupeKey!!.startsWith("resolve:") })
        val single = obs(Resolve.parse("""{"action":"split","keys":[$k1,$k2],"together":false}"""))
        assertEquals(listOf("split", "split"), single.map { it.payload.getString("action") })
    }

    @Test fun anAssignIsStoredAsAnAssignObservation() {
        val o = obs(Resolve.parse("""{"action":"assign","interval":{"device":"PS5","start":"2026-12-15T19:00:00Z"},"game":$k1}""")).single()
        assertEquals(Kind.ASSIGN, o.kind)
        assertEquals("PS5", o.payload.getJSONObject("interval").getString("device"))
        assertEquals("A", o.payload.getJSONObject("game").getString("source_game_id"))
        // it must pass the receiver's own observation validation of shape (kind assign is valid on the wire)
        val back = Observation.fromJson(o.toJson())
        assertEquals(Kind.ASSIGN, back.kind)
    }

    // ---- through derive ----

    private fun total(src: String, id: String, title: String, plat: String, at: String, minutes: Int, lp: String, concept: Long? = null) = Observation(
        src, Kind.TOTAL, at, id, title, plat,
        JSONObject().put("minutes", minutes).put("last_played", lp).put("first_played", JSONObject.NULL).also { if (concept != null) it.put("concept_id", concept) },
        "t$id$at$minutes",
    )

    /** Steam "HELLDIVERS" plus a PSN concept cluster of two titleIds (PS4 + PS5) with the same name: the cluster merges with Steam by name. */
    private fun cluster() = listOf(
        total("steam", "553850", "HELLDIVERS", "steam", "2026-12-10T10:00:00Z", 100, "2026-12-09T09:00:00Z"),
        total("psn", "CUSA1", "HELLDIVERS", "ps4", "2026-12-10T10:01:00Z", 50, "2026-12-09T09:00:00Z", concept = 9),
        total("psn", "PPSA1", "HELLDIVERS", "ps5", "2026-12-10T10:02:00Z", 70, "2026-12-09T09:00:00Z", concept = 9),
        total("steam", "999", "Other", "steam", "2026-12-10T10:03:00Z", 10, "2026-12-09T09:00:00Z"),
    )

    private fun how(o: List<Observation>) = Derive.run(o).aliases.associate { it.source + "/" + it.sourceGameId to (it.gameId to it.how) }

    @Test fun splittingANameMergedClusterDetachesItAsOneGameAndSurvivesRebuilds() {
        val base = cluster()
        val merged = how(base)
        assertEquals(setOf(merged["steam/553850"]!!.first), setOf(merged["psn/CUSA1"]!!.first, merged["psn/PPSA1"]!!.first))
        assertEquals("name", merged["psn/CUSA1"]!!.second); assertEquals("name", merged["psn/PPSA1"]!!.second); assertEquals("exact", merged["steam/553850"]!!.second)

        // the page's one-click Split sends every name-tagged key of the game
        val split = obs(Resolve.parse("""{"action":"split","keys":[{"source":"psn","source_game_id":"CUSA1"},{"source":"psn","source_game_id":"PPSA1"}]}"""))
        val after = base + split
        val h = how(after)
        assertTrue("Steam alone", h["steam/553850"]!!.first != h["psn/CUSA1"]!!.first)
        assertEquals("the PSN cluster stays one game", h["psn/CUSA1"]!!.first, h["psn/PPSA1"]!!.first)
        assertEquals("user", h["psn/CUSA1"]!!.second)
        assertEquals("exact", h["steam/553850"]!!.second)   // no tag left on the Steam game
        assertEquals(3, Derive.run(after).games.size)
        // rebuilding twice, in another order, and after new data: still split
        assertEquals(Derive.run(after), Derive.run(after.reversed()))
        val more = after + total("steam", "553850", "HELLDIVERS", "steam", "2026-12-12T10:00:00Z", 130, "2026-12-12T09:00:00Z")
        assertEquals(3, Derive.run(more).games.size)
    }

    @Test fun resetBringsTheAutomaticMergeBack() {
        val split = obs(Resolve.parse("""{"action":"split","keys":[{"source":"psn","source_game_id":"CUSA1"},{"source":"psn","source_game_id":"PPSA1"}]}"""))
        val reset = obs(Resolve.parse("""{"action":"reset","keys":[{"source":"psn","source_game_id":"CUSA1"},{"source":"psn","source_game_id":"PPSA1"}]}"""), at = Instant.parse("2026-12-17T10:00:00Z"))
        assertEquals(how(cluster()), how(cluster() + split + reset))
    }

    @Test fun aHandMergeJoinsTwoGamesAndResetUndoesIt() {
        val base = cluster()
        val merge = obs(Resolve.parse("""{"action":"merge","a":{"source":"steam","source_game_id":"553850"},"b":{"source":"steam","source_game_id":"999"}}"""))
        val h = how(base + merge)
        assertEquals(h["steam/553850"]!!.first, h["steam/999"]!!.first)
        assertEquals("user", h["steam/999"]!!.second)
        val undo = obs(Resolve.parse("""{"action":"reset","keys":[{"source":"steam","source_game_id":"553850"},{"source":"steam","source_game_id":"999"}]}"""), at = Instant.parse("2026-12-17T10:00:00Z"))
        assertEquals(how(base), how(base + merge + undo))
    }

    @Test fun anAssignIsIgnoredByDeriveForNow() {
        val a = obs(Resolve.parse("""{"action":"assign","interval":{"device":"PS5","start":"2026-12-15T19:00:00Z"},"game":$k1}"""))
        assertEquals(Derive.run(cluster()), Derive.run(cluster() + a))
        assertFalse(Derive.KINDS.contains(Kind.ASSIGN))
    }

    @Test fun makingAKeyPrimaryRenamesTheMergedGame() {
        val base = cluster()
        val merge = obs(Resolve.parse("""{"action":"merge","a":{"source":"steam","source_game_id":"553850"},"b":{"source":"steam","source_game_id":"999"}}"""))
        val primary = obs(Resolve.parse("""{"action":"primary","a":{"source":"steam","source_game_id":"999"}}"""), at = Instant.parse("2026-12-17T10:00:00Z"))
        assertEquals(ResolveAction.Primary(KeyRef("steam", "999")), Resolve.parse("""{"action":"primary","a":{"source":"steam","source_game_id":"999"}}""").single())
        assertEquals("primary", primary.single().payload.getString("action"))
        assertEquals(Kind.ALIAS, primary.single().kind)
        assertEquals(listOf("HELLDIVERS"), Derive.run(base + merge).games.map { it.name })
        assertEquals(listOf("Other"), Derive.run(base + merge + primary).games.map { it.name })
        assertEquals(how(base + merge), how(base + merge + primary))
        bad("""{"action":"primary"}""")
        try { obs(Resolve.parse("""{"action":"primary","a":$k1}"""), known = { false }); fail("unknown key accepted") } catch (e: InvalidObservation) { /* expected */ }
    }
}
