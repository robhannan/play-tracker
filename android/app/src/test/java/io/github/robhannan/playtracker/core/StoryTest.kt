package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchRef
import io.github.robhannan.playtracker.core.ach.Confidence
import io.github.robhannan.playtracker.core.ach.Story
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryCoverage
import io.github.robhannan.playtracker.core.ach.StoryGame
import io.github.robhannan.playtracker.core.ach.StoryIgdb
import io.github.robhannan.playtracker.core.ach.StoryOutcome
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The story classifier, overrides and the coverage report. Every achievement set is made up (names are generic; unlock states and times are invented). */
class StoryTest {
    private var n = 0
    private fun a(name: String, desc: String, earned: Boolean = false, at: String? = null, rarity: Double? = null, src: String = "steam", game: String = "1", grp: String? = null) =
        AchItem(src, game, "a${n++}", name, desc, earned, if (earned) at else null, rarity, false, grp)
    private fun game(vararg items: AchItem, igdb: StoryIgdb? = null, ov: StoryOverride? = null) = StoryGame("G", items.toList(), igdb, ov)
    private fun story(o: StoryOutcome) = o as StoryOutcome.Story

    @Test fun campaignGame() {
        val o = story(Story.classify(game(
            a("First Steps", "Complete the tutorial.", true, "2024-01-01T10:00:00Z", 90.0),
            a("The End", "Complete the campaign.", true, "2024-02-10T20:00:00Z", 40.0),
            a("Hard Hero", "Finish the campaign on Hard.", false, null, 3.0),
            a("Coins", "Collect 100 coins.", true, "2024-01-05T10:00:00Z", 60.0),
        )))
        assertEquals("The End", o.ref!!.name); assertTrue(o.earned); assertEquals("2024-02-10T20:00:00Z", o.earnedAt); assertEquals(Confidence.HIGH, o.confidence)
    }

    @Test fun unearnedStoryIsStillStory() {
        val o = story(Story.classify(game(a("Fin", "Complete the main story."), a("Other", "Jump."))))
        assertFalse(o.earned); assertNull(o.earnedAt); assertEquals(Confidence.HIGH, o.confidence)
    }

    @Test fun chapterNumberedGame() {
        val items = (1..9).map { a("Chapter $it", "Complete Chapter $it.", it <= 9, "2024-03-0${it}T10:00:00Z", 95.0 - it * 8) } + a("Collector", "Find all hats.")
        val o = story(Story.classify(game(*items.toTypedArray())))
        assertEquals("Chapter 9", o.ref!!.name); assertEquals(Confidence.MEDIUM, o.confidence)
        // fewer than three numbered items are not a chapter sequence
        val two = Story.classify(game(a("Chapter 1", "Complete Chapter 1."), a("Chapter 2", "Complete Chapter 2."), a("Coins", "Collect.")))
        assertTrue(two is StoryOutcome.Unknown)
        // roman numerals and words
        val roman = Story.classify(game(a("Act I", "Finish Act I."), a("Act II", "Finish Act II."), a("Act III", "Finish Act III."), a("Act IV", "Finish Act IV.")))
        assertEquals("Act IV", story(roman).ref!!.name)
    }

    @Test fun chapterRarityLowersConfidence() {
        // the last chapter is commoner than the first one: something is off
        val items = listOf(a("Chapter 1", "Complete Chapter 1.", rarity = 40.0), a("Chapter 2", "Complete Chapter 2.", rarity = 50.0), a("Chapter 3", "Complete Chapter 3.", rarity = 70.0))
        assertEquals(Confidence.LOW, story(Story.classify(game(*items.toTypedArray()))).confidence)
    }

    @Test fun difficultyTrap() {
        val o = story(Story.classify(game(
            a("Legend", "Finish the game on Legendary.", rarity = 1.0),
            a("Nightmare Done", "Complete the campaign on Nightmare difficulty.", rarity = 0.8),
            a("The End", "Finish the game on any difficulty.", true, "2024-05-01T10:00:00Z", 35.0),
            a("No Hit", "Complete the game without taking damage."),
        )))
        assertEquals("The End", o.ref!!.name); assertEquals(Confidence.MEDIUM, o.confidence)
        // only difficulty-specific ones exist: low confidence, an unearned one proves nothing
        val low = story(Story.classify(game(a("Hard End", "Finish the campaign on Hard."), a("Coins", "Collect."))))
        assertEquals(Confidence.LOW, low.confidence)
        // rarity: story rarer than the hardest-difficulty achievement lowers confidence
        val odd = story(Story.classify(game(a("Story", "Complete the campaign.", rarity = 0.5), a("Hardest", "Complete the game on Insane.", rarity = 2.0))))
        assertEquals(Confidence.MEDIUM, odd.confidence)
    }

    @Test fun tutorialTrap() {
        val o = story(Story.classify(game(a("Training Day", "Complete the tutorial campaign."), a("Prologue", "Finish the prologue story chapter."), a("Real End", "Finish the story."))))
        assertEquals("Real End", o.ref!!.name)
        val none = Story.classify(game(a("Training Day", "Complete the tutorial campaign."), a("Prologue", "Finish the prologue."), a("Chapter 1", "Complete chapter 1."), a("Coins", "Collect.")))
        assertTrue(none is StoryOutcome.Unknown)
    }

    @Test fun dlcTrap() {
        val o = story(Story.classify(game(
            a("Frozen Finale", "Finish the DLC story.", true, "2024-06-01T10:00:00Z"),
            a("Peak Story", "Complete the story of the Frozen Peaks expansion."),
            a("Main End", "Complete the story."),
        )))
        assertEquals("Main End", o.ref!!.name)
        // a PSN trophy group other than the base game is DLC whatever it says
        val psn = story(Story.classify(game(a("Epilogue End", "Finish the story.", src = "psn", grp = "001"), a("End", "Finish the story.", src = "psn"))))
        assertEquals("End", psn.ref!!.name)
    }

    @Test fun multiplayerOnly() {
        val mp = StoryIgdb(listOf("Multiplayer"), listOf("Shooter"), null, true)
        assertTrue(Story.classify(game(a("Win 10", "Win 10 matches."), igdb = mp)) is StoryOutcome.NoStory)
        assertTrue(Story.classify(game(a("Win 10", "Win 10 matches."), igdb = StoryIgdb(listOf("Massively Multiplayer Online (MMO)"), emptyList(), null, true))) is StoryOutcome.NoStory)
        // an achievement that reads as the story's end contradicts the modes: unknown, not a guess
        assertTrue(Story.classify(game(a("End", "Complete the campaign."), igdb = mp)) is StoryOutcome.Unknown)
        // single player listed: the rules decide
        assertTrue(Story.classify(game(a("End", "Complete the campaign."), igdb = StoryIgdb(listOf("Single player", "Multiplayer"), emptyList(), null, true))) is StoryOutcome.Story)
        // co-operative is not multiplayer-only
        assertTrue(Story.classify(game(a("Win", "Win."), igdb = StoryIgdb(listOf("Multiplayer", "Co-operative"), emptyList(), 600, true))) is StoryOutcome.Unknown)
    }

    @Test fun noStoryFromGenresAndTimeToBeat() {
        assertTrue(Story.classify(game(a("Goal", "Score a goal."), igdb = StoryIgdb(listOf("Single player"), listOf("Sport"), null, true))) is StoryOutcome.NoStory)
        // no time to beat and no single player mode: no story
        assertTrue(Story.classify(game(a("Goal", "Do a thing."), igdb = StoryIgdb(listOf("Multiplayer", "Co-operative"), listOf("Puzzle"), null, true))) is StoryOutcome.NoStory)
        // single player with no time to beat: unknown, not no-story
        assertTrue(Story.classify(game(a("Goal", "Do a thing."), igdb = StoryIgdb(listOf("Single player"), listOf("Puzzle"), null, true))) is StoryOutcome.Unknown)
        // a time to beat exists
        assertTrue(Story.classify(game(a("Goal", "Do a thing."), igdb = StoryIgdb(listOf("Single player"), listOf("Adventure"), 36000, true))) is StoryOutcome.Unknown)
    }

    @Test fun roguelikeFinalBossCountsOnce() {
        val plain = story(Story.classify(game(
            a("Victory", "Defeat the final boss.", true, "2024-07-02T10:00:00Z"),
            a("Knight Wins", "Defeat the final boss as the Knight.", true, "2024-07-01T10:00:00Z"),
            a("Mage Wins", "Defeat the final boss as the Mage.", false),
        )))
        assertEquals("Victory", plain.ref!!.name); assertEquals(Confidence.MEDIUM, plain.confidence)
        val variants = story(Story.classify(game(
            a("Knight Wins", "Defeat the final boss as the Knight.", true, "2024-07-09T10:00:00Z"),
            a("Mage Wins", "Defeat the final boss as the Mage.", true, "2024-07-03T10:00:00Z"),
            a("Rogue Wins", "Defeat the final boss as the Rogue."),
        )))
        assertTrue(variants.earned); assertEquals("2024-07-03T10:00:00Z", variants.earnedAt); assertEquals(Confidence.MEDIUM, variants.confidence)
    }

    @Test fun tiesAreUnknownUnlessRarityBreaksThem() {
        val tie = Story.classify(game(a("Solo Run", "Complete the campaign."), a("Story Done", "Finish the story.")))
        assertTrue(tie is StoryOutcome.Unknown)
        assertEquals(2, (tie as StoryOutcome.Unknown).candidates.size)
        // with rarity: the second is commoner than the first chapter, the first fits
        val items = arrayOf(a("Chapter 1", "Complete the first chapter.", rarity = 80.0), a("A", "Complete the campaign.", rarity = 30.0), a("B", "Finish the story.", rarity = 95.0))
        val broken = story(Story.classify(game(*items)))
        assertEquals("A", broken.ref!!.name); assertEquals(Confidence.MEDIUM, broken.confidence)
        // a mix of tiers: the explicit story wins over "finish the game"
        assertEquals("S", story(Story.classify(game(a("S", "Finish the story."), a("G", "Finish the game.")))).ref!!.name)
    }

    @Test fun severalPlatformsEarliestEarnedCounts() {
        val o = story(Story.classify(game(
            a("The End", "Complete the story.", true, "2024-09-10T10:00:00Z", src = "steam", game = "10"),
            a("Roll Credits", "Finish the story.", true, "2024-08-01T10:00:00Z", src = "psn", game = "PPSA1"),
            a("Credits", "Watch the credits roll.", false, src = "xbox", game = "55"),
        )))
        assertEquals("psn", o.ref!!.source); assertEquals("2024-08-01T10:00:00Z", o.earnedAt)
        // earned on one platform only still counts
        val one = story(Story.classify(game(a("End", "Finish the story.", false, src = "steam", game = "10"), a("End", "Finish the story.", true, "2024-01-01T00:00:00Z", src = "xbox", game = "55"))))
        assertTrue(one.earned); assertEquals("xbox", one.ref!!.source)
    }

    @Test fun earnedWithUnknownTime() {
        val o = story(Story.classify(game(a("Credits", "Watch the credits roll.", true, null))))
        assertTrue(o.earned); assertNull(o.earnedAt)
    }

    @Test fun nothingFetchedIsUnknown() {
        assertTrue(Story.classify(game()) is StoryOutcome.Unknown)
        assertTrue(Story.hasCandidate(listOf(a("End", "Finish the story."))))
        assertFalse(Story.hasCandidate(listOf(a("Coins", "Collect."))))
    }

    // ---- overrides ----

    private val key = KeyRef("steam", "1")
    private fun stored(id: Long, at: String, o: StoryOverride) = StoredStoryOverride(id, at, o)

    @Test fun overridesApplyOverTheRules() {
        val items = arrayOf(a("The End", "Complete the campaign.", true, "2024-02-10T20:00:00Z"), a("Odd One", "Do something odd.", true, "2024-03-01T10:00:00Z"))
        val odd = items[1]
        val pin = story(Story.classify(game(*items, ov = StoryOverride(key, StoryAction.STORY_ACH, AchRef(odd.source, odd.sourceGameId, odd.achId)))))
        assertEquals("Odd One", pin.ref!!.name); assertTrue(pin.manual); assertEquals("2024-03-01T10:00:00Z", pin.earnedAt)
        assertTrue(Story.classify(game(*items, ov = StoryOverride(key, StoryAction.NO_STORY))) is StoryOutcome.NoStory)
        val by = story(Story.classify(game(a("Fin", "Complete the campaign."), ov = StoryOverride(key, StoryAction.FINISHED, null, "2023-12-24"))))
        assertTrue(by.earned); assertEquals("2023-12-24", by.earnedAt); assertEquals("Fin", by.ref!!.name)
        val not = story(Story.classify(game(*items, ov = StoryOverride(key, StoryAction.NOT_FINISHED))))
        assertFalse(not.earned); assertNull(not.earnedAt)
        // finished by hand with no known story achievement
        val bare = story(Story.classify(game(a("Coins", "Collect."), ov = StoryOverride(key, StoryAction.FINISHED, null, null))))
        assertNull(bare.ref); assertTrue(bare.earned)
        // a pin to an achievement not fetched yet
        assertTrue(Story.classify(game(*items, ov = StoryOverride(key, StoryAction.STORY_ACH, AchRef("steam", "1", "missing")))) is StoryOutcome.Unknown)
        // reset: the rules again
        assertEquals("The End", story(Story.classify(game(*items, ov = StoryOverride(key, StoryAction.RESET)))).ref!!.name)
    }

    @Test fun overrideReplayLatestWinsPerGame() {
        val other = KeyRef("psn", "PPSA9")
        val keys = setOf(key, KeyRef("psn", "PPSA1"))
        val all = listOf(
            stored(1, "2026-12-16T10:00:00Z", StoryOverride(key, StoryAction.NO_STORY)),
            stored(2, "2026-12-16T11:00:00Z", StoryOverride(KeyRef("psn", "PPSA1"), StoryAction.FINISHED, null, "2024-01-02")),   // another key of the same game, later
            stored(3, "2026-12-16T12:00:00Z", StoryOverride(other, StoryAction.NOT_FINISHED)),                                    // another game
        )
        assertEquals(StoryAction.FINISHED, StoryOverrides.latestFor(all, keys)!!.action)
        assertEquals(StoryAction.NOT_FINISHED, StoryOverrides.latestFor(all, setOf(other))!!.action)
        // a reset is the undo: nothing applies
        assertNull(StoryOverrides.latestFor(all + stored(4, "2026-12-16T13:00:00Z", StoryOverride(key, StoryAction.RESET)), keys))
        // same time: the higher id wins
        assertEquals(StoryAction.NO_STORY, StoryOverrides.latestFor(listOf(stored(5, "t", StoryOverride(key, StoryAction.FINISHED)), stored(6, "t", StoryOverride(key, StoryAction.NO_STORY))), keys)!!.action)
        assertNull(StoryOverrides.latestFor(all, setOf(KeyRef("xbox", "1"))))
    }

    @Test fun overridesSurviveExportAndRestore() {
        val o = StoryOverride(key, StoryAction.STORY_ACH, AchRef("steam", "1", "ACH_X"))
        val obs = StoryOverrides.toObservation(o, Instant.parse("2026-12-16T10:00:00Z")) { "uuid-1" }
        assertEquals(Kind.STORY, obs.kind); assertEquals("story:uuid-1", obs.dedupeKey); assertEquals("manual", obs.source)
        val restored = Observation.parseRestore(Observation.toJsonArray(listOf(obs)).toString()).single()
        assertEquals(Kind.STORY, restored.kind)
        assertEquals(o, StoryOverrides.parse(restored.payload))
        // not a derive input: the signature and the games never see it
        assertFalse(io.github.robhannan.playtracker.core.derive.Derive.KINDS.contains(Kind.STORY))
        // bad payloads are ignored
        assertNull(StoryOverrides.parse(JSONObject().put("action", "story_ach").put("game", key.toJson())))
        assertNull(StoryOverrides.parse(JSONObject().put("action", "finished").put("game", key.toJson()).put("date", "yesterday")))
        assertNull(StoryOverrides.parse(JSONObject().put("action", "nope").put("game", key.toJson())))
    }

    // ---- the measurement report ----

    @Test fun coverageReport() {
        fun item(src: String, gid: String, id: String, name: String, desc: String, earned: Int, at: String?) =
            JSONObject().put("source", src).put("source_game_id", gid).put("ach_id", id).put("name", name).put("description", desc).put("earned", earned).put("earned_at", at ?: JSONObject.NULL).put("rarity", JSONObject.NULL).put("hidden", 0).put("grp", JSONObject.NULL)
        val input = JSONObject()
            .put("games", JSONArray()
                .put(JSONObject().put("id", 1).put("name", "Story Game").put("keys", JSONArray().put(JSONArray().put("steam").put("1"))))
                .put(JSONObject().put("id", 2).put("name", "Tie Game").put("keys", JSONArray().put(JSONArray().put("psn").put("P2"))))
                .put(JSONObject().put("id", 3).put("name", "Empty Game").put("keys", JSONArray().put(JSONArray().put("xbox").put("3")))))
            .put("items", JSONArray()
                .put(item("steam", "1", "A", "The End", "Complete the campaign.", 1, "2024-02-10T20:00:00Z"))
                .put(item("psn", "P2", "1", "Solo", "Complete the campaign.", 0, null))
                .put(item("psn", "P2", "2", "Duo", "Finish the story.", 0, null)))
            .put("overrides", JSONArray())
        val text = StoryCoverage.report(input)
        assertTrue(text, text.contains("Overall: story-high 1, unknown 1, unknown (no data) 1"))
        assertTrue(text, text.contains("steam: story-high 1")); assertTrue(text.contains("psn: unknown 1"))
        assertTrue(text, text.contains("Story Game | story-high | The End | earned | 2024-02-10T20:00:00Z"))
        assertTrue(text, text.contains("\"Solo\"") && text.contains("\"Duo\""))
    }
}
