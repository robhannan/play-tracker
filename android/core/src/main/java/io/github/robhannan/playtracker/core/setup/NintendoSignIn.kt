// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.setup

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.InvalidObservation
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * The Nintendo Account sign-in for Parental Controls, as `tools/auth-nintendo.ts` start/finish does it, from Settings: PKCE with the Parental
 * Controls app's client id. [start] makes no request: it answers the authorize address and keeps the verifier and state on the SHIELD (in memory,
 * [MAX_AGE]). The user signs in on Nintendo's page and pastes the Select this account button's link (`npf54789befb391a838://auth#…`); [code] checks
 * its state and [exchange] trades the code for the session token (about 2 years), which goes into `nintendo.session`. Errors never quote the link,
 * the code or the token.
 */
object NintendoSignIn {
    const val KEY = "nintendo.session"
    private const val CLIENT_ID = "54789befb391a838"
    const val REDIRECT_URI = "npf$CLIENT_ID://auth"
    private const val NA = "https://accounts.nintendo.com/connect/1.0.0"
    val MAX_AGE: Duration = Duration.ofMinutes(15)
    private val SCOPE = listOf(
        "openid", "user", "user.mii", "moonUser:administration", "moonDevice:create", "moonOwnedDevice:administration",
        "moonParentalControlSetting", "moonParentalControlSetting:update", "moonParentalControlSettingState",
        "moonPairingState", "moonSmartDevice:administration", "moonDailySummary", "moonMonthlySummary",
    ).joinToString(" ")

    class Pending(val verifier: String, val state: String, val url: String, val at: Instant)

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun start(random: SecureRandom, now: Instant): Pending {
        val verifier = b64(ByteArray(32).also(random::nextBytes))
        val state = b64(ByteArray(32).also(random::nextBytes))
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val q = linkedMapOf(
            "state" to state, "redirect_uri" to REDIRECT_URI, "client_id" to CLIENT_ID, "scope" to SCOPE,
            "response_type" to "session_token_code", "session_token_code_challenge" to challenge,
            "session_token_code_challenge_method" to "S256", "theme" to "login_form",
        ).entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        return Pending(verifier, state, "$NA/authorize?$q", now)
    }

    /** The session_token_code in a pasted Select this account link, after checking it belongs to [p] and [p] is recent. */
    fun code(link: String, p: Pending, now: Instant): String {
        if (Duration.between(p.at, now) > MAX_AGE) throw InvalidObservation("That Nintendo sign-in is too old: start it again")
        val u = try { URI(link.trim()) } catch (_: Exception) { throw InvalidObservation("That is not the Select this account link") }
        if (!link.trim().startsWith("$REDIRECT_URI#")) throw InvalidObservation("That is not the Select this account link (it starts $REDIRECT_URI#)")
        val params = (u.rawFragment ?: "").split('&').mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else URLDecoder.decode(kv.substring(0, i), "UTF-8") to URLDecoder.decode(kv.substring(i + 1), "UTF-8")
        }.toMap()
        if (params["state"] != p.state) throw InvalidObservation("That link is from another sign-in: start it again and use the new link")
        return params["session_token_code"]?.takeIf { it.isNotEmpty() } ?: throw InvalidObservation("That link has no sign-in code: copy the button's link, not the page address")
    }

    /** POSTs the code and verifier to Nintendo's session_token endpoint (read-only sign-in step) and returns the session token. */
    fun exchange(http: Http, code: String, verifier: String): String {
        val form = "client_id=${enc(CLIENT_ID)}&session_token_code=${enc(code)}&session_token_code_verifier=${enc(verifier)}"
        val r = http.request(HttpRequest(
            "$NA/api/session_token", method = "POST",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json", "User-Agent" to "NASDKAPI; Android"),
            body = form.toByteArray(Charsets.UTF_8), minSpacingMs = 1100, followRedirects = false, timeoutMs = 8000,
        ))
        val body = when (r) {
            is HttpResult.Ok -> r.body
            is HttpResult.Failure -> throw InvalidObservation("Nintendo did not accept that link (HTTP ${r.status}); it can be used only once, so start again")
            is HttpResult.RateLimited -> throw InvalidObservation("Nintendo is rate limiting; try again in a minute")
            is HttpResult.NetworkError -> throw InvalidObservation("Playd could not reach Nintendo (${r.what})")
        }
        val token = try { JSONObject(body).opt("session_token") as? String } catch (_: JSONException) { null }
        return token?.takeIf { it.length in 16..8192 && it.all { c -> c in '!'..'~' } } ?: throw InvalidObservation("Nintendo's answer had no session token; start again")
    }
}
