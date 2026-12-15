package io.github.robhannan.playtracker.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class RequestHead(val method: String, val target: String, val headers: Map<String, String>) {
    val path: String get() = target.substringBefore('?')
}

class Response(val status: Int, val body: String) {
    fun serialize(): ByteArray {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${reason(status)}\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        return head.toByteArray(Charsets.US_ASCII) + bytes
    }

    private fun reason(s: Int) = when (s) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 408 -> "Request Timeout"
        411 -> "Length Required"; 413 -> "Payload Too Large"; 500 -> "Internal Server Error"
        else -> "Error"
    }
}

/** The receiver's request handling (4.4), on plain streams so it is tested on the Mac. */
object ReceiverLogic {
    const val MAX_HEAD = 16 * 1024
    const val MAX_HEADERS = 64
    const val MAX_BODY = 1024 * 1024

    fun bearer(header: String?): String? {
        val h = header?.trim() ?: return null
        if (h.length < 8 || !h.substring(0, 7).equals("Bearer ", ignoreCase = true)) return null
        return h.substring(7).trim().ifEmpty { null }
    }

    /** Constant time for any given token: both sides are hashed first so length does not leak either. */
    fun tokenMatches(expected: String?, given: String?): Boolean {
        if (expected.isNullOrEmpty() || given == null) return false
        val md = MessageDigest.getInstance("SHA-256")
        val a = md.digest(expected.toByteArray(Charsets.UTF_8))
        val b = md.digest(given.toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(a, b)
    }

    /** Reads the request line and headers; null when malformed or over the limits. */
    fun readHead(input: InputStream): RequestHead? {
        val buf = ByteArrayOutputStream()
        var win = 0
        while (true) {
            val b = input.read()
            if (b < 0 || buf.size() >= MAX_HEAD) return null
            buf.write(b)
            win = (win shl 8) or b
            if (win == 0x0D0A0D0A || (win and 0xFFFF) == 0x0A0A) break
        }
        val lines = String(buf.toByteArray(), Charsets.ISO_8859_1).split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.size > MAX_HEADERS + 1) return null
        val parts = lines[0].split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i <= 0) return null
            headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return RequestHead(parts[0], parts[1], headers)
    }

    /**
     * Handles one request. [token] supplies the current receiver token (null if none yet); [sink] stores observations.
     * Anything unknown is 404; auth is checked before the body is read.
     */
    fun handle(input: InputStream, token: () -> String?, sink: (List<Observation>) -> IngestResult): Response {
        val head = try {
            readHead(input)
        } catch (e: IOException) {
            null
        } ?: return Response(400, """{"error":"bad request"}""")

        if (head.method == "GET" && head.path == "/v1/health") return Response(200, """{"ok":true}""")
        if (!(head.method == "POST" && head.path == "/v1/observations")) return Response(404, """{"error":"not found"}""")

        if (!tokenMatches(token(), bearer(head.headers["authorization"]))) {
            return Response(401, """{"error":"unauthorized"}""")
        }
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > MAX_BODY) return Response(413, """{"error":"body too large"}""")

        val body = ByteArray(length.toInt())
        var off = 0
        try {
            while (off < body.size) {
                val n = input.read(body, off, body.size - off)
                if (n < 0) return Response(400, """{"error":"truncated body"}""")
                off += n
            }
        } catch (e: IOException) {
            return Response(408, """{"error":"read failed"}""")
        }
        val list = try {
            Observation.parseArray(String(body, Charsets.UTF_8), forReceiver = true)
        } catch (e: InvalidObservation) {
            return Response(400, org.json.JSONObject().put("error", e.message).toString())
        }
        return try {
            val r = sink(list)
            Response(200, """{"stored":${r.stored},"duplicates":${r.duplicates}}""")
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }
}
