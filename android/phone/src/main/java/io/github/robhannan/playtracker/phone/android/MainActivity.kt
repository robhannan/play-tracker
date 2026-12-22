package io.github.robhannan.playtracker.phone.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.robhannan.playtracker.phone.R
import io.github.robhannan.playtracker.phone.core.GameRules
import io.github.robhannan.playtracker.phone.core.PairLink
import io.github.robhannan.playtracker.phone.core.Pairing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The phone app's one screen (WP14 A7): Usage access with a button to the setting, the receiver and whether it answers, sessions waiting, the last
 * run and send, the oldest event the phone holds and any gaps, the allow and deny lists, and pairing. It also takes the pairing link
 * (`playd-pair://…`, from the SHIELD's QR code) and asks before saving it. No layout XML. It never shows the token.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var access: Button
    private lateinit var allow: EditText
    private lateinit var deny: EditText
    private lateinit var paste: EditText
    private lateinit var listsNote: TextView
    private lateinit var logView: TextView
    @Volatile private var reachable: String = "checking…"
    @Volatile private var oldest: String = "checking…"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply {
            textSize = 15f
            setTextColor(context.getColor(R.color.ink))
            setLineSpacing(0f, 1.2f)
            setTextIsSelectable(true)
        }
        access = Button(this).apply {
            text = "Open Usage access settings"
            setOnClickListener {
                val withPkg = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))
                try { startActivity(withPkg) } catch (e: Exception) { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            }
        }
        val runNow = Button(this).apply { text = "Read and send now"; setOnClickListener { PhoneJob.runSoon(context); note("A run starts in a few seconds.") } }
        allow = list("Allow list: package names that are games (one per line)")
        deny = list("Deny list: package names that are never games")
        listsNote = TextView(this).apply { textSize = 13f; visibility = View.GONE }
        val saveLists = Button(this).apply { text = "Save lists"; setOnClickListener { saveLists() } }
        paste = EditText(this).apply {
            hint = "Or paste the pairing link here"
            // No suggestions and no learning: the link holds the token.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val pair = Button(this).apply {
            text = "Pair"
            setOnClickListener {
                val link = paste.text.toString()
                paste.setText("")
                confirmPairing(link)
            }
        }
        val unpair = Button(this).apply {
            text = "Forget the receiver"
            backgroundTintList = ColorStateList.valueOf(context.getColor(R.color.danger_surface))
            setTextColor(context.getColor(R.color.danger))
            setOnClickListener {
                AlertDialog.Builder(context).setMessage("Forget the receiver and its token? Sessions keep waiting on the phone until it is paired again.")
                    .setPositiveButton("Forget") { _, _ -> SecretStore.forget(context); Log.add(context, "pairing forgotten"); refresh() }
                    .setNegativeButton("Cancel", null).show()
            }
        }
        logView = TextView(this).apply { textSize = 12f; setTextColor(context.getColor(R.color.muted)); typeface = android.graphics.Typeface.MONOSPACE }
        val instructions = TextView(this).apply {
            textSize = 15f
            setTextColor(context.getColor(R.color.muted))
            text = "On the TV, open Playd and choose Pair Android phone. Scan the code with the camera and open the link with Playd."
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(brand())
            addView(heading("Phone tracking", 28f))
            addView(card(status, access, runNow))
            addView(card(heading("Games"), allow, deny, saveLists, listsNote))
            addView(card(heading("Pairing"), instructions, paste, pair, unpair))
            addView(card(heading("Log"), logView))
            for (i in 1 until childCount) (getChildAt(i).layoutParams as LinearLayout.LayoutParams).topMargin = pad
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        val rules = Store.rules(this)
        allow.setText(rules.allow.joinToString("\n"))
        deny.setText(rules.deny.joinToString("\n"))
        handlePairIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        PhoneJob.ensureScheduled(this)
        refresh()
        checkInBackground()
    }

    private fun list(h: String) = EditText(this).apply {
        hint = h
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        minLines = 2
    }

    private fun note(t: String) { listsNote.text = t; listsNote.visibility = View.VISIBLE }

    private fun saveLists() {
        val (a, badA) = GameRules.parseList(allow.text.toString())
        val (d, badD) = GameRules.parseList(deny.text.toString())
        Store.saveLists(this, a, d)
        allow.setText(a.joinToString("\n")); deny.setText(d.joinToString("\n"))
        val bad = badA + badD
        note(if (bad.isEmpty()) "Saved. They apply from the next run." else "Saved. Not package names, left out: ${bad.joinToString(", ")}")
        Log.add(this, "lists saved: ${a.size} allowed, ${d.size} denied")
    }

    private fun handlePairIntent(i: Intent?) {
        val data = i?.data ?: return
        if (i.action != Intent.ACTION_VIEW || data.scheme != PairLink.SCHEME) return
        setIntent(Intent(this, MainActivity::class.java))   // a rotation must not ask again
        confirmPairing(data.toString())
    }

    /** Pairing is saved only after the user says yes, so another app can't quietly point the phone at a different receiver. */
    private fun confirmPairing(link: String) {
        val p = PairLink.parse(link)
        if (p == null) {
            AlertDialog.Builder(this).setMessage("That is not a Playd pairing link. On the TV, open Playd and choose Pair Android phone.").setPositiveButton("OK", null).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Pair with this SHIELD?")
            .setMessage("Sessions will be sent to ${p.describe()}.")
            .setPositiveButton("Pair") { _, _ -> savePairing(p) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun savePairing(p: Pairing) {
        try {
            SecretStore.savePairing(this, p)
            Log.add(this, "paired with ${p.describe()}")
        } catch (e: Exception) {
            Log.add(this, "pairing not saved: ${e.javaClass.simpleName}")
        }
        refresh(); checkInBackground()
    }

    private fun checkInBackground() {
        val app = applicationContext
        Thread {
            val p = SecretStore.pairing(app)
            reachable = when {
                p == null -> "not paired"
                else -> p.urls.firstOrNull { Http.healthy(it) }?.let { "reachable at ${it.removePrefix("http://")}" } ?: "not reachable (off the home network?)"
            }
            oldest = if (Usage.hasAccess(app)) Usage.oldestHeld(app, System.currentTimeMillis())?.let(::fmt) ?: "unknown" else "needs Usage access"
            main.post { if (!isFinishing) refresh() }
        }.start()
    }

    private fun fmt(ms: Long) = SimpleDateFormat("EEE d MMM HH:mm", Locale.UK).format(Date(ms))

    private fun refresh() {
        val granted = Usage.hasAccess(this)
        access.visibility = if (granted) View.GONE else View.VISIBLE
        val state = Store.loadState(this)   // the file is replaced atomically, so a read needs no lock
        val st = Store.status(this)
        val p = SecretStore.pairing(this)
        val sb = StringBuilder()
        sb.append("Usage access: ").append(if (granted) "on" else "OFF — turn it on so play can be read").append('\n')
        sb.append("Receiver: ").append(if (p == null) "not paired" else p.describe() + " — " + reachable).append('\n')
        sb.append("Sessions waiting: ").append(state.spool.size)
        state.spool.firstOrNull()?.let { sb.append(" (oldest ").append(fmt(it.startMs)).append(')') }
        sb.append('\n')
        state.machine.open?.let { sb.append("Open session: ").append(it.game.title).append(" since ").append(fmt(it.startMs)).append('\n') }
        sb.append("Last send: ")
        if (st.has("send_at")) sb.append(fmt(st.optLong("send_at"))).append(" — ").append(st.optString("send_note")) else sb.append(st.optString("send_note", "never"))
        sb.append('\n')
        sb.append("Last run: ")
        if (st.has("run_at")) sb.append(fmt(st.optLong("run_at"))).append(" — ").append(st.optString("run_note")) else sb.append("not yet")
        sb.append('\n')
        val job = PhoneJob.pending(this)
        sb.append("Hourly job: ").append(if (job != null) "scheduled" else "not scheduled").append('\n')
        sb.append("Oldest event the phone holds: ").append(oldest).append('\n')
        if (state.gaps.isEmpty()) sb.append("Gaps: none\n")
        else {
            sb.append("Gaps (play in these times is lost):\n")
            state.gaps.takeLast(5).asReversed().forEach { g -> sb.append("  ").append(fmt(g.fromMs)).append(" to ").append(fmt(g.toMs)).append('\n') }
        }
        status.text = sb.trimEnd()
        logView.text = Log.lines(this).takeLast(30).asReversed().joinToString("\n")
    }
}
