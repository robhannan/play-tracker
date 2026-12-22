package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.GameInfo
import io.github.robhannan.playtracker.core.derive.GameKey
import io.github.robhannan.playtracker.core.derive.Games
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GamesTest {
    private fun n(s: String?) = Games.normalise(s)

    @Test fun namesThatMustMerge() {
        val same = listOf(
            "Horizon Zero Dawn™" to "Horizon Zero Dawn",
            "Rocket League®" to "rocket league",
            "STAR WARS™ Battlefront™" to "Star Wars Battlefront",
            "Marvel's Spider-Man" to "Marvels Spider Man",
            "Marvel’s Spider-Man" to "Marvel's Spider-Man",
            "Pokémon Legends: Arceus" to "Pokemon Legends Arceus",
            "FINAL FANTASY VII REMAKE" to "Final Fantasy VII Remake",
            "Tom & Jerry" to "Tom and Jerry",
            "Foo   Bar" to "Foo Bar",
            "Foo: Bar" to "Foo - Bar",
            "Halo 2 (PC)" to "Halo 2",
            "Halo 2 PC" to "Halo 2",
            "Halo 2 [Windows]" to "Halo 2 (Xbox)",
            "Foo - Xbox 360" to "Foo (Win 10)",
            "Foo (Xbox Series X|S)" to "Foo for PC",
            "Hades II (PS5)" to "Hades II",
            "Hades II [PS4]" to "Hades II",
            "Foo PS4 & PS5" to "Foo",
            "Foo PS4 and PS5" to "Foo",
            "Foo (PS4/PS5)" to "Foo",
            "Foo PS5™ Edition" to "Foo",
            "Foo for PS4" to "Foo",
            "Foo PlayStation 5" to "Foo",
            "Foo - Deluxe Edition" to "Foo",
            "Foo Digital Deluxe Edition" to "Foo",
            "Foo Digital Deluxe Edition PS5" to "Foo",
            "Foo PS5 Deluxe Edition" to "Foo",
            "Foo Standard Edition" to "Foo",
            "Control Ultimate Edition" to "Control",
            "Foo Nintendo Switch 2 Edition" to "Foo",
            "Foo – Nintendo Switch™ 2 Edition" to "Foo",
            "Foo Switch 2 Edition" to "Foo",
            "Foo Nintendo Switch Edition" to "Foo",
            "Foo Remastered" to "foo: remastered",              // "Remastered" on both sides: equal either way
            "Foo Remastered Deluxe Edition" to "Foo Remastered", // only the edition goes; both still have Remastered
            "Foo Remastered (PS4)" to "Foo Remastered PS5",
            "ファイナルファンタジー" to "ファイナルファンタジー",
            "Destiny 2" to "DESTINY 2®",
            "Foo Ⅱ" to "Foo II",   // roman numeral character folds to II
        )
        for ((a, b) in same) {
            assertEquals("$a ~ $b", n(a), n(b))
            assertNotEquals("$a is not empty", null, n(a))
        }
    }

    @Test fun namesThatMustNotMerge() {
        val different = listOf(
            "Foo" to "Foo Remastered",          // Remastered only when both sides have it
            "Foo" to "Foo Remake",
            "Foo Remastered PS5" to "Foo",
            "Foo" to "Foo 2",
            "Foo 2" to "Foo II",                // no numeral conversion
            "Destiny" to "Destiny 2",
            "Foo" to "Foo: Origins",            // subtitles
            "Foo" to "Foo Origins",
            "Foo" to "Fooo",                    // edit distance is never used
            "Foo" to "The Foo",
            "Foo Definitive Edition" to "Foo",  // only the listed editions
            "Foo Game of the Year Edition" to "Foo",
            "Foo Remastered" to "Foo Remastered 2",
            "Mario Kart 8 Deluxe" to "Mario Kart 8",
            "Final Fantasy VII Rebirth" to "Final Fantasy VII Remake",
            "Foo Bar" to "FooBar",
            "Foo" to "Foo Demo",
            "Foo" to "Foo Trial",
            "Foo" to "Foo Switch",
            "PC Building Simulator" to "Building Simulator",
            "Halo 2 (PC)" to "Halo 2: Anniversary",
            "Halo 2 (PC)" to "Halo 2 Remastered (PC)",
            "Halo 2 (PC)" to "Halo 2 (Beta)",
            "FIFA 23" to "FIFA 24",
        )
        for ((a, b) in different) assertNotEquals("$a !~ $b", n(a), n(b))
    }

    @Test fun nintendoNamesMergeAcrossDashesAndAccents() {
        // The Play Activity import writes the console's text ("–", "é"); Parental Controls titles may use "-", "—" or plain "e".
        assertEquals(n("Nintendo 64 – Nintendo Classics"), n("Nintendo 64 - Nintendo Classics"))
        assertEquals(n("Nintendo 64 – Nintendo Classics"), n("Nintendo 64 — Nintendo Classics"))
        assertEquals("nintendo 64 nintendo classics", n("Nintendo 64 – Nintendo Classics"))
        assertEquals(n("Pokémon Pokopia"), n("Pokemon Pokopia"))
        assertEquals(n("Pokémon Pokopia"), n("POKEMON POKOPIA™"))
        assertEquals(n("Stardew Valley"), n("Stardew Valley"))
        assertEquals(n("The Legend of Zelda: Ocarina of Time"), n("The Legend of Zelda - Ocarina of Time"))
        // different games stay apart
        assertNotEquals(n("Nintendo 64 – Nintendo Classics"), n("Nintendo 64 – Nintendo Classics: Mature"))
        assertNotEquals(n("The Jackbox Party Pack 3"), n("The Jackbox Party Pack 5"))
    }

    @Test fun normalisedFormAndEdges() {
        assertEquals("horizon zero dawn", n("Horizon Zero Dawn™"))
        assertEquals("tom and jerry", n("Tom & Jerry"))
        assertEquals("foo", n("Foo (PS5) Deluxe Edition"))
        assertNull(n(null)); assertNull(n("")); assertNull(n("™®")); assertNull(n("   "))
        assertEquals("ps5", n("PS5"))                       // never strip down to nothing
        assertEquals("deluxe edition", n("Deluxe Edition"))
        assertEquals("foo", n("Foo for PS5"))
    }

    @Test fun decisionPayloadParsing() {
        fun p(s: String) = Games.parseDecision(JSONObject(s))
        val m = p("""{"action":"merge","a":{"source":"psn","source_game_id":"A"},"b":{"source":"steam","source_game_id":"1"}}""")!!
        assertEquals(GameKey("psn", "A"), m.a); assertEquals(GameKey("steam", "1"), m.b); assertEquals(true, m.merge)
        val s = p("""{"action":"split","a":{"source":"psn","source_game_id":"A"}}""")!!
        assertEquals(false, s.merge); assertNull(s.b)
        assertNull(p("""{"action":"merge","a":{"source":"psn","source_game_id":"A"}}"""))
        assertNull(p("""{"action":"merge","a":{"source":"psn","source_game_id":"A"},"b":{"source":"psn","source_game_id":"A"}}"""))
        assertNull(p("""{"action":"explode","a":{"source":"psn","source_game_id":"A"}}"""))
        assertNull(p("""{"action":"split","a":{"source":"psn"}}""")); assertNull(p("{}"))
    }

    @Test fun resolveNumbersGroupsByEarliestMemberAndNamesThem() {
        fun g(src: String, id: String, name: String?, seen: String, grp: String? = null) = GameInfo(GameKey(src, id), name, seen, grp)
        val r = Games.resolve(listOf(
            g("steam", "2", "Zed", "2026-01-02T00:00:00Z"),
            g("psn", "P5", "Alpha PS5", "2026-01-03T00:00:00Z", "psn:concept:1"),
            g("psn", "P4", "Alpha", "2026-01-01T00:00:00Z", "psn:concept:1"),
            g("nintendo", "N", "Alpha", "2026-01-04T00:00:00Z"),
        ), emptyList())
        assertEquals(listOf("Alpha", "Zed"), r.games.map { it.name }); assertEquals(listOf(1, 2), r.games.map { it.id })
        val how = r.aliases.associate { it.source + "/" + it.sourceGameId to it.how }
        assertEquals(mapOf("nintendo/N" to "name", "psn/P4" to "exact", "psn/P5" to "exact", "steam/2" to "exact"), how)
    }

    @Test fun eaYearTagsMergeWithTheSameGameElsewhere() {
        fun g(src: String, id: String, name: String?, seen: String) = GameInfo(GameKey(src, id), name, seen, null)
        val r = Games.resolve(listOf(
            g("xbox", "ME1", "Mass Effect", "2026-01-01T00:00:00Z"),
            g("xbox", "ME2", "Mass Effect 2", "2026-01-01T00:00:01Z"),
            g("xbox", "ME3", "Mass Effect™ 3", "2026-01-01T00:00:02Z"),
            g("ea", "mass-effect", "Mass Effect (2007)", "2026-12-21T00:00:00Z"),
            g("ea", "mass-effect-2", "Mass Effect 2 (2010)", "2026-12-21T00:00:01Z"),
            g("ea", "mass-effect-3", "Mass Effect 3 (2012)", "2026-12-21T00:00:02Z"),
            g("ea", "mass-effect-legendary-edition", "Mass Effect Legendary Edition", "2026-12-21T00:00:03Z"),
            g("ea", "only-ea", "Dead Space (2008)", "2026-12-21T00:00:04Z"),
            g("steam", "2280", "DOOM (1993)", "2026-01-02T00:00:00Z"),
            g("steam", "379720", "DOOM", "2026-01-02T00:00:01Z"),
        ), emptyList())
        val game = r.gameOf.mapKeys { it.key.sourceGameId }
        assertEquals(game["ME1"], game["mass-effect"]); assertEquals(game["ME2"], game["mass-effect-2"]); assertEquals(game["ME3"], game["mass-effect-3"])
        assertNotEquals("the remaster stays apart", game["ME1"], game["mass-effect-legendary-edition"])
        assertNotEquals("a year tag outside EA still tells games apart", game["2280"], game["379720"])
        val names = r.games.associate { it.id to it.name }
        assertEquals("the earlier name is kept", "Mass Effect 2", names[game["ME2"]])
        assertEquals("an EA-only game keeps its tag", "Dead Space (2008)", names[game["only-ea"]])
        assertEquals("name", r.aliases.single { it.sourceGameId == "mass-effect-2" }.how)
    }

    @Test fun aPrimaryDecisionNamesTheMergedGameWithoutRegrouping() {
        fun g(src: String, id: String, name: String?, seen: String) = GameInfo(GameKey(src, id), name, seen, null)
        fun alias(at: String, json: String) = Observation("manual", Kind.ALIAS, at, null, null, null, JSONObject(json), "a$at")
        fun k(src: String, id: String) = """{"source":"$src","source_game_id":"$id"}"""
        val infos = listOf(
            g("xbox", "X", "Halo MCC (PC)", "2026-01-01T00:00:00Z"),
            g("steam", "1", "Halo: The Master Chief Collection", "2026-01-02T00:00:00Z"),
            g("psn", "P", null, "2026-01-03T00:00:00Z"),
        )
        val merge = listOf(alias("2026-02-01T00:00:00Z", """{"action":"merge","a":${k("xbox", "X")},"b":${k("steam", "1")}}"""))
        val merged = Games.resolve(infos, merge)
        assertEquals("the earliest-seen key names it", "Halo MCC", merged.games.single { it.id == merged.gameOf[GameKey("xbox", "X")] }.name)

        val toSteam = merge + alias("2026-02-02T00:00:00Z", """{"action":"primary","a":${k("steam", "1")}}""")
        val swapped = Games.resolve(infos, toSteam)
        assertEquals(merged.gameOf, swapped.gameOf)
        assertEquals(merged.aliases, swapped.aliases)
        assertEquals("Halo: The Master Chief Collection", swapped.games.single { it.id == swapped.gameOf[GameKey("xbox", "X")] }.name)
        assertEquals("order of input does not matter", swapped.games, Games.resolve(infos.reversed(), toSteam.reversed()).games)

        val back = toSteam + alias("2026-02-03T00:00:00Z", """{"action":"primary","a":${k("xbox", "X")}}""")
        assertEquals("the latest primary wins", merged.games, Games.resolve(infos, back).games)
        val reset = toSteam + alias("2026-02-03T00:00:00Z", """{"action":"reset","a":${k("steam", "1")}}""")
        assertEquals("reset forgets it (and the merge)", Games.resolve(infos, emptyList()).games.map { it.name }.sorted(), Games.resolve(infos, reset).games.map { it.name }.sorted())
        val nameless = merge + alias("2026-02-02T00:00:00Z", """{"action":"primary","a":${k("psn", "P")}}""")
        assertEquals("a key with no name changes nothing", Games.resolve(infos, merge).games, Games.resolve(infos, nameless).games)
        assertEquals(true, Games.parseDecision(JSONObject("""{"action":"primary","a":${k("psn", "P")}}"""))!!.primary)
    }
}
