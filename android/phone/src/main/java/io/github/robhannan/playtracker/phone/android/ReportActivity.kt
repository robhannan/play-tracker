package io.github.robhannan.playtracker.phone.android

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.Window
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import io.github.robhannan.playtracker.phone.core.EaSignIn
import io.github.robhannan.playtracker.phone.R
import io.github.robhannan.playtracker.phone.core.ReportSession
import io.github.robhannan.playtracker.phone.core.ShareImage

/**
 * The report as an app: its own launcher icon ("Playd", adaptive, with a themed variant) opening the SHIELD's report full screen in a WebView. The
 * browser route needs HTTPS to install properly (WP9, "Installable report"); this does not.
 *
 * Sign-in is the phone's pairing ([ReportSession]): on each opening (and when coming back after [RELOAD_AFTER_MS]) the screen asks the pairing's
 * receivers in order, LAN then Tailscale, for the report's session cookie, puts it in the WebView's cookie store for the one that answered and loads
 * the report there. Nothing to scan or paste; nothing kept but the WebView's cookie. The phone token is sent only in that request's header and the
 * receiver token never reaches the phone. Not paired, or the pairing refused: a panel says to pair, with a button to the phone tracking screen.
 *
 * The WebView stays on that one origin: any other address (store pages, SteamGridDB) opens in the browser. JavaScript is on (the report's scripts);
 * file and content access are off. The page's `confirm`, `alert` and `prompt` show as native dialogs ([Chrome]): a WebView without a
 * WebChromeClient answers them at once (`confirm` is false) and shows nothing.
 *
 * One JavaScript interface, `PlaydApp` ([Bridge]), for the game page's share card: a WebView has neither `navigator.share` nor downloads of a
 * blob, so the page hands the image over to share (the share sheet) or save (Pictures/Playd). It takes only an image ([ShareImage]) and acts only
 * while the WebView shows the report's own origin.
 */
class ReportActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var panel: StatusPanel
    private var origin: String? = null
    private var pausedAt = 0L
    /** One sign-in at a time; a 401 from the page gets one fresh sign-in before the panel shows. */
    private var signingIn = false
    private var retried401 = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)   // the report has its own header
        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            setBackgroundColor(pageBackground)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            webViewClient = Client()
            webChromeClient = Chrome()
            addJavascriptInterface(Bridge(), "PlaydApp")
        }
        panel = StatusPanel(this)
        val root = FrameLayout(this).apply {
            setBackgroundColor(pageBackground)
            addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // Edge to edge is enforced from targetSdk 35 on Android 15+: keep the page clear of the status and navigation bars.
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
        val saved = savedInstanceState?.getString(ORIGIN)
        if (saved != null && web.restoreState(savedInstanceState) != null) { origin = saved; showPage() } else signIn()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
        origin?.let { outState.putString(ORIGIN, it) }
    }

    override fun onPause() {
        super.onPause()
        pausedAt = SystemClock.elapsedRealtime()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        // Back after a while: sign in again (the phone may have moved between home and away) and show today's numbers.
        if (pausedAt != 0L && SystemClock.elapsedRealtime() - pausedAt > RELOAD_AFTER_MS) { retried401 = false; signIn(keepPage = true) }
    }

    @Deprecated("Activity results are enough here: one screen, one answer.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        // A new EA sign-in shows in Settings at once (the SHIELD records it as a good EA run).
        if (requestCode == EA_SIGN_IN && resultCode == RESULT_OK && panel.visibility != View.VISIBLE) web.reload()
    }

    // Android 10 to 12 only: from 13 the OnBackInvokedCallback registered in onCreate handles back, gestures included.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Below API 33 only.")
    override fun onBackPressed() = back()

    private fun back() {
        if (panel.visibility != View.VISIBLE && web.canGoBack()) web.goBack() else finish()
    }

    /**
     * Gets a session from the pairing off the main thread, then loads the report. [keepPage]: reload the page being shown when the receiver is the
     * same one, rather than going back to the front page.
     */
    private fun signIn(keepPage: Boolean = false) {
        if (signingIn) return
        val pairing = SecretStore.pairing(this)
        if (pairing == null) {
            showPanel("Pair this phone first", "Pair this phone with the SHIELD: on the TV, open Playd and choose Pair Android phone. " +
                "The report then opens here with no sign-in.", "Open phone tracking") { openPhoneApp() }
            return
        }
        signingIn = true
        if (panel.visibility == View.VISIBLE || origin == null) showPanel("Opening the report", "Connecting to ${pairing.describe()}…", null, null)
        Thread({
            val outcome = ReportSession.open(pairing) { url -> Http.reportSession(url, pairing.token) }
            runOnUiThread { signingIn = false; if (!isDestroyed) signedIn(outcome, keepPage) }
        }, "report-sign-in").start()
    }

    private fun signedIn(outcome: ReportSession.Outcome, keepPage: Boolean) {
        when (outcome) {
            is ReportSession.Outcome.Signed -> {
                val s = outcome.session
                val cookies = CookieManager.getInstance()
                cookies.setCookie(s.origin, s.setCookie)
                cookies.flush()
                val same = s.origin == origin && web.url?.let { ReportSession.sameOrigin(s.origin, it) } == true
                origin = s.origin
                showPage()
                if (keepPage && same) web.reload() else web.loadUrl("${s.origin}/")
            }
            is ReportSession.Outcome.Refused -> {
                Log.add(this, "report: ${outcome.origin.removePrefix("http://")} refused the pairing")
                showPanel("Pair this phone again", "The SHIELD did not accept this phone's pairing (it may have a new phone code). Open phone tracking and pair it again.",
                    "Open phone tracking") { openPhoneApp() }
            }
            is ReportSession.Outcome.Failed -> {
                Log.add(this, "report: sign-in at ${outcome.origin.removePrefix("http://")} answered HTTP ${outcome.status}")
                showPanel("Could not open the report", "The SHIELD answered HTTP ${outcome.status}. Its Playd app may need updating.", "Try again") { signIn() }
            }
            ReportSession.Outcome.Unreachable -> showPanel(
                "Could not reach the SHIELD",
                "Tried ${SecretStore.pairing(this)?.describe() ?: "the SHIELD"}. Check Wi-Fi, or that Tailscale is on, and try again.", "Try again",
            ) { signIn() }
        }
    }

    private fun openPhoneApp() {
        runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun showPage() { panel.visibility = View.GONE; web.visibility = View.VISIBLE }

    private fun showPanel(heading: String, text: String, button: String?, onClick: (() -> Unit)?) {
        panel.show(heading, text, button, onClick)
        web.visibility = View.INVISIBLE
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val o = origin ?: return true
            val url = request.url.toString()
            // Settings, Accounts, "Sign in to EA": the native sign-in screen (EaSignInActivity), not the receiver's help page for browsers.
            if (EaSignIn.isSignInLink(o, url)) { runCatching { @Suppress("DEPRECATION") startActivityForResult(Intent(this@ReportActivity, EaSignInActivity::class.java), EA_SIGN_IN) }; return true }
            if (ReportSession.sameOrigin(o, url)) return false
            if (request.url.scheme == "http" || request.url.scheme == "https") runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            return true
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // The cookie expired or the receiver token changed: one fresh sign-in, then the panel if the page still says 401.
            if (request.isForMainFrame && response.statusCode == 401) runOnUiThread {
                if (!retried401) { retried401 = true; signIn() }
                else showPanel("Could not open the report", "The report would not accept this phone's session.", "Try again") { retried401 = false; signIn() }
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (request.isForMainFrame) runOnUiThread {
                showPanel("Could not reach the SHIELD", "Lost ${origin?.removePrefix("http://")}. Check Wi-Fi, or that Tailscale is on, and try again.", "Try again") { signIn() }
            }
        }
    }

    /** `window.PlaydApp` in the page (share-card.ts). Called on a WebView thread: the image is checked there, then acted on from the UI thread. */
    private inner class Bridge {
        @JavascriptInterface fun share(data: String?, name: String?, title: String?) = image(data, name) { shareImage(it, title) }
        @JavascriptInterface fun save(data: String?, name: String?) = image(data, name) { saveImage(it) }

        private fun image(data: String?, name: String?, act: (ShareImage.Image) -> Unit) {
            val image = ShareImage.parse(data, name)
            runOnUiThread {
                val o = origin
                val url = web.url
                if (isDestroyed || o == null || url == null || !ReportSession.sameOrigin(o, url)) return@runOnUiThread
                if (image == null) toast("That image can't be shared.") else act(image)
            }
        }
    }

    /** Writes [image] to the share folder (replacing the last one) and opens the share sheet with read access to it alone. */
    private fun shareImage(image: ShareImage.Image, title: String?) {
        Thread({
            val uri = runCatching {
                val dir = ShareFiles.dir(this).apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val file = java.io.File(dir, image.fileName).apply { writeBytes(image.bytes) }
                ShareFiles.uri(this, file)
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (uri == null) { toast("Couldn't share the image."); return@runOnUiThread }
                val send = Intent(Intent.ACTION_SEND).setType(image.mime).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = ClipData.newRawUri(image.fileName, uri)
                title?.take(200)?.let { send.putExtra(Intent.EXTRA_TITLE, it) }
                runCatching { startActivity(Intent.createChooser(send, null)) }.onFailure { toast("No app can share images.") }
            }
        }, "share-image").start()
    }

    /** Saves [image] to Pictures/Playd through MediaStore (no storage permission from Android 10 on). */
    private fun saveImage(image: ShareImage.Image) {
        Thread({
            val ok = runCatching {
                val resolver = contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, image.fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, image.mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Playd")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
                try {
                    resolver.openOutputStream(uri)!!.use { it.write(image.bytes) }
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            }.isSuccess
            runOnUiThread { if (!isDestroyed) toast(if (ok) "Saved to Pictures/Playd" else "Couldn't save the image.") }
        }, "save-image").start()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    /** The page's own dialogs (goals removal, Share's copy fallback). Dismissing one counts as Cancel. */
    private inner class Chrome : WebChromeClient() {
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean = dialog(result) {
            setMessage(message).setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean = dialog(result) {
            setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
        }

        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
            val input = EditText(this@ReportActivity).apply { setText(defaultValue.orEmpty()); setSelectAllOnFocus(true) }
            return dialog(result) {
                setMessage(message).setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
            }
        }

        /** Shows the dialog when the screen can, answering [result] exactly once; otherwise cancels at once. */
        private fun dialog(result: JsResult, build: AlertDialog.Builder.() -> AlertDialog.Builder): Boolean {
            if (isFinishing || isDestroyed) { result.cancel(); return true }
            AlertDialog.Builder(this@ReportActivity).build().setOnCancelListener { result.cancel() }.show()
            return true
        }
    }

    /** The report's background (`report_bg` in the SHIELD app's colours) for the bars and before the page paints; the page itself follows the system's dark mode. */
    private val pageBackground: Int
        get() = getColor(R.color.page)

    companion object {
        private const val RELOAD_AFTER_MS = 10 * 60 * 1000L
        private const val ORIGIN = "report-origin"
        private const val EA_SIGN_IN = 1
    }
}
