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
}
