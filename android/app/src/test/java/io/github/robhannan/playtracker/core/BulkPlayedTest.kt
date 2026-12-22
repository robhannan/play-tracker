package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.igdb.BulkPlayed
import io.github.robhannan.playtracker.core.igdb.BulkPlayed.Line
import io.github.robhannan.playtracker.core.igdb.IgdbCandidate
import io.github.robhannan.playtracker.core.report.BulkPlayedView
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BulkPlayedTest {
    @Test fun parsesTitlesWithPlatformsAndYearsInEveryPastedShape() {
        val lines = BulkPlayed.parse(
            """
            Ico; PS2
            - Halo: Combat Evolved (Xbox, 2001)
            2. Pikmin - GameCube
            Metal Gear Solid 2 - Sons of Liberty
            Shenmue (US)
            Spider-Man	PS1	2000
            Pokémon Emerald | GBA
            Super Mario 64 [N64]

            ico; ps2
            Wario Ware (3DS)
            """.trimIndent(),
        )
        assertEquals(listOf(
            Line("Ico", 8),
            Line("Halo: Combat Evolved", 11, 2001),
            Line("Pikmin", 21),
            Line("Metal Gear Solid 2 - Sons of Liberty"),
            Line("Shenmue (US)"),
            Line("Spider-Man", 7, 2000),
            Line("Pokémon Emerald", 24),
            Line("Super Mario 64", 4),
            Line("Wario Ware", 37),
        ), lines)
    }

    @Test fun aDefaultPlatformFillsOnlyLinesWithoutOne() {
        assertEquals(listOf(Line("Ico", 8), Line("Halo", 11)), BulkPlayed.parse("Ico\nHalo (Xbox)", 8))
    }

    @Test fun platformAliases() {
        assertEquals(8, BulkPlayed.platform("PS 2"))
        assertEquals(24, BulkPlayed.platform("Game Boy Advance"))
        assertEquals(12, BulkPlayed.platform("360"))
        assertEquals(29, BulkPlayed.platform("Genesis"))
        assertEquals(21, BulkPlayed.platform("NGC"))
        assertNull(BulkPlayed.platform("US"))
        assertNull(BulkPlayed.platform("Steam"))   // a local id, not an IGDB platform
    }

    @Test fun tooManyLinesIsRefused() {
        val text = (1..BulkPlayed.MAX_LINES + 1).joinToString("\n") { "Game $it" }
        assertThrows(InvalidObservation::class.java) { BulkPlayed.parse(text) }
        assertEquals(BulkPlayed.MAX_LINES, BulkPlayed.parse(text.substringBeforeLast("\n")).size)
    }

    @Test fun browseQueriesOnePlatformByRatingsOrBySearch() {
        val q = BulkPlayed.browseQuery(8, 40)
        assertTrue(q.contains("where platforms = (8)"))
        assertTrue(q.contains("sort total_rating_count desc; limit 40; offset 40;"))
        assertTrue(q.contains("version_parent = null"))
        val s = BulkPlayed.browseQuery(8, 0, "Final \"Fantasy\"")
        assertTrue(s.startsWith("search \"Final \\\"Fantasy\\\"\";"))
        assertFalse(s.contains("sort"))
        assertThrows(InvalidObservation::class.java) { BulkPlayed.browseQuery(-1, 0) }
        assertThrows(InvalidObservation::class.java) { BulkPlayed.browseQuery(999, 0) }
        assertThrows(InvalidObservation::class.java) { BulkPlayed.browseQuery(8, 13) }
        assertThrows(InvalidObservation::class.java) { BulkPlayed.browseQuery(8, BulkPlayed.MAX_OFFSET + BulkPlayed.PAGE) }
    }

    @Test fun matchQueryAsksWithinThePlatformAndOpenly() {
        val q = BulkPlayed.matchQuery(listOf(Line("Ico", 8), Line("Halo")))
        assertEquals(3, Regex("query games").findAll(q).count())
        assertTrue(q.contains("query games \"p0\" { search \"Ico\";"))
        assertTrue(q.contains("& platforms = (8); limit 10; };"))
        assertTrue(q.contains("query games \"a1\" { search \"Halo\";"))
        assertFalse(q.contains("\"p1\""))
        assertThrows(InvalidObservation::class.java) { BulkPlayed.matchQuery(List(BulkPlayed.CHUNK + 1) { Line("G$it") }) }
    }

    @Test fun matchResultsAcceptOnlyAnExactOrNearMatchAndOfferTheRest() {
        val lines = listOf(Line("Spider-Man", 7), Line("Ico", 8), Line("Nothing"))
        val body = """[
            {"name":"p0","result":[{"id":10,"name":"Spider-Man","first_release_date":967766400,"platforms":[7,23],"game_type":0,"cover":{"image_id":"co10"}}]},
            {"name":"a0","result":[{"id":11,"name":"Spider-Man","first_release_date":1020211200,"platforms":[8,11],"game_type":0},
                                   {"id":10,"name":"Spider-Man","platforms":[7],"game_type":0},
                                   {"id":12,"name":"Spider-Man DLC","platforms":[7],"game_type":1}]},
            {"name":"a1","result":[{"id":20,"name":"ICO","platforms":[8],"game_type":0,"first_release_date":1000000000},
                                   {"id":21,"name":"Ico","platforms":[9],"game_type":9,"first_release_date":1300000000},
                                   {"id":22,"name":"Icon Quest","platforms":[6],"game_type":0}]},
            {"name":"a2","result":[]}]"""
        val r = BulkPlayed.matchResults(body, lines)!!
        assertEquals(10L, r[0].pick)
        assertEquals(listOf(10L, 11L), r[0].candidates.map { it.id })   // the DLC is never offered
        assertEquals(20L, r[1].pick)                                     // two exact names, narrowed by the line's platform
        assertEquals(20L, r[1].candidates.first().id)
        assertNull(r[2].pick)
        assertTrue(r[2].candidates.isEmpty())
        assertNull(BulkPlayed.matchResults("{}", lines))
    }

    @Test fun ambiguousLinesKeepCandidatesButNoPick() {
        val body = """[{"name":"a0","result":[{"id":1,"name":"Hades","platforms":[6],"game_type":0,"first_release_date":800000000},
            {"id":2,"name":"Hades","platforms":[6],"game_type":0,"first_release_date":1600000000}]}]"""
        val r = BulkPlayed.matchResults(body, listOf(Line("Hades")))!!.single()
        assertNull(r.pick)
        assertEquals(2, r.candidates.size)
    }

    @Test fun savesAreValidated() {
        val ok = BulkPlayed.saves(JSONObject("""{"save":[{"id":7,"platforms":[8]},{"id":"9","completed":true},{"id":7,"platforms":[11],"completed":false}]}"""))
        assertEquals(listOf(BulkPlayed.Save(9, emptySet(), true), BulkPlayed.Save(7, setOf(11), false)), ok)
        for (bad in listOf("""{}""", """{"save":[{"id":7,"completed":"yes"}]}""", """{"save":[]}""", """{"save":[{"id":0}]}""", """{"save":[{"id":7,"platforms":[12345]}]}""", """{"save":["x"]}""")) {
            assertThrows(bad, InvalidObservation::class.java) { BulkPlayed.saves(JSONObject(bad)) }
        }
        val many = JSONObject().put("save", org.json.JSONArray(List(BulkPlayed.MAX_SAVE + 1) { JSONObject().put("id", it + 1) }))
        assertThrows(InvalidObservation::class.java) { BulkPlayed.saves(many) }
    }

    @Test fun cardsEscapeNamesAndMarkOwnedPickedAndGroupedGames() {
        val games = listOf(
            IgdbCandidate(7, "<b>Ico</b>", 2001, setOf(8), 0, true, "co7"),
            IgdbCandidate(8, "Owned", 2002, setOf(8), 0, true, "../bad"),
        )
        val browse = BulkPlayedView.browse(games, 8, mapOf(8L to "Played"))
        assertTrue(browse.contains("&lt;b&gt;Ico&lt;/b&gt;"))
        assertFalse(browse.contains("<b>Ico</b>"))
        assertTrue(browse.contains("""data-id="7" data-name="&lt;b&gt;Ico&lt;/b&gt;" data-platforms="8"><button type="button" class="bulk-pick" aria-pressed="false">"""))
        assertTrue(browse.contains("""<button type="button" class="bulk-done" aria-pressed="false" aria-label="&lt;b&gt;Ico&lt;/b&gt;: completed">"""))
        assertTrue(browse.contains("co7.jpg"))
        assertFalse(browse.contains("../bad"))
        assertFalse(browse.contains("""data-id="8""""))
        assertTrue(browse.contains("""<i class="bulk-badge">Played</i>"""))

        val matched = BulkPlayed.LineMatch(Line("Ico", 8), games, 7)
        val owned = BulkPlayed.LineMatch(Line("Owned"), games.reversed(), 8)
        val none = BulkPlayed.LineMatch(Line("Zzz"), emptyList(), null)
        val html = BulkPlayedView.matches(listOf(matched, owned, none), 5, mapOf(8L to "Played"))
        assertTrue(html.contains("""data-group="g5"><button type="button" class="bulk-pick" aria-pressed="true">"""))
        assertTrue(html.contains("Matched"))
        assertTrue(html.contains("Already played"))
        assertTrue(html.contains("""data-group="g6"><button type="button" class="bulk-pick" aria-pressed="false">"""))
        assertTrue(html.contains("No match on IGDB"))
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            val dir = java.io.File(path).parentFile
            val grid = List(14) { IgdbCandidate(100L + it, listOf("Ico", "Shadow of the Colossus", "Okami", "Kingdom Hearts", "Jak and Daxter: The Precursor Legacy")[it % 5], 2001 + it % 6, setOf(8), 0, true, null) }
            dir.resolve("bulk-browse.json").writeText(JSONObject().put("html", BulkPlayedView.browse(grid, 8, mapOf(103L to "Played", 104L to "In library"))).put("more", true).toString())
            dir.resolve("bulk-match.json").writeText(JSONObject().put("html", html).put("total", 3).put("next", JSONObject.NULL).toString())
        }
    }

    @Test fun dialogOffersOnlyIgdbPlatformsAndStartsAtTheTop() {
        val html = BulkPlayedView.dialog()
        assertTrue(html.contains("""<option value="8">PS2</option>"""))
        assertFalse("the browser opens on the first platform in the list", html.contains(" selected>"))
        val first = html.substringAfter("""<select id="bulk-platform"""").substringAfter("<option value=\"").substringBefore('"')
        assertEquals(PlayedPlatforms.browseGroups().values.first().first().toString(), first)
        assertEquals("NES", PlayedPlatforms.name(first.toInt()))
        assertFalse(html.contains("""value="-1""""))
        assertTrue(html.contains("""<option value="">Default platform: none</option>"""))
    }
}
