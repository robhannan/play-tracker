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
        // v2: equally strong candidates are several endings, a group where any one finishes the game
        val tie = story(Story.classify(game(a("Solo Run", "Complete the campaign."), a("Story Done", "Finish the story.", true, "2024-04-01T00:00:00Z"))))
        assertEquals(2, tie.members.size); assertTrue(tie.earned); assertEquals("2024-04-01T00:00:00Z", tie.earnedAt); assertEquals(Confidence.MEDIUM, tie.confidence)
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

    @Test fun anyOfPin() {
        val items = arrayOf(a("House", "Complete All or Nothing."), a("Legion", "Complete Veni.", true, "2024-04-02T10:00:00Z"), a("Republic", "Complete Eureka.", true, "2024-03-01T10:00:00Z"), a("Coins", "Collect."))
        fun r(i: AchItem) = AchRef(i.source, i.sourceGameId, i.achId)
        val ov = StoryOverride(key, StoryAction.STORY_ACH, r(items[0]), also = listOf(r(items[1]), r(items[2]), AchRef("steam", "1", "missing")))
        val o = story(Story.classify(game(*items, ov = ov)))
        assertTrue(o.manual); assertTrue(o.earned); assertEquals("Republic", o.ref!!.name); assertEquals("2024-03-01T10:00:00Z", o.earnedAt)
        assertEquals(listOf("House", "Legion", "Republic"), o.members.map { it.ref.name })
        // round trip through the stored payload; "also" is dropped on any other action and never repeats the main pick
        assertEquals(ov, StoryOverrides.parse(ov.payload()))
        val noStory = JSONObject(ov.payload().toString()).put("action", "no_story")
        assertTrue(StoryOverrides.parse(noStory)!!.also.isEmpty())
        val dup = JSONObject(ov.payload().toString()).put("also", JSONArray().put(ov.payload().getJSONObject("ach")))
        assertTrue(StoryOverrides.parse(dup)!!.also.isEmpty())
    }

    @Test fun allOfPin() {
        val items = arrayOf(a("One", "Complete one.", true, "2024-01-01T00:00:00Z"), a("Two", "Complete two.", true, "2024-05-01T00:00:00Z"), a("Three", "Complete three."))
        fun r(i: AchItem) = AchRef(i.source, i.sourceGameId, i.achId)
        val ov = StoryOverride(key, StoryAction.STORY_ACH, r(items[0]), also = listOf(r(items[1]), r(items[2])), needAll = true)
        assertEquals(ov, StoryOverrides.parse(ov.payload()))
        val open = story(Story.classify(game(*items, ov = ov)))
        assertFalse(open.earned); assertNull(open.earnedAt); assertEquals("Three", open.ref!!.name); assertEquals(3, open.members.size)
        val done = story(Story.classify(game(items[0], items[1], a("Three", "Complete three.", true, "2024-03-01T00:00:00Z").let { it.copy(achId = items[2].achId) }, ov = ov)))
        assertTrue(done.earned); assertEquals("2024-05-01T00:00:00Z", done.earnedAt); assertEquals("Two", done.ref!!.name)
        // one not fetched yet: not finished
        assertFalse(story(Story.classify(game(items[0], items[1], ov = ov))).earned)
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
        assertTrue(text, text.contains("Overall: story-high 1, story-medium 1, unknown (no data) 1"))
        assertTrue(text, text.contains("steam: story-high 1")); assertTrue(text.contains("psn: story-medium 1"))
        assertTrue(text, text.contains("Story Game | story-high | The End | earned | 2024-02-10T20:00:00Z"))
        assertTrue(text, text.contains("Tie Game | story-medium | any of: Solo, Duo"))
        assertTrue(text, text.contains("1 are ending groups"))
    }

    // ---- v2: patterns from the first coverage run (public achievement texts; earned flags and dates invented) ----

    private fun unknownOrNot(o: StoryOutcome) = o !is StoryOutcome.Story
    private fun names(o: StoryOutcome.Story) = o.members.map { it.ref.name }.toSet()

    @Test fun challengeVariantsAreNeverTheStoryEndAlone() {
        val cases = listOf(
            "Scavenger hunt" to "Completed the Main Campaign in 1999 Mode without purchasing anything from a Dollar Bill machine.",
            "The One Free Bullet" to "Finish the game firing exactly one bullet. Grenade, crowbar, rocket, and Gravity Gun kills are okay!",
            "No Point in Dying" to "Complete the game in one sitting with five or less deaths",
            "Battle Royale" to "While using the Mantis Cruiser, kill the last enemy with your last crewmember on their ship.",
            "Dark Horse" to "Win the game while in a Dark Age",
            "Less than 100 deaths" to "Complete the game with less than 100 deaths",
        )
        for ((n, d) in cases) assertTrue(n, unknownOrNot(Story.classify(game(a(n, d, true, "2024-01-01T00:00:00Z"), a("Coins", "Collect.")))))
        // next to a plain completion they join the group as implied completions, never the basis
        val o = story(Story.classify(game(
            a("The End", "Complete the game."),
            a("The One Free Bullet", "Finish the game firing exactly one bullet.", true, "2024-02-02T00:00:00Z"),
            a("Scavenger hunt", "Completed the Main Campaign in 1999 Mode without purchasing anything from a Dollar Bill machine."),
        )))
        assertEquals("The One Free Bullet", o.ref!!.name); assertEquals(setOf("The End", "The One Free Bullet", "Scavenger hunt"), names(o)); assertTrue(o.earned); assertEquals("2024-02-02T00:00:00Z", o.earnedAt)
    }

    @Test fun shipVariantAloneIsNotTheEndButAGroupIs() {
        assertTrue(Story.classify(game(a("Pilot of Ferox", "Complete the game with Ferox"), a("Coins", "Collect."))) is StoryOutcome.Unknown)
        val o = story(Story.classify(game(
            a("Pilot of Ferox", "Complete the game with Ferox", true, "2024-03-03T00:00:00Z"), a("Pilot of Velocity", "Complete the game with Velocity"), a("Pilot of Phoenix", "Complete the game with Phoenix"),
        )))
        assertEquals(3, o.members.size); assertTrue(o.earned); assertEquals(Confidence.MEDIUM, o.confidence)
    }

    @Test fun anyLevelAndCoopAreNeverTheEnd() {
        val cases = listOf(
            "Demon" to "Complete any campaign level without dying once on Normal, Heroic, or Legendary",
            "Backscratcher" to "Completed any Campaign Mission in Co-op Mode",
            "Whatever" to "Finish any chapter of the story",
        )
        for ((n, d) in cases) assertTrue(n, unknownOrNot(Story.classify(game(a(n, d), a("Coins", "Collect.")))))
        // "any difficulty" is not "any level"
        val mw = story(Story.classify(game(a("For the Record", "Complete the Single Player campaign on any difficulty."))))
        assertEquals("For the Record", mw.ref!!.name); assertEquals(Confidence.HIGH, mw.confidence)
    }

    @Test fun difficultyNamesAreRecognised() {
        val cases = listOf(
            "Insanity" to "Complete the game on the \"Insanity\" difficulty level without changing the setting",
            "Insanity" to "Finish the game on Insanity without changing difficulty after leaving Earth.",
            "Ironman" to "Finish the game in Ironman mode.",
            "Honor" to "Complete the campaign on Honour mode.",
            "Tactician" to "Beat the game on Tactician.",
            "Crushing" to "Finish the story on Crushing.",
            "Deity" to "Complete the game on Deity difficulty.",
        )
        for ((n, d) in cases) {
            // never picked over a plain one, and alone they are only low confidence
            val o = story(Story.classify(game(a("The End", "Complete the game."), a(n, d))))
            assertEquals("$n $d", "The End", o.ref!!.name); assertEquals("$n $d", Confidence.MEDIUM, o.confidence)
            val alone = story(Story.classify(game(a(n, d))))
            assertEquals("$n $d", Confidence.LOW, alone.confidence)
        }
        // "Achieved all other achievements" is never a story end
        assertTrue(Story.classify(game(a("Insanity", "Achieved all other achievements."), a("Coins", "Collect."))) is StoryOutcome.Unknown)
    }

    @Test fun difficultyLadderIsAGroup() {
        val o = story(Story.classify(game(
            a("Normal", "Complete the campaign on Normal.", false), a("Heroic", "Complete the campaign on Heroic.", true, "2024-05-05T00:00:00Z"), a("Legendary", "Complete the campaign on Legendary."),
        )))
        assertEquals(3, o.members.size); assertTrue(o.earned); assertEquals("2024-05-05T00:00:00Z", o.earnedAt); assertEquals(Confidence.MEDIUM, o.confidence)
        // a ladder with no low rung leaves "not earned" unproven
        val high = story(Story.classify(game(a("Hard", "Complete the campaign on Hard."), a("Nightmare", "Complete the campaign on Nightmare."))))
        assertEquals(Confidence.LOW, high.confidence); assertEquals(2, high.members.size)
    }

    @Test fun countsAndMultiplayerAreNotStory() {
        val cases = listOf(
            "ONE MAN ARMY" to "COMPLETE 25 KILLING SPREES DURING THE CAMPAIGN.",
            "World Traveler" to "Play a complete game on 2Fort, Dustbowl, Gravel Pit and Badwater.",
            "World Traveler" to "Complete a match on at least 8 different multiplayer maps.",
        )
        for ((n, d) in cases) assertTrue(n, unknownOrNot(Story.classify(game(a(n, d), a("Coins", "Collect.")))))
    }

    @Test fun numberedMissionHeuristicNeedsAClearSequence() {
        // AC IV: a lone "present day mission 4" among a few numbered ones is not the end
        val ac = Story.classify(game(a("Bunker Buddies", "Complete present day mission 4."), a("Sequence", "Complete mission 1."), a("Sequence 2", "Complete mission 2."), a("Coins", "Collect.")))
        assertTrue(ac is StoryOutcome.Unknown)
        // gaps: 1, 2, 3 and 9 is not a sequence up to 9
        val gaps = Story.classify(game(a("M1", "Complete mission 1."), a("M2", "Complete mission 2."), a("M3", "Complete mission 3."), a("M9", "Complete mission 9.")))
        assertTrue(gaps is StoryOutcome.Unknown)
        // two numbers and a gap
        assertTrue(Story.classify(game(a("M2", "Complete mission 2."), a("M4", "Complete mission 4."), a("M5", "Complete mission 5."))) is StoryOutcome.Unknown)
        // a clean sequence still counts
        assertEquals("Mission 4", story(Story.classify(game(a("Mission 1", "Complete mission 1."), a("Mission 2", "Complete mission 2."), a("Mission 3", "Complete mission 3."), a("Mission 4", "Complete mission 4.")))).ref!!.name)
    }

    @Test fun storyWordsFarFromTheVerbAreNotTheStory() {
        // too loose before: "kill 50 ... campaign" and unrelated missions that mention the story
        for (d in listOf("Kill 50 enemies in the campaign.", "Complete the Ultimate Stunt Challenge from the story missions.", "Destroy every statue in the story.")) {
            assertTrue(d, unknownOrNot(Story.classify(game(a("Unrelated", d), a("Coins", "Collect.")))))
        }
    }

    @Test fun correctPicksStayCorrect() {
        fun pick(name: String, desc: String): StoryOutcome.Story = story(Story.classify(game(a(name, desc), a("Coins", "Collect 10 coins."))))
        val cases = listOf(
            "Beat the game" to "Complete The Stanley Parable.", "A Survivor Is Born" to "Complete the game.", "Rebirth" to "Finish the game and return to the beginning.",
            "She's Ready" to "Complete the story of inFAMOUS First Light\u2122", "For the Record" to "Complete the Single Player campaign on any difficulty.",
            "End of line" to "Completed The Game", "Closure" to "Complete the game.", "Completed!" to "Complete the entire game", "Throw The Book At Them" to "Complete the story",
            "Old Stancher" to "Complete the Single Player Campaign.", "Ivory League Of Jerks" to "Complete the campaign. Take that Ivory League!", "Whodunnit?" to "Watch the credits.",
            "Game over" to "Finish the game.",
        )
        for ((n, d) in cases) assertEquals("$n: $d", n, pick(n, d).ref!!.name)
        // Grimrock: the plain one is the basis, the difficulty / challenge variants are implied members (ref is the earned member)
        val gr = story(Story.classify(game(
            a("Master of the Dungeon", "Complete the game"), a("Hard Boiled", "Complete the game on Hard", true, "2024-06-06T00:00:00Z"), a("Doin' It Old School", "Complete the game without using the automap"),
        )))
        assertEquals("Hard Boiled", gr.ref!!.name); assertTrue(gr.earned); assertEquals(3, gr.members.size)
        // inFAMOUS Second Son: a karma path variant with its counterpart is one group
        val sc = story(Story.classify(game(a("Reconciliation", "Finish the story with Good Karma", true, "2024-07-07T00:00:00Z"), a("Atonement", "Finish the story with Evil Karma"))))
        assertEquals(setOf("Reconciliation", "Atonement"), names(sc)); assertTrue(sc.earned)
        // alone, a single karma path proves nothing
        assertTrue(Story.classify(game(a("Reconciliation", "Finish the story with Good Karma"), a("Coins", "Collect."))) is StoryOutcome.Unknown)
    }

    @Test fun severalEndingsAreAGroupWithACap() {
        val bigWalk = story(Story.classify(game(a("Big Goodbye", "Finish the game."), a("Big Game", "Finish the game.", true, "2024-08-08T00:00:00Z"))))
        assertEquals(2, bigWalk.members.size); assertTrue(bigWalk.earned)
        val credits = story(Story.classify(game(a("A", "Watch the credits."), a("B", "Roll the credits."), a("C", "See the credits."))))
        assertEquals(3, credits.members.size); assertEquals(Confidence.MEDIUM, credits.confidence)
        val watch = story(Story.classify(game(*(1..4).map { a("F$it", "Complete the final mission of region ${"abcd"[it - 1]}.") }.toTypedArray())))
        assertEquals(4, watch.members.size); assertEquals(Confidence.LOW, watch.confidence)
        // ten endings (a roguelike) stay unknown
        assertTrue(Story.classify(game(*(1..10).map { a("End $it", "Defeat the final boss in run type $it.") }.toTypedArray())) is StoryOutcome.Unknown)
        // the group's date is the earliest earned among its members
        val d = story(Story.classify(game(a("A", "Finish the story.", true, "2024-09-09T00:00:00Z"), a("B", "Complete the campaign.", true, "2024-01-01T00:00:00Z"))))
        assertEquals("2024-01-01T00:00:00Z", d.earnedAt)
    }

    @Test fun strategyGameVictoriesAreNotAStory() {
        val civ = StoryIgdb(listOf("Single player", "Multiplayer"), listOf("Turn-based strategy (TBS)", "Strategy"), 100000, true)
        val items = arrayOf(a("Science", "Win the game with a Science Victory."), a("Culture", "Win the game with a Cultural Victory."))
        assertTrue(Story.classify(game(*items, igdb = civ)) is StoryOutcome.Unknown)
        // a campaign in a strategy game still counts
        assertTrue(Story.classify(game(a("Campaign", "Complete the campaign."), igdb = civ)) is StoryOutcome.Story)
    }

    @Test fun thirdRunMisfires() {
        // Dragon Age: Inquisition: "at least Hard" and "without lowering the difficulty" are difficulty wording, not a quantity or a challenge: a ladder
        val dai = story(Story.classify(game(
            a("Herald", "Finish the single-player campaign on at least Hard without lowering the difficulty.", true, "2024-02-01T00:00:00Z"),
            a("Inquisitor", "Finish the single-player campaign on Nightmare without lowering the difficulty."), a("Coins", "Collect."),
        )))
        assertEquals(setOf("Herald", "Inquisitor"), (dai.members.map { it.ref.name } + listOfNotNull(dai.ref?.name)).toSet())
        // Halo MCC: a skulls playlist is a challenge mode, not the story
        assertTrue(unknownOrNot(Story.classify(game(a("Back for More", "Halo 2: Complete the LASO campaign playlist."),
            a("Because It Wasn't Hard Enough", "Halo: Reach: Complete a Legendary campaign mission with 3 or more skulls enabled (Scoring Only)."), a("Coins", "Collect.")))))
    }

    @Test fun fullLibraryRun() {
        // "Reach the end." is the end of the game; the end of a chapter is not
        val reach = story(Story.classify(game(a("Last Page", "Reach the end."), a("Boss", "Defeat the first boss."), a("Coins", "Collect."))))
        assertEquals("Last Page", reach.ref!!.name)
        assertTrue(unknownOrNot(Story.classify(game(a("Halfway", "Reach the end of the second chapter."), a("Coins", "Collect.")))))
        assertTrue(unknownOrNot(Story.classify(game(a("World", "Reach the end of the north game world (complete the onboarding)"), a("Coins", "Collect.")))))
        assertTrue(unknownOrNot(Story.classify(game(a("Licence", "Reach the end-boss of a level using boost"), a("Coins", "Collect.")))))
        // a feed read "at the end of the story" is a place, not finishing it
        assertTrue(unknownOrNot(Story.classify(game(a("Scroller", "Scroll through the whole feed at the end of the story."), a("Coins", "Collect.")))))
        // "a mountain story" is one of many stories
        assertTrue(unknownOrNot(Story.classify(game(a("Once", "Complete a MOUNTAIN STORY in the north."), a("Coins", "Collect.")))))
        assertTrue(unknownOrNot(Story.classify(game(a("One Down", "Complete a campaign."), a("Coins", "Collect.")))))
        // "Complete all chapters" beats the highest numbered chapter (the last chapter had no achievement of its own)
        val chapters = (1..16).map { a("C$it", "Complete chapter $it") } + a("Everything", "Complete all chapters", true, "2024-05-01T00:00:00Z", 36.0)
        val all = story(Story.classify(game(*chapters.toTypedArray())))
        assertEquals("Everything", all.ref!!.name); assertTrue(all.earned)
        // but not all chapters on a difficulty only, or all chapters' collectibles
        assertTrue(unknownOrNot(Story.classify(game(a("Gold", "Complete all chapters with a gold medal."), a("Coins", "Collect.")))))
        assertTrue(unknownOrNot(Story.classify(game(a("Pick Up", "Collect every item in all chapters."), a("Coins", "Collect.")))))
        // "Complete <the game's own name>" finishes it; the bracketed year and trademark signs do not matter
        val named = story(Story.classify(StoryGame("Some Saga™ II (2013)", listOf(a("Fin", "Complete SOME SAGA II"), a("Boss", "Defeat the dragon"), a("Coins", "Collect.")))))
        assertEquals("Fin", named.ref!!.name)
        assertTrue(unknownOrNot(Story.classify(StoryGame("Some Saga II", listOf(a("Other", "Complete Some Saga III"), a("Coins", "Collect."))))))
        // "... on any difficulty" is still the plain completion; "on hard difficulty" joins it as a variant
        val outer = story(Story.classify(StoryGame("The Far Worlds", listOf(a("Any", "Completed The Far Worlds on any difficulty."), a("Hard", "Completed The Far Worlds on hard difficulty."), a("Coins", "Collect.")))))
        assertEquals("Any", outer.ref!!.name); assertEquals(setOf("Any", "Hard"), outer.members.map { it.ref.name }.toSet())
        // numbered memory sequences are a chapter sequence (present-day missions are a side track)
        val seqs = (1..13).map { a("S$it", "Complete memory sequence $it.") } + a("PD", "Complete present day mission 5.")
        assertEquals("S13", story(Story.classify(game(*seqs.toTypedArray()))).ref!!.name)
        // a chapter called "The <name>" is not the game "<name>"
        val chapter = story(Story.classify(StoryGame("Model", listOf(a("Chapter", "Completed The Model."), a("End", "Completed Model."), a("Coins", "Collect.")))))
        assertEquals("End", chapter.ref!!.name); assertTrue(chapter.members.none { it.ref.name == "Chapter" })
        // a trophy named after a hard difficulty is not a hard completion, so it does not make the ending's rarity look wrong
        val aw = story(Story.classify(StoryGame("Wake", listOf(a("Map", "Nightmare Territory: pick up a map", rarity = 85.0), a("Done", "Complete Wake", rarity = 24.0), a("Coins", "Collect.")))))
        assertEquals(Confidence.MEDIUM, aw.confidence)
        // nine worlds each "complete the story" are too many to be endings; the one "finish the game" is the end
        val worlds = (1..9).map { a("W$it", "Adventure through world $it and complete the story.") } + a("Closed", "Finish the game and view the ending.", true, "2024-06-01T00:00:00Z")
        val kh = story(Story.classify(game(*(worlds + a("Books", "Complete the Game Records section of the phone.")).toTypedArray())))
        assertEquals("Closed", kh.ref!!.name); assertTrue(kh.members.none { it.ref.name == "Books" })
    }

    @Test fun secondRunMisfires() {
        // Just Cause 2: numbered story missions with gaps: the highest, never a group
        val jc = story(Story.classify(game(
            a("Casino Bust", "Complete story mission 2."), a("The White Tiger", "Complete story mission 3.", true, "2024-01-03T00:00:00Z"), a("Three Kings", "Complete story mission 4."),
            a("Into the Den", "Complete story mission 5."), a("A Just Cause", "Complete story mission 7."), a("Coins", "Collect."),
        )))
        assertEquals("A Just Cause", jc.ref!!.name); assertTrue(jc.members.isEmpty()); assertEquals(Confidence.MEDIUM, jc.confidence)
        // SteamWorld Dig
        assertTrue(unknownOrNot(Story.classify(game(a("Just Like Real Life", "Complete the game without getting killed once."), a("Coins", "Collect.")))))
        // Total War: a campaign battle is not the campaign
        assertTrue(unknownOrNot(Story.classify(game(a("Obliterate the Odds", "Win a campaign battle in which you are outnumbered 10-to-1."), a("Coins", "Collect.")))))
        // Dragon Age: Origins: origin stories are the start
        assertTrue(unknownOrNot(Story.classify(game(a("Last of Your Line", "Completed the Human Noble origin story"), a("Bloodied", "Completed an origin story without the main character ever falling in battle")))))
        // The Wolf Among Us: chapters of episode 1
        val wolf = (1..5).map { a("Chapter $it", "Completed Chapter $it of Episode 1.") }
        assertTrue(unknownOrNot(Story.classify(game(*wolf.toTypedArray()))))
        // Isaac: secrets are not the end
        assertTrue(unknownOrNot(Story.classify(game(a("The Lost", "Finish the game's final secret"), a("Coins", "Collect.")))))
        // kept: Evil Genius group, Bastion NG+ in a group
        val eg = story(Story.classify(game(a("Emma", "Complete the Game as Emma on any Difficulty"), a("Zalika", "Complete the Game as Zalika on any Difficulty"))))
        assertEquals(2, eg.members.size)
        val bastion = story(Story.classify(game(a("Calamity Kid", "Complete the story in New Game Plus"), a("Done", "Complete the story."))))
        assertEquals(2, bastion.members.size)
    }
}
