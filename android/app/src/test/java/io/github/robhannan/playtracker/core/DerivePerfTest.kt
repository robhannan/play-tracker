package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.Synthetic
import org.junit.Assert.assertTrue
import org.junit.Test

/** A year of synthetic data (5 platforms, ~250 game entries, hourly totals for the busiest 60). The SHIELD limit is 2 s; this is the Mac figure, printed. */
class DerivePerfTest {
    @Test fun aYearDerivesFast() {
        val obs = Synthetic.year()
        repeat(2) { Derive.run(obs) }  // warm-up
        val t = System.nanoTime()
        val r = Derive.run(obs)
        val ms = (System.nanoTime() - t) / 1_000_000
        println("derive over ${obs.size} observations: $ms ms, ${r.games.size} games, ${r.playDays.size} play days")
        assertTrue("took $ms ms", ms < 1000)
    }
}
