// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import org.json.JSONException
import org.json.JSONObject

/**
 * `POST /v1/ea-session` (the phone app's EA sign-in, sent with the phone-only token): the body is the accounts.ea.com cookies as a JSON object of
 * strings (`sid`, `remid`, `_nx_mpcid`; `sid` or `remid` required). [accept] checks the shape, then tries the cookies once at EA's token endpoint
 * (the same read-only call each collect run makes) and returns the jar to store, with any cookie EA rotated in that reply. Nothing is stored
 * unless EA gave a token. The cookies are never echoed, logged or put in an error.
 */
object EaSignIn {
    const val PATH = "/v1/ea-session"
    /** The help page the report's "Sign in to EA" button opens; the phone app's report screen catches it and opens its sign-in screen instead. */
    const val PAGE = "/ea-signin"
    const val MAX_BODY = 4 * 1024
    private val NAMES = setOf("sid", "remid", "_nx_mpcid")

    /** The jar in [body], or [InvalidObservation] when it is not exactly the expected shape. */
    fun parse(body: String): JSONObject {
        val o = try { JSONObject(body) } catch (_: JSONException) { throw InvalidObservation("body must be a JSON object") }
        val jar = JSONObject()
        for (k in o.keys()) {
            if (k !in NAMES) throw InvalidObservation("unknown field")
            val v = o.opt(k) as? String ?: throw InvalidObservation("cookie values must be strings")
            if (v.isNotEmpty()) jar.put(k, v)
        }
        if (EaSource.cookieHeader(jar) == null) throw InvalidObservation("sid or remid is required, as plain cookie values")
        return jar
    }

    /** The jar to store. [InvalidObservation] for a bad body; [SourceException] when EA refuses it ([EaSource.LOGIN]) or cannot be reached. */
    fun accept(body: String, ctx: SourceContext): JSONObject = EaSource().exchange(ctx, parse(body)).second

    /** Status and JSON body for the receiver's answer to an [accept] that threw [e]. Never carries the cookies. */
    fun refusal(e: SourceException): Pair<Int, String> =
        if (e.message == EaSource.LOGIN) 422 to """{"error":"EA did not accept this sign-in"}"""
        else 502 to JSONObject().put("error", e.message ?: "EA could not be reached").toString()
}
