package io.github.robhannan.playtracker.server.golden

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.sources.SteamParse
import org.json.JSONArray
import org.json.JSONObject

/**
 * The hand-made observation set (WP16 R0): invented games, ids and times (no real play data, section 3), small enough to read, and chosen to exercise each
 * derive rule once: a merge by name and a `primary` choice, a user merge, a split, a split undone by a reset, unknown Xbox minutes, a PSN data-report import
 * and a Play Activity import, Mac and Android exact sessions (and an open one, which is not listed), Nintendo daily days, a hidden game, achievements and a
 * story finished by an achievement, and a manual story decision. The report's clock is [Golden.NOW] (Friday 18 December 2026, 21:00 in London).
 */
object GoldenData {
    private var seq = 0

    private fun key(source: String, id: String) = JSONObject().put("source", source).put("source_game_id", id)

    private fun total(source: String, id: String, title: String, platform: String, at: String, minutes: Int?, lastPlayed: String?, extra: (JSONObject) -> Unit = {}) =
        Observation(source, Kind.TOTAL, at, id, title, platform,
            JSONObject().put("minutes", minutes ?: JSONObject.NULL).put("last_played", lastPlayed ?: JSONObject.NULL).put("first_played", JSONObject.NULL).also(extra),
            "golden:${++seq}")

    private fun daily(source: String, id: String, title: String, platform: String, at: String, date: String, minutes: Int) =
        Observation(source, Kind.DAILY, at, id, title, platform, JSONObject().put("date", date).put("minutes", minutes), "golden:${++seq}")

    private fun session(source: String, id: String, title: String, platform: String, start: String, end: String?) =
        Observation(source, Kind.SESSION, end ?: start, id, title, platform, JSONObject().put("start", start).put("end", end ?: JSONObject.NULL), "golden:${++seq}")

    private fun manual(kind: Kind, at: String, payload: JSONObject, title: String? = null) =
        Observation("manual", kind, at, null, title, null, payload, "golden:${++seq}")

    private fun alias(at: String, action: String, a: JSONObject, b: JSONObject? = null) =
        manual(Kind.ALIAS, at, JSONObject().put("action", action).put("a", a).also { if (b != null) it.put("b", b) })

    fun observations(): List<Observation> {
        seq = 0
        val out = ArrayList<Observation>()
        // Starfall Odyssey: PS5 and Steam Deck, the same name (merged by name), the Steam key chosen as the name; and Sony's data report for the time before.
        out += total("psn", "PPSA90001_00", "Starfall Odyssey", "ps5", "2026-11-30T20:00:00Z", 600, "2026-11-30T19:30:00Z") {
            it.put("category", "ps5_native_game").put("play_count", 12).put("concept_id", 90001)
        }
        out += total("psn", "PPSA90001_00", "Starfall Odyssey", "ps5", "2026-12-14T22:00:00Z", 690, "2026-12-14T21:40:00Z") {
            it.put("category", "ps5_native_game").put("play_count", 14).put("concept_id", 90001)
        }
        out += total("psn", "PPSA90001_00", "Starfall Odyssey", "ps5", "2026-12-16T21:00:00Z", 735, "2026-12-16T20:50:00Z") {
            it.put("category", "ps5_native_game").put("play_count", 15).put("concept_id", 90001)
        }
        out += daily("import:psn-gdpr", "title:starfall-odyssey", "STARFALL ODYSSEY", "ps", "2026-12-01T12:00:00Z", "2026-11-20", 95)
        out += daily("import:psn-gdpr", "title:starfall-odyssey", "STARFALL ODYSSEY", "ps", "2026-12-01T12:00:00Z", "2026-11-22", 130)
        out += total("steam", "900001", "STARFALL ODYSSEY™", "deck", "2026-12-01T12:00:00Z", 120, "2026-11-28T18:00:00Z")
        out += total("steam", "900001", "STARFALL ODYSSEY™", "deck", "2026-12-15T23:00:00Z", 180, "2026-12-15T22:30:00Z")
        // Lantern Keep: PS4 and Xbox under different names, merged by the user; a manual "finished" story decision.
        out += total("psn", "CUSA90002_00", "Lantern Keep", "ps4", "2026-11-25T19:00:00Z", 1500, "2026-11-24T21:00:00Z") {
            it.put("category", "ps4_game").put("play_count", 40).put("concept_id", 90002)
        }
        out += total("psn", "CUSA90002_00", "Lantern Keep", "ps4", "2026-12-09T22:00:00Z", 1560, "2026-12-09T21:30:00Z") {
            it.put("category", "ps4_game").put("play_count", 41).put("concept_id", 90002)
        }
        out += total("xbox", "9000003", "Lantern Keep Remastered", "xbox", "2026-12-12T20:00:00Z", 45, "2026-12-12T19:45:00Z")
        // Ember Trail: Steam and Switch 2 merged by name, then the Switch key split off.
        out += total("steam", "900004", "Ember Trail", "steam", "2026-12-02T12:00:00Z", 300, "2026-12-01T20:00:00Z")
        out += total("steam", "900004", "Ember Trail", "steam", "2026-12-17T23:00:00Z", 370, "2026-12-17T22:10:00Z")
        out += daily("nintendo", "0100900000000004", "Ember Trail", "switch2", "2026-12-15T23:00:00Z", "2026-12-15", 50)
        out += daily("nintendo", "0100900000000004", "Ember Trail", "switch2", "2026-12-18T20:00:00Z", "2026-12-18", 35)
        // Moss Garden: PS5 and Steam merged by name; split, then the split undone (reset): merged by name again.
        out += total("psn", "PPSA90005_00", "Moss Garden", "ps5", "2026-12-03T19:00:00Z", 200, "2026-12-03T18:30:00Z") {
            it.put("category", "ps5_native_game").put("play_count", 5).put("concept_id", 90005)
        }
        out += total("steam", "900005", "Moss Garden", "steam", "2026-12-04T12:00:00Z", 60, "2026-12-04T11:00:00Z")
        out += total("steam", "900005", "Moss Garden", "steam", "2026-12-11T22:00:00Z", 95, "2026-12-11T21:20:00Z")
        // Iron Harbor: Xbox with no MinutesPlayed (unknown time), seen played twice.
        out += total("xbox", "9000006", "Iron Harbor", "xbox", "2026-12-10T21:00:00Z", null, "2026-12-10T20:00:00Z")
        out += total("xbox", "9000006", "Iron Harbor", "xbox", "2026-12-17T21:00:00Z", null, "2026-12-17T20:30:00Z")
        // Tide Pool Tales: only in a Play Activity import (at least 12 hours), and one "played a little while" import.
        out += total("import:play-activity", "title:tide-pool-tales", "Tide Pool Tales", "switch", "2026-12-01T12:00:00Z", 720, null) { it.put("at_least", true) }
        out += total("import:play-activity", "title:pebble-post", "Pebble Post", "switch", "2026-12-01T12:00:00Z", null, null) { it.put("at_least", true) }
        // Lighthouse Shift: Mac sessions (exact), and an open one that derive does not list.
        out += session("mac", "com.example.lighthouse", "Lighthouse Shift", "mac", "2026-12-15T19:00:00Z", "2026-12-15T20:30:00Z")
        out += session("mac", "com.example.lighthouse", "Lighthouse Shift", "mac", "2026-12-17T18:00:00Z", "2026-12-17T18:45:00Z")
        out += session("mac", "com.example.lighthouse", "Lighthouse Shift", "mac", "2026-12-18T20:30:00Z", null)
        // Puzzle Box: the Android phone app's sessions, one across midnight (it belongs to the day it started).
        out += session("android", "com.example.puzzlebox", "Puzzle Box", "android", "2026-12-16T08:00:00Z", "2026-12-16T08:20:00Z")
        out += session("android", "com.example.puzzlebox", "Puzzle Box", "android", "2026-12-17T23:50:00Z", "2026-12-18T00:25:00Z")
        // Example Quest: Steam appid 480 (the achievement fixtures' game), with its achievements and items.
        out += total("steam", "480", "Example Quest", "steam", "2026-12-05T12:00:00Z", 240, "2026-12-04T20:00:00Z")
        out += total("steam", "480", "Example Quest", "steam", "2026-12-13T22:00:00Z", 330, "2026-12-13T21:30:00Z")
        // Paper Crown: a story finished by an achievement ("Complete the story").
        out += total("steam", "900008", "Paper Crown", "steam", "2026-12-06T12:00:00Z", 400, "2026-12-05T21:00:00Z")
        out += total("steam", "900008", "Paper Crown", "steam", "2026-12-12T23:00:00Z", 520, "2026-12-12T22:00:00Z")
        // Demo Disc: hidden by the user.
        out += total("psn", "CUSA90010_00", "Demo Disc", "ps4", "2026-12-07T19:00:00Z", 15, "2026-12-07T18:45:00Z") {
            it.put("category", "ps4_game").put("play_count", 1).put("concept_id", 90010)
        }

        // The user's decisions, in observed_at order.
        out += alias("2026-12-10T08:00:00Z", "merge", key("psn", "CUSA90002_00"), key("xbox", "9000003"))
        out += alias("2026-12-10T08:00:01Z", "split", key("nintendo", "0100900000000004"))
        out += alias("2026-12-10T08:00:02Z", "split", key("steam", "900005"))
        out += alias("2026-12-10T08:00:03Z", "reset", key("steam", "900005"))
        out += alias("2026-12-10T08:00:04Z", "primary", key("steam", "900001"))
        out += manual(Kind.VISIBILITY, "2026-12-10T08:00:05Z", JSONObject().put("hidden", true).put("keys", JSONArray().put(key("psn", "CUSA90010_00"))), "Demo Disc")
        out += manual(Kind.STORY, "2026-12-10T08:00:06Z", JSONObject().put("game", key("psn", "CUSA90002_00")).put("action", "finished").put("date", "2026-12-09"))
        return out
    }

    /** Achievement rows (`achievements`), as the achievement phase stores them. */
    fun achievements(steamItems: List<AchItem>): List<AchRow> = listOf(
        AchRow("steam", "480", steamItems.count { it.earned }, steamItems.size, lastUnlock = steamItems.mapNotNull { it.earnedAt }.maxOrNull(), fetchedAt = Golden.SEED_AT),
        AchRow("steam", "900008", 3, 4, lastUnlock = "2026-12-12T21:40:00Z", fetchedAt = Golden.SEED_AT),
    )

    /** Paper Crown's achievements (invented); Example Quest's come from the Steam fixture through its parser. */
    fun paperCrownItems(): List<AchItem> = listOf(
        AchItem("steam", "900008", "FIRST_STEPS", "First Steps", "Finish the prologue.", true, "2026-12-05T20:10:00Z", 91.2, false, fetchedAt = Golden.SEED_AT),
        AchItem("steam", "900008", "LONG_ROAD", "The Long Road", "Reach the capital.", true, "2026-12-06T21:00:00Z", 64.0, false, fetchedAt = Golden.SEED_AT),
        AchItem("steam", "900008", "CROWNED", "Crowned", "Complete the story.", true, "2026-12-12T21:40:00Z", 41.5, false, fetchedAt = Golden.SEED_AT),
        AchItem("steam", "900008", "EVERY_SECRET", "Every Secret", "Find every hidden letter.", false, null, 3.1, false, fetchedAt = Golden.SEED_AT),
    )

    /** Platform artwork hints, as the Steam source stores them (links only). */
    fun artHints(): List<ArtHint> = listOf("480", "900001", "900004", "900005", "900008").flatMap { SteamParse.artOf(it.toLong()).hints("steam", it) }

    /** `runs` rows: each source's last run (Nintendo's failed), so the Sources section and "Updated" have something fixed to show. */
    val RUNS = listOf(
        listOf("steam", "2026-12-18T20:00:02Z", "2026-12-18T20:00:04Z", true, null, 3, 120L),
        listOf("psn", "2026-12-18T20:00:04Z", "2026-12-18T20:00:07Z", true, null, 0, 210L),
        listOf("xbox", "2026-12-18T20:00:07Z", "2026-12-18T20:00:15Z", true, null, 1, 340L),
        listOf("nintendo", "2026-12-18T20:00:15Z", "2026-12-18T20:00:16Z", false, "nintendo sign-in expired: sign in again in Settings", null, 40L),
        listOf("derive", "2026-12-18T20:00:16Z", "2026-12-18T20:00:17Z", true, null, 20, 90L),
    )
}
