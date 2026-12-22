// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core

import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

class HttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    /** Minimum gap between requests to the same host; 1000 for unofficial APIs (PSN, Nintendo). */
    val minSpacingMs: Long = 0,
    /** False to get a 3xx back as a [HttpResult.Failure] with its `location` header (PSN's authorize redirect to an app scheme). */
    val followRedirects: Boolean = true,
    /** Connect and read timeout for this request in ms; null for the client's default (10 s connect, 15 s read). */
    val timeoutMs: Int? = null,
)

sealed class HttpResult {
    /** A 2xx response. */
    class Ok(val status: Int, val body: String, val headers: Map<String, String>, val setCookies: List<String> = emptyList()) : HttpResult()

    /** 429; [retryAfterSeconds] is null when the server gave no usable Retry-After. */
    class RateLimited(val retryAfterSeconds: Long?) : HttpResult()

    /** Any other status. The body is capped. */
    class Failure(val status: Int, val body: String, val headers: Map<String, String> = emptyMap()) : HttpResult()

    /** No response: DNS, connect, timeout, TLS. [what] is an exception class name, never a URL. */
    class NetworkError(val what: String) : HttpResult()
}

interface Http {
    fun request(req: HttpRequest): HttpResult
}

/** Retry-After as delta-seconds or an HTTP date; null when absent or unparseable. Never negative. */
fun parseRetryAfter(value: String?, now: Instant = Instant.now()): Long? {
    val v = value?.trim().orEmpty()
    if (v.isEmpty()) return null
    v.toLongOrNull()?.let { return maxOf(0L, it) }
    return try {
        val at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        maxOf(0L, at.epochSecond - now.epochSecond)
    } catch (e: DateTimeParseException) {
        null
    }
}
