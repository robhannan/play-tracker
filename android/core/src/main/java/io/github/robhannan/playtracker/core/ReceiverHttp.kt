package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ContinueChoice
import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.ach.AchGpg
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ImageChoice
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.report.WebApp
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.GameKey
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.ResolveAction
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.security.MessageDigest

class RequestHead(val method: String, val target: String, val headers: Map<String, String>) {
    val path: String get() = target.substringBefore('?')
}

class Response(
    val status: Int,
    val body: String,
    val contentType: String = "application/json",
    val headers: List<Pair<String, String>> = emptyList(),
    /** A binary body (an image) instead of [body]. */
    val bytes: ByteArray? = null,
    val cacheControl: String = "no-store",
    /** A streamed body (the backup export): written after the head, with no Content-Length (the connection closes at the end). */
    val stream: ((OutputStream) -> Unit)? = null,
) {
    /** True for [NONE]: the client sent nothing (a browser's idle preconnect), so the connection is closed without a reply. */
    val isNone: Boolean get() = this === NONE

    companion object {
        /** No reply. Answering an idle connection would make a browser that later sends a request on it read that answer. */
        val NONE = Response(0, "")
    }

    private fun head(length: Int?): ByteArray {
        val head = StringBuilder("HTTP/1.1 $status ${reason(status)}\r\nContent-Type: $contentType\r\n")
        if (length != null) head.append("Content-Length: $length\r\n")
        head.append("Cache-Control: $cacheControl\r\nConnection: close\r\n")
        for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        return head.toString().toByteArray(Charsets.US_ASCII)
    }

    /** The whole response in memory (a streamed body is collected, with its length). */
    fun serialize(): ByteArray {
        val bytes = this.bytes ?: stream?.let { s -> ByteArrayOutputStream().also(s).toByteArray() } ?: body.toByteArray(Charsets.UTF_8)
        return head(bytes.size) + bytes
    }

    /** Writes the response to [out]; a streamed body goes out as it is produced, never held whole. */
    fun writeTo(out: OutputStream) {
        val s = stream
        if (s == null) { out.write(serialize()); return }
        out.write(head(null))
        val buffered = java.io.BufferedOutputStream(out, 8192)
        s(buffered)
        buffered.flush()
    }

    private fun reason(s: Int) = when (s) {
        200 -> "OK"; 303 -> "See Other"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 408 -> "Request Timeout"
        411 -> "Length Required"; 413 -> "Payload Too Large"; 500 -> "Internal Server Error"
        else -> "Error"
    }
}

/**
 * The report page and its actions (WP9), supplied by the Android side. [page] renders the page for a CSRF value; [resolve]
 * stores the decisions, rebuilds the derived tables, and returns how many observations it stored (it may throw
 * [InvalidObservation] for a bad request, whose message is shown to the caller).
 */
class WebHooks(
    val page: (csrf: String) -> String,
    val resolve: (List<ResolveAction>) -> Int,
    /** The detail page of the game that source key [KeyRef] belongs to now, for a CSRF value; null when no game has that key. */
    val game: ((key: KeyRef, csrf: String) -> String?)? = null,
    /** `POST /v1/art`: use the platforms' images ([Resolve.ArtChoice.usePlatform]) or SteamGridDB's for the game of these keys; returns how many keys changed. */
    val artChoice: ((Resolve.ArtChoice) -> Int)? = null,
    /** `POST /v1/story`: stores a story-completion decision ([io.github.robhannan.playtracker.core.ach.StoryOverride]) and recomputes that game's result; may throw [InvalidObservation] (a 400 with its message). */
    val storyChoice: ((io.github.robhannan.playtracker.core.ach.StoryOverride) -> Unit)? = null,
    /** `POST /v1/goals`: stores a goal decision ([io.github.robhannan.playtracker.core.goals.GoalDecision]); may throw [InvalidObservation] (a 400 with its message). */
    val goalChoice: ((io.github.robhannan.playtracker.core.goals.GoalDecision) -> Unit)? = null,
    /** `POST /v1/prefs`: stores a rating, favourite or bookmark ([io.github.robhannan.playtracker.core.prefs.PrefDecision]); may throw [InvalidObservation] (a 400 with its message). */
    val prefChoice: ((io.github.robhannan.playtracker.core.prefs.PrefDecision) -> Unit)? = null,
    /** `GET /replay`: the Replay of a year ([ReplayPage]); null asks for the default year. */
    val replay: ((year: Int?) -> String)? = null,
    val replayCover: ((Int) -> Response?)? = null,
    val readIcon: ((String) -> ByteArray?)? = null,
    val achievements: ((KeyRef) -> String?)? = null,
    val gameSearch: ((String) -> String)? = null,
    val wantSearch: ((String) -> List<io.github.robhannan.playtracker.core.igdb.IgdbCandidate>)? = null,
    val continueChoice: ((ContinueChoice) -> Unit)? = null,
    val wantMove: ((WantToPlay.Move) -> Unit)? = null,
    val wantChoice: ((WantToPlay) -> Unit)? = null,
    val storeIcon: ((String, ByteArray) -> Boolean)? = null,
    val discover: ((String) -> String)? = null,
    /** `POST /v1/played/bulk`: "Add played games" (browse, match, save); answers JSON for the page. */
    val bulkPlayed: ((String) -> String)? = null,
    val artOptions: ((Long, ArtRole) -> List<ImageChoice>)? = null,
    /** `POST /v1/setup`: Settings saves one integration value ([io.github.robhannan.playtracker.core.setup.SetupActions.save]); answers JSON for the page. */
    val setup: ((String) -> String)? = null,
    /** `POST /v1/setup/nintendo`: Settings' Nintendo sign-in, start and finish ([io.github.robhannan.playtracker.core.setup.SetupActions.nintendo]). */
    val nintendoSignIn: ((String) -> String)? = null,
    /** `POST /v1/server`: the home server's Settings buttons, a sign-in code or the phone pairing code ([io.github.robhannan.playtracker.core.host.ServerActions]); null on the SHIELD. */
    val server: ((String) -> String)? = null,
    val now: () -> java.time.Instant = { java.time.Instant.now() },
)

/** The receiver's request handling (4.4), on plain streams so it is tested on the Mac. */
object ReceiverLogic {
    const val ICON_PATH = "/v1/android-icon/"
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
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

    /** The phone app's source and platform (WP14 part A). */
    const val PHONE_SOURCE = "android"

    /** What a batch sent with the phone-only token may hold: `android` sessions only (never aliases, art or anything a report action writes). */
    fun phoneMayStore(list: List<Observation>): Boolean = list.all { it.source == PHONE_SOURCE && it.kind == Kind.SESSION }

    /** Reads the request line and headers; null when malformed or over the limits. */
    /** The connection closed or timed out before sending a single byte. */
    class EmptyConnection : IOException("no request")

    fun readHead(input: InputStream): RequestHead? {
        val buf = ByteArrayOutputStream()
        var win = 0
        while (true) {
            val b = try {
                input.read()
            } catch (e: IOException) {
                if (buf.size() == 0) throw EmptyConnection() else throw e
            }
            if (b < 0 && buf.size() == 0) throw EmptyConnection()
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

    const val MAX_RESOLVE_BODY = 64 * 1024
    const val COOKIE = "pt_session"
    const val COOKIE_MAX_AGE = 30 * 24 * 3600

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** What the browser cookie holds: derived from the token, so the cookie is not the token (which also opens the Mac agent's API). */
    fun sessionValue(token: String): String = sha256Hex("play-tracker session\n$token")

    /** The per-token value the page embeds and a cookie-authenticated POST must send back in `X-CSRF`. */
    fun csrfValue(token: String): String = sha256Hex("play-tracker csrf\n$token")

    /** The decoded value of query parameter [name] in a request target, or null. */
    fun queryParam(target: String, name: String): String? {
        val q = target.substringAfter('?', "")
        if (q.isEmpty()) return null
        for (pair in q.split('&')) {
            val k = pair.substringBefore('=')
            if (k == name && pair.contains('=')) return try { URLDecoder.decode(pair.substringAfter('='), "UTF-8") } catch (e: IllegalArgumentException) { null }
        }
        return null
    }

    fun cookie(header: String?, name: String): String? {
        for (part in (header ?: return null).split(';')) {
            val t = part.trim()
            if (t.startsWith("$name=")) return t.substring(name.length + 1)
        }
        return null
    }

    /** The Origin (or, failing that, Referer) of a browser request names this same host:port. Absent both: not same-origin. */
    fun sameOrigin(h: Map<String, String>): Boolean {
        val host = h["host"] ?: return false
        val from = h["origin"] ?: h["referer"] ?: return false
        if (!from.contains("://")) return false
        return from.substringAfter("://").substringBefore('/').equals(host, ignoreCase = true)
    }

    private val HTML_HEADERS = listOf(
        "Content-Security-Policy" to "default-src 'none'; ${ArtUrls.CSP_IMG_SRC} 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer", "X-Frame-Options" to "DENY",
    )

    /** The favicon and bundled platform logos are public, cacheable assets with no user data. */
    private fun svg(content: String): Response = Response(
        200, content, "image/svg+xml",
        listOf("Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'", "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer"),
        cacheControl = Favicon.CACHE_CONTROL,
    )

    /** `GET /manifest.webmanifest` and its icons ([WebApp]): no login, like the favicon; constants with no data in them. */
    private val STATIC_HEADERS = listOf("Content-Security-Policy" to "default-src 'none'", "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer")

    private fun webAppFile(path: String): Response {
        if (path == WebApp.PATH) return Response(200, WebApp.JSON, WebApp.CONTENT_TYPE, STATIC_HEADERS, cacheControl = WebApp.MANIFEST_CACHE_CONTROL)
        val png = WebApp.icon(path) ?: return Response(404, """{"error":"not found"}""")
        return pngResponse(png)
    }

    private fun pngResponse(png: ByteArray) = Response(200, "", "image/png",
        STATIC_HEADERS, bytes = png, cacheControl = Favicon.CACHE_CONTROL)

    private fun page(head: RequestHead, tok: String?, web: WebHooks): Response {
        if (tok.isNullOrEmpty()) return Response(401, Html.unauthorized(), "text/html; charset=utf-8", HTML_HEADERS)
        val t = queryParam(head.target, "t")
        if (t != null && tokenMatches(tok, t)) {
            // The token leaves the URL: the browser keeps a derived, HttpOnly, same-site-only cookie and lands on a clean address.
            return Response(
                303, "", "text/plain",
                listOf("Location" to "/", "Set-Cookie" to "$COOKIE=${sessionValue(tok)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=$COOKIE_MAX_AGE") + HTML_HEADERS,
            )
        }
        if (tokenMatches(sessionValue(tok), cookie(head.headers["cookie"], COOKIE))) {
            return Response(200, web.page(csrfValue(tok)), "text/html; charset=utf-8", HTML_HEADERS)
        }
        return Response(401, Html.unauthorized(), "text/html; charset=utf-8", HTML_HEADERS)
    }

    /**
     * `GET /game/<source>%7C<id>`: one game's detail page. Same auth as `/` (the session cookie; the token in the address is not accepted
     * here, the report's own link sets the cookie), same headers. A well-formed key that no game has any more, or a malformed one, is a 404
     * page with a link back and no data; without the cookie every address under /game/ is the same 401 page, so nothing is revealed.
     */
    private fun gamePage(head: RequestHead, tok: String?, web: WebHooks): Response {
        if (tok.isNullOrEmpty() || !tokenMatches(sessionValue(tok), cookie(head.headers["cookie"], COOKIE))) {
            return Response(401, Html.unauthorized(), "text/html; charset=utf-8", HTML_HEADERS)
        }
        val key = GameKey.parsePath(head.path.removeSuffix(GameKey.ACHIEVEMENTS))
        val html = when {
            key == null -> null
            head.path.endsWith(GameKey.ACHIEVEMENTS) -> web.achievements?.invoke(key)
            else -> web.game?.invoke(key, csrfValue(tok))
        }
        return if (html == null) Response(404, Html.notFound(), "text/html; charset=utf-8", HTML_HEADERS)
        else Response(200, html, "text/html; charset=utf-8", HTML_HEADERS)
    }

    /**
     * `GET /replay` (`?y=2025` for another year): the year's Replay. Same auth as a game page (the session cookie only); an unreadable year is the
     * default year, not an error.
     */
    private fun replayPage(head: RequestHead, tok: String?, web: WebHooks): Response {
        if (tok.isNullOrEmpty() || !tokenMatches(sessionValue(tok), cookie(head.headers["cookie"], COOKIE))) {
            return Response(401, Html.unauthorized(), "text/html; charset=utf-8", HTML_HEADERS)
        }
        if (head.path.startsWith(ReplayPage.COVER)) {
            val id = head.path.removePrefix(ReplayPage.COVER).toIntOrNull()?.takeIf { it > 0 } ?: return Response(404, "{}")
            return web.replayCover?.invoke(id) ?: Response(404, "{}")
        }
        val hook = web.replay ?: return Response(404, "{}")
        return Response(200, hook(ReplayPage.yearParam(head.target, web.now())), "text/html; charset=utf-8", HTML_HEADERS)
    }

    /** Reads a body of [length] bytes (already checked against the limit); null on a short or failed read, with [fail] set. */
    private fun readBody(input: InputStream, length: Int): Pair<ByteArray?, Response?> {
        val body = ByteArray(length)
        var off = 0
        try {
            while (off < body.size) {
                val n = input.read(body, off, body.size - off)
                if (n < 0) return null to Response(400, """{"error":"truncated body"}""")
                off += n
            }
        } catch (e: IOException) {
            return null to Response(408, """{"error":"read failed"}""")
        }
        return body to null
    }

    /**
     * The checks every browser-writable route shares: the bearer token, or the page's cookie plus same-origin plus the CSRF value; then a bounded body.
     * Returns the body, or the error response.
     */
    private fun writeBody(head: RequestHead, input: InputStream, tok: String?): Pair<ByteArray?, Response?> {
        val bearer = tokenMatches(tok, bearer(head.headers["authorization"]))
        if (!bearer) {
            val cookieOk = !tok.isNullOrEmpty() && tokenMatches(sessionValue(tok), cookie(head.headers["cookie"], COOKIE))
            if (!cookieOk) return null to Response(401, """{"error":"unauthorized"}""")
            // A browser session: the request must come from this page (same origin) and carry the page's CSRF value.
            if (!sameOrigin(head.headers) || !tokenMatches(csrfValue(tok!!), head.headers["x-csrf"])) {
                return null to Response(403, """{"error":"forbidden"}""")
            }
        }
        if (head.headers.containsKey("transfer-encoding")) return null to Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return null to Response(411, """{"error":"content-length required"}""")
        if (length > MAX_RESOLVE_BODY) return null to Response(413, """{"error":"body too large"}""")
        return readBody(input, length.toInt())
    }

    private fun resolve(head: RequestHead, input: InputStream, tok: String?, web: WebHooks): Response {
        val (body, err) = writeBody(head, input, tok)
        if (body == null) return err!!
        return try {
            val stored = web.resolve(Resolve.parse(String(body, Charsets.UTF_8)))
            Response(200, """{"stored":$stored}""")
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /** `POST /v1/art`: which artwork a game uses (SteamGridDB or the platforms'). Same auth as `/v1/resolve`. */
    private fun artChoice(head: RequestHead, input: InputStream, tok: String?, web: WebHooks): Response {
        val (body, err) = writeBody(head, input, tok)
        if (body == null) return err!!
        return try {
            val n = web.artChoice!!.invoke(Resolve.parseArt(String(body, Charsets.UTF_8)))
            Response(200, """{"changed":$n}""")
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /** `POST /v1/story`: the person's story-completion decision for one game (the payload of a `story` observation). Same auth, CSRF and size limits as `/v1/art`. */
    private fun storyChoice(head: RequestHead, input: InputStream, tok: String?, web: WebHooks): Response {
        val (body, err) = writeBody(head, input, tok)
        if (body == null) return err!!
        return try {
            web.storyChoice!!.invoke(StoryOverrides.parseBody(String(body, Charsets.UTF_8)))
            Response(200, """{"stored":1}""")
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    private fun reportAction(head: RequestHead, input: InputStream, tok: String?, action: (String) -> String): Response {
        val (body, err) = writeBody(head, input, tok)
        if (body == null) return err!!
        return try {
            Response(200, action(String(body, Charsets.UTF_8)))
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /** `POST /v1/prefs`: a game's rating, favourite or bookmark (core/prefs/Prefs.kt). Same auth, CSRF and size limits as `/v1/goals`. */
    private fun prefChoice(head: RequestHead, input: InputStream, tok: String?, web: WebHooks): Response {
        val (body, err) = writeBody(head, input, tok)
        if (body == null) return err!!
        return try {
            web.prefChoice!!.invoke(io.github.robhannan.playtracker.core.prefs.Prefs.parseBody(String(body, Charsets.UTF_8)))
            Response(200, """{"stored":1}""")
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /** `GET /v1/export?since=<id>&limit=<n>`: bearer token only (no cookie), JSON Lines; `X-Last-Id` and `X-More` say where the next page starts. */
    private fun exportRoute(head: RequestHead, tok: String?, export: (Long, Int) -> ExportPage): Response {
        if (!tokenMatches(tok, bearer(head.headers["authorization"]))) return Response(401, """{"error":"unauthorized"}""")
        val since = queryParam(head.target, "since")?.let { it.toLongOrNull()?.takeIf { v -> v >= 0 } ?: return Response(400, """{"error":"bad since"}""") } ?: 0L
        val limit = queryParam(head.target, "limit")?.let { it.toIntOrNull()?.takeIf { v -> v >= 1 } ?: return Response(400, """{"error":"bad limit"}""") } ?: Export.MAX_ROWS
        return try {
            val p = export(since, limit)
            Response(
                200, "", "application/x-ndjson; charset=utf-8",
                listOf("X-Last-Id" to p.lastId.toString(), "X-More" to if (p.more) "1" else "0", "X-Count" to p.count.toString()),
                stream = p.write,
            )
        } catch (e: Exception) {
            Response(500, """{"error":"export failed"}""")
        }
    }

    private fun icon(head: RequestHead, input: InputStream, web: WebHooks, token: () -> String?, phoneToken: () -> String?): Response {
        val pkg = head.path.removePrefix(ICON_PATH)
        if (pkg.length > 255 || !packageName.matches(pkg)) return Response(400, "{}")
        if (head.method == "GET") {
            val tok = token()
            if (tok.isNullOrEmpty() || !tokenMatches(sessionValue(tok), cookie(head.headers["cookie"], COOKIE))) return Response(401, "{}")
            val png = web.readIcon?.invoke(pkg) ?: return Response(404, "{}")
            return Response(200, "", "image/png", listOf("X-Content-Type-Options" to "nosniff"), bytes = png, cacheControl = "private, max-age=3600")
        }
        if (head.method != "POST" || web.storeIcon == null) return Response(404, "{}")
        if (!tokenMatches(phoneToken(), bearer(head.headers["authorization"]))) return Response(401, "{}")
        if (head.headers["content-type"] != "image/png") return Response(400, "{}")
        val n = head.headers["content-length"]?.toLongOrNull()
        if (n == null || n < 1 || "transfer-encoding" in head.headers) return Response(411, "{}")
        if (n > 96 * 1024) return Response(413, "{}")
        val (bytes, error) = readBody(input, n.toInt())
        if (bytes == null) return error!!
        return try {
            if (web.storeIcon(pkg, bytes)) Response(200, """{"stored":1}""") else Response(400, "{}")
        } catch (e: Exception) {
            Response(500, "{}")
        }
    }

    /**
     * `POST /v1/gpg` (WP14 part B): the Google Play Games payload the Mac pushes (`tools/gpg.ts push`; [AchGpg]). The full receiver token as a bearer only:
     * no cookie (a browser never sends this), and the phone token gets the same 401 as a wrong one. `Content-Length` required, at most [MAX_BODY]. The body
     * is parsed here ([AchGpg.parse]; a bad one is a 400 with a safe message) and [store] writes it, returning how many observations were new. Answers
     * `{"games":n,"achievements":n,"skipped":n,"stored":n}`.
     */
    private fun gpgRoute(head: RequestHead, input: InputStream, tok: String?, web: WebHooks?, store: (AchGpg.Parsed) -> Int): Response {
        if (!tokenMatches(tok, bearer(head.headers["authorization"]))) return Response(401, """{"error":"unauthorized"}""")
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > MAX_BODY) return Response(413, """{"error":"body too large"}""")
        val (body, err) = readBody(input, length.toInt())
        if (body == null) return err!!
        val parsed = try {
            AchGpg.parse(String(body, Charsets.UTF_8), web?.now?.invoke() ?: java.time.Instant.now())
        } catch (e: InvalidObservation) {
            return Response(400, org.json.JSONObject().put("error", e.message).toString())
        }
        return try {
            val stored = store(parsed)
            Response(200, """{"games":${parsed.games},"achievements":${parsed.achievements},"skipped":${parsed.skipped},"stored":$stored}""")
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /**
     * `POST /v1/report-session`: the phone app's report screen signs in with its pairing instead of the report link. The phone-only token as a bearer
     * (the receiver token and a cookie get the same 401 as a wrong one; a paired phone already holds the phone token, so it stands for the person). No
     * body is read. Answers `{"cookie":"pt_session","session":<the cookie value>,"max_age":<seconds>}`: the derived value the report link's cookie holds,
     * never the receiver token, so it opens the report and nothing the token opens (export, restore, the Mac agent's API). 401 before there is a token.
     */
    private fun reportSession(head: RequestHead, tok: String?, phoneToken: String?): Response {
        if (tok.isNullOrEmpty() || !tokenMatches(phoneToken, bearer(head.headers["authorization"]))) return Response(401, """{"error":"unauthorized"}""")
        return Response(200, org.json.JSONObject().put("cookie", COOKIE).put("session", sessionValue(tok)).put("max_age", COOKIE_MAX_AGE).toString())
    }

    /**
     * `POST /v1/ea-session`: the phone app's EA sign-in ([io.github.robhannan.playtracker.core.sources.EaSignIn]). The phone-only token as a bearer, nothing else
     * (the receiver token and a cookie get the same 401 as a wrong one). `Content-Length` required, at most 4 KiB. [store] checks the cookies with EA and keeps
     * them: 200 `{"stored":1}`; 400 for a bad body; 422 when EA refuses them; 502 when EA could not be asked. Never echoes the body.
     */
    private fun eaSessionRoute(head: RequestHead, input: InputStream, phoneToken: String?, store: (String) -> Unit): Response {
        if (!tokenMatches(phoneToken, bearer(head.headers["authorization"]))) return Response(401, """{"error":"unauthorized"}""")
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > io.github.robhannan.playtracker.core.sources.EaSignIn.MAX_BODY) return Response(413, """{"error":"body too large"}""")
        val (body, err) = readBody(input, length.toInt())
        if (body == null) return err!!
        return try {
            store(String(body, Charsets.UTF_8))
            Response(200, """{"stored":1}""")
        } catch (e: InvalidObservation) {
            Response(400, org.json.JSONObject().put("error", e.message).toString())
        } catch (e: SourceException) {
            val (status, json) = io.github.robhannan.playtracker.core.sources.EaSignIn.refusal(e)
            Response(status, json)
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }

    /**
     * `POST /v1/refresh`: the TV watcher's nudge that a console stopped being used ([Refresh]). No token: it carries and reveals nothing and only
     * books one early collect run, bounded by [Refresh.COOLDOWN]. `Content-Length` required, at most [Refresh.MAX_BODY]. Answers `{"console","run_at"}`.
     */
    const val SIGN_IN_PATH = "/v1/sign-in"
    const val SIGN_IN_MAX_BODY = 1024

    /** Where codes sign in, a page that needs the cookie answers with the code form ([Html.signIn]) instead of the SHIELD's access-link page. */
    private fun signInPage(r: Response, signIn: Any?): Response =
        if (signIn != null && r.status == 401 && r.contentType.startsWith("text/html")) Response(401, Html.signIn(), r.contentType, HTML_HEADERS) else r

    /**
     * `POST /v1/sign-in` `{"code":"ABCD-EFGH"}` (the home server only): a code from `playd setup-code`. Same-origin only (it is the sign-in page's own
     * request; no cookie exists yet, so no CSRF value either), `Content-Length` required, at most [SIGN_IN_MAX_BODY]. A right code answers 200 with the
     * report cookie, as the token link sets it, and `{"first":true,"token":…}` the first time ever, `{"first":false}` after; anything else is the same 403.
     */
    private fun signInRoute(head: RequestHead, input: InputStream, tok: String?, signIn: (String) -> io.github.robhannan.playtracker.core.setup.SignInCode.Result): Response {
        if (tok.isNullOrEmpty()) return Response(503, """{"error":"not ready"}""")
        if (!sameOrigin(head.headers)) return Response(403, """{"error":"forbidden"}""")
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > SIGN_IN_MAX_BODY) return Response(413, """{"error":"body too large"}""")
        val (body, err) = readBody(input, length.toInt())
        if (body == null) return err!!
        val code = try { org.json.JSONObject(String(body, Charsets.UTF_8)).opt("code") as? String } catch (_: org.json.JSONException) { null }
            ?: return Response(400, """{"error":"Enter the code"}""")
        return when (val r = signIn(code)) {
            is io.github.robhannan.playtracker.core.setup.SignInCode.Result.Ok -> Response(
                200,
                org.json.JSONObject().put("first", r.first).apply { if (r.first) put("token", tok) }.toString(),
                headers = listOf("Set-Cookie" to "$COOKIE=${sessionValue(tok)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=$COOKIE_MAX_AGE"),
            )
            else -> Response(403, """{"error":"That code is wrong or has expired. Run playd setup-code for a new one."}""")
        }
    }

    private fun refreshRoute(head: RequestHead, input: InputStream, book: (Refresh.Console) -> java.time.Instant): Response {
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > Refresh.MAX_BODY) return Response(413, """{"error":"body too large"}""")
        val (body, err) = readBody(input, length.toInt())
        if (body == null) return err!!
        val console = try {
            Refresh.parseBody(String(body, Charsets.UTF_8))
        } catch (e: InvalidObservation) {
            return Response(400, org.json.JSONObject().put("error", e.message).toString())
        }
        return try {
            val at = book(console)
            Response(200, org.json.JSONObject().put("console", console.wire).put("run_at", at.iso()).toString())
        } catch (e: Exception) {
            Response(500, """{"error":"not booked"}""")
        }
    }

    /**
     * Handles one request. [token] supplies the current receiver token (null if none yet); [sink] stores observations; [web]
     * (the report page and `POST /v1/resolve`) is null where the report isn't wired in. Anything unknown is 404; auth is
     * checked before the body is read.
     */
    fun handle(
        input: InputStream, token: () -> String?, sink: (List<Observation>) -> IngestResult, web: WebHooks? = null,
        /** `GET /v1/export` (null where the backup is not wired in): `since`, a row limit -> the page. */
        export: ((since: Long, limit: Int) -> ExportPage)? = null,
        /**
         * The phone-only token (`phone.token`, WP14 part A; null if none yet). It can upload Android icons and is accepted for `POST /v1/observations` and only for a batch
         * that is all `android` sessions ([phoneMayStore]); everything else it is sent with gets the same 401 as a wrong token, or a 403 for a batch it may not send.
         */
        phoneToken: () -> String? = { null },
        /** `POST /v1/gpg` (null where it is not wired in, then a 404): stores a parsed Google Play Games payload and returns how many observations were new. */
        gpg: ((AchGpg.Parsed) -> Int)? = null,
        /** `POST /v1/refresh` (null where it is not wired in, then a 404): books an early collect run for a console ([Refresh]) and returns when it starts. */
        refresh: ((Refresh.Console) -> java.time.Instant)? = null,
        /** `POST /v1/ea-session` (null where it is not wired in, then a 404): checks the phone's EA sign-in with EA and stores it ([eaSessionRoute]). */
        eaSession: ((String) -> Unit)? = null,
        /**
         * The home server's sign-in by code ([io.github.robhannan.playtracker.core.setup.SignInCode]; null on the SHIELD, which has its QR link): `POST /v1/sign-in`
         * and, for a browser without the cookie, the sign-in page instead of the access-link page.
         */
        signIn: ((String) -> io.github.robhannan.playtracker.core.setup.SignInCode.Result)? = null,
    ): Response {
        val head = try {
            readHead(input)
        } catch (e: EmptyConnection) {
            return Response.NONE
        } catch (e: IOException) {
            null
        } ?: return Response(400, """{"error":"bad request"}""")

        if (head.method == "GET" && head.path == "/v1/health") return Response(200, """{"ok":true}""")
        if (web != null && head.path.startsWith(ICON_PATH)) return icon(head, input, web, token, phoneToken)
        if (web != null && head.method == "GET" && head.path == Favicon.PATH) return svg(Favicon.SVG)
        if (web != null && head.method == "GET" && head.path in PlayedPlatforms.logoPaths) {
            WebApp::class.java.getResourceAsStream(head.path.removePrefix("/"))?.use { logo ->
                if (head.path.endsWith(".png")) return pngResponse(logo.readBytes())
                return svg(logo.bufferedReader().readText())
            }
        }
        if (web != null && head.method == "GET" && (head.path == WebApp.PATH || head.path in WebApp.ICONS)) return webAppFile(head.path)
        if (web != null && head.method == "GET" && head.path == "/") return signInPage(page(head, token(), web), signIn)
        if (web != null && head.method == "GET" && head.path.startsWith(GameKey.PREFIX)) return signInPage(gamePage(head, token(), web), signIn)
        if (web != null && head.method == "GET" && (head.path == ReplayPage.PATH || head.path.startsWith(ReplayPage.COVER))) return signInPage(replayPage(head, token(), web), signIn)
        if (web != null && signIn != null && head.method == "POST" && head.path == SIGN_IN_PATH) return signInRoute(head, input, token(), signIn)
        if (web != null && head.method == "POST" && head.path == "/v1/resolve") return resolve(head, input, token(), web)
        if (web?.artChoice != null && head.method == "POST" && head.path == "/v1/art") return artChoice(head, input, token(), web)
        if (web?.storyChoice != null && head.method == "POST" && head.path == "/v1/story") return storyChoice(head, input, token(), web)
        if (web?.prefChoice != null && head.method == "POST" && head.path == "/v1/prefs") return prefChoice(head, input, token(), web)
        if (web?.goalChoice != null && head.method == "POST" && head.path == "/v1/goals") return reportAction(head, input, token()) {
            web.goalChoice.invoke(io.github.robhannan.playtracker.core.goals.Goals.parseBody(it))
            """{"stored":1}"""
        }
        if (web?.artOptions != null && head.method == "POST" && (head.path == "/v1/art-options" || head.path == "/v1/thumbnails")) return reportAction(head, input, token()) {
            val legacy = head.path == "/v1/thumbnails"
            val request = if (legacy) null else try { org.json.JSONObject(it) } catch (_: org.json.JSONException) { throw InvalidObservation("Invalid artwork request") }
            val id = SgdbId.parse(request?.optString("sgdbId") ?: it) ?: throw InvalidObservation("Invalid SteamGridDB id")
            val role = if (request == null) ArtRole.LANDSCAPE else ArtRole.parse(request.optString("role")) ?: throw InvalidObservation("Invalid artwork role")
            val options = web.artOptions.invoke(id, role)
            val images = if (legacy) options.mapNotNull { choice -> choice.ref?.src } else options.map { choice -> choice.payload() }
            org.json.JSONObject().put("images", org.json.JSONArray(images)).toString()
        }
        if (web?.discover != null && head.method == "POST" && head.path == "/v1/discover") return reportAction(head, input, token()) {
            org.json.JSONObject().put("html", web.discover.invoke(it)).toString()
        }
        if (web?.bulkPlayed != null && head.method == "POST" && head.path == "/v1/played/bulk") return reportAction(head, input, token(), web.bulkPlayed)
        if (web?.gameSearch != null && head.method == "POST" && head.path == "/v1/search") return reportAction(head, input, token()) {
            org.json.JSONObject().put("html", web.gameSearch.invoke(WantToPlay.searchTerm(it))).toString()
        }
        if (web?.wantSearch != null && head.method == "POST" && head.path == "/v1/want/search") return reportAction(head, input, token()) {
            val hits = web.wantSearch.invoke(WantToPlay.searchTerm(it))
            org.json.JSONObject().put("html", Html.wantResults(hits)).toString()
        }
        if (web?.continueChoice != null && head.method == "POST" && head.path == "/v1/continue") return reportAction(head, input, token()) {
            web.continueChoice.invoke(ContinueChoice.parseBody(it))
            """{"stored":1}"""
        }
        if (web?.wantMove != null && head.method == "POST" && head.path == "/v1/want/move") return reportAction(head, input, token()) {
            web.wantMove.invoke(WantToPlay.Move.parseBody(it))
            """{"stored":1}"""
        }
        if (web?.setup != null && head.method == "POST" && head.path == "/v1/setup") return reportAction(head, input, token(), web.setup)
        if (web?.nintendoSignIn != null && head.method == "POST" && head.path == "/v1/setup/nintendo") return reportAction(head, input, token(), web.nintendoSignIn)
        if (web?.server != null && head.method == "POST" && head.path == io.github.robhannan.playtracker.core.report.ServerPanel.PATH) return reportAction(head, input, token(), web.server)
        if (web?.wantChoice != null && head.method == "POST" && head.path == "/v1/want") return reportAction(head, input, token()) {
            web.wantChoice.invoke(WantToPlay.parseBody(it))
            """{"stored":1}"""
        }
        if (export != null && head.method == "GET" && head.path == "/v1/export") return exportRoute(head, token(), export)
        if (gpg != null && head.method == "POST" && head.path == "/v1/gpg") return gpgRoute(head, input, token(), web, gpg)
        if (web != null && head.method == "POST" && head.path == "/v1/report-session") return reportSession(head, token(), phoneToken())
        if (eaSession != null && head.method == "POST" && head.path == io.github.robhannan.playtracker.core.sources.EaSignIn.PATH) return eaSessionRoute(head, input, phoneToken(), eaSession)
        if (web != null && head.method == "GET" && head.path == io.github.robhannan.playtracker.core.sources.EaSignIn.PAGE) return Response(200, Html.eaSignInHelp(), "text/html; charset=utf-8", HTML_HEADERS)
        if (refresh != null && head.method == "POST" && head.path == "/v1/refresh") return refreshRoute(head, input, refresh)
        val restore = head.method == "POST" && head.path == "/v1/restore"
        if (!restore && !(head.method == "POST" && head.path == "/v1/observations")) return Response(404, """{"error":"not found"}""")

        val given = bearer(head.headers["authorization"])
        val full = tokenMatches(token(), given)
        val phone = !full && !restore && tokenMatches(phoneToken(), given)
        if (!full && !phone) {
            return Response(401, """{"error":"unauthorized"}""")
        }
        if (head.headers.containsKey("transfer-encoding")) return Response(411, """{"error":"content-length required"}""")
        val length = head.headers["content-length"]?.toLongOrNull()
        if (length == null || length < 0) return Response(411, """{"error":"content-length required"}""")
        if (length > MAX_BODY) return Response(413, """{"error":"body too large"}""")

        val (body, err) = readBody(input, length.toInt())
        if (body == null) return err!!
        val list = try {
            if (restore) Observation.parseRestore(String(body, Charsets.UTF_8)) else Observation.parseArray(String(body, Charsets.UTF_8), forReceiver = true)
        } catch (e: InvalidObservation) {
            return Response(400, org.json.JSONObject().put("error", e.message).toString())
        }
        if (phone && !phoneMayStore(list)) return Response(403, """{"error":"the phone token may only send android sessions"}""")
        return try {
            val r = sink(list)
            Response(200, """{"stored":${r.stored},"duplicates":${r.duplicates}}""")
        } catch (e: Exception) {
            Response(500, """{"error":"storage failed"}""")
        }
    }
}
