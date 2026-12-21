package io.github.robhannan.playtracker.phone.core

import java.net.URI

/**
 * The EA app sign-in for the SHIELD's EA source (`android/EaSignInActivity.kt`). The report's Settings button links to [PAGE] on the receiver; the report
 * screen catches that address and opens the sign-in screen. There the user signs in on EA's own page; when EA sends the browser on to www.ea.com
 * ([finished]) the screen reads the accounts.ea.com cookies ([cookies]: `sid`, `remid`, `_nx_mpcid`) and sends them as JSON with the phone token to
 * `POST /v1/ea-session` ([send]), which tries them once with EA and keeps them on the SHIELD. They are never shown, logged or kept on the phone.
 */
object EaSignIn {
    /** The receiver page the report's button opens (the SHIELD's `EaSignIn.PAGE`). */
    const val PAGE = "/ea-signin"
    const val PATH = "/v1/ea-session"
    /** EA's own sign-in for its web app; it ends with a redirect to www.ea.com. */
    const val SIGN_IN_URL = "https://accounts.ea.com/connect/auth?client_id=DX_DROP_JS_WEB_APP&response_type=token&redirect_uri=https%3A%2F%2Fwww.ea.com%2Fstatic-pages%2Fauth.html"
    /** The address whose cookies hold the sign-in (`CookieManager.getCookie` returns HttpOnly ones too). */
    const val COOKIE_URL = "https://accounts.ea.com/connect/auth"
    private val NAMES = listOf("sid", "remid", "_nx_mpcid")

    /** True when the report screen should open the sign-in screen for [url]: [PAGE] on the report's own [origin]. */
    fun isSignInLink(origin: String, url: String): Boolean {
        if (!ReportSession.sameOrigin(origin, url)) return false
        val u = try { URI(url) } catch (e: Exception) { return false }
        return u.rawPath == PAGE
    }

    /** True once EA has sent the sign-in on to www.ea.com, so the cookies are set. */
    fun finished(url: String): Boolean = try { URI(url).let { it.scheme == "https" && it.host == "www.ea.com" } } catch (e: Exception) { false }

    /** The sign-in screen stays on https (EA's page and the account providers it offers: Google, Apple, Xbox and so on). */
    fun allowed(url: String): Boolean = try { URI(url).scheme == "https" } catch (e: Exception) { false }

    /** The sign-in cookies from a `Cookie`-style list (`a=b; c=d`) as the JSON body, or null without `sid` or `remid`. */
    fun cookies(header: String?): String? {
        val found = LinkedHashMap<String, String>()
        for (part in header.orEmpty().split(';')) {
            val eq = part.indexOf('=')
            if (eq < 0) continue
            val k = part.substring(0, eq).trim()
            val v = part.substring(eq + 1).trim()
            if (k in NAMES && v.isNotEmpty() && v.all { it in '!'..'~' && it != ';' && it != ',' && it != '"' && it != '\\' }) found.putIfAbsent(k, v)
        }
        if (!found.containsKey("sid") && !found.containsKey("remid")) return null
        val o = org.json.JSONObject()
        for (n in NAMES) found[n]?.let { o.put(n, it) }
        return o.toString()
    }

    sealed class Outcome(val heading: String, val text: String) {
        object Stored : Outcome("Signed in to EA", "The SHIELD will bring in your EA app playtime within a few minutes, then every hour.")
        object Refused : Outcome("EA didn't accept the sign-in", "Try signing in again. If it keeps failing, use swift tools/auth-ea.swift on the Mac.")
        object Unpaired : Outcome("Pair this phone again", "The SHIELD did not accept this phone's pairing. Open phone tracking and pair it again.")
        object Unreachable : Outcome("Could not reach the SHIELD", "Check Wi-Fi, or that Tailscale is on, and try again.")
        data class Failed(val status: Int) : Outcome(
            "Could not save the sign-in",
            when (status) {
                404 -> "The SHIELD's Playd app needs updating (it does not know EA sign-in yet)."
                502 -> "The SHIELD could not reach EA. Try again in a moment."
                else -> "The SHIELD answered HTTP $status."
            },
        )
    }

    /** Sends [body] to the pairing's receivers in order (as [ReportSession.open]); the first that answers decides. [post] returns null when nothing answered. */
    fun send(pairing: Pairing, body: String, post: (url: String, body: String) -> HttpResult?): Outcome {
        for (origin in pairing.urls) {
            val r = post("$origin$PATH", body) ?: continue
            return when (r.status) {
                200 -> Outcome.Stored
                422 -> Outcome.Refused
                401 -> Outcome.Unpaired
                else -> Outcome.Failed(r.status)
            }
        }
        return Outcome.Unreachable
    }
}
