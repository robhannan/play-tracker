package io.github.robhannan.playtracker.android

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.robhannan.playtracker.BuildConfig
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Status for the TV: receiver address, each source's last run, the job's next time, recent log. No layout XML. */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var body: TextView
    private val refresh = object : Runnable {
        override fun run() { show(); main.postDelayed(this, 5000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.init(this)
        body = TextView(this).apply { textSize = 20f; setTextColor(Color.WHITE); typeface = Typeface.MONOSPACE }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(96, 48, 96, 48)
            addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(BG); addView(col) })
    }

    override fun onResume() {
        super.onResume()
        // This process only reads. Starting the service makes the main process ingest the inbox and ensure the job.
        ReceiverService.start(this)
        main.post(refresh)
    }

    override fun onPause() { super.onPause(); main.removeCallbacks(refresh) }

    // Leaving the screen ends it and its :ui process, so the UI's ~100 MB is returned instead of sitting cached.
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) finish() }
    override fun onDestroy() { super.onDestroy(); if (isFinishing) android.os.Process.killProcess(android.os.Process.myPid()) }

    private fun show() {
        val db = Db.get(this)
        val sb = StringBuilder()
        sb.append("Play Tracker\n\n")
        sb.append("Receiver: http://${lanIp() ?: "no network"}:${ReceiverService.PORT}\n")
        sb.append("Observations stored: ${db.observationCount()}\n\n")
        sb.append("Sources, last run\n")
        val runs = db.lastRuns()
        if (runs.isEmpty()) sb.append("  none yet\n")
        for (r in runs) {
            sb.append("  ${r.source}: ${r.startedAt} ")
            sb.append(if (r.ok) "ok, ${r.count ?: 0} new" else "FAILED (${r.error ?: "?"})")
            sb.append(", cpu ${r.cpuMs ?: "?"} ms\n")
        }
        sb.append("\nCollect job\n")
        val p = CollectJob.pending(this)
        if (p == null) sb.append("  not scheduled\n") else {
            sb.append("  scheduled every ${p.intervalMillis / 60000} min (flex ${p.flexMillis / 60000}), persisted: ${p.isPersisted}\n")
            val last = CollectJob.state(this).optLong("last_start", 0)
            if (last > 0) {
                val f = SimpleDateFormat("MM-dd HH:mm", Locale.UK)
                sb.append("  last started ${f.format(Date(last))}; next about ${f.format(Date(last + p.intervalMillis - p.flexMillis))}" +
                    " to ${f.format(Date(last + p.intervalMillis))} (estimate)\n")
            } else sb.append("  not run since install\n")
            val d = CollectJob.state(this).optInt("deferrals", 0)
            if (d > 0) sb.append("  deferred for audio $d time(s) in a row\n")
        }
        if (BuildConfig.DEBUG) {
            val v = KeystoreSecrets.get(this).get("test.key")
            sb.append("\n[debug] test.key: ${v?.take(2) ?: "not set"}\n")
        }
        sb.append("\nLog\n")
        Journal.lines().asReversed().forEach { sb.append("  ").append(it).append('\n') }
        body.text = sb
    }

    private fun lanIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }

    private companion object { val BG = Color.parseColor("#1F2A44") }
}
