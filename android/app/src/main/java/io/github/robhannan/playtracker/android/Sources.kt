package io.github.robhannan.playtracker.android

import android.content.Context
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.android.sources.NintendoSource
import io.github.robhannan.playtracker.android.sources.PsnSource
import io.github.robhannan.playtracker.android.sources.SteamSource
import io.github.robhannan.playtracker.android.sources.XboxSource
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
    fun steamId(c: Context): String =
        KeystoreSecrets.get(c).get(io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID)?.let { io.github.robhannan.playtracker.core.setup.Setup.field(io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID)!!.normalise(it) }
            ?: BuildConfig.STEAM_ID

    fun enabled(c: Context): List<RemoteSource> = buildList {
        add(SteamSource(steamId(c)))
        add(PsnSource())
        add(NintendoSource())
        add(XboxSource())
        if (KeystoreSecrets.get(c).has(EaSource.KEY)) add(EaSource())
        if (BuildConfig.DEBUG && File(c.filesDir, FAKE_FLAG).exists()) add(FakeSource())
    }
}
