// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import java.net.URLEncoder

/**
 * The PSN token endpoint call, shared by the PSN source (titles fetch) and the achievements phase (trophy items on runs without the titles list), so the
 * request shape and what counts as "rejected" live in one place. Tokens are never logged or put in an error.
 */
object PsnTokenCall {
    const val AUTH_BASE = "https://ca.account.sony.com/api/authz/v3/oauth"
    const val SCOPE = "psn:mobile.v2.core psn:clientapp"

    // Public client credentials of the PlayStation Android app (client_id:secret), the same for every user; not account secrets.
    private const val BASIC = "Basic MDk1MTUxNTktNzIzNy00MzcwLTliNDAtMzgwNmU2N2MwODkxOnVjUGprYTV0bnRCMktxc1A="

    fun form(vararg kv: Pair<String, String>) = kv.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun refreshBody(refresh: String) = form("refresh_token" to refresh, "grant_type" to "refresh_token", "token_format" to "jwt", "scope" to SCOPE)

    /** The POST to the token endpoint with a form [body]. */
    fun request(body: String) = HttpRequest(
        "$AUTH_BASE/token", method = "POST",
        headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Authorization" to BASIC),
        body = body.toByteArray(Charsets.UTF_8),
    )

    sealed class Reply {
        class Tokens(val tokens: PsnTokens) : Reply()
        /** Sony answered 400..403: the grant (refresh token, code) is no longer good. */
        object Rejected : Reply()
        /** 200 with a body that has no access token. */
        object NotUnderstood : Reply()
        /** Anything else (429, 5xx, network): [result] is the failure for the caller to word. */
        class Failed(val result: HttpResult) : Reply()
    }

    fun interpret(r: HttpResult): Reply = when (r) {
        is HttpResult.Ok -> PsnAuth.parseTokens(r.body)?.let { Reply.Tokens(it) } ?: Reply.NotUnderstood
        is HttpResult.Failure -> if (r.status in 400..403) Reply.Rejected else Reply.Failed(r)
        else -> Reply.Failed(r)
    }
}
