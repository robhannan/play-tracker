package io.github.robhannan.playtracker.android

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
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.ReceiverServer

/**
 * The LAN receiver (4.4) in a foreground service. The socket and the routes are core's [ReceiverServer]; this is the service plumbing, the tokens and the
 * job schedule.
 */
class ReceiverService : Service() {
    private var server: ReceiverServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = AndroidHost.get(this)
        startForegroundNow()
        val secrets = KeystoreSecrets.get(this)
        secrets.ensureReceiverToken()
        secrets.ensurePhoneToken()
        CollectJob.ensureScheduled(this)
        synchronized(this) { (server ?: ReceiverServer(host, PORT).also { server = it }).start() }
        // Also whenever the UI (re)starts the service: this process is the only one that ingests the inbox.
        // The same thread opens the db (so a schema migration runs here, in the writer process) and brings the derived tables up to
        // date if anything changed since they were built (a no-op, one cheap query, otherwise).
        Thread { secrets.ingestInbox(); runCatching { host.db.writableDatabase; DeriveRunner.runNow(host) } }.start()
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

    override fun onDestroy() {
        synchronized(this) { server?.stop(); server = null }
        super.onDestroy()
    }

    companion object {
        const val PORT = ReceiverServer.PORT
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
        FileJournal.init(context)
        Journal.log("${intent.action?.substringAfterLast('.')}: starting receiver, scheduling job")
        CollectJob.ensureScheduled(context)
        ReceiverService.start(context)
    }
}
