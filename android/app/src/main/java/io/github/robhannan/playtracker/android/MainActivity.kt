package io.github.robhannan.playtracker.android

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.report.PhonePair
import io.github.robhannan.playtracker.core.report.ReportLink
import io.github.robhannan.playtracker.core.report.Summary
import java.time.Instant
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Status for the TV: the report's address and this week in one line, local and Tailscale buttons (a QR code of the report link with
 * the access token, shown for 60 s: the token is never written as text anywhere), each source's last run, the job's next time,
 * recent log. No layout XML.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var body: TextView
    private lateinit var qrView: ImageView
    private lateinit var qrNote: TextView
    private val hideQr = Runnable { hideQrNow() }
    private val refresh = object : Runnable {
        override fun run() { show(); main.postDelayed(this, 5000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.init(this)
        body = TextView(this).apply { textSize = 20f; setTextColor(Color.WHITE); typeface = Typeface.MONOSPACE }
        val links = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(context).apply { text = "Show phone link"; setOnClickListener { showQr(tailscale = false) } })
            addView(Button(context).apply { text = "Show Tailscale link"; setOnClickListener { showQr(tailscale = true) } })
            addView(Button(context).apply { text = "Pair Android phone"; setOnClickListener { showPairQr() } })
        }
        qrNote = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); visibility = View.GONE }
        qrView = ImageView(this).apply { visibility = View.GONE; setBackgroundColor(Color.WHITE); setPadding(0, 0, 0, 0) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(96, 48, 96, 48)
            addView(links, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(qrNote, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(qrView, LinearLayout.LayoutParams(QR_PX, QR_PX))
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

    override fun onPause() { super.onPause(); main.removeCallbacks(refresh); hideQrNow() }

    /** The link for a phone as a QR code for [QR_SECONDS] s. The window is marked secure while it shows (no screenshots or screen capture). */
    private fun showQr(tailscale: Boolean) {
        hideQrNow()
        val secrets = KeystoreSecrets.get(this)
        val host = if (tailscale) {
            ReportLink.tailscaleHost(secrets.get("tailscale.host"))
                ?: return showNote("On the Mac, run tools/push-secret tailscale.host and enter the SHIELD’s full .ts.net name. Then reopen Playd.")
        } else {
            lanIp() ?: return showNote("No network address yet.")
        }
        val token = secrets.get(KeystoreSecrets.RECEIVER_TOKEN)
            ?: return showNote("The receiver has no token yet. Open this screen again in a moment.")
        val code = ReportLink.qr(host, ReceiverService.PORT, token)
            ?: return showNote("The report address is too long for a QR code.")
        val prompt = if (tailscale) "Connect your phone to Tailscale and scan for $host." else "Scan with the phone's camera."
        drawQr(code, prompt)
    }

    /**
     * The phone app's pairing link (WP14 part A, core/report/PhonePair.kt) as a QR code: the LAN address, the Tailscale name when one is set, and the
     * phone-only token, which the receiver accepts only for android sessions. Shown and hidden like the report links.
     */
    private fun showPairQr() {
        hideQrNow()
        val secrets = KeystoreSecrets.get(this)
        val lan = lanIp() ?: return showNote("No network address yet.")
        val token = secrets.get(KeystoreSecrets.PHONE_TOKEN)
            ?: return showNote("The phone token is not made yet. Open this screen again in a moment.")
        val code = PhonePair.qr(lan, ReceiverService.PORT, token, secrets.get("tailscale.host"))
            ?: return showNote("This network address can't be used for pairing (it must be a private address).")
        drawQr(code, "On the phone, open Playd phone once, then scan this with the camera and open the link in Playd phone.")
    }

    private fun drawQr(code: io.github.robhannan.playtracker.core.report.Qr.Code, prompt: String) {
        val quiet = 4
        val n = code.size + 2 * quiet
        val scale = QR_PX / n
        val px = IntArray(n * scale * n * scale) { Color.WHITE }
        val w = n * scale
        for (y in 0 until code.size) for (x in 0 until code.size) if (code.dark(x, y)) {
            for (dy in 0 until scale) for (dx in 0 until scale) px[((y + quiet) * scale + dy) * w + (x + quiet) * scale + dx] = Color.BLACK
        }
        qrView.setImageBitmap(Bitmap.createBitmap(px, w, w, Bitmap.Config.ARGB_8888))
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        showNote("$prompt Hides in $QR_SECONDS seconds.")
        qrView.visibility = View.VISIBLE
        main.removeCallbacks(hideQr)
        main.postDelayed(hideQr, QR_SECONDS * 1000L)
    }

    private fun showNote(message: String) {
        qrNote.text = message
        qrNote.visibility = View.VISIBLE
    }

    private fun hideQrNow() {
        main.removeCallbacks(hideQr)
        qrView.setImageDrawable(null)
        qrView.visibility = View.GONE
        qrNote.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // Leaving the screen ends it and its :ui process, so the UI's ~100 MB is returned instead of sitting cached.
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) finish() }
    override fun onDestroy() { super.onDestroy(); if (isFinishing) android.os.Process.killProcess(android.os.Process.myPid()) }

    private fun show() {
        val db = Db.get(this)
        val sb = StringBuilder()
        sb.append("Playd\n\n")
        sb.append("Report: http://${lanIp() ?: "no network"}:${ReceiverService.PORT}/  (open with the phone link)\n")
        sb.append(runCatching { Summary.thisWeek(ReportQueries.loadWeek(db.readableDatabase, Instant.now())) }.getOrDefault("This week: unavailable")).append("\n")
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

    private companion object {
        val BG = Color.parseColor("#1F2A44")
        const val QR_PX = 440
        const val QR_SECONDS = 60
    }
}
