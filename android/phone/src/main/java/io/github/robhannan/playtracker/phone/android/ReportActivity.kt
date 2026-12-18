package io.github.robhannan.playtracker.phone.android

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.robhannan.playtracker.phone.core.ReportLink

/**
 * The report as an app: its own launcher icon ("Playd", adaptive, with a themed variant) opening the SHIELD's report full screen in a WebView. The
 * browser route needs HTTPS to install properly (WP9, "Installable report"); this does not.
 *
 * Sign-in is the report's own: the user pastes the link from the TV's "Show Tailscale link" (or "Show phone link") QR code, the WebView loads it
 * once and the receiver sets its session cookie (30 days) in the WebView's cookie store. Only the origin is kept (`files/report-origin.txt`); the
 * token is never stored, logged or shown. A 401 from the report brings the sign-in panel back.
 *
 * The WebView stays on that one origin: any other address (store pages, SteamGridDB) opens in the browser. JavaScript is on (the report's scripts);
 * file and content access are off; no JavaScript interface is added.
 */
class ReportActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var signIn: View
    private lateinit var paste: EditText
    private lateinit var signInNote: TextView
    private lateinit var retry: Button
    private var origin: String? = null
    private var pausedAt = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)   // the report has its own header
        origin = Store.reportOrigin(this)
        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            setBackgroundColor(pageBackground)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            webViewClient = Client()
        }
        signIn = signInPanel()
        val root = FrameLayout(this).apply {
            setBackgroundColor(pageBackground)
            addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(signIn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // Edge to edge is enforced from targetSdk 35 on Android 15+: keep the page clear of the status and navigation bars and the keyboard.
            // (Android 10 is not edge to edge here, and its insets API is older: nothing to do there.)
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        val o = origin
        when {
            o == null -> showSignIn(null)
            savedInstanceState != null && web.restoreState(savedInstanceState) != null -> showPage()
            else -> { showPage(); web.loadUrl("$o/") }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        pausedAt = SystemClock.elapsedRealtime()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        // Back after a while: show today's numbers, not the ones from when the app was last opened.
        if (pausedAt != 0L && SystemClock.elapsedRealtime() - pausedAt > RELOAD_AFTER_MS && signIn.visibility != View.VISIBLE) web.reload()
    }

    // Android 10 to 12 only: from 13 the OnBackInvokedCallback registered in onCreate handles back, gestures included.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Below API 33 only.")
    override fun onBackPressed() = back()

    private fun back() {
        if (signIn.visibility != View.VISIBLE && web.canGoBack()) web.goBack() else finish()
    }

    private fun showPage() { signIn.visibility = View.GONE; web.visibility = View.VISIBLE }

    private fun showSignIn(note: String?, offline: Boolean = false) {
        signInNote.text = note ?: ""
        signInNote.visibility = if (note == null) View.GONE else View.VISIBLE
        retry.visibility = if (offline) View.VISIBLE else View.GONE
        signIn.visibility = View.VISIBLE
        web.visibility = View.INVISIBLE
    }

    private fun signInPanel(): View {
        val pad = (24 * resources.displayMetrics.density).toInt()
        signInNote = TextView(this).apply { textSize = 14f }
        paste = EditText(this).apply {
            hint = "Paste the report link"
            // No suggestions and no learning: the link holds the token.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, action, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (action == EditorInfo.IME_ACTION_GO || enter) { submit(); true } else false
            }
        }
        val go = Button(this).apply { text = "Sign in"; setOnClickListener { submit() } }
        retry = Button(this).apply { text = "Try again"; setOnClickListener { origin?.let { o -> showPage(); web.loadUrl("$o/") } } }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(pageBackground)
            addView(TextView(context).apply { text = "Sign in to Playd"; textSize = 24f })
            addView(signInNote)
            addView(retry)
            addView(TextView(context).apply {
                textSize = 15f; setPadding(0, pad / 2, 0, pad / 2)
                text = "On the TV, open Playd and choose Show Tailscale link (works away from home) or Show phone link (home network only). " +
                    "Scan the code with the camera, copy the link instead of opening it, and paste it here. The sign-in lasts 30 days."
            })
            addView(paste)
            addView(go)
        }
    }

    private fun submit() {
        val link = paste.text.toString()
        paste.setText("")
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(paste.windowToken, 0)
        signInWith(link)
    }

    private fun signInWith(link: String) {
        val r = ReportLink.parse(link)
        if (r == null) {
            AlertDialog.Builder(this).setMessage("That is not a Playd report link. On the TV, open Playd and choose Show Tailscale link.").setPositiveButton("OK", null).show()
            return
        }
        Store.saveReportOrigin(this, r.origin)
        origin = r.origin
        Log.add(this, "report signed in at ${r.origin.removePrefix("http://")}")
        showPage()
        web.loadUrl(r.signInUrl)
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val o = origin ?: return true
            val url = request.url.toString()
            if (ReportLink.sameOrigin(o, url)) return false
            if (request.url.scheme == "http" || request.url.scheme == "https") runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            return true
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && response.statusCode == 401) runOnUiThread { showSignIn("The sign-in has expired or the token changed.") }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (request.isForMainFrame) runOnUiThread {
                showSignIn("Could not reach the SHIELD at ${origin?.removePrefix("http://")}. Check Tailscale or Wi-Fi and try again, or sign in with another link.", offline = true)
            }
        }
    }

    /** The report's background (`report_bg` in the SHIELD app's colours) for the bars and before the page paints; the page itself follows the system's dark mode. */
    private val pageBackground: Int
        get() = Color.parseColor(if (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) "#151418" else "#f1eff4")

    companion object {
        private const val RELOAD_AFTER_MS = 10 * 60 * 1000L
    }
}
