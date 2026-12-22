package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchRef
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOutcome
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.report.KeyRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two editions merged by hand, each with its own hand-picked ending from before the merge (Skyrim and Skyrim Special Edition, 2026-12-22). */
class StoryMergeTest {
    private val orig = KeyRef("steam", "72850")
    private val se = KeyRef("steam", "489830")
    private fun item(k: KeyRef, id: String, name: String, earned: Boolean, at: String? = null) =
        AchItem(k.source, k.sourceGameId, id, name, "Read the scroll.", earned, at, null, false)
    private val byKey = mapOf(
        (orig.source to orig.sourceGameId) to listOf(item(orig, "A8", "Dragonslayer", true, "2012-11-01T10:00:00Z"), item(orig, "A9", "Legend", true, "2013-01-01T10:00:00Z")),
        (se.source to se.sourceGameId) to listOf(item(se, "A8", "Dragonslayer", false), item(se, "A9", "Legend", false)),
    )
    private fun pick(id: Long, at: String, k: KeyRef, ach: String, action: StoryAction = StoryAction.STORY_ACH) =
        StoredStoryOverride(id, at, StoryOverride(k, action, if (action == StoryAction.STORY_ACH) AchRef(k.source, k.sourceGameId, ach) else null))
    private fun outcome(vararg o: StoredStoryOverride) = StoryResults.outcomeFor("Skyrim", listOf(orig, se), byKey, null, o.toList()) as StoryOutcome.Story

    @Test fun theSameEndingPickedOnEachEditionStillCountsAfterAMerge() {
        val o = outcome(pick(1, "2026-12-16T21:47:02Z", orig, "A8"), pick(2, "2026-12-16T22:19:48Z", se, "A8"))
        assertTrue(o.earned); assertEquals("2012-11-01T10:00:00Z", o.earnedAt); assertEquals("72850", o.ref!!.sourceGameId); assertTrue(o.manual)
    }

    @Test fun aDifferentEndingPickedLaterIsNotWidenedByAnOlderPick() {
        val o = outcome(pick(1, "2026-12-16T21:47:02Z", orig, "A8"), pick(2, "2026-12-20T10:00:00Z", se, "A9"))
        assertFalse(o.earned)
    }

    @Test fun aLaterNotFinishedOnTheOtherKeyStillWins() {
        val nf = StoredStoryOverride(2, "2026-12-20T10:00:00Z", StoryOverride(se, StoryAction.NOT_FINISHED))
        assertFalse(outcome(pick(1, "2026-12-16T21:47:02Z", orig, "A8"), nf).earned)
    }

    @Test fun anOlderPickOnTheSameKeyIsReplacedNotAdded() {
        // se first picked Dragonslayer, then changed its mind to Legend (unearned there): the old pick is gone, not an extra ending
        assertFalse(outcome(pick(1, "2026-12-16T22:00:00Z", se, "A8"), pick(2, "2026-12-17T10:00:00Z", se, "A9")).earned)
    }
}
