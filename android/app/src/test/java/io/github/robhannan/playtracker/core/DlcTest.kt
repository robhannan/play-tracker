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
        assertEquals(listOf("Arrival"), rows.map { it.name })
        assertTrue(rows[0].finished); assertEquals("2014-03-02T20:00:00Z", rows[0].date); assertEquals("Last Stand", rows[0].evidence)
        val events = listOf(item("Beep Beep", "Complete the Unleashed Goal of an Event of the HOT WHEELS - Looney Tunes expansion", true, "2022-01-01T00:00:00Z", "1"))
        assertTrue(Dlc.resolve(events, null, emptyList()).isEmpty())
    }

    @Test fun anIgdbListingAloneNeverCounts() {
        assertTrue(Dlc.resolve(listOf(item("Kill 100", "Defeat 100 enemies", earned = true, at = "2014-01-01T00:00:00Z")), igdb, emptyList()).isEmpty())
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
        assertEquals(listOf("Arrival"), rows.map { it.name })
        assertTrue(rows[0].manual); assertEquals("2014-03-02", rows[0].date)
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
