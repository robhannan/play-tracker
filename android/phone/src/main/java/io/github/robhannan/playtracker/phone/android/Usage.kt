package io.github.robhannan.playtracker.phone.android

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import io.github.robhannan.playtracker.phone.core.AppMeta
import io.github.robhannan.playtracker.phone.core.EvType
import io.github.robhannan.playtracker.phone.core.UsageEvent

/** Android's usage events and app metadata, mapped to the core's types. Reads only. */
object Usage {
    /** Whether the user granted Usage access (Settings, Apps, Special app access, Usage access) to this app. */
    fun hasAccess(c: Context): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
    }

    /** The events of the kinds the session rules use, in [fromMs, toMs). */
    fun read(c: Context, fromMs: Long, toMs: Long): List<UsageEvent> {
        val usm = c.getSystemService(UsageStatsManager::class.java)
        val events = usm.queryEvents(fromMs, toMs) ?: return emptyList()
        val out = ArrayList<UsageEvent>()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val type = when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> EvType.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> EvType.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED -> EvType.STOPPED
                UsageEvents.Event.SCREEN_INTERACTIVE -> EvType.SCREEN_ON
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> EvType.SCREEN_OFF
                UsageEvents.Event.KEYGUARD_SHOWN -> EvType.KEYGUARD_SHOWN
                UsageEvents.Event.KEYGUARD_HIDDEN -> EvType.KEYGUARD_HIDDEN
                UsageEvents.Event.DEVICE_SHUTDOWN -> EvType.SHUTDOWN
                UsageEvents.Event.DEVICE_STARTUP -> EvType.STARTUP
                else -> null
            } ?: continue
            val activity = type == EvType.RESUMED || type == EvType.PAUSED || type == EvType.STOPPED
            out.add(UsageEvent(e.timeStamp, type, if (activity) e.packageName else null, if (activity) e.className else null))
        }
        return out
    }

    /**
     * The oldest time the phone still holds usage data for: the start of its oldest daily usage bucket. Events live in the same daily files, so this is
     * taken as the oldest event it holds (to be confirmed on the phone: see WP14 part A Findings). Null when it says nothing.
     */
    fun oldestHeld(c: Context, nowMs: Long): Long? {
        val usm = c.getSystemService(UsageStatsManager::class.java)
        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, 0, nowMs) ?: return null
        return stats.minOfOrNull { it.firstTimeStamp }?.takeIf { it in 1 until nowMs }
    }

    /** The app's label and declared category, or null when it is not installed (or not visible to this app). */
    @Suppress("DEPRECATION")
    fun meta(c: Context, pkg: String): AppMeta? = try {
        val pm = c.packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        val game = ai.category == ApplicationInfo.CATEGORY_GAME || (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        AppMeta(pkg, pm.getApplicationLabel(ai).toString(), game)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /** The phone's home-screen apps (never games). */
    fun launchers(c: Context): Set<String> =
        c.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .mapNotNull { it.activityInfo?.packageName }.toSet()
}
