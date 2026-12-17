package io.github.robhannan.playtracker.phone.core

/** An HTTP answer: status and body. A request that got no answer (no route, refused, timed out) is null instead. */
data class HttpResult(val status: Int, val body: String)

/** What a send did, for the log and the screen. Never holds the token. */
data class SendOutcome(val sent: Int, val stored: Int, val duplicates: Int, val left: Int, val via: String?, val error: String?) {
    val ok: Boolean get() = error == null

    fun line(gapNote: String?): String {
        val base = when {
            error != null -> "send failed: $error; $left session(s) waiting"
            sent == 0 -> "nothing to send"
            else -> "sent $sent session(s) to $via: stored $stored, duplicates $duplicates" + if (left > 0) "; $left waiting" else ""
        }
        return if (gapNote != null) "$base; $gapNote" else base
    }
}

/**
 * Sending the spool (WP14 A5): only closed sessions, in chunks of [Wire.CHUNK], to the first receiver that answers ([Pairing.urls] in order: LAN, then
 * Tailscale). A session leaves the spool only after a 200 with a `{stored, duplicates}` body; anything else keeps it and stops this send (the next job
 * run retries; there is no retry loop). The dedupe key makes a resend after a lost 200 a harmless duplicate.
 */
object Send {
    fun run(state: PhoneState, pairing: Pairing, post: (url: String, body: String) -> HttpResult?): SendOutcome {
        if (state.spool.isEmpty()) return SendOutcome(0, 0, 0, 0, null, null)
        var sent = 0; var stored = 0; var dups = 0
        var url: String? = null
        while (state.spool.isNotEmpty()) {
            val chunk = state.spool.take(Wire.CHUNK)
            val body = Wire.batch(chunk)
            var answer: HttpResult? = null
            var target: String? = null
            for (u in if (url != null) listOf(url) else pairing.urls) {
                answer = post("$u/v1/observations", body)
                if (answer != null) { target = u; break }
            }
            if (answer == null) return SendOutcome(sent, stored, dups, state.spool.size, url, "receiver not reachable")
            url = target
            val r = if (answer.status == 200) Wire.parseResponse(answer.body) else null
            if (r == null) {
                val why = when (answer.status) {
                    200 -> "unexpected answer"
                    401 -> "HTTP 401: the token was refused; pair the phone again"
                    403 -> "HTTP 403: the receiver refused this batch"
                    else -> "HTTP ${answer.status}"
                }
                return SendOutcome(sent, stored, dups, state.spool.size, url, why)
            }
            state.acknowledge(chunk.map { it.id })
            sent += chunk.size; stored += r.first; dups += r.second
        }
        return SendOutcome(sent, stored, dups, 0, url?.removePrefix("http://"), null)
    }
}
