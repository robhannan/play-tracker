package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.core.db.Db
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.robhannan.playtracker.core.Export
import io.github.robhannan.playtracker.core.ReceiverLogic
import io.github.robhannan.playtracker.core.WebHooks
import io.github.robhannan.playtracker.core.iso
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * The LAN receiver (4.4): one thread blocked in accept(), a short-lived thread per request. No timers. The HTTP
 * handling is core/ReceiverHttp.kt; this is the socket and the foreground-service plumbing.
 */
class ReceiverService : Service() {
    private var server: ServerSocket? = null
    private val active = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Journal.init(this)
        startForegroundNow()
        val secrets = KeystoreSecrets.get(this)
        secrets.ensureReceiverToken()
        secrets.ensurePhoneToken()
        CollectJob.ensureScheduled(this)
        startServer()
        // Also whenever the UI (re)starts the service: this process is the only one that ingests the inbox.
        // The same thread opens the db (so a schema migration runs here, in the writer process) and brings the derived tables up to
        // date if anything changed since they were built (a no-op, one cheap query, otherwise).
        Thread { secrets.ingestInbox(); runCatching { Db.get(this).writableDatabase; DeriveRunner.runNow(this) } }.start()
        return START_STICKY
    }

    private fun startForegroundNow() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Receiver", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Playd receiver")
            .setContentText("Listening on port $PORT")
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    @Synchronized
    private fun startServer() {
        if (server?.isClosed == false) return
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
        } catch (e: Exception) {
            Journal.log("receiver cannot listen on $PORT: ${e.javaClass.simpleName}")
            return
        }
        server = ss
        Journal.log("receiver listening on $PORT")
        val secrets = KeystoreSecrets.get(this)
        val db = Db.get(this)
        val web = ReportWeb.hooks(this)
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                if (active.incrementAndGet() > MAX_CONCURRENT) { active.decrementAndGet(); runCatching { s.close() }; continue }
                Thread({ try { handle(s, secrets, db, web) } finally { active.decrementAndGet() } }, "receiver-req").start()
            }
        }, "receiver-accept").start()
    }

    private fun handle(s: Socket, secrets: KeystoreSecrets, db: Db, web: WebHooks) {
        s.use {
            try {
                it.soTimeout = 10_000
                val resp = ReceiverLogic.handle(
                    BufferedInputStream(it.getInputStream()),
                    { secrets.get(KeystoreSecrets.RECEIVER_TOKEN) },
                    { list ->
                        db.insertObservations(list).also { r ->
                            Journal.log("receiver: stored ${r.stored}, duplicates ${r.duplicates}")
                            // The phone's sends show in the report's Sources section as its "last send" (WP14 part A): one runs row per accepted batch.
                            if (list.any { o -> o.source == ReceiverLogic.PHONE_SOURCE }) {
                                val now = java.time.Instant.now().iso()
                                runCatching { db.recordRun(ReceiverLogic.PHONE_SOURCE, now, now, true, null, r.stored, null) }
                            }
                            if (r.stored > 0) DeriveRunner.request(this)
                            if (r.stored > 0 && list.any { o -> o.kind == io.github.robhannan.playtracker.core.Kind.ART }) db.replayArt()  // a restore brings art choices back
                        }
                    },
                    web,
                    { since, limit -> Export.page(db, since, limit).also { p -> Journal.log("export: ${p.count} row(s) after $since") } },
                    { secrets.get(KeystoreSecrets.PHONE_TOKEN) },
                    { parsed -> storeGpg(db, parsed) },
                    { console -> CollectJob.bookRefresh(this, console) },
                    eaSession = { body -> storeEaSession(secrets, db, body) },
                )
                if (resp.isNone) return@use
                if (resp.status == 401) Journal.log("receiver: 401 from ${it.inetAddress.hostAddress}")
                it.getOutputStream().apply { resp.writeTo(this); flush() }
            } catch (e: Exception) {
                Journal.log("receiver request failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * `POST /v1/gpg` (WP14 part B): the Mac's Google Play Games push, stored in one transaction ([Db.commitGpg]), then a `runs` row for source `gpg` (the
     * Sources card's "Google Play Games" last send; count = achievements new to the db) and a derive request (which also brings the story results up to date,
     * new items or not). A failure records a failed run with the exception's class name only, and the receiver answers 500.
     */
    private fun storeGpg(db: Db, parsed: io.github.robhannan.playtracker.core.ach.AchGpg.Parsed): Int {
        val started = java.time.Instant.now().iso()
        val run = io.github.robhannan.playtracker.core.ach.AchGpg.RUN_SOURCE
        val s = try {
            db.commitGpg(parsed)
        } catch (e: Exception) {
            runCatching { db.recordRun(run, started, java.time.Instant.now().iso(), false, "not stored: ${e.javaClass.simpleName}", null, null) }
            Journal.log("gpg: not stored (${e.javaClass.simpleName}: ${e.message?.substringBefore(", while compiling")?.take(160)})")
            throw e
        }
        Journal.log("gpg: ${parsed.games} game(s), ${parsed.achievements} achievement(s) (${s.newItems} new), ${parsed.skipped} skipped, last played ${s.observations.stored} new")
        runCatching { db.recordRun(run, started, java.time.Instant.now().iso(), true, null, s.newItems, null) }
        DeriveRunner.request(this)
        return s.observations.stored
    }

    /**
     * `POST /v1/ea-session`: the phone's EA sign-in, checked with EA ([EaSignIn.accept]) and then kept in the Keystore store. A good sign-in is recorded as
     * a good `ea` run (so Settings shows it signed in at once) and books a catch-up run, which brings in the EA playtime within minutes.
     */
    private fun storeEaSession(secrets: KeystoreSecrets, db: Db, body: String) {
        val ctx = io.github.robhannan.playtracker.core.SourceContext(UrlHttp(5_000, 8_000), secrets, { Journal.log(it) }, { java.time.Instant.now() })
        val jar = try {
            io.github.robhannan.playtracker.core.sources.EaSignIn.accept(body, ctx)
        } catch (e: io.github.robhannan.playtracker.core.SourceException) {
            Journal.log("ea: sign-in from the phone not accepted (${e.message})")
            throw e
        }
        secrets.put(io.github.robhannan.playtracker.core.sources.EaSource.KEY, jar.toString())
        val now = java.time.Instant.now().iso()
        runCatching { db.recordRun(io.github.robhannan.playtracker.core.sources.EaSource.SOURCE, now, now, true, null, null, null) }
        Journal.log("ea: new sign-in stored from the phone")
        runCatching { CollectJob.bookSoon(this, "ea sign-in") }
    }

    override fun onDestroy() {
        runCatching { server?.close() }
        server = null
        super.onDestroy()
    }

    companion object {
        const val PORT = 8473
        private const val MAX_CONCURRENT = 8
        private const val CHANNEL = "receiver"

        fun start(c: Context) {
            try {
                c.startForegroundService(Intent(c, ReceiverService::class.java))
            } catch (e: Exception) {
                Journal.log("receiver could not start: ${e.javaClass.simpleName}")
            }
        }
    }
}

/** At boot (and after an install) starts the receiver and makes sure the job is scheduled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Journal.init(context)
        Journal.log("${intent.action?.substringAfterLast('.')}: starting receiver, scheduling job")
        CollectJob.ensureScheduled(context)
        ReceiverService.start(context)
    }
}
