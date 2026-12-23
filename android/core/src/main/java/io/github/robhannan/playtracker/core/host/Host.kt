package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.db.Db
import java.io.File
import java.time.Instant

/**
 * What the app's logic needs from the device it runs on (WP15 step 3): the SHIELD ([io.github.robhannan.playtracker.android.AndroidHost] in :app) or the
 * home server (:server). Everything in core/host (the collect run, its phases, derive and story runners, the receiver and its hooks) takes one, where the
 * Android code used to take a Context.
 */
interface Host {
    val db: Db
    val secrets: SecretStore
    /** Private files: the collect job's bookkeeping, the debug flags, logs. The SHIELD's `files/`. */
    val filesDir: File
    /** A debug build: the debug-only flag files in [filesDir] are read (4.4a). */
    val debug: Boolean
    /** The SteamID64 the build was given (`playtracker.steamId`), the fallback when Settings has none; empty when neither. */
    val buildSteamId: String

    /** Books one catch-up collect run about ten minutes on, unless one is booked already (a new sign-in, a saved key). */
    fun bookSoon(why: String)

    /** Books the early run for a console that stopped being used (`POST /v1/refresh`); returns when it starts. Throws if it could not be booked. */
    fun bookRefresh(console: Refresh.Console): Instant

    /** A phone icon as a 144×144 PNG re-encoded by the platform's own decoder, or null when [bytes] is not one (`POST /v1/android-icon/…`). */
    fun reencodeIcon(bytes: ByteArray): ByteArray?

    /**
     * Browsers sign in with a code from `playd setup-code` (`POST /v1/sign-in`, [io.github.robhannan.playtracker.core.setup.SignInCode]): the home server.
     * The SHIELD signs them in with the QR link on its status screen instead.
     */
    val signInByCode: Boolean get() = false

    /** The home server's part of Settings ([ServerInfo], WP15 step 6); null on the SHIELD, whose status screen shows the same on the TV. */
    val server: ServerInfo? get() = null
}

/** What the home server tells Settings about itself ([io.github.robhannan.playtracker.core.report.ServerPanel]). */
interface ServerInfo {
    /** `PLAYD_URL`'s addresses, normalised; empty when it is not set. */
    val urls: List<String>
    fun lastRun(): Instant?
    fun nextRun(): Instant?
    /** The database's size on disk, its WAL included. */
    fun dbBytes(): Long
    /** The recent log lines, oldest first. */
    fun log(): List<String>
    /** The zone used when Settings has none: the machine's `TZ`. */
    val defaultZone: java.time.ZoneId
}

/** The secrets store (4.5): the SHIELD's Keystore-encrypted files, the home server's key-file-encrypted ones. */
interface SecretStore : Secrets {
    fun has(key: String): Boolean
    fun remove(key: String)

    companion object {
        const val RECEIVER_TOKEN = "receiver.token"
        const val PHONE_TOKEN = "phone.token"
    }
}

/**
 * Process-wide meters the platform plugs in at start: a monotonic clock, this process's CPU time and its network bytes (the run caps of section 3).
 * The defaults work anywhere; a counter the platform cannot read returns -1, which [io.github.robhannan.playtracker.core.byteDelta] treats as unknown.
 */
object Platform {
    @Volatile var elapsed: () -> Long = { System.nanoTime() / 1_000_000L }
    @Volatile var cpu: () -> Long = { 0L }
    @Volatile var rx: () -> Long = { -1L }
    @Volatile var tx: () -> Long = { -1L }
    /** Test seam (WP16 R5c's differential): the phases' wall clock and the spacing between their requests. */
    @Volatile var now: () -> java.time.Instant = { java.time.Instant.now() }
    @Volatile var sleep: (Long) -> Unit = { Thread.sleep(it) }

    fun elapsedMs(): Long = elapsed()
    fun cpuMs(): Long = cpu()
    fun rxBytes(): Long = rx()
    fun txBytes(): Long = tx()
}

/** The log. The platform sets [sink] (the SHIELD: logcat and files/log.txt). Never pass secrets in. */
object Journal {
    @Volatile var sink: (String) -> Unit = {}

    fun log(msg: String) = sink(msg)
}
