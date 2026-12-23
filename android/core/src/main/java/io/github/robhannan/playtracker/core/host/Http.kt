// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.parseRetryAfter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** HttpURLConnection with timeouts, gzip, typed 429, and optional per-host spacing. Errors never carry URLs or bodies of secrets. */
class UrlHttp(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
) : Http {
    private val lastByHost = HashMap<String, Long>()

    override fun request(req: HttpRequest): HttpResult {
        val url = try { URL(req.url) } catch (e: IOException) { return HttpResult.NetworkError("MalformedURL") }
        if (url.protocol != "https" && url.protocol != "http") return HttpResult.NetworkError("BadScheme")
        if (req.minSpacingMs > 0) space(url.host, req.minSpacingMs)
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = req.timeoutMs ?: connectTimeoutMs
                readTimeout = req.timeoutMs ?: readTimeoutMs
                requestMethod = req.method
                instanceFollowRedirects = req.followRedirects
                setRequestProperty("Accept-Encoding", "gzip")
                req.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                req.body?.let { b -> doOutput = true; setFixedLengthStreamingMode(b.size); outputStream.use { it.write(b) } }
            }
            val status = conn.responseCode
            if (req.minSpacingMs > 0) stamp(url.host)
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val gzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
            val body = stream?.let { read(if (gzip) GZIPInputStream(it) else it, if (status in 200..299) MAX_OK else MAX_ERR) } ?: ""
            val h = HashMap<String, String>()
            conn.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) h[k.lowercase()] = v.last() }
            when {
                status in 200..299 -> HttpResult.Ok(status, body, h,
                    conn.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value })
                status == 429 -> HttpResult.RateLimited(parseRetryAfter(conn.getHeaderField("Retry-After")))
                else -> HttpResult.Failure(status, body, h)
            }
        } catch (e: IOException) {
            HttpResult.NetworkError(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun read(input: InputStream, max: Int): String = input.use {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = it.read(buf)
            if (n < 0) break
            out.write(buf, 0, minOf(n, max - out.size()))
        }
        String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun space(host: String, gap: Long) {
        val wait = synchronized(lastByHost) { (lastByHost[host] ?: 0L) + gap - System.currentTimeMillis() }
        if (wait > 0) Thread.sleep(wait)
    }

    private fun stamp(host: String) = synchronized(lastByHost) { lastByHost[host] = System.currentTimeMillis() }

    private companion object {
        const val MAX_OK = 4 * 1024 * 1024
        const val MAX_ERR = 4 * 1024
    }
}
