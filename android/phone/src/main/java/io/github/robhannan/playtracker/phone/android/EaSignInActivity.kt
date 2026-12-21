package io.github.robhannan.playtracker.phone.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.robhannan.playtracker.phone.core.EaSignIn

/**
 * Sign in to EA for the SHIELD's EA source ([EaSignIn]), opened by the report screen when the report's Settings button links to [EaSignIn.PAGE].
 *
 * Runs in its own process (`:ea` in the manifest) with its own WebView data directory, so EA's cookies never share a store with the report's session
 * cookie and the report screen's WebView. It starts from an empty store, shows EA's own sign-in page, and when EA moves on to www.ea.com reads the
 * accounts.ea.com cookies (CookieManager returns HttpOnly ones), wipes the store, and sends them to the SHIELD with the phone token. Nothing is kept on
 * the phone or logged; the log line says only the outcome.
 */
class EaSignInActivity : Activity() {
    private var web: WebView? = null
    private lateinit var root: FrameLayout
    private lateinit var panel: View
    private lateinit var title: TextView
    private lateinit var note: TextView
    private lateinit var action: Button
    private var captured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        // Before any WebView in this process: a data directory of its own. It throws if one was already made, which only happens on a re-create.
        if (!suffixSet) { runCatching { WebView.setDataDirectorySuffix("ea") }; suffixSet = true }
        panel = panel()
        root = FrameLayout(this).apply {
            addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start() {
        if (SecretStore.pairing(this) == null) {
            showPanel(EaSignIn.Outcome.Unpaired.heading, "Pair this phone with the SHIELD first: on the TV, open Playd and choose Pair Android phone.", "Open phone tracking") { openPhoneApp() }
            return
        }
        captured = false
        wipe()
        web?.let { root.removeView(it); it.destroy() }
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true      // EA's sign-in page needs it
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            webViewClient = Client()
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)   // the account providers EA offers sign in through frames
        web = w
        root.addView(w, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panel.visibility = View.GONE
        w.loadUrl(EaSignIn.SIGN_IN_URL)
    }

    /** EA is done: take the cookies, wipe the store, send them. Once per sign-in. */
    private fun capture() {
        if (captured) return
        captured = true
        val body = EaSignIn.cookies(CookieManager.getInstance().getCookie(EaSignIn.COOKIE_URL))
        web?.stopLoading()
        wipe()
        if (body == null) {
            Log.add(this, "ea sign-in: EA finished without a usable sign-in")
            showPanel("Sign-in not finished", "EA didn't hand over a sign-in Playd can use. Try again, and tick Remember me if EA offers it.", "Try again") { start() }
            return
        }
        val pairing = SecretStore.pairing(this) ?: return start()
        showPanel("Saving the sign-in", "Sending it to ${pairing.describe()}…", null, null)
        Thread({
            val outcome = EaSignIn.send(pairing, body) { url, b -> Http.post(url, b, pairing.token) }
            runOnUiThread { if (!isDestroyed) done(outcome) }
        }, "ea-sign-in").start()
    }

    private fun done(outcome: EaSignIn.Outcome) {
        Log.add(this, "ea sign-in: ${outcome.javaClass.simpleName}" + if (outcome is EaSignIn.Outcome.Failed) " (HTTP ${outcome.status})" else "")
        when (outcome) {
            EaSignIn.Outcome.Stored -> { setResult(RESULT_OK); showPanel(outcome.heading, outcome.text, "Back to the report") { finish() } }
            EaSignIn.Outcome.Unpaired -> showPanel(outcome.heading, outcome.text, "Open phone tracking") { openPhoneApp() }
            else -> showPanel(outcome.heading, outcome.text, "Try again") { start() }
        }
    }

    /** Empties this process's cookie and web storage, so no EA sign-in stays on the phone. */
    private fun wipe() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        web?.clearCache(true)
    }

    private fun openPhoneApp() {
        runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        finish()
    }

    override fun onDestroy() {
        wipe()
        web?.destroy()
        web = null
        super.onDestroy()
    }

    private fun showPanel(heading: String, text: String, button: String?, onClick: (() -> Unit)?) {
        title.text = heading
        note.text = text
        action.text = button ?: ""
        action.visibility = if (button == null) View.GONE else View.VISIBLE
        action.setOnClickListener { onClick?.invoke() }
        web?.visibility = View.INVISIBLE
        panel.visibility = View.VISIBLE
    }

    private fun panel(): View {
        val pad = (24 * resources.displayMetrics.density).toInt()
        title = TextView(this).apply { textSize = 24f }
        note = TextView(this).apply { textSize = 15f; setPadding(0, pad / 2, 0, pad / 2) }
        action = Button(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(title)
            addView(note)
            addView(action)
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (EaSignIn.finished(url)) { capture(); return true }
            return !EaSignIn.allowed(url)
        }

        // Some redirects reach the page without passing shouldOverrideUrlLoading.
        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            if (EaSignIn.finished(url)) capture()
        }
    }

    companion object {
        private var suffixSet = false
    }
}
