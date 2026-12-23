package io.github.robhannan.playtracker.android

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.R
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos

/**
 * Status for the TV, styled like the report's dark theme: a header with the "Updated …" dot, the overview tiles (this week against last week,
 * the week's top game, games and days played, a bar per day), buttons for the local and Tailscale report links and phone pairing (a QR code
 * with the access token, shown for 60 s: the token is never written as text anywhere), each source as a card with the report's wording and
 * fixes, the collect job, and the recent log. No layout XML; the content is worked out by the Rust library ([Native.status]: `TvStatus` and `Fmt`, as
 * core's were). Cards and buttons take focus
 * so the remote's D-pad can move down the page.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    private lateinit var syncDot: View
    private lateinit var syncText: TextView
    private lateinit var address: TextView
    private lateinit var weekValue: TextView
    private lateinit var weekSub: TextView
    private lateinit var topValue: TextView
    private lateinit var topScroller: NameScroller
    private lateinit var topSub: TextView
    private lateinit var gamesValue: TextView
    private lateinit var gamesSub: TextView
    private lateinit var bars: WeekBars
    private lateinit var banner: TextView
    private lateinit var firstButton: View
    private lateinit var qrPanel: LinearLayout
    private lateinit var qrView: ImageView
    private lateinit var qrNote: TextView
    private lateinit var sourcesSub: TextView
    private lateinit var sourcesGrid: LinearLayout
    private var sourceKeys: List<String> = emptyList()
    private val sourceCards = mutableListOf<View>()
    private lateinit var jobBody: TextView
    private lateinit var shieldBody: TextView
    private lateinit var logBody: TextView

    private val hideQr = Runnable { hideQrNow() }
    private val refresh = object : Runnable {
        override fun run() { show(); main.postDelayed(this, 5000) }
    }

    /** Deprecated from API 35 (edge-to-edge), but the SHIELD runs Android 11, where these still colour the bars. */
    @Suppress("DEPRECATION")
    private fun colourBars() {
        window.statusBarColor = BG
        window.navigationBarColor = BG
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileJournal.init(this)
        colourBars()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // About 5 % of a 960 × 540 dp screen on each side, so nothing falls into a TV's overscan.
            // The bottom padding matches the focus margin below, so the last card (Log) can scroll fully clear of the fade and the overscan.
            setPadding(dp(48), dp(28), dp(48), dp(FOCUS_MARGIN))
        }
        col.addView(header())
        address = text(14f, MUTED).also { col.addView(it, lp(top = 4)) }
        col.addView(tiles(), lp(top = 18))
        banner = text(15f, BAD).apply {
            background = rounded(BAD_BG, BAD, 12f)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            visibility = View.GONE
        }.also { col.addView(it, lp(top = 14)) }
        col.addView(actions(), lp(top = 18))
        col.addView(qrPanel(), lp(top = 14))

        val sourcesHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(heading("Sources"))
            sourcesSub = text(14f, MUTED).also { addView(it, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) }) }
        }
        col.addView(sourcesHead, lp(top = 26))
        sourcesGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sourcesGrid, lp(top = 10))

        val lower = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        jobBody = text(15f, TEXT)
        shieldBody = text(15f, TEXT)
        lower.addView(card("Collect job", jobBody), weighted(right = 6))
        lower.addView(card("This SHIELD", shieldBody), weighted(left = 6))
        col.addView(lower, lp(top = 20))

        logBody = text(12f, MUTED).apply { typeface = Typeface.MONOSPACE; setLineSpacing(0f, 1.15f) }
        col.addView(card("Log", logBody), lp(top = 12))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            isSmoothScrollingEnabled = true
            // ScrollView keeps a focused view this far from the top and bottom edges (its fading-edge length), out of a TV's overscan; the
            // fade into BG also marks that there is more above or below.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(FOCUS_MARGIN))
            addView(col)
        })
        firstButton.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        // This process only reads. Starting the service makes the main process ingest the inbox and ensure the job.
        ReceiverService.start(this)
        main.post(refresh)
        topScroller.resume()
    }

    // Pause always comes before onStop/finish, so nothing is left animating after the screen goes.
    override fun onPause() { super.onPause(); main.removeCallbacks(refresh); topScroller.pause(); hideQrNow() }

    // ---- layout ----

    private fun header(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(context).apply { setImageResource(R.drawable.controller) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(text(28f, TEXT, bold = true).apply { text = "Playd" }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) })
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(SURFACE, BORDER, 999f)
            setPadding(dp(14), dp(7), dp(16), dp(7))
            syncDot = View(context).also { addView(it, LinearLayout.LayoutParams(dp(8), dp(8))) }
            syncText = text(14f, MUTED).also { addView(it, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10) }) }
        }
        addView(pill)
    }

    private fun tiles(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        weekValue = text(30f, TEXT, bold = true)
        weekSub = text(14f, MUTED)
        topValue = text(22f, TEXT, bold = true)
        topScroller = NameScroller(topValue)
        topSub = text(14f, MUTED)
        gamesValue = text(30f, TEXT, bold = true)
        gamesSub = text(14f, MUTED)
        bars = WeekBars(context)
        addView(tile("This week", weekValue, weekSub, lead = true), weighted(right = 6))
        addView(tile("Top game this week", topValue, topSub), weighted(left = 6, right = 6))
        addView(tile("Games this week", gamesValue, gamesSub), weighted(left = 6, right = 6))
        addView(tile("Mon to Sun", bars, null), weighted(left = 6))
    }

    private fun tile(label: String, value: View, sub: TextView?, lead: Boolean = false): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = if (lead) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(ACCENT_BG, SURFACE, SURFACE)).apply {
            cornerRadius = dpf(12f); setStroke(dp(1), ACCENT)
        } else rounded(SURFACE, BORDER, 12f)
        setPadding(dp(16), dp(12), dp(16), dp(14))
        addView(text(14f, MUTED).apply { text = label })
        addView(value, LinearLayout.LayoutParams(MATCH, if (value is WeekBars) dp(64) else WRAP).apply { topMargin = dp(4) })
        if (sub != null) addView(sub, lp(top = 2))
    }

    private fun actions(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        firstButton = button("Show phone link") { showQr(tailscale = false) }.also { addView(it) }
        addView(button("Show Tailscale link") { showQr(tailscale = true) }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) })
        addView(button("Pair Android phone") { showPairQr() }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) })
        addView(button("Pair 3DS") { showPair3ds() }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) })
    }

    private fun qrPanel(): View {
        qrView = ImageView(this).apply { setBackgroundColor(Color.WHITE) }
        qrNote = text(18f, TEXT).apply { setLineSpacing(0f, 1.2f) }
        qrPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(RAISED, ACCENT, 16f)
            setPadding(dp(16), dp(16), dp(24), dp(16))
            visibility = View.GONE
            addView(qrView, LinearLayout.LayoutParams(QR_PX, QR_PX))
            addView(qrNote, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(24) })
        }
        return qrPanel
    }

    private fun card(title: String?, vararg body: View, bad: Boolean = false): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        background = focusable(RAISED, if (bad) BAD else BORDER, 12f, bad)
        setPadding(dp(16), dp(12), dp(16), dp(14))
        if (title != null) addView(text(16f, TEXT, bold = true).apply { text = title })
        for (b in body) addView(b, lp(top = 4))
    }

    private fun sourceCard(s: SourceCard): View {
        val title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(16f, TEXT, bold = true).apply { text = s.label; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, WRAP, 1f))
            val (fg, bg) = when (s.ok) { true -> OK to OK_BG; false -> BAD to BAD_BG; null -> MUTED to Color.TRANSPARENT }
            addView(text(12f, fg, bold = true).apply {
                text = s.pill
                background = rounded(bg, fg, 999f)
                setPadding(dp(9), dp(1), dp(9), dp(2))
            }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(8) })
        }
        val views = mutableListOf<View>(title, text(14f, MUTED).apply { text = keepTogether(s.detail) })
        s.error?.let { e -> views += text(14f, BAD).apply { text = keepTogether(e) } }
        s.fix?.let { f -> views += text(14f, TEXT).apply { text = bold("Fix: ", f) } }
        return card(null, *views.toTypedArray(), bad = s.ok == false)
    }

    /** Non-breaking spaces inside a time ("Fri 18 Dec 00:45") and a count ("(16 new)"), so a line wraps only between those pieces. */
    private fun keepTogether(t: String): String = UNBROKEN.replace(t) { it.value.replace(' ', '\u00A0') }

    private fun button(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 16f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFocusable = true
        isClickable = true
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(10), dp(20), dp(11))
        setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(BTN_FG, TEXT)))
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rounded(ACCENT, ACCENT, 999f))
            addState(intArrayOf(android.R.attr.state_focused), rounded(ACCENT, ACCENT, 999f))
            addState(intArrayOf(), rounded(SURFACE, BORDER, 999f))
        }
        setOnClickListener { onClick() }
    }

    private fun heading(t: String) = text(20f, TEXT, bold = true).apply { text = t }

    // ---- QR codes ----

    /** The link for a phone as a QR code for [QR_SECONDS] s. The window is marked secure while it shows (no screenshots or screen capture). */
    private fun showQr(tailscale: Boolean) {
        hideQrNow()
        val lan = lanIp()
        if (!tailscale && lan == null) return showNote("No network address yet.")
        val q = Native.qr(this, if (tailscale) "tailscale" else "report", lan) ?: return showNote("Status unavailable.")
        when (q.optString("error")) {
            "" -> {}
            "tailscale" -> return showNote("On the Mac, run tools/push-secret tailscale.host and enter the SHIELD’s full .ts.net name. Then reopen Playd.")
            "token" -> return showNote("The receiver has no token yet. Open this screen again in a moment.")
            else -> return showNote("The report address is too long for a QR code.")
        }
        val host = q.optString("host")
        val prompt = if (tailscale) "Connect your phone to Tailscale and scan for $host." else "Scan with the phone's camera."
        drawQr(q.getJSONArray("rows"), prompt)
    }

    /**
     * The phone app's pairing link (WP14 part A, `PhonePair`) as a QR code: the LAN address, the Tailscale name when one is set, and the
     * phone-only token, which the receiver accepts only for android sessions. Shown and hidden like the report links.
     */
    private fun showPairQr() {
        hideQrNow()
        val lan = lanIp() ?: return showNote("No network address yet.")
        val q = Native.qr(this, "pair", lan) ?: return showNote("Status unavailable.")
        when (q.optString("error")) {
            "" -> {}
            "token" -> return showNote("The phone token is not made yet. Open this screen again in a moment.")
            else -> return showNote("This network address can't be used for pairing (it must be a private address).")
        }
        drawQr(q.getJSONArray("rows"), "On the phone, install Playd and open it once, then scan this with the camera and open the link in Playd.")
    }

    /**
     * The 3DS uploader's pairing code (WP17): the Rust library makes it (and the 3DS token the first time) and answers the code and the
     * address to type on the 3DS. Text, as the 3DS can't scan; shown while it works, with the window marked secure, like the QR codes.
     */
    private fun showPair3ds() {
        hideQrNow()
        val lan = lanIp() ?: return showNote("No network address yet.")
        val q = Native.qr(this, "3ds", lan) ?: return showNote("Status unavailable.")
        if (q.optString("error") != "") return showNote("This network address can't be used for pairing (it must be a private address).")
        val minutes = q.optInt("minutes", 10)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        showNote("In Playd on the 3DS, enter the address ${q.optString("address")} and the code ${q.optString("code")}.\n\nIt works once, for $minutes minutes.")
        main.removeCallbacks(hideQr)
        main.postDelayed(hideQr, minutes * 60_000L)
    }

    /** [rows] are the code's rows of modules, `#` dark and `.` light. */
    private fun drawQr(rows: org.json.JSONArray, prompt: String) {
        val size = rows.length()
        val quiet = 4
        val n = size + 2 * quiet
        val scale = QR_PX / n
        val px = IntArray(n * scale * n * scale) { Color.WHITE }
        val w = n * scale
        for (y in 0 until size) {
            val row = rows.getString(y)
            for (x in 0 until size) if (row[x] == '#') {
                for (dy in 0 until scale) for (dx in 0 until scale) px[((y + quiet) * scale + dy) * w + (x + quiet) * scale + dx] = Color.BLACK
            }
        }
        qrView.setImageBitmap(Bitmap.createBitmap(px, w, w, Bitmap.Config.ARGB_8888))
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        qrView.visibility = View.VISIBLE
        showNote("$prompt\n\nHides in $QR_SECONDS seconds.")
        main.removeCallbacks(hideQr)
        main.postDelayed(hideQr, QR_SECONDS * 1000L)
    }

    private fun showNote(message: String) {
        qrNote.text = message
        qrPanel.visibility = View.VISIBLE
        // At 960 × 540 dp the panel can end below the screen (more so with the attention banner); bring all of it into view.
        reveal(qrPanel, immediate = false)
    }

    private fun hideQrNow() {
        main.removeCallbacks(hideQr)
        qrView.setImageDrawable(null)
        qrView.visibility = View.GONE
        qrPanel.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // The page gets shorter, so the scroll position can move; keep whatever the remote has focused on screen.
        currentFocus?.let { reveal(it, immediate = true) }
    }

    /** Scrolls [v] fully into view once the pending layout is done (its size and position are only right after it). */
    private fun reveal(v: View, immediate: Boolean) {
        v.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                v.viewTreeObserver.removeOnPreDrawListener(this)
                if (v.isShown) v.requestRectangleOnScreen(Rect(0, 0, v.width, v.height), immediate)
                return true
            }
        })
    }

    // Leaving the screen ends it and its :ui process, so the UI's ~100 MB is returned instead of sitting cached.
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) finish() }
    override fun onDestroy() { super.onDestroy(); if (isFinishing) android.os.Process.killProcess(android.os.Process.myPid()) }

    // ---- content ----

    private fun show() {
        val ip = lanIp()
        address.text = if (ip == null) "No network address yet" else "Report at http://$ip:${ReceiverService.PORT}/ · open it on a phone with Show phone link"

        val p = CollectJob.pending(this)
        val state = CollectJob.state(this)
        val all = runCatching { Native.status(this, state.optLong("last_start", 0), p?.intervalMillis ?: 0, p?.flexMillis ?: 0) }.getOrNull()
        val status = all?.optJSONObject("status")
        if (status == null) showUnavailable() else showStatus(status)

        jobBody.text = jobText(p, state, all?.optJSONObject("job"))
        shieldBody.text = SpannableStringBuilder().apply {
            val count = all?.takeIf { it.has("observations") && !it.isNull("observations") }?.getLong("observations")
            append(bold("Observations stored ", if (count == null) "–" else "%,d".format(count)))
            append("\n").append(bold("Receiver port ", ReceiverService.PORT.toString()))
            if (BuildConfig.DEBUG) {
                val v = KeystoreSecrets.get(this@MainActivity).get("test.key")
                append("\n").append(muted("[debug] test.key: ${v?.take(2) ?: "not set"}"))
            }
        }
        val log = FileJournal.lines().asReversed().take(LOG_LINES)
        logBody.text = if (log.isEmpty()) "Nothing logged yet" else log.joinToString("\n")
    }

    /** Loading failed: nothing on screen may look current, so the tiles say so and the banner and source cards go. */
    private fun showUnavailable() {
        syncText.text = "Status unavailable"
        syncDot.background = dot(WAITING)
        for (v in listOf(weekValue, gamesValue)) { v.text = "–"; v.setTextColor(MUTED) }
        topScroller.set("Unavailable", scroll = false)
        topValue.setTextColor(MUTED)
        for (v in listOf(weekSub, topSub, gamesSub)) v.text = "Unavailable"
        bars.set(List(7) { 0 }, -1)
        banner.visibility = View.GONE
        sourcesSub.text = "Unavailable"
        sourcesSub.setTextColor(MUTED)
        sourcesGrid.removeAllViews()
        sourceCards.clear()
        sourceKeys = emptyList()
    }

    /** One source's card, as `TvStatus.Source`. */
    private data class SourceCard(val label: String, val pill: String, val ok: Boolean?, val detail: String, val error: String?, val fix: String?)

    private fun org.json.JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key)

    private fun showStatus(s: org.json.JSONObject) {
        syncText.text = s.optString("updated")
        syncDot.background = dot(when (s.optString("state")) { "ready" -> READY; "warning" -> WARNING; else -> WAITING })

        weekValue.text = s.optString("week")
        weekValue.setTextColor(TEXT)
        gamesValue.setTextColor(TEXT)
        val delta = s.optInt("delta")
        weekSub.text = SpannableStringBuilder().apply {
            val trend = s.optString("trend")
            if (trend.isNotEmpty()) {
                append(trend, ForegroundColorSpan(if (delta > 0) UP else DOWN), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(" ")
            }
            append(s.optString("comparison"))
        }
        val topGame = s.text("top_game")
        topScroller.set(topGame ?: "No play yet", scroll = topGame != null)
        topValue.setTextColor(if (topGame == null) MUTED else TEXT)
        topSub.text = if (topGame == null) "Nothing tracked since Monday" else s.optString("top_time")
        gamesValue.text = s.optInt("games").toString()
        val days = s.optInt("days_played")
        gamesSub.text = if (days == 1) "on 1 day" else "on $days days"
        val perDay = s.optJSONArray("per_day")
        bars.set(List(7) { perDay?.optInt(it) ?: 0 }, s.optInt("today"))

        val list = s.optJSONArray("sources") ?: org.json.JSONArray()
        val sources = List(list.length()) { i ->
            val o = list.getJSONObject(i)
            SourceCard(o.optString("label"), o.optString("pill"), if (o.isNull("ok")) null else o.getBoolean("ok"), o.optString("detail"), o.text("error"), o.text("fix"))
        }
        val n = s.optInt("attention")
        banner.visibility = if (n > 0) View.VISIBLE else View.GONE
        val hasFix = sources.any { it.ok == false && it.fix != null }
        banner.text = (if (n == 1) "1 source needs attention" else "$n sources need attention") +
            (if (hasFix) ". The fix is on its card below." else ". See its card below.")
        sourcesSub.text = when {
            sources.isEmpty() -> "No source has run yet"
            n > 0 -> "$n of ${sources.size} need attention"
            sources.all { it.ok == true } -> "All ${sources.size} ok"
            else -> "${sources.count { it.ok == true }} of ${sources.size} ok"
        }
        sourcesSub.setTextColor(if (n > 0) BAD else MUTED)
        showSources(sources)
    }

    /**
     * Updates the source cards when what they say changed. The 5-second refresh must never move the remote's focus: with the same number of
     * sources only the changed cards are swapped, in place; when the number changes the grid is rebuilt and focus goes back to the same index.
     */
    private fun showSources(sources: List<SourceCard>) {
        val keys = sources.map { listOf(it.label, it.pill, it.detail, it.error, it.fix).joinToString("\u0000") }
        if (keys == sourceKeys) return
        val focused = sourceCards.indexOfFirst { it.hasFocus() }
        if (keys.size == sourceKeys.size) {
            for (i in keys.indices) if (keys[i] != sourceKeys[i]) {
                val old = sourceCards[i]
                val row = old.parent as ViewGroup
                val at = row.indexOfChild(old)
                val card = sourceCard(sources[i])
                // Add the new card and give it focus before the old one goes, so focus never falls back to the top of the page.
                row.addView(card, at, old.layoutParams)
                if (i == focused) card.requestFocus()
                row.removeView(old)
                sourceCards[i] = card
            }
        } else {
            sourcesGrid.removeAllViews()
            sourceCards.clear()
            sources.chunked(SOURCE_COLUMNS).forEachIndexed { r, row ->
                // Cards wrap their content and sit at the top of the row, so one tall failing card doesn't stretch its neighbours.
                val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
                for (i in 0 until SOURCE_COLUMNS) {
                    val p = LinearLayout.LayoutParams(0, WRAP, 1f).apply { gravity = Gravity.TOP; if (i > 0) leftMargin = dp(12) }
                    line.addView(row.getOrNull(i)?.let { sourceCard(it).also(sourceCards::add) } ?: View(this), p)
                }
                sourcesGrid.addView(line, lp(top = if (r == 0) 0 else 12))
            }
            if (focused >= 0) sourceCards.getOrNull(minOf(focused, sourceCards.size - 1))?.requestFocus()
        }
        sourceKeys = keys
    }

    /** The periodic job from JobScheduler and `collect.json`; [job] is the library's wording of its times (`Fmt.dateTime`, `ago`, `clock`). */
    private fun jobText(p: android.app.job.JobInfo?, state: org.json.JSONObject, job: org.json.JSONObject?): CharSequence {
        if (p == null) return SpannableStringBuilder().append("Not scheduled", ForegroundColorSpan(BAD), 0)
        val out = SpannableStringBuilder()
        out.append(bold("Every ", "${p.intervalMillis / 60000} min (flex ${p.flexMillis / 60000})" + if (p.isPersisted) ", kept across restarts" else ""))
        if (job != null) {
            out.append("\n").append(bold("Last started ", job.optString("last")))
            out.append("\n").append(bold("Next about ", job.optString("next_from") + " to " + job.optString("next_to")))
        } else if (state.optLong("last_start", 0) > 0) {
            out.append("\n").append(muted("Last started: unavailable"))
        } else out.append("\n").append(muted("Not run since install"))
        val d = state.optInt("deferrals", 0)
        if (d > 0) out.append("\n").append(muted("Waiting for audio to stop: deferred $d time" + (if (d == 1) "" else "s") + " in a row"))
        return out
    }

    private fun lanIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }

    // ---- small helpers ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun text(sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun rounded(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpf(radiusDp)
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    /**
     * A card background that shows the remote's focus as a lighter fill and a 2 dp outline, so focus doesn't rely on colour alone. The outline
     * is the accent, or red on a failing card ([bad]), which keeps the failure visible while focused.
     */
    private fun focusable(fill: Int, stroke: Int, radiusDp: Float, bad: Boolean = false): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(FOCUSED); cornerRadius = dpf(radiusDp); setStroke(dp(2), if (bad) BAD else ACCENT)
        })
        addState(intArrayOf(), rounded(fill, stroke, radiusDp))
    }

    private fun dot(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** "Label value" with the label in the muted colour and the value in the text colour. */
    private fun bold(label: String, value: String): CharSequence = SpannableStringBuilder().apply {
        append(label, ForegroundColorSpan(MUTED), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        append(value)
    }

    private fun muted(t: String): CharSequence = SpannableStringBuilder().append(t, ForegroundColorSpan(MUTED), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(top) }
    private fun weighted(left: Int = 0, right: Int = 0) = LinearLayout.LayoutParams(0, MATCH, 1f).apply { leftMargin = dp(left); rightMargin = dp(right) }

    /**
     * A long game name in a one-line tile: when it doesn't fit, it shows the start for [HOLD_START_MS], scrolls at a constant [SCROLL_DP_PER_S]
     * to the end, waits [HOLD_END_MS], eases back to the start and repeats; the clipped edges fade, with no "…". A name that fits never moves.
     * Not MARQUEE: that needs focus or selection (the tile isn't focusable) and loops without pauses. The 5-second refresh doesn't restart it
     * while the name is the same; layout changes re-measure it.
     */
    private inner class NameScroller(private val tv: TextView) {
        private var name: CharSequence? = null
        private var scrolls = false
        private var overflow = 0
        private var resumed = false
        private var anim: ValueAnimator? = null

        init {
            tv.setSingleLine(true)   // also scrolls horizontally, so the line is laid out at full width
            tv.ellipsize = null
            tv.isHorizontalFadingEdgeEnabled = true
            tv.setFadingEdgeLength(dp(24))
            tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> remeasure() }
        }

        fun set(text: CharSequence, scroll: Boolean) {
            if (text == name && scroll == scrolls) return
            name = text
            scrolls = scroll
            overflow = 0
            stop()
            tv.text = text
            remeasure()   // a fixed-width TextView may relayout without a layout pass; the listener covers the rest
        }

        fun resume() { resumed = true; remeasure() }
        fun pause() { resumed = false; stop() }

        private fun remeasure() {
            val layout = tv.layout
            val room = tv.width - tv.totalPaddingLeft - tv.totalPaddingRight
            val o = if (!scrolls || layout == null || room <= 0) 0 else (ceil(layout.getLineWidth(0)).toInt() - room).coerceAtLeast(0)
            val run = o > 0 && resumed
            if (o == overflow && (anim != null) == run) return
            overflow = o
            stop()
            if (run) start()
        }

        private fun start() {
            val px = overflow.toFloat()
            val travel = (px / (SCROLL_DP_PER_S * resources.displayMetrics.density) * 1000).toLong().coerceAtLeast(1)
            val total = HOLD_START_MS + travel + HOLD_END_MS + BACK_MS
            anim = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
                duration = total
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    val x = when {
                        t < HOLD_START_MS -> 0f
                        t < HOLD_START_MS + travel -> px * (t - HOLD_START_MS) / travel
                        t < HOLD_START_MS + travel + HOLD_END_MS -> px
                        else -> px * (1 + cos(PI * (t - HOLD_START_MS - travel - HOLD_END_MS) / BACK_MS).toFloat()) / 2
                    }
                    tv.scrollTo(x.toInt(), 0)
                }
                start()
            }
        }

        private fun stop() {
            anim?.cancel()
            anim = null
            tv.scrollTo(0, 0)
        }
    }

    /** This week as seven bars, Monday first, today in the accent colour (the report's week timeline in miniature). */
    private class WeekBars(c: Context) : View(c) {
        private var minutes: List<Int> = List(7) { 0 }
        private var today = -1
        private val d = c.resources.displayMetrics.density
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, c.resources.displayMetrics) }
        private val r = RectF()

        fun set(perDay: List<Int>, todayIndex: Int) {
            if (perDay == minutes && todayIndex == today) return
            minutes = perDay; today = todayIndex; invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val labelH = label.textSize + 4 * d
            val h = height - labelH
            val slot = width / 7f
            val w = minOf(slot * 0.56f, 18 * d)
            val max = maxOf(minutes.maxOrNull() ?: 0, 1)
            for (i in 0 until 7) {
                val cx = slot * i + slot / 2
                val m = minutes.getOrElse(i) { 0 }
                val bh = if (m <= 0) 3 * d else maxOf(4 * d, h * m / max)
                r.set(cx - w / 2, h - bh, cx + w / 2, h)
                bar.color = when { m <= 0 -> BORDER; i == today -> ACCENT; i > today -> MUTED; else -> ACCENT_DIM }
                canvas.drawRoundRect(r, 3 * d, 3 * d, bar)
                label.color = if (i == today) TEXT else MUTED
                label.isFakeBoldText = i == today
                canvas.drawText(dayLetter(i), cx, height - 2 * d, label)
            }
        }

        private fun dayLetter(i: Int) = "MTWTFSS"[i].toString()
    }

    private companion object {
        // The report's dark theme (the report's CSS, Hero.kt's sync dot, Overview.kt's trend colours): the TV is always dark.
        val BG = Color.parseColor("#151418")
        val SURFACE = Color.parseColor("#0f0e11")
        val RAISED = Color.parseColor("#1b1a1f")
        val TEXT = Color.parseColor("#fcfbfe")
        val MUTED = Color.parseColor("#a3a1a9")
        val BORDER = Color.parseColor("#2f2d33")
        val ACCENT = Color.parseColor("#a08efe")
        val ACCENT_DIM = Color.parseColor("#6a5cb0")
        val ACCENT_BG = Color.parseColor("#241a4a")
        val BTN_FG = Color.parseColor("#0f0e11")
        val OK = Color.parseColor("#64c094")
        val OK_BG = Color.parseColor("#0f2a1e")
        val BAD = Color.parseColor("#f0877f")
        val BAD_BG = Color.parseColor("#2a1213")
        val UP = Color.parseColor("#7eddb6")
        val DOWN = Color.parseColor("#ff94a1")
        val READY = Color.parseColor("#73dbb8")
        val WARNING = Color.parseColor("#ff9568")
        val WAITING = Color.parseColor("#aaaaaa")
        val FOCUSED = Color.parseColor("#25232b")
        val UNBROKEN = Regex("""\b[A-Z][a-z]{2} \d{1,2} [A-Z][a-z]{2} \d{2}:\d{2}|\(\d+ new\)""")
        const val FOCUS_MARGIN = 48
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val QR_PX = 440
        const val QR_SECONDS = 60
        const val HOLD_START_MS = 3000L
        const val HOLD_END_MS = 2000L
        const val BACK_MS = 600L
        const val SCROLL_DP_PER_S = 50f
        const val SOURCE_COLUMNS = 3
        const val LOG_LINES = 14
    }
}
