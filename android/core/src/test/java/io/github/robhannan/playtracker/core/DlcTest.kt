package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchRef
import io.github.robhannan.playtracker.core.ach.Dlc
import io.github.robhannan.playtracker.core.ach.DlcChoice
import io.github.robhannan.playtracker.core.ach.DlcMode
import io.github.robhannan.playtracker.core.ach.DlcProgress
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.StoryBrief
import io.github.robhannan.playtracker.core.report.StoryDetail
import io.github.robhannan.playtracker.core.report.StoryView
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class DlcTest {
    private val key = KeyRef("psn", "NPWR1")
    private var n = 0
    private fun item(name: String, desc: String, earned: Boolean = false, at: String? = null, group: String? = null) =
        AchItem("psn", "NPWR1", "a${n++}", name, desc, earned, if (earned) at else null, null, false, group)
    private fun ref(i: AchItem) = AchRef(i.source, i.sourceGameId, i.achId)
    private fun decision(id: Long, name: String, mode: DlcMode, ach: AchRef? = null, also: List<AchRef> = emptyList(), all: Boolean = false, date: String? = null) =
        StoredStoryOverride(id, "2026-12-17T10:00:0${id}Z", StoryOverride(key, StoryAction.DLC, ach, date, also, all, dlc = DlcChoice(name, mode)))
    private val igdb = """{"n":"Mass Effect 2","dlc":[[1,"Mass Effect 2: Arrival"],[2,"Mass Effect 2: Lair of the Shadow Broker"]]}"""

    @Test fun detectsNamedCampaignEndingsAndUsesIgdbSpelling() {
        val arrival = item("Last Stand", "Complete the Arrival campaign", earned = true, at = "2014-03-02T20:00:00Z", group = "1")
        val lair = item("Shadow Broker", "Finish the Lair of the Shadow Broker expansion")
        val rows = Dlc.resolve(listOf(arrival, lair, item("Gunner", "Complete all missions on Insanity")), igdb, emptyList())
        assertEquals(listOf("Arrival", "Lair of the Shadow Broker"), rows.map { it.name })
        assertTrue(rows[0].finished); assertEquals("2014-03-02T20:00:00Z", rows[0].date); assertEquals("Last Stand", rows[0].evidence)
        assertFalse(rows[1].finished); assertEquals("Shadow Broker", rows[1].evidence)
        val events = listOf(item("Beep Beep", "Complete the Unleashed Goal of an Event of the HOT WHEELS - Looney Tunes expansion", true, "2022-01-01T00:00:00Z", "1"))
        assertTrue(Dlc.resolve(events, null, emptyList()).isEmpty())
    }

    @Test fun detectsEpisodeEndingsOnlyInDlcGroups() {
        // IGDB lists The Lake House first; the dates put Night Springs (June 2024) before it (October 2024)
        val aw2 = """{"n":"Alan Wake 2","dlc":[[2,"Alan Wake 2: The Lake House",1729555200],[1,"Alan Wake 2: Night Springs",1717804800]]}"""
        val items = listOf(
            item("Love Always Wins!", "Complete Episode 1: Number One Fan", true, "2024-06-10T20:00:00Z", group = "001"),
            item("You Are Coffee", "Complete Episode 2: North Star", true, "2024-06-11T20:00:00Z", group = "001"),
            item("Multiversal Agent", "Complete Episode 3: Time Breaker", true, "2024-06-12T20:00:00Z", group = "001"),
            item("Lake House", "Complete The Lake House", true, "2024-11-01T20:00:00Z", group = "002"),
        )
        val rows = Dlc.resolve(items, aw2, emptyList())
        assertEquals(listOf("Night Springs", "The Lake House"), rows.map { it.name })
        assertTrue(rows[0].finished); assertEquals("2024-06-12T20:00:00Z", rows[0].date); assertEquals("3/3 episodes", rows[0].evidence)
        assertEquals(listOf("Love Always Wins!", "You Are Coffee", "Multiversal Agent"), rows[0].endings); assertEquals(listOf("Lake House"), rows[1].endings)
        assertEquals(rows, Dlc.decode(JSONObject().put("dlc", Dlc.encode(rows)).toString()))
        val partly = Dlc.resolve(items.mapIndexed { n, i -> if (n == 2) i.copy(earned = false, earnedAt = null) else i }, aw2, emptyList())
        assertEquals("release order, finished or not", listOf("Night Springs", "The Lake House"), partly.map { it.name }); assertFalse(partly[0].finished); assertEquals("2/3 episodes", partly[0].evidence)
        // Without IGDB, or with two unnamed add-ons left, the episodes cannot be placed: each earned one is its own row.
        val two = """{"n":"Alan Wake 2","dlc":[[1,"Alan Wake 2: Night Springs"],[3,"Alan Wake 2: Something Else"]]}"""
        assertEquals(listOf("Night Springs", "Something Else", "Episode 1: Number One Fan", "Episode 2: North Star", "Episode 3: Time Breaker"),
            Dlc.resolve(items.take(3), two, emptyList()).map { it.name })
        assertEquals(3, Dlc.resolve(items.take(3), null, emptyList()).size)
        // A base-game episode (no trophy group) is the story, not DLC.
        assertTrue(Dlc.resolve(listOf(item("Chrysalis", "Complete Episode 1: Chrysalis", true, "2015-01-30T00:00:00Z")), null, emptyList()).isEmpty())
    }

    @Test fun igdbListsEveryAddOnButNeverFinishesOne() {
        val rows = Dlc.resolve(listOf(item("Kill 100", "Defeat 100 enemies", earned = true, at = "2014-01-01T00:00:00Z")), igdb, emptyList())
        assertEquals(listOf("Arrival", "Lair of the Shadow Broker"), rows.map { it.name }); assertTrue(rows.none { it.finished })
    }

    @Test fun dropsTheGamesNameFromAddOnNamesAndMatchesEndingsThatRepeatIt() {
        val nv = """{"n":"Fallout: New Vegas","dlc":[[1,"Fallout: New Vegas - Honest Hearts"],[2,"Fallout: New Vegas - Old World Blues"],[3,"Fallout: New Vegas – Dead Money"]]}"""
        assertEquals(listOf("Honest Hearts", "Old World Blues", "Dead Money"), Dlc.canon(nv))
        val owb = item("Outsmarted", "Completed Old World Blues.", true, "2012-04-23T00:00:00Z")
        assertEquals(listOf("Old World Blues"), Dlc.resolve(listOf(owb), nv, emptyList()).filter { it.finished }.map { it.name })
        val kh = """{"n":"Kingdom Hearts III","dlc":[[1,"Kingdom Hearts III Re Mind"]]}"""
        assertEquals(listOf("Kingdom Hearts III Re Mind"), Dlc.canon(kh))
        val kh2 = """{"n":"Kingdom Hearts III","dlc":[[1,"Kingdom Hearts III: Re Mind"]]}"""
        val clear = item("Behind the Curtain", "Clear KINGDOM HEARTS Ⅲ Re Mind.", true, "2020-02-01T00:00:00Z", group = "001")
        assertTrue(Dlc.resolve(listOf(clear), kh2, emptyList()).single().finished)
        val me3 = """{"n":"Mass Effect 3","dlc":[[1,"Mass Effect 3: Earth"]]}"""
        assertFalse(Dlc.resolve(listOf(item("x", "Complete Middle Earth", true, "2012-01-01T00:00:00Z", group = "1")), me3, emptyList()).single().finished)
    }

    @Test fun aGameWithoutAStoryListsOnlyItsEndingsAndDecisions() {
        val arrival = item("Last Stand", "Complete the Arrival campaign", true, "2014-03-02T20:00:00Z", group = "1")
        assertEquals(listOf("Arrival"), Dlc.resolve(listOf(arrival), igdb, emptyList(), listAll = false).map { it.name })
        assertTrue(Dlc.resolve(emptyList(), igdb, emptyList(), listAll = false).isEmpty())
        assertEquals(listOf("Lair of the Shadow Broker"), Dlc.resolve(emptyList(), igdb, listOf(decision(1, "Lair of the Shadow Broker", DlcMode.OPEN)), listAll = false).map { it.name })
    }

    @Test fun undatedAddOnsFollowTheDatedOnesAndHandAddedCampaignsComeLast() {
        val j = """{"n":"G","dlc":[[1,"G: Undated A"],[2,"G: Newer",1700000000],[3,"G: Undated B"],[4,"G: Older",1600000000]]}"""
        assertEquals(listOf("Older", "Newer", "Undated A", "Undated B"), Dlc.canon(j))
        val rows = Dlc.resolve(emptyList(), j, listOf(decision(1, "Something Else", DlcMode.FINISHED), decision(2, "Newer", DlcMode.FINISHED)))
        assertEquals(listOf("Older", "Newer", "Undated A", "Undated B", "Something Else"), rows.map { it.name })
    }

    @Test fun coversAreKeyedByTheRowName() {
        val j = """{"n":"Destiny 2","dlc":[[1,"Destiny 2: Forsaken",1536019200,"co1z9s"],[2,"Destiny 2: Warmind",1525737600],[3,"Destiny 2: Shadowkeep",0,"co1p7h"]]}"""
        assertEquals(mapOf("Forsaken" to "co1z9s", "Shadowkeep" to "co1p7h"), Dlc.covers(IgdbMeta.parse(j)))
        assertEquals("a cover with no date sorts as undated", listOf("Warmind", "Forsaken", "Shadowkeep"), Dlc.canon(j))
        assertTrue(Dlc.covers(null).isEmpty())
    }

    @Test fun storeItemsInIgdbAreNotCampaigns() {
        val me2 = """{"n":"Mass Effect 2","dlc":[[1,"Mass Effect 2: Firepower Pack"],[2,"Mass Effect 2: Kasumi - Stolen Memory"],[3,"Mass Effect 2: Alternate Appearance Pack 1"],[4,"Mass Effect 2 Original Soundtrack"],[5,"Mass Effect 2: Digital Deluxe Edition"],[6,"Season Pass"]]}"""
        assertEquals(listOf("Kasumi - Stolen Memory"), Dlc.canon(me2))
    }

    @Test fun ignoresChallengeAndModeStatements() {
        val items = listOf(item("a", "Complete the main campaign", true, "2014-01-01T00:00:00Z"), item("b", "Complete the campaign on Veteran difficulty"), item("c", "Finish every challenge"))
        assertTrue(Dlc.resolve(items, null, emptyList()).isEmpty())
    }

    @Test fun manualDecisionsOverrideDetectionAndTheLatestWins() {
        val arrival = item("Last Stand", "Complete the Arrival campaign", true, "2014-03-01T00:00:00Z", group = "1")
        val rows = Dlc.resolve(listOf(arrival), igdb, listOf(
            decision(1, "Arrival", DlcMode.FINISHED, date = "2014-03-02"),
            decision(2, "The Taken King", DlcMode.FINISHED),
            decision(3, "Taken King", DlcMode.REMOVE),
        ))
        assertEquals(listOf("Arrival", "Lair of the Shadow Broker"), rows.map { it.name })
        assertTrue(rows[0].manual); assertEquals("2014-03-02", rows[0].date)
        assertEquals(listOf("Arrival"), Dlc.resolve(listOf(arrival), igdb, listOf(decision(1, "Lair of the Shadow Broker", DlcMode.REMOVE))).map { it.name })
        assertEquals(1, Dlc.resolve(listOf(arrival), igdb, listOf(decision(1, "Arrival", DlcMode.FINISHED), decision(2, "arrival", DlcMode.RESET))).count { !it.manual && it.finished })
    }

    @Test fun trackedEndingsNeedAllWhenAsked() {
        val a = item("Ending A", "Beat A", true, "2015-09-20T10:00:00Z"); val b = item("Ending B", "Beat B", true, "2015-09-15T10:00:00Z"); val c = item("Ending C", "Beat C")
        val any = Dlc.resolve(listOf(a, b, c), null, listOf(decision(1, "Rise of Iron", DlcMode.TRACK, ref(a), listOf(ref(c)))))
        assertTrue(any.single().finished); assertEquals("2015-09-20T10:00:00Z", any.single().date)
        val all = Dlc.resolve(listOf(a, b, c), null, listOf(decision(1, "Rise of Iron", DlcMode.TRACK, ref(a), listOf(ref(c)), all = true)))
        assertFalse(all.single().finished); assertEquals("1/2 endings", all.single().evidence)
        val both = Dlc.resolve(listOf(a, b, c), null, listOf(decision(1, "Rise of Iron", DlcMode.TRACK, ref(a), listOf(ref(b)), all = true)))
        assertTrue(both.single().finished); assertEquals("2015-09-20T10:00:00Z", both.single().date)
    }

    @Test fun parsesDlcDecisionsAndKeepsThemOutOfTheStoryDecision() {
        fun p(s: String) = StoryOverrides.parse(JSONObject("""{"game":{"source":"psn","source_game_id":"NPWR1"},"action":"dlc",$s}"""))
        assertNotNull(p(""""dlc":"Arrival","mode":"finished","date":"2014-03-02""""))
        assertNull(p(""""dlc":"Arrival","mode":"not_finished","date":"2014-03-02""""))
        assertNull(p(""""dlc":"Arrival","mode":"track""""))
        assertNull(p(""""dlc":"  ","mode":"finished""""))
        assertNull(p(""""dlc":"Arrival","mode":"bogus""""))
        val t = p(""""dlc":"Arrival","mode":"track","ach":{"source":"psn","source_game_id":"NPWR1","ach_id":"7"}""")!!
        assertEquals(t, StoryOverrides.parse(t.payload()))
        val stored = listOf(StoredStoryOverride(1, "2026-12-17T10:00:00Z", t))
        assertNull(StoryOverrides.latestFor(stored, setOf(key)))
        assertFalse(StoryOverrides.manualPerfect(stored, setOf(key)))
    }

    @Test fun storedRowsRoundTrip() {
        val rows = listOf(DlcProgress("Arrival", true, "2014-03-02", "Last Stand", false), DlcProgress("Lair", false, null, null, true, missing = true))
        val r = StoryResult(StoryState.FINISHED, "high", false, "x", null, emptyList(), false, "", rows)
        assertEquals(rows, Dlc.decode(r.membersJson()))
        assertTrue(Dlc.decode(null).isEmpty())
    }

    @Test fun rendersTheChipSectionAndEditor() {
        val zone = ZoneId.of("UTC")
        val rows = listOf(DlcProgress("Arrival", true, "2014-03-02T20:00:00Z", "Last <Stand>", false), DlcProgress("Lair", false, null, null, false))
        val chip = StringBuilder().also { StoryView.chip(it, StoryBrief(StoryState.FINISHED, "2014-01-01", dlc = rows), zone) }.toString()
        assertTrue(chip.contains("Completed")); assertTrue(chip.contains("1/2 DLC")); assertTrue(chip.contains("pending"))
        val unfinishedStory = StringBuilder().also { StoryView.chip(it, StoryBrief(StoryState.NOT_FINISHED, null, dlc = rows.take(1)), zone) }.toString()
        assertTrue(unfinishedStory.contains("1/1 DLC")); assertTrue(unfinishedStory.contains("#dlc-mark")); assertFalse(unfinishedStory.contains("Completed"))
        val detail = StoryDetail(StoryResult(StoryState.FINISHED, "high", false, "x", null, emptyList(), false, "", rows), emptyList())
        val page = StringBuilder().also { StoryView.dlcSection(it, detail, zone) }.toString()
        assertTrue(page.contains("1 of 2 finished")); assertTrue(page.contains("Last &lt;Stand&gt;")); assertTrue(page.contains("Not finished"))
        assertTrue(StringBuilder().also { StoryView.dlcSection(it, StoryDetail(detail.result.copy(dlc = emptyList()), emptyList()), zone) }.isEmpty())
    }
}
