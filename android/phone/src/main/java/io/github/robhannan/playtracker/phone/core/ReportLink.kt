package io.github.robhannan.playtracker.phone.core

import java.net.URI

/**
 * The report sign-in link the SHIELD shows as a QR code ("Show phone link" or "Show Tailscale link", `core/report/ReportLink.kt` in the SHIELD app):
 * `http://<private IPv4 or Tailscale name>:<port>/?t=<64 hex>`. The report screen loads it once so the receiver sets its session cookie in the
 * WebView, then keeps only [origin]; the token itself is never stored, logged or shown by the phone app.
 */
data class ReportLink(val origin: String, val token: String) {
    /** The address the WebView loads once to sign in (the receiver answers 303 to `/` with the cookie). */
    val signInUrl: String get() = "$origin/?t=$token"

    companion object {
        /** The sign-in in [link], or null unless it is exactly such a link with an allowed host (as [PairLink.receiverUrl]). */
        fun parse(link: String): ReportLink? {
            val uri = try { URI(link.trim()) } catch (e: Exception) { return null }
            if (uri.scheme != "http" || uri.rawUserInfo != null || uri.rawFragment != null || uri.rawPath != "/") return null
            val origin = PairLink.receiverUrl("http://${uri.rawAuthority ?: return null}") ?: return null
            val q = uri.rawQuery ?: return null
            if (!q.startsWith("t=")) return null
            val t = q.removePrefix("t=").takeIf { PairLink.TOKEN.matches(it) } ?: return null
            return ReportLink(origin, t)
        }

        /** True when [url] is on [origin] (scheme, host and port all equal), so the report screen keeps it; anything else opens in the browser. */
        fun sameOrigin(origin: String, url: String): Boolean {
            val u = try { URI(url) } catch (e: Exception) { return false }
            return u.scheme == "http" && u.rawUserInfo == null && "http://${u.rawAuthority}" == origin
        }
    }
}
