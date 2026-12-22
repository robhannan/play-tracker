package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchGpg
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.report.Fmt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * WP14 part B on the SHIELD: the Google Play Games payload the Mac pushes to `POST /v1/gpg` ([AchGpg]), the route's auth and limits, and what derive makes of
 * its last-played totals next to the phone's sessions. The fixture has the real payload's shape (`tools/gpg.ts`) with made-up ids, names and addresses.
 */
class GpgTest {
    private val now: Instant = Instant.parse("2026-12-17T12:00:00Z")

    private val payload = """
        {"player_id":"g000","gamer_tag":"Someone","fetched_at":"2026-12-17T11:59:30.123Z",
         "games":[
          {"app_id":"111","package":"com.example.cards","name":"Card Game","last_played":"2026-12-17T11:58:07.332Z","unlocked":2,"total":3,"icon":"https://lh3.googleusercontent.com/game1"},
          {"app_id":"222","package":"com.example.done","name":"Finished Game","last_played":"2026-12-10T09:00:00Z","unlocked":1,"total":1,"icon":null},
          {"app_id":"333","package":null,"name":"PC Only Game","last_played":"2026-12-01T10:00:00Z","unlocked":4,"total":10,"icon":null},
          {"app_id":"444","package":"com.example.noach","name":"No Achievements","last_played":"2026-12-12T20:00:00Z","unlocked":0,"total":0,"icon":null},
          {"app_id":"555","package":"com.example.nolast","name":"Never Dated","last_played":null,"unlocked":null,"total":null,"icon":null}
         ],
         "achievements":[
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA1","unlocked_at":"2026-12-15T20:00:00.500Z","xp":"1000","name":"First  win","description":"Win\n once","icon":"https://lh3.googleusercontent.com/a1","rarity":21.21},
          {"app_id":"111","package":null,"id":"CgkAAA2","unlocked_at":"2026-12-17T11:50:00Z","xp":"500","name":"Second","description":null,"icon":"http://lh5.ggpht.com/a2","rarity":"3.5"},
          {"app_id":"222","package":"com.example.done","id":"CgkBBB1","unlocked_at":"2026-12-10T08:59:00Z","xp":null,"name":"The End","description":"Finish the story","icon":"https://evil.example.com/x.png","rarity":null},
          {"app_id":"333","package":null,"id":"CgkCCC1","unlocked_at":"2026-12-01T10:00:00Z","xp":"100","name":"Unmapped","description":null,"icon":null,"rarity":null},
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA3","unlocked_at":null,"xp":"x","name":null,"description":null,"icon":null,"rarity":null},
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA1","unlocked_at":"2026-12-15T20:00:00Z","xp":"1000","name":"First win","description":null,"icon":null,"rarity":null},
          null
         ]}
    """.trimIndent()

    @Test fun parsesGamesAchievementsAndLastPlayed() {
        val p = AchGpg.parse(payload, now)
        assertEquals("games with a package", 4, p.games)
        assertEquals(3, p.achievements)
        // skipped: the package-less game; the package-less achievement of that game; the nameless one; the duplicate; the null entry
        assertEquals(5, p.skipped)

        val rows = p.rows.associateBy { it.sourceGameId }
        assertEquals(setOf("com.example.cards", "com.example.done"), rows.keys)   // total 0 / null and nothing unlocked: no row
        val cards = rows.getValue("com.example.cards")
        assertEquals("android", cards.source)
        assertEquals(2, cards.earned); assertEquals(3, cards.total); assertFalse(cards.completed)
        assertEquals("2026-12-17T11:50:00Z", cards.lastUnlock)
        assertEquals(1500L, cards.detail!!.getLong("xp"))
        assertEquals(66, cards.percent)
        val done = rows.getValue("com.example.done")
        assertTrue(done.completed); assertEquals(100, done.percent); assertNull(done.detail)

        val items = p.items.associateBy { it.achId }
        assertEquals(setOf("CgkAAA1", "CgkAAA2", "CgkBBB1"), items.keys)
        val a1 = items.getValue("CgkAAA1")
        assertEquals("android", a1.source); assertEquals("com.example.cards", a1.sourceGameId)
        assertTrue(a1.earned); assertEquals("2026-12-15T20:00:00Z", a1.earnedAt)
        assertEquals("First win", a1.name); assertEquals("Win once", a1.description)
        assertEquals(21.21, a1.rarity!!, 1e-9)
        assertEquals("https://lh3.googleusercontent.com/a1", a1.icon)
        val a2 = items.getValue("CgkAAA2")
        assertEquals("package from its game's app_id in the same payload", "com.example.cards", a2.sourceGameId)
        assertEquals("https://lh5.ggpht.com/a2", a2.icon)   // http upgraded, allow-listed host
        assertEquals(3.5, a2.rarity!!, 1e-9)
        assertNull("a host outside the allow-list is not stored", items.getValue("CgkBBB1").icon)

        val totals = p.totals.associateBy { it.sourceGameId }
        assertEquals(setOf("com.example.cards", "com.example.done", "com.example.noach"), totals.keys)   // no last_played: no total
        val t = totals.getValue("com.example.cards")
        assertEquals("android", t.source); assertEquals("android", t.platform); assertEquals(Kind.TOTAL, t.kind)
        assertEquals("Card Game", t.title)
        assertEquals("2026-12-17T11:59:30Z", t.observedAt)
        assertEquals("gpg:com.example.cards:2026-12-17T11:58:07Z", t.dedupeKey)
        assertTrue(t.payload.isNull("minutes")); assertEquals("2026-12-17T11:58:07Z", t.payload.getString("last_played")); assertTrue(t.payload.isNull("first_played"))
        // the same payload as Xbox's unknown-minutes totals, and a backup of it restores
        assertEquals(setOf("minutes", "last_played", "first_played"), t.payload.keys().asSequence().toSet())
        val restored = Observation.parseRestore(Observation.toJsonArray(p.totals).toString())
        assertEquals(p.totals.map { it.dedupeKey }, restored.map { it.dedupeKey })
    }

    @Test fun nothingWithoutAPackageIsStored() {
        val body = """{"games":[{"app_id":"1","package":null,"name":"A","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2},
            {"app_id":"2","package":"not a package","name":"B","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2},
            {"app_id":"3","package":"nodots","name":"C","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2}],
            "achievements":[{"app_id":"1","package":null,"id":"x","unlocked_at":"2026-12-01T00:00:00Z","name":"N"}]}"""
        val p = AchGpg.parse(body, now)
        assertEquals(0, p.games); assertEquals(0, p.achievements); assertEquals(4, p.skipped)
        assertTrue(p.rows.isEmpty() && p.items.isEmpty() && p.totals.isEmpty())
    }

    @Test fun lenientOnMissingPartsStrictOnShapeAndSize() {
        val empty = AchGpg.parse("""{"fetched_at":null}""", now)
        assertEquals(0, empty.games); assertEquals(0, empty.skipped)
        for (bad in listOf("[]", "nope", """{"games":{}}""", """{"achievements":"x"}""")) {
            try { AchGpg.parse(bad, now); fail(bad) } catch (e: InvalidObservation) { assertFalse(e.message!!.contains("x\"")) }
        }
        val many = JSONObject().put("games", JSONArray().also { a -> repeat(AchGpg.MAX_GAMES + 1) { a.put(JSONObject()) } })
        try { AchGpg.parse(many.toString(), now); fail() } catch (e: InvalidObservation) { assertEquals("too many games", e.message) }
        val lots = JSONObject().put("achievements", JSONArray().also { a -> repeat(AchGpg.MAX_ACHIEVEMENTS + 1) { a.put(1) } })
        try { AchGpg.parse(lots.toString(), now); fail() } catch (e: InvalidObservation) { assertEquals("too many achievements", e.message) }
        // a fetched_at that is not a time falls back to now; a count given as a string works
        val p = AchGpg.parse("""{"fetched_at":"yesterday","games":[{"package":"a.b","last_played":"2026-12-01T00:00:00Z","unlocked":"2","total":"4"}]}""", now)
        assertEquals(now.iso(), p.totals.single().observedAt)
        assertEquals(2, p.rows.single().earned); assertEquals(4, p.rows.single().total)
    }

    // ---- the route ----

    private val receiverToken = "r".repeat(64)
    private val phoneToken = "0123456789abcdef".repeat(4)

    private fun req(headers: Map<String, String>, body: String?, contentLength: Boolean = true, method: String = "POST"): ByteArray {
        val b = body?.toByteArray()
        val h = buildString {
            append("$method /v1/gpg HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n")
            for ((k, v) in headers) append("$k: $v\r\n")
            if (b != null && contentLength) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }
        return h.toByteArray() + (b ?: ByteArray(0))
    }

    private fun handle(raw: ByteArray, got: MutableList<AchGpg.Parsed> = mutableListOf(), wired: Boolean = true) =
        ReceiverLogic.handle(
            ByteArrayInputStream(raw), { receiverToken }, { l -> IngestResult(l.size, 0) }, null, null, { phoneToken },
            if (wired) { p -> got.add(p); p.totals.size - 1 } else null,
        )

    @Test fun routeTakesTheFullTokenOnly() {
        val got = mutableListOf<AchGpg.Parsed>()
        val ok = handle(req(mapOf("Authorization" to "Bearer $receiverToken"), payload), got)
        assertEquals(200, ok.status)
        assertEquals("""{"games":4,"achievements":3,"skipped":5,"stored":2}""", ok.body)
        assertEquals(1, got.size)

        val calls = mutableListOf<AchGpg.Parsed>()
        assertEquals(401, handle(req(mapOf("Authorization" to "Bearer $phoneToken"), payload), calls).status)
        assertEquals(401, handle(req(emptyMap(), payload), calls).status)
        assertEquals(401, handle(req(mapOf("Authorization" to "Bearer nope"), payload), calls).status)
        // the report's cookie (with same-origin and the CSRF value) opens the browser routes, never this one
        val cookie = mapOf(
            "Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(receiverToken)}", "Origin" to "http://192.168.1.40:8473",
            "X-CSRF" to ReceiverLogic.csrfValue(receiverToken),
        )
        assertEquals(401, handle(req(cookie, payload), calls).status)
        assertTrue("nothing reached the store", calls.isEmpty())
    }

    @Test fun routeLimits() {
        val auth = mapOf("Authorization" to "Bearer $receiverToken")
        val calls = mutableListOf<AchGpg.Parsed>()
        assertEquals(411, handle(req(auth, payload, contentLength = false), calls).status)
        assertEquals(411, handle(req(auth + ("Transfer-Encoding" to "chunked"), payload), calls).status)
        assertEquals(413, handle(req(auth + ("Content-Length" to (ReceiverLogic.MAX_BODY + 1).toString()), null), calls).status)
        val bad = handle(req(auth, """{"games":"no"}"""), calls)
        assertEquals(400, bad.status); assertEquals("""{"error":"games must be an array"}""", bad.body)
        assertTrue(calls.isEmpty())
        assertEquals(404, handle(req(auth, payload, method = "GET"), calls).status)
        assertEquals("not wired in: 404", 404, handle(req(auth, payload), calls, wired = false).status)
        val failing = ReceiverLogic.handle(ByteArrayInputStream(req(auth, payload)), { receiverToken }, { IngestResult(0, 0) }, gpg = { throw IllegalStateException("db") })
        assertEquals(500, failing.status); assertEquals("""{"error":"storage failed"}""", failing.body)
    }

    // ---- derive ----

    private fun session(start: String, end: String, n: Int) = Observation(
        "android", Kind.SESSION, end, "com.example.cards", "Cards (phone label)", "android", JSONObject().put("start", start).put("end", end), "android:s$n",
    )

    private fun total(lastPlayed: String, observed: String, pkg: String = "com.example.cards") = AchGpg.totalObservation(pkg, "Card Game", lastPlayed, observed)!!

    @Test fun deriveKeepsTheSessionsAndNeverAddsMinutes() {
        val obs = listOf(
            total("2026-12-10T09:00:00Z", "2026-12-10T10:00:00Z"),          // first sighting: a lifetime of unknown minutes
            session("2026-12-15T20:00:00Z", "2026-12-15T20:30:00Z", 1),       // 30 minutes on the phone
            total("2026-12-15T20:30:00Z", "2026-12-16T09:00:00Z"),          // a newer last played on the session's day
            total("2026-12-17T08:00:00Z", "2026-12-17T09:00:00Z"),          // played on a day the phone sent nothing (another device)
            total("2026-12-17T08:00:00Z", "2026-12-17T10:00:00Z").copy(dedupeKey = "gpg:dup"),   // a resend's copy: nothing new
        )
        val r = Derive.run(obs)
        assertEquals("one game for the sessions and the totals", 1, r.games.size)
        val days = r.playDays.associateBy { it.date }
        assertEquals(setOf("2026-12-15", "2026-12-17"), days.keys)
        val d15 = days.getValue("2026-12-15")
        assertEquals("sessions", d15.basis); assertEquals(30, d15.minutes); assertTrue(d15.minutesKnown)
        val d17 = days.getValue("2026-12-17")
        assertEquals("a marker day: played, time unknown", 0, d17.minutes); assertFalse(d17.minutesKnown); assertEquals("delta", d17.basis)
        assertEquals("no minutes beyond the sessions", 30, r.playDays.sumOf { it.minutes })
        val life = r.lifetime.single()
        assertEquals("android", life.platform); assertNull("unknown, not zero", life.minutes)
        assertEquals(1, r.sessions.size)
    }

    @Test fun aGameOnlyGooglePlayGamesKnowsIsCreated() {
        val p = AchGpg.parse(payload, now)
        val r = Derive.run(p.totals + session("2026-12-15T20:00:00Z", "2026-12-15T20:06:00Z", 1))
        assertEquals(3, r.games.size)
        val names = r.games.map { it.name }.toSet()
        assertTrue(names.containsAll(listOf("Finished Game", "No Achievements")))
        assertTrue(r.aliases.all { it.source == "android" })
        assertTrue("first sightings give no play day", r.playDays.all { it.basis == "sessions" })
        assertEquals(6, r.playDays.sumOf { it.minutes })
        assertTrue(r.lifetime.all { it.minutes == null && it.platform == "android" })
    }

    // ---- report ----

    @Test fun theAchievementsCardSaysGooglePlayGames() {
        val p = AchGpg.parse(payload, now)
        val sb = StringBuilder()
        AchView.section(sb, p.rows.filter { it.sourceGameId == "com.example.cards" }, ZoneId.of("Europe/London"), LocalDate.parse("2026-12-17"), p.items)
        val html = sb.toString()
        assertTrue(html, html.contains("<h3>Google Play Games<span class=\"total\">2 of 3</span></h3>"))
        assertTrue(html, html.contains("1500 XP"))
        assertTrue(html.contains("<strong>Second</strong>"))
        assertFalse(html.contains("First win"))
        assertEquals("Google Play Games", Fmt.achSource("android"))
        assertEquals("Steam", Fmt.achSource("steam"))
        assertTrue(AchView.perfect(listOf(AchRow("android", "x.y", 1, 1))))
    }
}
