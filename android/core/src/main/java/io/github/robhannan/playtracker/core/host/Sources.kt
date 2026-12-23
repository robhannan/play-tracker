// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.sources.NintendoSource
import io.github.robhannan.playtracker.core.sources.PsnSource
import io.github.robhannan.playtracker.core.sources.SteamSource
import io.github.robhannan.playtracker.core.sources.XboxSource
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.sources.EaSource
import io.github.robhannan.playtracker.core.sources.FakeSource
import java.io.File

/**
 * The sources the collect job runs. "fake" is opt-in: a debug build AND the file files/debug-fake-source (made with run-as).
 * The SHIELD runs the debug build, so without the opt-in the fake source wrote a dummy row every hour into the real db.
 */
object Sources {
    const val FAKE_FLAG = "debug-fake-source"

    /** The SteamID64: the one saved in Settings (`steam.id`), else the build's `playtracker.steamId` (empty when neither is set). */
    fun steamId(c: Host): String =
        c.secrets.get(io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID)?.let { io.github.robhannan.playtracker.core.setup.Setup.field(io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID)!!.normalise(it) }
            ?: c.buildSteamId

    fun enabled(c: Host): List<RemoteSource> = buildList {
        add(SteamSource(steamId(c)))
        add(PsnSource())
        add(NintendoSource())
        add(XboxSource())
        if (c.secrets.has(EaSource.KEY)) add(EaSource())
        if (c.debug && File(c.filesDir, FAKE_FLAG).exists()) add(FakeSource())
    }
}
