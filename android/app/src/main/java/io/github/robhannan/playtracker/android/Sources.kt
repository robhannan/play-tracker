package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.android.sources.PsnSource
import io.github.robhannan.playtracker.android.sources.SteamSource
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.sources.FakeSource

/** The sources the collect job runs. Real ones are added by later work packages; "fake" is debug builds only. */
object Sources {
    fun enabled(): List<RemoteSource> = buildList {
        add(SteamSource(BuildConfig.STEAM_ID))
        add(PsnSource())
        if (BuildConfig.DEBUG) add(FakeSource())
    }
}
