package io.github.robhannan.playtracker.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.TrafficStats
import android.os.Process
import io.github.robhannan.playtracker.BuildConfig
import java.io.ByteArrayOutputStream

/**
 * The Rust library (WP16 R8, `rust/crates/playd-android`): the receiver, the collect run, derive and the database. Kotlin keeps what only Android
 * does: the services and JobScheduler ([CollectJob]), the Keystore store ([KeystoreSecrets]), the log ([FileJournal]) and the status screen's views.
 * Text crosses as UTF-8 byte arrays (JNI's own strings are modified UTF-8). [ensure] starts the library once per process; every entry point calls it.
 */
object Native {
    init { System.loadLibrary("playd_android") }

    @Volatile private var ready = false

    /** Starts the library in this process (the receiver and job process, or the status screen's :ui). False if it could not. */
    fun ensure(c: Context): Boolean {
        if (ready) return true
        synchronized(this) {
            if (!ready) {
                val app = c.applicationContext
                FileJournal.init(app)
                ready = init(NativeShell(app), app.filesDir.path.utf8(), app.getDatabasePath("play.db").path.utf8(), BuildConfig.STEAM_ID.utf8(), BuildConfig.DEBUG, (System.getProperty("http.agent") ?: "").utf8())
            }
            return ready
        }
    }

    @JvmStatic private external fun init(shell: NativeShell, filesDir: ByteArray, dbPath: ByteArray, buildSteamId: ByteArray, debug: Boolean, userAgent: ByteArray): Boolean

    /** `ReceiverServer.start`: listens on [port] unless already listening; false when the port could not be bound (logged). */
    @JvmStatic external fun startReceiver(port: Int): Boolean
    @JvmStatic external fun stopReceiver()
    /** Opens the database (a new one gets the schema) and brings the derived tables up to date if anything changed (`DeriveRunner.runNow`). */
    @JvmStatic external fun deriveNow()
    /** Encrypts each file in files/inbox into the Keystore store and deletes it (4.5, `tools/push-secret`); how many were stored. */
    @JvmStatic external fun ingestInbox(): Int
    /** One collect run on this thread. [jobId] books the run's catch-up beside it; [early] marks job 5 or 6. False if it failed. */
    @JvmStatic external fun collect(refreshPsn: Boolean, jobId: Int, early: Boolean): Boolean
    /** The system stopped the job: the run ends after its current step. */
    @JvmStatic external fun stopCollect()
    @JvmStatic private external fun statusJson(lastStart: Long, intervalMs: Long, flexMs: Long): ByteArray?
    @JvmStatic private external fun qrJson(kind: ByteArray, lan: ByteArray?): ByteArray?

    /** The status screen's content (rust/crates/playd-android/src/status.rs), or null before [ensure] worked. */
    fun status(c: Context, lastStart: Long, intervalMs: Long, flexMs: Long): org.json.JSONObject? =
        if (!ensure(c)) null else statusJson(lastStart, intervalMs, flexMs)?.let { org.json.JSONObject(String(it, Charsets.UTF_8)) }

    /** A QR code: `{"rows":["#..#",…],"host"}` or `{"error"}` ([kind] `report`, `tailscale` or `pair`). */
    fun qr(c: Context, kind: String, lan: String?): org.json.JSONObject? =
        if (!ensure(c)) null else qrJson(kind.utf8(), lan?.utf8())?.let { org.json.JSONObject(String(it, Charsets.UTF_8)) }
}

private fun String.utf8(): ByteArray = toByteArray(Charsets.UTF_8)
private fun ByteArray.text(): String = String(this, Charsets.UTF_8)

/**
 * What the Rust library asks of Android (`Shell` in rust/crates/playd-android/src/shell.rs), called from its threads. Each method catches everything
 * and answers its "nothing": an exception reaching the library is cleared there and never printed. A secret's value crosses only as an argument or a
 * return value here, never into a log line or an exception text.
 */
class NativeShell(private val app: Context) {
    private val secrets: KeystoreSecrets get() = KeystoreSecrets.get(app)

    fun secretGet(key: ByteArray): ByteArray? = try { secrets.get(key.text())?.utf8() } catch (e: Exception) { null }

    /** Null when stored, else the failure's class name (the library logs it with the key's name). */
    fun secretPut(key: ByteArray, value: ByteArray): ByteArray? = try {
        secrets.put(key.text(), value.text()); null
    } catch (e: Exception) { e.javaClass.simpleName.utf8() }

    fun secretRemove(key: ByteArray) { runCatching { secrets.remove(key.text()) } }

    fun secretHas(key: ByteArray): Boolean = runCatching { secrets.has(key.text()) }.getOrDefault(false)

    fun bookSoon(why: ByteArray) { runCatching { CollectJob.bookSoon(app, why.text()) } }

    fun bookRefresh(console: ByteArray, delayMs: Long, atMs: Long, ps5: Boolean): Boolean =
        runCatching { CollectJob.bookRefresh(app, console.text(), delayMs, atMs, ps5) }.getOrDefault(false)

    fun catchUp(waiting: Int, what: ByteArray?, runningJob: Int) { runCatching { CollectJob.catchUp(app, waiting, runningJob, what?.text()) } }

    fun log(msg: ByteArray) { runCatching { FileJournal.log(msg.text()) } }

    fun traffic(sent: Boolean): Long =
        runCatching { if (sent) TrafficStats.getUidTxBytes(Process.myUid()) else TrafficStats.getUidRxBytes(Process.myUid()) }.getOrDefault(-1L)

    /** A phone icon as a 144×144 PNG, decoded and re-encoded by Android, or null when it is not one (`POST /v1/android-icon/…`). */
    fun reencodeIcon(bytes: ByteArray): ByteArray? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outMimeType != "image/png" || opts.outWidth != 144 || opts.outHeight != 144) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val png = ByteArrayOutputStream()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) return null
        } finally {
            bitmap.recycle()
        }
        png.toByteArray()
    }.getOrNull()
}
