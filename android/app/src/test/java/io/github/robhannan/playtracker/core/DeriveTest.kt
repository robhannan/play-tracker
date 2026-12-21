package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.AliasRow
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import io.github.robhannan.playtracker.core.derive.LifetimeRow
import io.github.robhannan.playtracker.core.derive.PlayDayRow
import io.github.robhannan.playtracker.core.derive.Synthetic
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeriveTest {
    private var seq = 0
    private val logs = ArrayList<String>()

    private fun total(src: String, id: String, title: String?, plat: String, at: String, minutes: Int?, lp: String?, fp: String? = null, concept: Long? = null) =
        Observation(
            src, Kind.TOTAL, at, id, title, plat,
            JSONObject().put("minutes", minutes ?: JSONObject.NULL).put("last_played", lp ?: JSONObject.NULL).put("first_played", fp ?: JSONObject.NULL)
                .also { if (concept != null) it.put("concept_id", concept) },
            "t${seq++}",
        )

    private fun daily(src: String, id: String, plat: String, at: String, date: String, minutes: Int) =
        Observation(src, Kind.DAILY, at, id, "Daily Game", plat, JSONObject().put("date", date).put("minutes", minutes), "d${seq++}")

    private fun session(src: String, id: String, title: String?, plat: String, at: String, start: String, end: String?, via: String? = null) =
        Observation(src, Kind.SESSION, at, id, title, plat, JSONObject().put("start", start).put("end", end ?: JSONObject.NULL).also { if (via != null) it.put("via", via) }, "s${seq++}")

    private fun alias(at: String, action: String, a: Pair<String, String>, b: Pair<String, String>? = null): Observation {
        fun k(p: Pair<String, String>) = JSONObject().put("source", p.first).put("source_game_id", p.second)
        val p = JSONObject().put("action", action).put("a", k(a)).also { if (b != null) it.put("b", k(b)) }
        return Observation("manual", Kind.ALIAS, at, null, null, null, p, "a${seq++}")
    }

    private fun run(vararg o: Observation, list: List<Observation> = o.toList()): DeriveResult = Derive.run(list, { logs.add(it) })
    private fun days(r: DeriveResult) = r.playDays.map { Triple(it.platform, it.date, it.minutes) }

    @Test fun platformTagsAreRemovedFromTheGameButKeptOnSourceRecordsAndExplicitSplits() {
        val pc = total("xbox", "1", "Halo 2 (PC)", "xbox", "2026-01-01T10:00:00Z", 45, null)
        val other = total("steam", "2", "Halo 2", "steam", "2026-01-02T10:00:00Z", 30, null)
        assertEquals("Halo 2", run(pc).games.single().name)
        val merged = run(other, pc)
        assertEquals("Halo 2", merged.games.single().name)
        assertEquals(2, merged.aliases.size)
        assertEquals(setOf("exact", "name"), merged.aliases.map { it.how }.toSet())
        assertEquals(75, merged.lifetime.sumOf { it.minutes ?: 0 })
        assertEquals("Halo 2 (PC)", pc.title)
        val split = alias("2026-01-03T10:00:00Z", "split", "xbox" to "1")
        assertEquals(listOf("Halo 2 (PC)", "Halo 2"), run(pc, other, split).games.map { it.name })
    }

    // ---- totals -> days ----

    @Test fun firstSightingIsLifetimeNotPlay() {
        val r = run(total("steam", "10", "Game A", "steam", "2026-12-10T18:00:00Z", 600, "2026-12-09T20:00:00Z", fp = "2025-01-01T00:00:00Z"))
        assertTrue(r.playDays.isEmpty())
        assertEquals(listOf(LifetimeRow(1, "steam", 600, "2025-01-01T00:00:00Z", "2026-12-10T18:00:00Z")), r.lifetime)
        assertEquals(listOf(AliasRow("steam", "10", 1, "exact")), r.aliases)
    }

    @Test fun normalHourPutsTheDeltaOnTheLastPlayedDate() {
        val r = run(
            total("steam", "10", "Game A", "steam", "2026-12-10T18:00:00Z", 600, "2026-12-10T17:00:00Z"),
            total("steam", "10", "Game A", "steam", "2026-12-10T19:00:00Z", 630, "2026-12-10T18:40:00Z"),
            total("steam", "10", "Game A", "steam", "2026-12-10T20:00:00Z", 630, "2026-12-10T18:40:00Z"),  // unchanged: nothing
        )
        assertEquals(listOf(PlayDayRow(1, "steam", "2026-12-10", 30, true, "delta")), r.playDays)
        assertEquals(600, r.lifetime.single().minutes)
    }

    @Test fun twoDaysWithoutRunsSpreadEvenlyAndTheSumMatches() {
        val base = total("psn", "A", "G", "ps5", "2026-12-10T20:00:00Z", 100, "2026-12-10T19:00:00Z")
        val even = run(base, total("psn", "A", "G", "ps5", "2026-12-12T20:00:00Z", 190, "2026-12-12T19:30:00Z"))
        assertEquals(listOf(Triple("ps5", "2026-12-10", 30), Triple("ps5", "2026-12-11", 30), Triple("ps5", "2026-12-12", 30)), days(even))
        val odd = run(base, total("psn", "A", "G", "ps5", "2026-12-12T20:00:00Z", 200, "2026-12-12T19:30:00Z"))
        assertEquals(listOf(33, 33, 34), odd.playDays.map { it.minutes })  // remainder to the latest dates
        assertEquals(100, odd.playDays.sumOf { it.minutes })
        val few = run(base, total("psn", "A", "G", "ps5", "2026-12-12T20:00:00Z", 102, "2026-12-12T19:30:00Z"))
        assertEquals(listOf("2026-12-11" to 1, "2026-12-12" to 1), few.playDays.map { it.date to it.minutes })  // no zero rows
    }

    @Test fun windowStartsAtThePreviousObservationNotAnOldLastPlayed() {
        // First sighting says last played in 2019. The play after it is dated from the sighting on, not spread over years.
        val r = run(
            total("psn", "A", "G", "ps4", "2026-12-10T12:00:00Z", 100, "2019-04-02T21:00:00Z"),
            total("psn", "A", "G", "ps4", "2026-12-11T22:00:00Z", 160, "2026-12-11T21:00:00Z"),
        )
        assertEquals(listOf("2026-12-10" to 30, "2026-12-11" to 30), r.playDays.map { it.date to it.minutes })
        // A last-played earlier than the previous observation by days (lag) is clamped the same way.
        val r2 = run(
            total("steam", "1", "G", "steam", "2026-12-10T12:00:00Z", 100, "2026-12-05T21:00:00Z"),
            total("steam", "1", "G", "steam", "2026-12-10T13:00:00Z", 110, "2026-12-10T12:30:00Z"),
        )
        assertEquals(listOf("2026-12-10" to 10), r2.playDays.map { it.date to it.minutes })
    }

    @Test fun totalCorrectedDownwardIsIgnoredAndLoggedThenGrowthCountsFromTheLowerValue() {
        val r = run(
            total("steam", "1", "G", "steam", "2026-12-10T10:00:00Z", 100, "2026-12-10T09:00:00Z"),
            total("steam", "1", "G", "steam", "2026-12-10T11:00:00Z", 90, "2026-12-10T10:30:00Z"),
            total("steam", "1", "G", "steam", "2026-12-10T12:00:00Z", 95, "2026-12-10T11:30:00Z"),
        )
        assertEquals(listOf(PlayDayRow(1, "steam", "2026-12-10", 5, true, "delta")), r.playDays)
        assertEquals(1, logs.size); assertTrue(logs[0], logs[0].startsWith("negative delta ignored"))
    }

    @Test fun datesAreEuropeLondonLocal() {
        // 23:30Z on 1 July is 00:30 BST on 2 July.
        val r = run(
            total("steam", "1", "G", "steam", "2026-07-01T23:10:00Z", 10, "2026-07-01T23:00:00Z"),
            total("steam", "1", "G", "steam", "2026-07-01T23:45:00Z", 40, "2026-07-01T23:30:00Z"),
        )
        assertEquals(listOf("2026-07-02" to 30), r.playDays.map { it.date to it.minutes })
    }

    @Test fun steamZeroMinuteTotalAndLaterMinutes() {
        val r = run(
            total("steam", "1", "G", "steam", "2026-12-10T10:00:00Z", 0, "2026-12-09T09:00:00Z"),
            total("steam", "1", "G", "steam", "2026-12-11T10:00:00Z", 25, "2026-12-11T09:00:00Z"),
        )
        assertEquals(0, r.lifetime.single().minutes)
        // 25 minutes between the sighting (10th) and the last play (11th): spread over both dates
        assertEquals(listOf("2026-12-10" to 12, "2026-12-11" to 13), r.playDays.map { it.date to it.minutes })
    }

    @Test fun unknownMinutesGiveMarkerDaysNotKnown() {
        val r = run(
            total("xbox", "X", "Halo", "xbox", "2026-12-10T10:00:00Z", null, "2026-12-09T09:00:00Z"),
            total("xbox", "X", "Halo", "xbox", "2026-12-11T10:00:00Z", null, "2026-12-09T09:00:00Z"),   // same last played: nothing new
            total("xbox", "X", "Halo", "xbox", "2026-12-12T10:00:00Z", null, "2026-12-12T08:00:00Z"),
        )
        assertEquals(listOf(PlayDayRow(1, "xbox", "2026-12-12", 0, false, "delta")), r.playDays)
        assertEquals(null, r.lifetime.single().minutes)
    }

    @Test fun dailyObservationsMapStraightAndTheLatestForADateWins() {
        val r = run(
            daily("xbox", "X", "xbox", "2026-12-10T20:00:00Z", "2026-12-10", 40),
            daily("xbox", "X", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 55),
            daily("xbox", "X", "xbox", "2026-12-11T23:00:00Z", "2026-12-11", 20),
        )
        assertEquals(listOf(PlayDayRow(1, "xbox", "2026-12-10", 55, true, "daily"), PlayDayRow(1, "xbox", "2026-12-11", 20, true, "daily")), r.playDays)
    }

    @Test fun sessionsSumByStartDateAndOpenOnesWait() {
        val r = run(
            session("mac", "com.x", "Mac Game", "mac", "2026-12-10T19:00:00Z", "2026-12-10T18:00:00Z", "2026-12-10T18:30:00Z"),
            session("mac", "com.x", "Mac Game", "mac", "2026-12-10T22:00:00Z", "2026-12-10T21:00:00Z", "2026-12-10T21:20:30Z"),
            session("mac", "com.x", "Mac Game", "mac", "2026-12-10T23:00:00Z", "2026-12-10T23:30:00Z", "2026-12-11T00:30:00Z"),  // starts on the 10th
            session("mac", "com.x", "Mac Game", "mac", "2026-12-12T10:00:00Z", "2026-12-12T09:00:00Z", null),                  // still open
        )
        assertEquals(listOf(PlayDayRow(1, "mac", "2026-12-10", 30 + 21 + 60, true, "sessions")), r.playDays)  // 20:30 rounds to 21
        // an open session that later arrives closed counts once
        val s = session("mac", "com.x", "Mac Game", "mac", "2026-12-12T09:00:00Z", "2026-12-12T09:00:00Z", null)
        val c = session("mac", "com.x", "Mac Game", "mac", "2026-12-12T10:00:00Z", "2026-12-12T09:00:00Z", "2026-12-12T09:45:00Z")
        assertEquals(45, run(c, s).playDays.single().minutes); assertEquals(45, run(s, c).playDays.single().minutes)
    }

    @Test fun steamMacDeltaIsSupersededByMacSessionsOnTheirDaysOnly() {
        val r = run(
            total("steam", "730", "Counter Game", "mac", "2026-12-10T10:00:00Z", 100, "2026-12-09T09:00:00Z"),
            total("steam", "730", "Counter Game", "mac", "2026-12-12T22:00:00Z", 190, "2026-12-12T21:00:00Z"),  // 90 over the 10th, 11th, 12th
            session("mac", "com.counter", "Counter Game", "mac", "2026-12-11T20:00:00Z", "2026-12-11T19:00:00Z", "2026-12-11T19:50:00Z", via = "steam"),
        )
        assertEquals(1, r.games.size); assertEquals(setOf("exact", "name"), r.aliases.map { it.how }.toSet())  // joined by name
        assertEquals(
            listOf(PlayDayRow(1, "mac", "2026-12-10", 30, true, "delta"), PlayDayRow(1, "mac", "2026-12-11", 50, true, "sessions"), PlayDayRow(1, "mac", "2026-12-12", 30, true, "delta")),
            r.playDays,
        )
    }

    @Test fun dailyBeatsDeltaAndSessionsBeatDaily() {
        val r = run(
            total("x", "1", "G", "xbox", "2026-12-10T10:00:00Z", 100, "2026-12-09T09:00:00Z"),
            total("x", "1", "G", "xbox", "2026-12-10T12:00:00Z", 130, "2026-12-10T11:00:00Z"),
            daily("x", "1", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 33),
        )
        assertEquals(listOf(PlayDayRow(1, "xbox", "2026-12-10", 33, true, "daily")), r.playDays)
        val s = run(
            daily("x", "1", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 33),
            session("x", "1", "G", "xbox", "2026-12-10T23:00:00Z", "2026-12-10T20:00:00Z", "2026-12-10T20:40:00Z"),
        )
        assertEquals(listOf(PlayDayRow(1, "xbox", "2026-12-10", 40, true, "sessions")), s.playDays)
    }

    // ---- one game across platforms ----

    @Test fun oneSteamGameOnThreePlatformsIsOneGameByExactId() {
        val r = run(
            total("steam", "620", "Portal 2", "steam", "2026-12-10T10:00:00Z", 500, "2026-12-09T09:00:00Z"),
            total("steam", "620", "Portal 2", "deck", "2026-12-10T10:00:00Z", 120, "2026-12-09T09:00:00Z"),
            total("steam", "620", "Portal 2", "deck", "2026-12-10T12:00:00Z", 150, "2026-12-10T11:00:00Z"),
            total("steam", "620", "Portal 2", "mac", "2026-12-10T10:00:00Z", 30, "2026-12-01T09:00:00Z"),
        )
        assertEquals(1, r.games.size); assertEquals("Portal 2", r.games[0].name)
        assertEquals(listOf(AliasRow("steam", "620", 1, "exact")), r.aliases)
        assertEquals(listOf("deck", "mac", "steam"), r.lifetime.map { it.platform }); assertEquals(listOf(120, 30, 500), r.lifetime.map { it.minutes })
        assertEquals(listOf(Triple("deck", "2026-12-10", 30)), days(r))
    }

    @Test fun ps4AndPs5LinkedByConceptAreExactEvenWithDifferentNames() {
        val r = run(
            total("psn", "CUSA1", "Space Thing", "ps4", "2026-12-10T10:00:00Z", 600, "2026-12-01T09:00:00Z", concept = 77),
            total("psn", "PPSA1", "Space Thing: Enhanced Edition", "ps5", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z", concept = 77),
            total("psn", "CUSA9", "Space Thing", "ps4", "2026-12-10T10:00:00Z", 10, "2026-12-09T09:00:00Z", concept = 77),  // another regional id
        )
        assertEquals(1, r.games.size)
        assertEquals(setOf("exact"), r.aliases.map { it.how }.toSet()); assertEquals(3, r.aliases.size)
        assertEquals(mapOf("ps4" to 610, "ps5" to 60), r.lifetime.associate { it.platform to it.minutes })  // the two ps4 ids add up
    }

    @Test fun twoPsnIdsOfOneGameOnTheSamePlatformAddUpOnADay() {
        val r = run(
            total("psn", "CUSA1", "G", "ps4", "2026-12-10T10:00:00Z", 100, "2026-12-09T09:00:00Z", concept = 5),
            total("psn", "CUSA9", "G", "ps4", "2026-12-10T10:00:00Z", 10, "2026-12-09T09:00:00Z", concept = 5),
            total("psn", "CUSA1", "G", "ps4", "2026-12-10T12:00:00Z", 120, "2026-12-10T11:00:00Z", concept = 5),
            total("psn", "CUSA9", "G", "ps4", "2026-12-10T12:00:00Z", 15, "2026-12-10T11:00:00Z", concept = 5),
        )
        assertEquals(listOf(Triple("ps4", "2026-12-10", 25)), days(r))
    }

    @Test fun sameNameOnPs5AndSwitch2MergesAndIsTaggedName() {
        val r = run(
            total("psn", "PPSA2", "Cool Game™", "ps5", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z"),
            total("nintendo", "0100AB", "Cool Game", "switch2", "2026-12-10T11:00:00Z", 30, "2026-12-09T09:00:00Z"),
            total("psn", "PPSA3", "Cool Game Remastered", "ps5", "2026-12-10T10:00:00Z", 5, "2026-12-09T09:00:00Z"),
        )
        assertEquals(2, r.games.size)
        val how = r.aliases.associate { it.source + "/" + it.sourceGameId to (it.gameId to it.how) }
        assertEquals(1 to "exact", how["psn/PPSA2"]); assertEquals(1 to "name", how["nintendo/0100AB"]); assertEquals(2 to "exact", how["psn/PPSA3"])
        assertEquals("Cool Game™", r.games[0].name)  // as the earliest source gave it
    }

    // ---- user decisions ----

    private fun nameMerged() = listOf(
        total("psn", "PPSA2", "Cool Game", "ps5", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z"),
        total("nintendo", "0100AB", "Cool Game", "switch2", "2026-12-10T11:00:00Z", 30, "2026-12-09T09:00:00Z"),
    )

    @Test fun aUserSplitOverridesTheNameMergeAndSurvivesRebuildsAndNewData() {
        val split = alias("2026-12-11T09:00:00Z", "split", "nintendo" to "0100AB")
        val base = nameMerged() + split
        val r1 = Derive.run(base)
        assertEquals(2, r1.games.size)
        assertEquals(mapOf("psn/PPSA2" to "exact", "nintendo/0100AB" to "user"), r1.aliases.associate { it.source + "/" + it.sourceGameId to it.how })
        assertTrue(r1.aliases[0].gameId != r1.aliases[1].gameId)
        assertEquals(r1, Derive.run(base))                   // rebuild twice
        assertEquals(r1, Derive.run(base.reversed()))
        val more = base + total("nintendo", "0100AB", "Cool Game", "switch2", "2026-12-12T11:00:00Z", 50, "2026-12-12T10:00:00Z") +
            total("psn", "PPSA2", "Cool Game", "ps5", "2026-12-12T11:00:00Z", 70, "2026-12-12T10:00:00Z")
        val r2 = Derive.run(more)
        assertEquals(2, r2.games.size)                        // still split after new observations
        assertEquals(setOf(1, 2), r2.playDays.map { it.gameId }.toSet())
    }

    @Test fun aUserMergeJoinsDifferentNamesAndALaterSplitUndoesIt() {
        val obs = listOf(
            total("steam", "1", "Foo", "steam", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z"),
            total("psn", "A", "Foo: The Game", "ps5", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z"),
        )
        assertEquals(2, Derive.run(obs).games.size)
        val merged = Derive.run(obs + alias("2026-12-11T09:00:00Z", "merge", "steam" to "1", "psn" to "A"))
        assertEquals(1, merged.games.size); assertEquals(setOf("user"), merged.aliases.map { it.how }.toSet())
        val undone = Derive.run(obs + alias("2026-12-11T09:00:00Z", "merge", "steam" to "1", "psn" to "A") + alias("2026-12-12T09:00:00Z", "split", "psn" to "A"))
        assertEquals(2, undone.games.size)
        // the latest word wins whatever the order they are given in
        assertEquals(undone, Derive.run((obs + alias("2026-12-12T09:00:00Z", "split", "psn" to "A") + alias("2026-12-11T09:00:00Z", "merge", "steam" to "1", "psn" to "A"))))
        // re-merging after the split joins them again
        assertEquals(1, Derive.run(obs + alias("2026-12-11T09:00:00Z", "split", "psn" to "A") + alias("2026-12-12T09:00:00Z", "merge", "steam" to "1", "psn" to "A")).games.size)
    }

    @Test fun aSplitDetachesFromAnExactGroupToo() {
        val obs = listOf(
            total("psn", "CUSA1", "Space Thing", "ps4", "2026-12-10T10:00:00Z", 600, "2026-12-01T09:00:00Z", concept = 77),
            total("psn", "PPSA1", "Space Thing", "ps5", "2026-12-10T10:00:00Z", 60, "2026-12-09T09:00:00Z", concept = 77),
        )
        assertEquals(2, Derive.run(obs + alias("2026-12-11T09:00:00Z", "split", "psn" to "PPSA1")).games.size)
    }

    @Test fun aliasesForUnknownGamesAndBadPayloadsAreIgnoredAndLogged() {
        val r = run(list = nameMerged() + alias("2026-12-11T09:00:00Z", "split", "psn" to "NOPE") +
            Observation("manual", Kind.ALIAS, "2026-12-11T09:00:00Z", null, null, null, JSONObject().put("action", "?"), "bad"))
        assertEquals(1, r.games.size); assertEquals(2, logs.size)
    }

    // ---- determinism ----

    @Test fun rebuildingTwiceAndInAnyOrderGivesIdenticalTables() {
        val obs = Synthetic.year(games = 40, played = 15, days = 60)
        val a = Derive.run(obs)
        assertEquals(a, Derive.run(obs))
        assertEquals(a, Derive.run(obs.shuffled(java.util.Random(3))))
        assertTrue(a.games.size in 40..50); assertTrue(a.playDays.isNotEmpty()); assertTrue(a.aliases.any { it.how == "name" })
        assertEquals(a.games.indices.map { it + 1 }, a.games.map { it.id })
    }

    @Test fun observationsWithoutAGameIdAreSkipped() {
        val r = Derive.run(listOf(Observation("tv", Kind.CONSOLE_ON, "2026-12-10T10:00:00Z", null, null, null, JSONObject().put("device", "PS5"), "c1")))
        assertTrue(r.games.isEmpty() && r.playDays.isEmpty())
    }

    // ---- imports (WP11): lifetime figures, never dated play ----

    private fun imp(title: String, plat: String, at: String, minutes: Int?, id: String = "title:" + title.lowercase().replace(' ', '-')) = Observation(
        "import:switch-play-activity", Kind.TOTAL, at, id, title, plat,
        JSONObject().put("minutes", minutes ?: JSONObject.NULL).put("last_played", JSONObject.NULL).put("first_played", JSONObject.NULL).put("at_least", true),
        "i${seq++}",
    )

    @Test fun anImportIsALifetimeLowerBoundAndNeverPlay() {
        val r = run(imp("Mario Kart 8 Deluxe", "switch", "2026-12-15T12:00:00Z", 2400), imp("Virtual Boy", "switch", "2026-12-15T12:00:00Z", null))
        assertTrue(r.playDays.isEmpty())
        assertEquals(
            listOf(LifetimeRow(1, "switch", 2400, null, "2026-12-15T12:00:00Z", true), LifetimeRow(2, "switch", null, null, "2026-12-15T12:00:00Z", true)),
            r.lifetime,
        )
    }

    @Test fun aLaterImportReplacesTheFigureAndStillMakesNoPlayDays() {
        val r = run(
            imp("Mario Kart 8 Deluxe", "switch", "2026-12-15T12:00:00Z", 2400),
            imp("Mario Kart 8 Deluxe", "switch", "2027-02-01T12:00:00Z", 3000),   // more minutes, last_played null: not a delta
            imp("Mario Kart 8 Deluxe", "switch", "2027-01-01T12:00:00Z", 2700),
        )
        assertTrue(r.playDays.isEmpty())
        assertEquals(listOf(LifetimeRow(1, "switch", 3000, null, "2027-02-01T12:00:00Z", true)), r.lifetime)
        // a null correction after a figure: unknown wins (it is the latest word), still no play
        val r2 = run(imp("X", "switch", "2026-12-15T12:00:00Z", 60), imp("X", "switch", "2026-12-16T12:00:00Z", null))
        assertTrue(r2.playDays.isEmpty()); assertEquals(null, r2.lifetime.single().minutes)
        // even if an import carried a last_played, it makes no dated play
        val dated = Observation("import:switch-play-activity", Kind.TOTAL, "2026-12-15T12:00:00Z", "title:d", "D", "switch",
            JSONObject().put("minutes", 60).put("last_played", "2026-12-14T10:00:00Z").put("at_least", true), "id1")
        val dated2 = dated.copy(observedAt = "2026-12-16T12:00:00Z", payload = JSONObject().put("minutes", 120).put("last_played", "2026-12-15T10:00:00Z").put("at_least", true), dedupeKey = "id2")
        assertTrue(run(dated, dated2).playDays.isEmpty())
    }

    @Test fun anImportMergesByNameWithSteamAndNintendoAndAddsToPlay() {
        val r = run(
            total("steam", "413150", "Stardew Valley", "steam", "2026-12-10T10:00:00Z", 6000, "2026-12-09T09:00:00Z"),
            Observation("nintendo", Kind.DAILY, "2026-12-16T08:00:00Z", "0100E65002BB8000", "Stardew Valley", "switch", JSONObject().put("date", "2026-12-15").put("minutes", 30), "nd1"),
            imp("Stardew Valley", "switch", "2026-12-15T12:00:00Z", 60),
            imp("Pokémon Pokopia", "switch2", "2026-12-15T12:00:00Z", 9000),
            Observation("nintendo", Kind.DAILY, "2026-12-16T08:00:00Z", "0100POKO", "Pokemon Pokopia", "switch2", JSONObject().put("date", "2026-12-15").put("minutes", 45), "nd2"),
        )
        assertEquals(2, r.games.size)
        val stardew = r.aliases.filter { it.source != "steam" && it.gameId == r.aliases.first { a -> a.source == "steam" }.gameId }
        assertEquals(setOf("import:switch-play-activity", "nintendo"), stardew.map { it.source }.toSet())
        assertTrue(stardew.all { it.how == "name" })
        val gid = r.aliases.first { it.source == "steam" }.gameId
        assertEquals(setOf("steam" to 6000, "switch" to 60), r.lifetime.filter { it.gameId == gid }.map { it.platform to it.minutes!! }.toSet())
        assertEquals(listOf(Triple("switch", "2026-12-15", 30)), days(r).filter { r.playDays.first { d -> d.platform == it.first && d.date == it.second }.gameId == gid })
        assertEquals(2, r.aliases.filter { it.gameId != gid }.size)   // Pokopia: import + nintendo daily, merged despite é
        val poko = r.lifetime.first { it.platform == "switch2" }
        assertTrue(poko.atLeast && poko.minutes == 9000)
        assertTrue(r.lifetime.filter { it.platform == "steam" }.none { it.atLeast })
    }

    // ---- Sony GDPR import (WP11): dated, approximate, inside the PSN lifetime ----

    private fun gdpr(id: String, title: String, date: String, minutes: Int, at: String = "2026-12-16T12:00:00Z") = Observation(
        "import:psn-gdpr", Kind.DAILY, at, id, title, "ps", JSONObject().put("date", date).put("minutes", minutes).put("sessions", 1), "g${seq++}",
    )
    private fun dateN(i: Int) = java.time.LocalDate.of(2021, 1, 1).plusDays(i.toLong()).toString()
    private val psnFirst = "2026-12-10T10:00:00Z"

    @Test fun sonyNamesMergeWithThePsnGame() {
        // the shapes seen in the export: case variants (PS4 era upper case), a trade mark, a double space, a hyphen
        val pairs = listOf(
            "DESTINY 2" to "Destiny 2", "Fall Guys: Ultimate  Knockout" to "Fall Guys: Ultimate Knockout",
            "Crash\u2122 Team Racing Nitro-Fueled" to "Crash Team Racing Nitro-Fueled", "HOT WHEELS UNLEASHED\u2122" to "Hot Wheels Unleashed",
        )
        for ((sony, psn) in pairs) assertEquals(sony, io.github.robhannan.playtracker.core.derive.Games.normalise(psn), io.github.robhannan.playtracker.core.derive.Games.normalise(sony))
        val r = run(
            total("psn", "CUSA1", "Destiny 2", "ps4", psnFirst, 6000, null, concept = 7), total("psn", "PPSA1", "Destiny 2", "ps5", psnFirst, 600, null, concept = 7),
            total("psn", "CUSA2", "Fall Guys: Ultimate Knockout", "ps5", psnFirst, 600, null),
            gdpr("title:destiny-2", "DESTINY 2", "2020-05-01", 60), gdpr("title:destiny-2-b", "Destiny 2", "2020-05-02", 60),
            gdpr("title:fall-guys-ultimate-knockout", "Fall Guys: Ultimate  Knockout", "2021-01-01", 60),
        )
        assertEquals(2, r.games.size)
        val gid = r.aliases.first { it.sourceGameId == "CUSA1" }.gameId
        assertEquals(setOf("title:destiny-2", "title:destiny-2-b"), r.aliases.filter { it.gameId == gid && it.source == "import:psn-gdpr" }.map { it.sourceGameId }.toSet())
        assertTrue(r.aliases.filter { it.source == "import:psn-gdpr" }.all { it.how == "name" || it.how == "exact" })
        // Destiny 2 has PS4 6000 and PS5 600 with no PS5 first-played date: both days are before the PS5 launch, so ps4; the lifetime rows are untouched
        assertEquals(listOf(Triple("ps4", "2020-05-01", 60), Triple("ps4", "2020-05-02", 60)), days(r).filter { true }.take(2))
        assertEquals(setOf("ps4" to 6000, "ps5" to 600), r.lifetime.filter { it.gameId == gid }.map { it.platform to it.minutes!! }.toSet())
        assertTrue(r.playDays.all { it.basis == "import" })
    }

    @Test fun daysSplitBetweenPs4AndPs5AtThePs5FirstPlayedDate() {
        val r = run(
            total("psn", "CUSA1", "Destiny 2", "ps4", psnFirst, 6000, null, fp = "2019-09-01T10:00:00Z", concept = 7),
            total("psn", "PPSA1", "Destiny 2", "ps5", psnFirst, 6000, null, fp = "2021-03-15T10:00:00Z", concept = 7),
            gdpr("title:destiny-2", "Destiny 2", "2019-09-02", 60), gdpr("title:destiny-2", "Destiny 2", "2021-03-14", 60),
            gdpr("title:destiny-2", "Destiny 2", "2021-03-15", 60), gdpr("title:destiny-2", "Destiny 2", "2024-01-01", 60),
        )
        assertEquals(listOf(Triple("ps4", "2019-09-02", 60), Triple("ps4", "2021-03-14", 60), Triple("ps5", "2021-03-15", 60), Triple("ps5", "2024-01-01", 60)), days(r))
    }

    @Test fun withoutAPs5FirstPlayedDateThePs5LaunchIsTheSwitchOver() {
        val r = run(
            total("psn", "CUSA1", "Destiny 2", "ps4", psnFirst, 6000, null, concept = 7), total("psn", "PPSA1", "Destiny 2", "ps5", psnFirst, 6000, null, concept = 7),
            gdpr("title:destiny-2", "Destiny 2", "2020-11-11", 60), gdpr("title:destiny-2", "Destiny 2", "2020-11-12", 60),
        )
        assertEquals(listOf(Triple("ps4", "2020-11-11", 60), Triple("ps5", "2020-11-12", 60)), days(r))
    }

    @Test fun eachPlatformIsScaledAgainstItsOwnLifetime() {
        val ds = (0 until 10).map { gdpr("title:g", "G", java.time.LocalDate.of(2019, 1, 1).plusDays(it.toLong()).toString(), 120) } +
            (0 until 10).map { gdpr("title:g", "G", java.time.LocalDate.of(2022, 1, 1).plusDays(it.toLong()).toString(), 120) }
        val r = run(
            total("psn", "CUSA1", "G", "ps4", psnFirst, 1200, null, fp = "2019-01-01T00:00:00Z", concept = 9),
            total("psn", "PPSA1", "G", "ps5", psnFirst, 300, null, fp = "2021-06-01T00:00:00Z", concept = 9), *ds.toTypedArray(),
        )
        assertEquals(1200, r.playDays.filter { it.platform == "ps4" }.sumOf { it.minutes })   // exactly the PS4 lifetime: no scaling needed
        assertEquals(300, r.playDays.filter { it.platform == "ps5" }.sumOf { it.minutes })    // 1200 scaled to the PS5 lifetime
        assertTrue(r.playDays.filter { it.platform == "ps4" }.all { it.minutes == 120 })
        assertTrue(r.playDays.filter { it.platform == "ps5" }.all { it.minutes == 30 })
    }

    @Test fun aSideWithoutLifetimeMinutesIsCappedByWhatIsLeftOfTheCombinedLifetime() {
        val ds = (0 until 5).map { gdpr("title:g", "G", java.time.LocalDate.of(2019, 1, 1).plusDays(it.toLong()).toString(), 100) } +
            (0 until 5).map { gdpr("title:g", "G", java.time.LocalDate.of(2022, 1, 1).plusDays(it.toLong()).toString(), 100) }
        val r = run(
            total("psn", "CUSA1", "G", "ps4", psnFirst, 700, null, fp = "2019-01-01T00:00:00Z", concept = 9),
            total("psn", "PPSA1", "G", "ps5", psnFirst, null, null, fp = "2021-06-01T00:00:00Z", concept = 9), *ds.toTypedArray(),
        )
        assertEquals(500, r.playDays.filter { it.platform == "ps4" }.sumOf { it.minutes })
        assertEquals(200, r.playDays.filter { it.platform == "ps5" }.sumOf { it.minutes })    // 700 combined less the 500 PS4 kept
    }

    @Test fun aGameListedOnOnePlatformKeepsItEvenForOldDays() {
        val r = run(total("psn", "PPSA1", "G", "ps5", psnFirst, 6000, null, fp = "2021-06-01T00:00:00Z"), gdpr("title:g", "G", "2019-01-01", 60), gdpr("title:g", "G", "2023-01-01", 60))
        assertEquals(listOf("ps5", "ps5"), r.playDays.map { it.platform })
    }

    @Test fun importedDaysNeverExceedThePsnLifetimeAndScaleProportionally() {
        // PSN says 10 h; the export has 20 days of 120 min (40 h) and one day that is mostly a long idle (26 h, capped to 24 h first)
        val ds = (0 until 20).map { gdpr("title:g", "G", dateN(it), 120) } + gdpr("title:g", "G", "2022-01-01", 26 * 60)
        val r = run(total("psn", "P1", "G", "ps5", psnFirst, 600, null), *ds.toTypedArray())
        assertEquals(600, r.playDays.sumOf { it.minutes })           // scaled to exactly the lifetime (largest remainders)
        assertEquals(21, r.playDays.size)
        val regular = r.playDays.filter { it.date < "2022" }.map { it.minutes }
        assertTrue(regular.max() - regular.min() <= 1)                 // all the 120-minute days were scaled by the same factor
        val big = r.playDays.single { it.date == "2022-01-01" }.minutes
        assertEquals(1440.0 / 120.0, big.toDouble() / regular.average(), 0.5)   // 24 h (the cap), not 26 h, before scaling
        assertEquals(listOf(LifetimeRow(1, "ps5", 600, null, psnFirst)), r.lifetime)   // the lifetime (and so the total) is unchanged
        assertTrue(logs.any { it.contains("scaled down") })
    }

    @Test fun importedDaysUnderTheLifetimeAreKeptAsTheyAre() {
        val r = run(total("psn", "P1", "G", "ps5", psnFirst, 6000, null), gdpr("title:g", "G", "2022-01-01", 120), gdpr("title:g", "G", "2022-01-02", 90))
        assertEquals(listOf(Triple("ps5", "2022-01-01", 120), Triple("ps5", "2022-01-02", 90)), days(r))
    }

    @Test fun aSingleImportedDayIsCappedAtTwentyFourHours() {
        val r = run(total("psn", "P1", "G", "ps5", psnFirst, 100000, null), gdpr("title:g", "G", "2022-01-01", 1000 * 60))
        assertEquals(listOf(1440), r.playDays.map { it.minutes })
        // no PSN lifetime to check against: still capped, and the capped sum becomes the lifetime
        val r2 = run(gdpr("title:only", "Only Sony", "2019-07-01", 30 * 60), gdpr("title:only", "Only Sony", "2019-07-02", 60))
        assertEquals(listOf(1440, 60), r2.playDays.map { it.minutes })
        assertEquals(listOf("ps4", "ps4"), r2.playDays.map { it.platform })         // before the PS5 launch
        assertEquals(1, r2.lifetime.size); assertEquals(1500, r2.lifetime.single().minutes); assertEquals("ps4", r2.lifetime.single().platform)
    }

    @Test fun anImportOnlyGameAfterThePs5LaunchIsPs5AndPsnDaysCoverTheTimeAfterTheBaseline() {
        val r = run(gdpr("title:only", "Only Sony", "2021-02-01", 60))
        assertEquals("ps5", r.playDays.single().platform)
        // days on or after the date of PSN's own first snapshot are PSN's to count (its deltas), so they are dropped here
        val r2 = run(total("psn", "P1", "G", "ps5", psnFirst, 6000, null), gdpr("title:g", "G", "2026-12-09", 60), gdpr("title:g", "G", "2026-12-10", 60), gdpr("title:g", "G", "2026-12-12", 60))
        assertEquals(listOf("2026-12-09"), r2.playDays.map { it.date })
    }

    @Test fun importedDaysNeverBeatARealDayAndRebuildsAreIdentical() {
        val obs = listOf(
            total("psn", "P1", "G", "ps5", "2026-12-12T08:00:00Z", 600, null), total("psn", "P1", "G", "ps5", "2026-12-12T10:00:00Z", 660, "2026-12-12T09:00:00Z"),
            gdpr("title:g", "G", "2026-11-30", 60), gdpr("title:g", "G", "2026-12-12", 500),
        )
        val a = run(*obs.toTypedArray())
        assertEquals(listOf("2026-11-30" to "import", "2026-12-12" to "delta"), a.playDays.map { it.date to it.basis })
        assertEquals(listOf(60, 60), a.playDays.map { it.minutes })   // the delta's own 60, not the import's 500 (that day is PSN's to count)
        val b = run(list = obs.reversed() + obs.last())   // any order, one observation twice
        assertEquals(a.playDays, b.playDays); assertEquals(a.lifetime, b.lifetime)
    }
}

class DebounceTest {
    @Test fun firstRequestRunsAtOnceThenOnePerMinute() {
        val d = io.github.robhannan.playtracker.core.derive.Debounce(60_000)
        assertEquals(0L, d.request(1_000))           // nothing has run: now
        d.woke(); d.started(1_000)
        assertEquals(51_000L, d.request(10_000))     // 9 s later: wait out the rest of the minute
        assertEquals(null, d.request(20_000))        // joins the waiting run
        assertEquals(null, d.request(30_000))
        d.woke(); d.started(61_000)
        assertEquals(60_000L, d.request(61_000))     // the next one is a minute after that start
        d.woke(); d.started(125_000)
        assertEquals(0L, d.request(190_000))         // over a minute since the last start: now
    }

    @Test fun aRunStartedByTheJobDelaysTheNextReceiverRequest() {
        val d = io.github.robhannan.playtracker.core.derive.Debounce(60_000)
        d.started(5_000)
        assertEquals(35_000L, d.request(30_000))
    }
}

class ClockTest {
    private val none = Long.MIN_VALUE

    @Test fun fastParserMatchesJavaTimeAndFallsBack() {
        listOf("2026-12-15T10:00:00Z", "1970-01-01T00:00:00Z", "2019-04-02T21:15:30.500000Z", "2000-02-29T23:59:59Z", "2026-07-01T23:30:00.1Z", "1969-12-31T23:59:59Z", "2100-03-01T00:00:00Z")
            .forEach { assertEquals(it, java.time.Instant.parse(it).epochSecond, io.github.robhannan.playtracker.core.derive.Clock.parse(it)) }
        listOf(null, "", "x", "2026-12-15", "2026-13-15T10:00:00Z", "2026-12-15T25:00:00Z", "2026-12-15T10:00:00", "2026-12-15T10:00:0aZ")
            .forEach { assertEquals(it, none, io.github.robhannan.playtracker.core.derive.Clock.parse(it)) }
    }

    @Test fun dayStringRoundTripsEveryDayFor150Years() {
        var d = java.time.LocalDate.of(1950, 1, 1)
        val end = java.time.LocalDate.of(2100, 12, 31)
        while (d <= end) {
            assertEquals(d.toString(), io.github.robhannan.playtracker.core.derive.Clock.dayString(d.toEpochDay()))
            assertEquals(d.toEpochDay(), io.github.robhannan.playtracker.core.derive.Clock.daysFromCivil(d.year, d.monthValue, d.dayOfMonth))
            d = d.plusDays(1)
        }
    }

    @Test fun londonDatesAcrossDaylightSavingChanges() {
        val c = io.github.robhannan.playtracker.core.derive.Clock(io.github.robhannan.playtracker.core.derive.Totals.LONDON)
        fun d(s: String) = c.date(java.time.Instant.parse(s).epochSecond)
        // 2026 clocks go forward on 29 March (01:00Z) and back on 25 October (01:00Z); look up out of order to exercise the segment cache
        assertEquals("2026-03-29", d("2026-03-29T00:59:59Z")); assertEquals("2026-03-29", d("2026-03-29T22:59:59Z")); assertEquals("2026-03-30", d("2026-03-29T23:00:00Z"))
        assertEquals("2026-07-02", d("2026-07-01T23:00:00Z")); assertEquals("2026-07-01", d("2026-07-01T22:59:59Z"))
        assertEquals("2026-10-25", d("2026-10-24T23:00:00Z")); assertEquals("2026-10-25", d("2026-10-25T23:59:59Z")); assertEquals("2026-10-26", d("2026-10-26T00:00:00Z"))
        assertEquals("2026-12-15", d("2026-12-15T23:59:59Z")); assertEquals("2026-01-01", d("2026-01-01T00:00:00Z"))
        for (s in listOf("2026-07-01T23:30:00Z", "2026-01-01T12:00:00Z", "2026-10-25T00:30:00Z", "2026-10-25T01:30:00Z", "2026-03-29T00:30:00Z", "2026-03-29T01:30:00Z")) {
            val i = java.time.Instant.parse(s)
            assertEquals(s, i.atZone(io.github.robhannan.playtracker.core.derive.Totals.LONDON).toLocalDate().toString(), d(s))
        }
    }
}
