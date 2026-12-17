package io.github.robhannan.playtracker.phone.core

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The job's run (plan, gaps, cursor), game rules, the wire text, the send loop and the pairing link. */
class PhoneCoreTest {
    private val hour = 3600_000L
    private val day = 24 * hour
    private val now = 1_800_000_000_000L
    private val a = GameInfo("com.a", "A")

    // ---- the run ----

    @Test fun firstRunReadsAsFarBackAsHeldButAtMostTwoWeeks() {
        assertEquals(ReadPlan(now - 5 * day, now, null), PhoneRun.plan(PhoneState(), now, now - 5 * day))
        assertEquals(now - PhoneRun.FIRST_RUN_BACK_MS, PhoneRun.plan(PhoneState(), now, now - 400 * day).fromMs)
        assertEquals(now - day, PhoneRun.plan(PhoneState(), now, null).fromMs)
        assertTrue(PhoneRun.needsOldest(PhoneState(), now))
        assertFalse(PhoneRun.needsOldest(PhoneState(cursorMs = now - hour), now))
        assertTrue(PhoneRun.needsOldest(PhoneState(cursorMs = now - 3 * day), now))
    }

    @Test fun aCursorOlderThanWhatThePhoneHoldsIsAGapAndNoTimeIsInvented() {
        // a game was open and seen at the last run (cursor), then the job did not run for 12 days and the phone holds only 10
        val st = PhoneState(cursorMs = now - 12 * day)
        st.machine.handle(UsageEvent(now - 12 * day - hour, EvType.RESUMED, "com.a", "com.a.Main"), { a }, { "s1" })
        st.machine.tick(now - 12 * day)
        val r = PhoneRun.run(st, now, now - 10 * day, { _, _ -> emptyList() }, { a }, { "x" })
        assertEquals(GapRecord(now - 12 * day, now - 10 * day, now), r.gap)
        // the open session ends at the last moment it was known to be played, not at the gap's end or now
        assertEquals(listOf(ClosedSession("s1", a, now - 12 * day - hour, now - 12 * day)), r.closed)
        assertEquals("android gap ${Wire.iso(now - 12 * day)}–${Wire.iso(now - 10 * day)}", st.gapNote)
        assertEquals(now, st.cursorMs)
        assertEquals(1, st.gaps.size)
        // no gap when the cursor is inside what is held
        assertNull(PhoneRun.plan(PhoneState(cursorMs = now - 9 * day), now, now - 10 * day).gap)
    }

    @Test fun eventsAreReadADayAtATimeAndTheCursorMovesToNow() {
        val windows = ArrayList<Pair<Long, Long>>()
        val st = PhoneState(cursorMs = now - 2 * day - hour)
        PhoneRun.run(st, now, null, { f, t -> windows += f to t; emptyList() }, { null }, { "x" })
        assertEquals(listOf(now - 2 * day - hour to now - day - hour, now - day - hour to now - hour, now - hour to now), windows)
        assertEquals(now, st.cursorMs)
    }

    @Test fun acceptanceFiveMinutesAwayOneMinuteBackThenCloseAcrossTwoRuns() {
        // WP14's acceptance: played 0-300, home screen 300-360, back, closed at 370; the run at 400 s sees it away within the grace, the next one closes it
        val t0 = now
        fun ev(s: Long, t: EvType, p: String? = null) = UsageEvent(t0 + s * 1000, t, p, p?.let { "$it.Main" })
        val all = listOf(ev(0, EvType.RESUMED, "com.a"), ev(300, EvType.PAUSED, "com.a"), ev(300, EvType.RESUMED, "com.launcher"),
            ev(360, EvType.PAUSED, "com.launcher"), ev(360, EvType.RESUMED, "com.a"), ev(370, EvType.PAUSED, "com.a"), ev(370, EvType.RESUMED, "com.launcher"))
        val read = { f: Long, t: Long -> all.filter { it.atMs >= f && it.atMs < t } }
        val detect = { p: String -> if (p == "com.a") GameInfo(p, "A") else null }
        var n = 0
        val st = PhoneState(cursorMs = t0 - hour)
        val first = PhoneRun.run(st, t0 + 400_000, null, read, detect, { "id${++n}" })
        assertTrue(first.closed.isEmpty())
        assertEquals(t0 + 370_000, st.machine.open?.awaySinceMs)
        val saved = PhoneState.fromJson(st.toJson().toString())
        val second = PhoneRun.run(saved, t0 + hour, null, read, detect, { "id${++n}" })
        assertEquals(1, second.closed.size)
        assertEquals(t0 to t0 + 370_000, second.closed[0].startMs to second.closed[0].endMs)   // one ~6-minute session: the minute away does not split it
        assertEquals(1, saved.spool.size)
        assertEquals("A", saved.known["com.a"])
    }

    @Test fun stateRoundTripsAndBadInputGivesAFreshState() {
        val st = PhoneState(cursorMs = now)
        st.spool += ClosedSession("u1", a, now - hour, now - hour + 600_000)
        st.known["com.a"] = "A"
        st.addGap(GapRecord(1, 2, 3))
        val back = PhoneState.fromJson(st.toJson().toString())
        assertEquals(st.spool, back.spool); assertEquals(st.known, back.known); assertEquals(st.gaps, back.gaps); assertEquals(now, back.cursorMs)
        assertEquals(st.gapNote, back.gapNote)
        assertNull(PhoneState.fromJson("not json").cursorMs)
        assertNull(PhoneState.fromJson(null).cursorMs)
        back.acknowledge(listOf("u1"))
        assertTrue(back.spool.isEmpty())
    }

    // ---- game rules ----

    @Test fun gameRulesInOrder() {
        val r = GameRules(allow = setOf("com.emu", "com.both"), deny = setOf("com.cardgame", "com.both"), launchers = setOf("com.home"), gpgGames = setOf("com.gpg"))
        assertTrue(r.isGame("com.puzzle", AppMeta("com.puzzle", "Puzzle", true)))
        assertFalse(r.isGame("com.mail", AppMeta("com.mail", "Mail", false)))
        assertFalse(r.isGame("com.cardgame", AppMeta("com.cardgame", "Cards", true)))   // deny wins over the category
        assertFalse(r.isGame("com.both", null))                                        // and over the allow list
        assertTrue(r.isGame("com.emu", AppMeta("com.emu", "Emulator", false)))         // allow wins over the category
        assertFalse(r.isGame("com.android.vending", AppMeta("com.android.vending", "Play Store", true)))
        assertFalse(r.isGame("com.google.android.play.games", AppMeta("com.google.android.play.games", "Play Games", true)))
        assertFalse(r.isGame("io.github.robhannan.playtracker.phone", null))
        assertFalse(r.isGame("com.home", AppMeta("com.home", "Launcher", true)))
        assertTrue(r.isGame("com.gpg", AppMeta("com.gpg", "Gpg", false)))
        assertFalse(r.isGame("com.gone", null))
        assertEquals(GameInfo("com.puzzle", "Puzzle"), r.detect("com.puzzle", AppMeta("com.puzzle", " Puzzle ", true)))
        assertEquals(GameInfo("com.emu", "com.emu"), r.detect("com.emu", null))
        // a game uninstalled before the run still resolves from what was seen before
        assertEquals(GameInfo("com.gone", "Gone"), r.detect("com.gone", null, mapOf("com.gone" to "Gone")))
        assertNull(r.detect("com.cardgame", null, mapOf("com.cardgame" to "Cards")))
    }

    @Test fun listsAcceptPackageNamesOnly() {
        val (ok, bad) = GameRules.parseList("com.b.game\ncom.a.game, com.a.game  nope\n\n1bad.x ../x")
        assertEquals(sortedSetOf("com.a.game", "com.b.game"), ok)
        assertEquals(listOf("nope", "1bad.x", "../x"), bad)
    }

    // ---- wire ----

    private val two = listOf(
        ClosedSession("7f0c2a3e-0000-4000-8000-000000000001", GameInfo("com.example.puzzle", "Puzzle \"Quest\""), 1_797_364_800_000L, 1_797_365_160_000L),
        ClosedSession("7f0c2a3e-0000-4000-8000-000000000002", GameInfo("com.example.racer", "Racer"), 1_797_368_400_000L, 1_797_370_200_400L),
    )

    @Test fun batchIsExactlyWhatTheShieldTestFeedsToTheReceiver() {
        assertEquals(PHONE_BATCH, Wire.batch(two))
        assertEquals("2026-12-15T20:00:00Z", Wire.iso(1_797_364_800_000L))
    }

    @Test fun stringsAreEscapedAndClipped() {
        assertEquals("\"a\\\"b\\\\c\\nd\\u0001\\u2028\"", Wire.str("a\"b\\c\nd\u0001 "))
        assertEquals(512, Wire.clip("x".repeat(600)).length)
        val pair = "x".repeat(511) + "🎮"   // a surrogate pair across the limit is dropped whole
        assertEquals(511, Wire.clip(pair).length)
        val o = JSONArray(Wire.batch(listOf(two[0].copy(game = GameInfo("p.q", "Tab\tand é 🎮"))))).getJSONObject(0)
        assertEquals("Tab\tand é 🎮", o.getString("title"))
    }

    @Test fun responseParsing() {
        assertEquals(2 to 1, Wire.parseResponse("""{"stored":2,"duplicates":1}"""))
        assertNull(Wire.parseResponse("""{"error":"x"}"""))
        assertNull(Wire.parseResponse("<html>"))
    }

    // ---- send ----

    private val pairing = Pairing(listOf("http://192.168.1.20:8473", "http://shield.tail1234.ts.net:8473"), "0123456789abcdef".repeat(4))

    @Test fun sendRemovesOnlyAfterA200AndFallsBackToTailscale() {
        val st = PhoneState(); st.spool += two
        val calls = ArrayList<String>()
        val out = Send.run(st, pairing) { url, body ->
            calls += url
            if (url.startsWith("http://192.168")) null else HttpResult(200, """{"stored":${JSONArray(body).length()},"duplicates":0}""")
        }
        assertEquals(listOf("http://192.168.1.20:8473/v1/observations", "http://shield.tail1234.ts.net:8473/v1/observations"), calls)
        assertTrue(out.ok); assertEquals(2, out.sent); assertEquals(2, out.stored); assertTrue(st.spool.isEmpty())
        assertEquals("sent 2 session(s) to shield.tail1234.ts.net:8473: stored 2, duplicates 0; android gap x", out.line("android gap x"))
    }

    @Test fun failuresKeepTheSpool() {
        for (answer in listOf(null, HttpResult(401, "{}"), HttpResult(500, ""), HttpResult(200, "not json"))) {
            val st = PhoneState(); st.spool += two
            val out = Send.run(st, pairing) { _, _ -> answer }
            assertFalse(out.ok); assertEquals(2, st.spool.size); assertEquals(2, out.left)
        }
        val st = PhoneState()
        assertEquals("nothing to send", Send.run(st, pairing) { _, _ -> error("no request expected") }.line(null))
    }

    @Test fun bigSpoolsGoInChunksAndAFailedChunkKeepsTheRest() {
        val st = PhoneState()
        repeat(2500) { st.spool += ClosedSession("id$it", a, now, now + 60_000) }
        var n = 0
        val out = Send.run(st, pairing) { _, body -> n++; if (n == 3) null else HttpResult(200, """{"stored":${JSONArray(body).length()},"duplicates":0}""") }
        assertEquals(2000, out.sent); assertEquals(500, st.spool.size); assertEquals("id2000", st.spool.first().id)
    }

    // ---- pairing ----

    @Test fun pairingLinkFromTheShieldParses() {
        val t = "0123456789abcdef".repeat(4)
        assertEquals(Pairing(listOf("http://192.168.1.20:8473"), t), PairLink.parse("playd-pair://pair?h=192.168.1.20&p=8473&t=$t"))
        assertEquals(pairing, PairLink.parse("playd-pair://pair?h=192.168.1.20&p=8473&ts=shield.tail1234.ts.net&t=$t"))
        assertEquals(pairing, Pairing.fromStored(pairing.toStored()))
        assertEquals("192.168.1.20:8473 or shield.tail1234.ts.net:8473", pairing.describe())
        for (bad in listOf(
            "https://pair?h=192.168.1.20&p=8473&t=$t",
            "playd-pair://other?h=192.168.1.20&p=8473&t=$t",
            "playd-pair://pair?h=8.8.8.8&p=8473&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=0&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=08473&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=8473&t=${t.uppercase()}",
            "playd-pair://pair?h=192.168.1.20&p=8473&t=$t&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=8473&ts=evil.com&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=8473&x=1&t=$t",
            "playd-pair://pair/path?h=192.168.1.20&p=8473&t=$t",
            "playd-pair://pair?h=192.168.1.20&p=8473&t=$t#frag",
            "",
        )) assertNull(bad, PairLink.parse(bad))
        assertNull(Pairing.fromStored("""{"urls":["http://8.8.8.8:80"],"token":"$t"}"""))
    }

    companion object {
        /** The same text as the SHIELD app's PhoneAppTest.PHONE_BATCH. */
        const val PHONE_BATCH = """[{"source":"android","kind":"session","observed_at":"2026-12-15T20:06:00Z","source_game_id":"com.example.puzzle","title":"Puzzle \"Quest\"","platform":"android","payload":{"start":"2026-12-15T20:00:00Z","end":"2026-12-15T20:06:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000001"},{"source":"android","kind":"session","observed_at":"2026-12-15T21:30:00Z","source_game_id":"com.example.racer","title":"Racer","platform":"android","payload":{"start":"2026-12-15T21:00:00Z","end":"2026-12-15T21:30:00Z"},"dedupe_key":"android:7f0c2a3e-0000-4000-8000-000000000002"}]"""
    }
}
