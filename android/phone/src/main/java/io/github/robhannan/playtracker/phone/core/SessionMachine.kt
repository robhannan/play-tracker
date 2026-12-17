package io.github.robhannan.playtracker.phone.core

import org.json.JSONObject

/**
 * The usage events the phone app reads (`UsageStatsManager.queryEvents`), mapped by the Android glue (`android/Usage.kt`). Times are epoch
 * milliseconds. [pkg] and [cls] are the package and activity class for the activity events and null for the device ones.
 */
enum class EvType {
    /** `ACTIVITY_RESUMED`: an activity came to the front. */
    RESUMED,
    /** `ACTIVITY_PAUSED`: it lost the front. */
    PAUSED,
    /** `ACTIVITY_STOPPED`: it is no longer visible (follows PAUSED; handled the same way, in case a PAUSED was not recorded). */
    STOPPED,
    /** `SCREEN_INTERACTIVE`. */
    SCREEN_ON,
    /** `SCREEN_NON_INTERACTIVE`: the screen went off (counts as away). */
    SCREEN_OFF,
    /** `KEYGUARD_SHOWN`: the lock screen is up (counts as away). */
    KEYGUARD_SHOWN,
    /** `KEYGUARD_HIDDEN`. */
    KEYGUARD_HIDDEN,
    /** `DEVICE_SHUTDOWN`: everything closes now. */
    SHUTDOWN,
    /** `DEVICE_STARTUP`: a shutdown that was not recorded (a flat battery) closes what was open at the last moment it was known to be played. */
    STARTUP,
}

data class UsageEvent(val atMs: Long, val type: EvType, val pkg: String? = null, val cls: String? = null)

/** A game as the session machine sees it: the package name and the app's label at the time. */
data class GameInfo(val id: String, val title: String)

data class OpenSession(
    val id: String,
    val game: GameInfo,
    val startMs: Long,
    /** When the game last stopped being played (another app in front, screen off, lock screen); null while it is being played. */
    val awaySinceMs: Long?,
    /** The last time the machine knew the state of this session (an event, or a job run that saw it still in front). */
    val lastSeenMs: Long,
) {
    /** The time the session is known to have lasted until: when it stopped being played, else the last time it was seen. */
    val lastKnownActiveMs: Long get() = awaySinceMs ?: lastSeenMs
}

data class ClosedSession(val id: String, val game: GameInfo, val startMs: Long, val endMs: Long)

/**
 * The session rules of the Mac agent (WP5 Findings, `mac-agent/.../SessionMachine.swift`), ported for Android's usage events.
 *
 * A session is the time a game's activity is resumed with the screen on and the lock screen down. No timers: when the game stops being played the
 * session stays open with [OpenSession.awaySinceMs] set and the next event (or the next job run, [tick]) decides it. More than [graceMs] later it is
 * closed *at* the moment it went away; the same game back in front within the grace carries on as one session; another game in front closes the first at
 * the moment it went away and opens a second. Sessions under [MIN_MS] are dropped. Android has no "app quit" event: closing a game is the game's activity
 * pausing, so it ends like any other away, at the pause, once the grace has run out.
 *
 * Which activity is in front is tracked by package *and* class: a game moving from its splash activity to its main one resumes the second before the first
 * stops, and that STOPPED must not count as the game leaving.
 */
class SessionMachine(private val graceMs: Long = GRACE_MS) {
    private var frontPkg: String? = null
    private var frontCls: String? = null
    /** The game in front ([frontPkg] when it is a game), resolved once when it resumed. */
    private var frontGame: GameInfo? = null
    private var screenOff = false
    private var locked = false
    var open: OpenSession? = null
        private set

    /** Closed sessions this event produced (zero, one, or two when a grace expiry and a game switch coincide). */
    fun handle(e: UsageEvent, detect: (String) -> GameInfo?, newId: () -> String): List<ClosedSession> {
        val closed = ArrayList<ClosedSession>()
        expire(e.atMs, closed)
        when (e.type) {
            EvType.RESUMED -> {
                val pkg = e.pkg ?: return closed
                frontPkg = pkg; frontCls = e.cls
                frontGame = detect(pkg)
                // An activity resuming means the user is in front of it: the screen is on and unlocked (a missed SCREEN_ON or KEYGUARD_HIDDEN must not
                // block every later session).
                screenOff = false; locked = false
            }
            EvType.PAUSED, EvType.STOPPED -> if (e.pkg != null && e.pkg == frontPkg && (e.cls == null || frontCls == null || e.cls == frontCls)) {
                frontPkg = null; frontCls = null; frontGame = null
            }
            EvType.SCREEN_ON -> screenOff = false
            EvType.SCREEN_OFF -> screenOff = true
            EvType.KEYGUARD_SHOWN -> locked = true
            EvType.KEYGUARD_HIDDEN -> locked = false
            EvType.SHUTDOWN -> {
                open?.let { close(it.awaySinceMs ?: e.atMs, closed) }
                frontPkg = null; frontCls = null; frontGame = null; screenOff = false; locked = false
                return closed
            }
            EvType.STARTUP -> {
                open?.let { close(it.lastKnownActiveMs, closed) }
                frontPkg = null; frontCls = null; frontGame = null; screenOff = false; locked = false
                return closed
            }
        }
        reconcile(e.atMs, newId, closed)
        return closed
    }

    /**
     * The job's run at [nowMs], after every event up to then was handled: a pending away that ran out is closed at the moment it began, and a game still
     * being played is known to have been played until now.
     */
    fun tick(nowMs: Long): List<ClosedSession> {
        val closed = ArrayList<ClosedSession>()
        expire(nowMs, closed)
        val o = open
        if (o != null && o.awaySinceMs == null && nowMs > o.lastSeenMs) open = o.copy(lastSeenMs = nowMs)
        return closed
    }

    /** Events were lost (a gap): close what was open at the last moment it was known to be played, and forget what was in front. */
    fun closeAtLastKnown(): List<ClosedSession> {
        val closed = ArrayList<ClosedSession>()
        open?.let { close(it.lastKnownActiveMs, closed) }
        frontPkg = null; frontCls = null; frontGame = null; screenOff = false; locked = false
        return closed
    }

    private fun expire(atMs: Long, closed: MutableList<ClosedSession>) {
        val o = open ?: return
        val away = o.awaySinceMs ?: return
        if (atMs - away > graceMs) close(away, closed)
    }

    private fun close(endMs: Long, closed: MutableList<ClosedSession>) {
        val o = open ?: return
        open = null
        val end = maxOf(endMs, o.startMs)
        if (end - o.startMs >= MIN_MS) closed.add(ClosedSession(o.id, o.game, o.startMs, end))
    }

    private fun reconcile(atMs: Long, newId: () -> String, closed: MutableList<ClosedSession>) {
        val f = frontGame
        val playing = f != null && !screenOff && !locked
        val o = open
        if (o != null) {
            if (playing && f!!.id == o.game.id) {
                open = o.copy(awaySinceMs = null, lastSeenMs = atMs)
            } else if (playing) {
                close(o.awaySinceMs ?: atMs, closed)
                open = OpenSession(newId(), f!!, atMs, null, atMs)
            } else {
                open = o.copy(awaySinceMs = o.awaySinceMs ?: atMs, lastSeenMs = atMs)
            }
        } else if (playing) {
            open = OpenSession(newId(), f!!, atMs, null, atMs)
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("front_pkg", frontPkg ?: JSONObject.NULL)
        put("front_cls", frontCls ?: JSONObject.NULL)
        val g = frontGame
        put("front_game", if (g == null) JSONObject.NULL else JSONObject().put("id", g.id).put("title", g.title))
        put("screen_off", screenOff)
        put("locked", locked)
        val o = open
        put("open", if (o == null) JSONObject.NULL else JSONObject().apply {
            put("id", o.id); put("game_id", o.game.id); put("title", o.game.title); put("start", o.startMs)
            put("away_since", o.awaySinceMs ?: JSONObject.NULL); put("last_seen", o.lastSeenMs)
        })
    }

    companion object {
        /** Away for this long or less does not split a session (the Mac agent's 2 minutes). */
        const val GRACE_MS = 120_000L
        /** Sessions shorter than this are noise and are dropped. */
        const val MIN_MS = 10_000L

        fun fromJson(o: JSONObject?, graceMs: Long = GRACE_MS): SessionMachine {
            val m = SessionMachine(graceMs)
            if (o == null) return m
            m.frontPkg = o.optStr("front_pkg")
            m.frontCls = o.optStr("front_cls")
            m.frontGame = o.optJSONObject("front_game")?.let { g -> g.optStr("id")?.let { GameInfo(it, g.optStr("title") ?: it) } }
            m.screenOff = o.optBoolean("screen_off", false)
            m.locked = o.optBoolean("locked", false)
            m.open = o.optJSONObject("open")?.let { s ->
                val id = s.optStr("id") ?: return@let null
                val gid = s.optStr("game_id") ?: return@let null
                if (!s.has("start") || !s.has("last_seen")) return@let null
                OpenSession(id, GameInfo(gid, s.optStr("title") ?: gid), s.getLong("start"), if (s.isNull("away_since")) null else s.optLong("away_since"), s.getLong("last_seen"))
            }
            return m
        }
    }
}

/** A string value, or null when absent or JSON null (org.json's optString would turn null into "null"). */
internal fun JSONObject.optStr(key: String): String? = if (!has(key) || isNull(key)) null else opt(key) as? String
