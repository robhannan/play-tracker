package io.github.robhannan.playtracker.phone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mac agent's MachineTests (mac-agent/Tests/.../MachineTests.swift), case by case, in Android's events, plus the Android-only cases. On Android
 * "switching away" is the game's activity pausing and another app resuming; "quitting" is the game pausing with nothing after it, which the job's
 * run ([SessionMachine.tick]) resolves once the grace has passed.
 */
class SessionMachineTest {
    private val t0 = 1_800_000_000_000L
    private fun at(s: Long) = t0 + s * 1000
    private val a = GameInfo("com.a", "A")
    private val b = GameInfo("com.b", "B")
    private val games = mapOf(a.id to a, b.id to b)
    private val launcher = "com.launcher"

    private fun resumed(pkg: String, cls: String = "$pkg.Main") = EvType.RESUMED to (pkg to cls)
    private fun paused(pkg: String, cls: String = "$pkg.Main") = EvType.PAUSED to (pkg to cls)
    private fun stopped(pkg: String, cls: String = "$pkg.Main") = EvType.STOPPED to (pkg to cls)
    private fun dev(t: EvType) = t to (null as Pair<String, String>?)

    /** Leaving [pkg] for the home screen, as Android records it. */
    private fun leave(s: Long, pkg: String) = listOf(s to paused(pkg), s to resumed(launcher), s to stopped(pkg))

    private class Run(val closed: List<ClosedSession>, val m: SessionMachine)

    private fun run(steps: List<Pair<Long, Pair<EvType, Pair<String, String>?>>>, tickAt: Long? = null, m: SessionMachine = SessionMachine()): Run {
        val out = ArrayList<ClosedSession>()
        var n = 0
        for ((s, e) in steps) out += m.handle(UsageEvent(at(s), e.first, e.second?.first, e.second?.second), { games[it] }, { n++; "s$n" })
        if (tickAt != null) out += m.tick(at(tickAt))
        return Run(out, m)
    }

    // ---- the Mac agent's cases ----

    @Test fun fiveMinutesAwayOneMinuteBackThenQuitIsOneSixMinuteSession() {
        // play 0-300, another app 300-360, back, play until 420 (7 min wall, 6 min of play), then close the game; the next job run decides it
        val r = run(listOf(0L to resumed("com.a")) + leave(300, "com.a") + listOf(360L to resumed("com.a")) + leave(420, "com.a"), tickAt = 420 + 3600)
        assertEquals(1, r.closed.size)
        assertEquals(at(0), r.closed[0].startMs); assertEquals(at(420), r.closed[0].endMs)
        assertNull(r.m.open)
    }

    @Test fun awayLongerThanGraceSplitsAtTheTimeFocusWasLost() {
        val r = run(listOf(0L to resumed("com.a")) + leave(300, "com.a") + listOf(300L + 121 to resumed("com.a")) + leave(900, "com.a"), tickAt = 3600)
        assertEquals(2, r.closed.size)
        assertEquals(at(0) to at(300), r.closed[0].startMs to r.closed[0].endMs)
        assertEquals(at(421) to at(900), r.closed[1].startMs to r.closed[1].endMs)
    }

    @Test fun exactlyTheGraceStillContinues() {
        val r = run(listOf(0L to resumed("com.a")) + leave(60, "com.a") + listOf(180L to resumed("com.a")) + leave(240, "com.a"), tickAt = 1000)
        assertEquals(1, r.closed.size); assertEquals(at(240), r.closed[0].endMs)
    }

    @Test fun gameClosedWhileNotInFrontEndsWhenFocusWasLost() {
        // Android has no "quit": the game leaving at 200 and nothing else; a run long after closes it at 200
        val r = run(listOf(0L to resumed("com.a")) + leave(200, "com.a"), tickAt = 7200)
        assertEquals(1, r.closed.size); assertEquals(at(200), r.closed[0].endMs)
    }

    @Test fun unrelatedLaterEventClosesTheExpiredSession() {
        val r = run(listOf(0L to resumed("com.a")) + leave(200, "com.a") + listOf(700L to resumed("com.chat")))
        assertEquals(1, r.closed.size); assertEquals(at(200), r.closed[0].endMs)
        assertNull(r.m.open)
    }

    @Test fun unrelatedEventWithinGraceKeepsItOpen() {
        val r = run(listOf(0L to resumed("com.a")) + leave(200, "com.a") + listOf(230L to resumed("com.chat"), 240L to paused("com.chat")))
        assertTrue(r.closed.isEmpty())
        assertEquals(at(200), r.m.open?.awaySinceMs)
    }

    @Test fun screenOffEndsTheSessionAtScreenOffAfterALongNap() {
        // the screen goes off over the game; eight hours later it comes on, is unlocked and the game resumes
        val r = run(listOf(0L to resumed("com.a"), 600L to dev(EvType.SCREEN_OFF), 600L to paused("com.a"), 600L to dev(EvType.KEYGUARD_SHOWN),
            28800L + 600 to dev(EvType.SCREEN_ON), 28805L + 600 to dev(EvType.KEYGUARD_HIDDEN), 28805L + 600 to resumed("com.a")))
        assertEquals(1, r.closed.size); assertEquals(at(600), r.closed[0].endMs)
        assertEquals(at(28805 + 600), r.m.open?.startMs)
    }

    @Test fun shortLockDoesNotSplit() {
        val r = run(listOf(0L to resumed("com.a"), 600L to dev(EvType.SCREEN_OFF), 600L to dev(EvType.KEYGUARD_SHOWN), 600L to paused("com.a"),
            620L to dev(EvType.SCREEN_ON), 630L to dev(EvType.KEYGUARD_HIDDEN), 630L to resumed("com.a")) + leave(700, "com.a"), tickAt = 2000)
        assertEquals(1, r.closed.size); assertEquals(at(0) to at(700), r.closed[0].startMs to r.closed[0].endMs)
    }

    @Test fun screenOffCountsAsAwayEvenWithoutAPause() {
        // some games keep their activity resumed under the lock screen; the screen and keyguard events still make it away
        val r = run(listOf(0L to resumed("com.a"), 600L to dev(EvType.SCREEN_OFF), 1800L to dev(EvType.SCREEN_ON)), tickAt = 1900)
        assertEquals(1, r.closed.size); assertEquals(at(600), r.closed[0].endMs)
        // the game is still the resumed activity and the screen is on again: a new session from the screen coming on
        assertEquals(at(1800), r.m.open?.startMs)
    }

    @Test fun keyguardCountsAsAway() {
        val r = run(listOf(0L to resumed("com.a"), 600L to dev(EvType.KEYGUARD_SHOWN), 1800L to dev(EvType.KEYGUARD_HIDDEN), 2000L to paused("com.a")), tickAt = 4000)
        assertEquals(2, r.closed.size)
        assertEquals(at(600), r.closed[0].endMs)
        assertEquals(at(1800) to at(2000), r.closed[1].startMs to r.closed[1].endMs)
    }

    @Test fun gameResumedWhileLockedDoesNotStartUntilUnlocked() {
        val r = run(listOf(0L to dev(EvType.KEYGUARD_SHOWN), 0L to dev(EvType.SCREEN_OFF)))
        assertNull(r.m.open)
        // a resume means someone is in front of it: it starts
        val r2 = run(listOf(10L to resumed("com.a")), m = r.m)
        assertEquals(at(10), r2.m.open?.startMs)
    }

    @Test fun switchingDirectlyBetweenTwoGames() {
        val r = run(listOf(0L to resumed("com.a"), 300L to paused("com.a"), 300L to resumed("com.b"), 300L to stopped("com.a")) + leave(900, "com.b"), tickAt = 2000)
        assertEquals(2, r.closed.size)
        assertEquals(a, r.closed[0].game); assertEquals(at(300), r.closed[0].endMs)
        assertEquals(b, r.closed[1].game); assertEquals(at(300) to at(900), r.closed[1].startMs to r.closed[1].endMs)
    }

    @Test fun gameBThroughANonGameWithinGrace() {
        val r = run(listOf(0L to resumed("com.a")) + leave(300, "com.a") + listOf(330L to paused(launcher), 330L to resumed("com.b"), 900L to dev(EvType.SHUTDOWN)))
        assertEquals(2, r.closed.size)
        assertEquals(at(300), r.closed[0].endMs)
        assertEquals(at(330) to at(900), r.closed[1].startMs to r.closed[1].endMs)
    }

    @Test fun shutdownClosesAtOnce() {
        val r = run(listOf(0L to resumed("com.a"), 500L to dev(EvType.SHUTDOWN)))
        assertEquals(1, r.closed.size); assertEquals(at(500), r.closed[0].endMs)
    }

    @Test fun blipsUnderTenSecondsAreDropped() {
        val r = run(listOf(0L to resumed("com.a")) + leave(4, "com.a") + listOf(200L to resumed("com.chat")))
        assertTrue(r.closed.isEmpty()); assertNull(r.m.open)
        val nine = run(listOf(0L to resumed("com.a")) + leave(9, "com.a"), tickAt = 500)
        assertTrue(nine.closed.isEmpty())
        val ten = run(listOf(0L to resumed("com.a")) + leave(10, "com.a"), tickAt = 500)
        assertEquals(1, ten.closed.size)
    }

    @Test fun noGameNoSession() {
        val r = run(listOf(0L to resumed("com.chat"), 100L to resumed(launcher), 200L to dev(EvType.SCREEN_OFF), 300L to dev(EvType.SCREEN_ON)), tickAt = 1000)
        assertTrue(r.closed.isEmpty()); assertNull(r.m.open)
    }

    @Test fun eachSessionGetsItsOwnId() {
        val r = run(listOf(0L to resumed("com.a"), 100L to dev(EvType.SHUTDOWN), 200L to dev(EvType.STARTUP), 200L to resumed("com.a"), 300L to dev(EvType.SHUTDOWN)))
        assertEquals(listOf("s1", "s2"), r.closed.map { it.id })
    }

    // ---- Android only ----

    @Test fun movingBetweenTheGamesOwnActivitiesIsOneSession() {
        // splash -> main: the main activity resumes before the splash one stops
        val r = run(listOf(0L to resumed("com.a", "com.a.Splash"), 3L to paused("com.a", "com.a.Splash"), 3L to resumed("com.a", "com.a.Main"),
            4L to stopped("com.a", "com.a.Splash")) + leave(600, "com.a"), tickAt = 2000)
        assertEquals(1, r.closed.size); assertEquals(at(0) to at(600), r.closed[0].startMs to r.closed[0].endMs)
    }

    @Test fun startupAfterAnUnrecordedShutdownClosesAtTheLastKnownTime() {
        // battery died while playing: the run at 900 saw it still in front, then nothing until the phone starts again
        val m = run(listOf(0L to resumed("com.a")), tickAt = 900).m
        val r = run(listOf(5000L to dev(EvType.STARTUP)), m = m)
        assertEquals(1, r.closed.size); assertEquals(at(0) to at(900), r.closed[0].startMs to r.closed[0].endMs)
    }

    @Test fun tickKeepsAPlayedGameOpenAndMovesItsLastSeen() {
        val r = run(listOf(0L to resumed("com.a")), tickAt = 3600)
        assertTrue(r.closed.isEmpty())
        assertEquals(at(3600), r.m.open?.lastSeenMs)
        // within the grace after leaving: still open at the tick
        val r2 = run(listOf(0L to resumed("com.a")) + leave(3500, "com.a"), tickAt = 3600)
        assertTrue(r2.closed.isEmpty()); assertEquals(at(3500), r2.m.open?.awaySinceMs)
    }

    @Test fun stateSurvivesASaveBetweenRuns() {
        val first = run(listOf(0L to resumed("com.a")) + leave(300, "com.a"), tickAt = 330)
        val restored = SessionMachine.fromJson(first.m.toJson())
        val r = run(listOf(360L to resumed("com.a")) + leave(420, "com.a"), tickAt = 4000, m = restored)
        assertEquals(1, r.closed.size); assertEquals(at(0) to at(420), r.closed[0].startMs to r.closed[0].endMs)
        assertEquals("A", r.closed[0].game.title)
    }
}
