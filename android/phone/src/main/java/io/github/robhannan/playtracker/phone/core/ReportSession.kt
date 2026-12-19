package io.github.robhannan.playtracker.phone.core

import java.net.URI

/**
 * The report screen's sign-in through the pairing: `POST /v1/report-session` with the phone token (the SHIELD's `ReceiverLogic.reportSession`)
 * answers the report's session cookie value, which the screen puts in its WebView's cookie store for that receiver. Tried on each opening at the
 * pairing's receivers in order (LAN, then Tailscale), so the screen uses whichever one is reachable from where the phone is.
 *
 * The cookie value is derived from the receiver token on the SHIELD; the phone never sees the receiver token, and logs neither.
 */
object ReportSession {
    const val PATH = "/v1/report-session"
    const val COOKIE = "pt_session"

    /** What the receiver answered: the cookie for [origin]'s report. */
    data class Session(val origin: String, val value: String, val maxAge: Int) {
        /** For `CookieManager.setCookie(origin, …)`: the same attributes the report link's 303 sets. */
        val setCookie: String get() = "$COOKIE=$value; Path=/; HttpOnly; SameSite=Lax; Max-Age=$maxAge"
    }

    sealed class Outcome {
        data class Signed(val session: Session) : Outcome()
        /** A receiver answered 401: the phone token is not (or no longer) the SHIELD's, so the phone has to be paired again. */
        data class Refused(val origin: String) : Outcome()
        /** No receiver answered at all. */
        object Unreachable : Outcome()
        /** A receiver answered something else (an older SHIELD app without the route answers 404). */
        data class Failed(val origin: String, val status: Int) : Outcome()
    }

    private val VALUE = Regex("[0-9a-f]{64}")

    /** The session in a 200 body from [origin], or null unless it is exactly the expected shape. */
    fun parse(origin: String, body: String): Session? = try {
        val o = org.json.JSONObject(body)
        val v = o.optStr("session")
        val age = o.opt("max_age") as? Int
        if (o.optStr("cookie") != COOKIE || v == null || !VALUE.matches(v) || age == null || age <= 0) null else Session(origin, v, age)
    } catch (e: org.json.JSONException) {
        null
    }

    /** Asks the pairing's receivers in order; the first that answers decides. [post] is a body-less POST with the phone token, null when nothing answered. */
    fun open(pairing: Pairing, post: (url: String) -> HttpResult?): Outcome {
        for (origin in pairing.urls) {
            val r = post("$origin$PATH") ?: continue
            return when (r.status) {
                200 -> parse(origin, r.body)?.let { Outcome.Signed(it) } ?: Outcome.Failed(origin, 200)
                401 -> Outcome.Refused(origin)
                else -> Outcome.Failed(origin, r.status)
            }
        }
        return Outcome.Unreachable
    }

    /** True when [url] is on [origin] (scheme, host and port all equal), so the report screen keeps it; anything else opens in the browser. */
    fun sameOrigin(origin: String, url: String): Boolean {
        val u = try { URI(url) } catch (e: Exception) { return false }
        return u.scheme == "http" && u.rawUserInfo == null && "http://${u.rawAuthority}" == origin
    }
}
