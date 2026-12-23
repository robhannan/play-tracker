package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.host.Collect
import io.github.robhannan.playtracker.core.host.Host
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.host.Sources
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant

/**
 * The Kotlin half of rust/golden/host/run.py (WP16 R5a); `examples/host_probe.rs` is the Rust half. Only fake values, in temp directories:
 * - `secrets-write <dir> <key-file>`: stores each stdin line `key<TAB>value` with [FileSecrets].
 * - `secrets-read <dir> <key-file>`: prints `{key: sha256(value)}` for every stored key (never the values).
 * - `scheduler`: stdin `{"first": [[last|null, now]], "refresh": [{"now", "last_early", "consoles"}]}`; prints the first delays in ms and each
 *   booking's start (epoch ms) and PSN force.
 * - `collect <dir> <fixtures>`: one collect run over `<dir>/play.db` at a fixed clock with the fake secrets in `<dir>/secrets.json` and a scripted
 *   client answering with the EA fixtures; writes `<dir>/after.json` (the secrets' hashes, the requests and the log).
 * - `sources <dir> <case.json>` (WP16 R5b): collect runs of Steam, PSN, Nintendo and Xbox over `<dir>/play.db`, each with its scripted answers, on a
 *   fake millisecond clock that the answers advance and the sources' spacing sleeps on; writes `<dir>/after.json`. See [sourcesCase].
 */
fun main(args: Array<String>) {
    when (args[0]) {
        "secrets-write" -> {
            val s = FileSecrets(File(args[1]), FileSecrets.loadKey(File(args[2]), create = false))
            System.`in`.bufferedReader().readLines().filter { it.isNotEmpty() }.forEach { line ->
                val (k, v) = line.split('\t', limit = 2)
                s.put(k, v)
            }
        }
        "secrets-read" -> println(hashes(FileSecrets(File(args[1]), FileSecrets.loadKey(File(args[2]), create = false))).toString())
        "scheduler" -> println(scheduler(JSONObject(System.`in`.bufferedReader().readText())).toString())
        "collect" -> collect(File(args[1]), File(args[2]))
        "sources" -> sourcesCase(File(args[1]), JSONObject(File(args[2]).readText()))
        "phase" -> phase(File(args[1]), File(args[2]))
        else -> error("unknown probe ${args[0]}")
    }
}

private fun sha(v: String) = MessageDigest.getInstance("SHA-256").digest(v.toByteArray()).joinToString("") { "%02x".format(it) }

private fun hashes(s: FileSecrets) = JSONObject().also { o -> s.keys().forEach { o.put(it, s.get(it)?.let(::sha) ?: JSONObject.NULL) } }

private fun instant(v: Any?) = if (v == null || v == JSONObject.NULL) null else Instant.parse(v as String)

private fun scheduler(input: JSONObject): JSONObject {
    val first = JSONArray()
    val cases = input.getJSONArray("first")
    for (i in 0 until cases.length()) {
        val c = cases.getJSONArray(i)
        first.put(Scheduler.firstDelay(instant(c.opt(0)), instant(c.get(1))!!).toMillis())
    }
    val refresh = JSONArray()
    val tables = input.getJSONArray("refresh")
    val dir = kotlin.io.path.createTempDirectory("probe").toFile()
    for (i in 0 until tables.length()) {
        val t = tables.getJSONObject(i)
        val now = instant(t.get("now"))!!
        val s = Scheduler(File(dir, "collect.json"), { _, _ -> }, { now })
        s.lastEarlyStart = instant(t.opt("last_early"))
        val out = JSONArray()
        val consoles = t.getJSONArray("consoles")
        for (j in 0 until consoles.length()) {
            val at = s.bookRefresh(Refresh.Console.parse(consoles.getString(j))!!)
            out.put(JSONArray().put(at.toEpochMilli()).put(s.earlyForcesPsn))
        }
        s.stop()
        refresh.put(out)
    }
    dir.deleteRecursively()
    return JSONObject().put("first", first).put("refresh", refresh)
}

private class Script(val fixtures: File) : Http {
    val requests = JSONArray()
    private val answers = listOf(
        HttpResult.Ok(200, File(fixtures, "token.json").readText(), emptyMap(), listOf("remid=FIXTURE-REM2; Max-Age=100", "other=x")),
        HttpResult.Ok(200, File(fixtures, "library.json").readText(), emptyMap()),
        HttpResult.Ok(200, File(fixtures, "recent.json").readText(), emptyMap()),
    )

    @Synchronized override fun request(req: HttpRequest): HttpResult {
        requests.put(JSONObject().put("method", req.method).put("url", req.url).put("headers", JSONArray(req.headers.keys.toList())))
        return answers.getOrNull(requests.length() - 1) ?: HttpResult.Failure(404, "", emptyMap())
    }
}

private fun collect(dir: File, fixtures: File) {
    val t0 = Instant.parse("2026-12-15T10:00:00Z")
    val secrets = sortedMapOf<String, String>()
    JSONObject(File(dir, "secrets.json").readText()).let { o -> o.keys().forEach { secrets[it] = o.getString(it) } }
    val log = JSONArray()
    Journal.sink = { synchronized(log) { log.put(it) } }
    File(dir, Sources.FAKE_FLAG).writeText("")
    val store = object : SecretStore {
        override fun get(key: String) = synchronized(secrets) { secrets[key] }
        override fun has(key: String) = get(key) != null
        override fun put(key: String, value: String) { synchronized(secrets) { secrets[key] = value } }
        override fun remove(key: String) { synchronized(secrets) { secrets.remove(key) } }
    }
    val host = object : Host {
        override val db = Db(JdbcOpener(File(dir, "play.db"))) { t0 }
        override val secrets = store
        override val filesDir = dir
        override val debug = true
        override val buildSteamId = ""
        override fun bookSoon(why: String) {}
        override fun bookRefresh(console: Refresh.Console): Instant = t0
        override fun reencodeIcon(bytes: ByteArray): ByteArray? = null
    }
    val http = Script(fixtures)
    val booked = JSONArray()
    Collect.run(host, false, { n, what -> booked.put(JSONArray().put(n).put(what ?: JSONObject.NULL)) }, http) { t0 }
    // A JSON value (EA's cookie jar) by its sorted `key=value` lines: org.json writes keys in hash order, Rust sorted.
    fun canonical(v: String) = runCatching { JSONObject(v).let { o -> o.keys().asSequence().sorted().joinToString("\n") { "$it=${o.get(it)}" } } }.getOrDefault(v)
    val after = JSONObject().also { o -> secrets.forEach { (k, v) -> o.put(k, sha(canonical(v))) } }
    File(dir, "after.json").writeText(
        JSONObject().put("secrets", after).put("requests", http.requests).put("log", log).put("booked", booked).toString(),
    )
}

// ---- WP16 R5b: the Steam, PSN, Nintendo and Xbox sources ----

/** A scripted answer: `{"status", "body", "headers", "cookies"}` (2xx is Ok, else Failure), `{"rate_limited": seconds|null}` or `{"network": class}`. */
private fun answer(a: JSONObject): HttpResult {
    fun map(k: String) = a.optJSONObject(k)?.let { o -> o.keys().asSequence().associateWith { o.getString(it) } } ?: emptyMap()
    return when {
        a.has("network") -> HttpResult.NetworkError(a.getString("network"))
        a.has("rate_limited") -> HttpResult.RateLimited(if (a.isNull("rate_limited")) null else a.getLong("rate_limited"))
        a.optInt("status", 200) in 200..299 -> HttpResult.Ok(
            a.optInt("status", 200), a.optString("body", ""), map("headers"),
            a.optJSONArray("cookies")?.let { c -> (0 until c.length()).map { c.getString(it) } } ?: emptyList(),
        )
        else -> HttpResult.Failure(a.getInt("status"), a.optString("body", ""), map("headers"))
    }
}

/** The fake millisecond clock: requests take their answer's `ms` (default 250), the sources' sleeps take what they ask for. */
private class FakeClock {
    @Volatile var ms = 5_000_000L
    val sleeps = JSONArray()
    @Synchronized fun sleep(n: Long) { sleeps.put(n); ms += n }
}

private class Scripted(val clock: FakeClock, val requests: JSONArray) : Http {
    private var i = 0
    var answers: List<JSONObject> = emptyList()
        set(v) { field = v; i = 0 }

    @Synchronized override fun request(req: HttpRequest): HttpResult {
        requests.put(
            JSONObject().put("t", clock.ms).put("method", req.method).put("url", req.url)
                .put("headers", JSONArray(req.headers.entries.map { JSONArray().put(it.key).put(it.value) }))
                .put("body", req.body?.toString(Charsets.UTF_8) ?: JSONObject.NULL)
                .put("min_spacing_ms", req.minSpacingMs).put("follow_redirects", req.followRedirects).put("timeout_ms", req.timeoutMs ?: JSONObject.NULL),
        )
        val a = answers.getOrNull(i++) ?: return HttpResult.Failure(404, "", emptyMap())
        clock.ms += a.optLong("ms", 250)
        return answer(a)
    }
}

/** A source that records what it handed the run besides its observations: its ach rows (drained, so the rows are R5b's output and their commit stays R5c's) and its hand-over. */
private class Watch(val inner: RemoteSource, val out: JSONArray) : RemoteSource {
    override val name = inner.name

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<io.github.robhannan.playtracker.core.Observation>, JSONObject> =
        try { inner.collect(ctx, state) } finally {
            val o = JSONObject().put("source", name)
            o.put("rows", JSONArray(ctx.ach.drainRows().map { r ->
                JSONObject().put("source", r.source).put("game", r.sourceGameId).put("earned", r.earned).put("total", r.total ?: JSONObject.NULL)
                    .put("points_earned", r.pointsEarned ?: JSONObject.NULL).put("points_total", r.pointsTotal ?: JSONObject.NULL)
                    .put("last_unlock", r.lastUnlock ?: JSONObject.NULL).put("detail", r.detail?.toString() ?: JSONObject.NULL)
                    .put("fetched_at", r.fetchedAt).put("status", r.status)
            }))
            if (name == "psn") ctx.ach.psn?.let { h ->
                o.put("psn", JSONObject().put("access", sha(h.access)).put("titles", JSONArray(h.titles.map { it.titleId })).put("now", h.now.toString()))
            }
            if (name == "xbox") ctx.ach.xbox?.let { h ->
                o.put("xbox", JSONObject().put("titles", JSONArray(h.titles.map { it.id })).put("xuid", sha(h.xuid))
                    .put("remaining", h.remaining ?: JSONObject.NULL).put("now", h.now.toString()))
            }
            synchronized(out) { out.put(o) }
        }
}

/**
 * `case`: `{"secrets": {k: v}, "seed": {source: state}, "runs": [{"now", "refresh_psn", "answers": [...]}]}`. Each run is one [Collect.run] over the four
 * sources (wrapped in [Watch]) on one database; the run stops after Xbox's `runs` row (the probe interrupts itself on that log line), so the phases and
 * derive, which are R5c's and already compared elsewhere, don't run.
 */
private fun sourcesCase(dir: File, case: JSONObject) {
    val secrets = sortedMapOf<String, String>()
    case.optJSONObject("secrets")?.let { o -> o.keys().forEach { secrets[it] = o.getString(it) } }
    val log = JSONArray()
    val main = Thread.currentThread()
    Journal.sink = { m ->
        synchronized(log) { log.put(m) }
        if (Thread.currentThread() === main && Regex("^xbox: (ok, \\d+ new|failed \\()").containsMatchIn(m)) main.interrupt()
    }
    val store = object : SecretStore {
        override fun get(key: String) = synchronized(secrets) { secrets[key] }
        override fun has(key: String) = get(key) != null
        override fun put(key: String, value: String) { synchronized(secrets) { secrets[key] = value } }
        override fun remove(key: String) { synchronized(secrets) { secrets.remove(key) } }
    }
    var now = Instant.parse("2026-12-15T10:00:00Z")
    val host = object : Host {
        override val db = Db(JdbcOpener(File(dir, "play.db"))) { now }
        override val secrets = store
        override val filesDir = dir
        override val debug = false
        override val buildSteamId = ""
        override fun bookSoon(why: String) {}
        override fun bookRefresh(console: Refresh.Console): Instant = now
        override fun reencodeIcon(bytes: ByteArray): ByteArray? = null
    }
    case.optJSONObject("seed")?.let { o -> o.keys().forEach { host.db.putState(it, o.getJSONObject(it)) } }
    val clock = FakeClock()
    val requests = JSONArray()
    val http = Scripted(clock, requests)
    val booked = JSONArray()
    val watched = JSONArray()
    val runs = case.getJSONArray("runs")
    for (i in 0 until runs.length()) {
        val run = runs.getJSONObject(i)
        now = Instant.parse(run.getString("now"))
        val answers = run.getJSONArray("answers")
        http.answers = (0 until answers.length()).map { answers.getJSONObject(it) }
        val sources = listOf(
            io.github.robhannan.playtracker.core.sources.SteamSource(Sources.steamId(host)),
            io.github.robhannan.playtracker.core.sources.PsnSource({ clock.ms }, clock::sleep),
            io.github.robhannan.playtracker.core.sources.NintendoSource({ clock.ms }, clock::sleep),
            io.github.robhannan.playtracker.core.sources.XboxSource({ clock.ms }, clock::sleep),
        ).map { Watch(it, watched) }
        val at = now
        Collect.run(host, run.optBoolean("refresh_psn", false), { n, what -> booked.put(JSONArray().put(n).put(what ?: JSONObject.NULL)) }, http, sources) { at }
        Thread.interrupted()
        requests.put(JSONObject().put("end_of_run", i))
    }
    val after = JSONObject().also { o -> secrets.forEach { (k, v) -> o.put(k, sha(v)) } }
    File(dir, "after.json").writeText(
        JSONObject().put("secrets", after).put("requests", requests).put("sleeps", clock.sleeps).put("log", log).put("booked", booked)
            .put("watched", watched).toString(),
    )
}

// ---- WP16 R5c: the collect phases and the catalogue ----

/**
 * `phase <dir> <fixtures>`: one phase (`ach`, `sgdb`, `igdb`) or catalogue call (`ask`, `art`, `saved`, `saved-art`) over `<dir>/play.db` with the case in
 * `<dir>/case.json`: a fixed clock, a fake elapsed clock that sleeps move on, fake secrets, scripted answers (fixture files or inline bodies) and the PSN and
 * Xbox hand-overs parsed from fixtures. Writes `<dir>/after.json`: the result, log, requests (secret values masked), sleeps and the secrets' hashes.
 */
private class PhaseScript(val fixtures: File, val answers: JSONArray, val masks: List<Pair<String, String>>, val clock: java.util.concurrent.atomic.AtomicLong) : Http {
    val requests = JSONArray()
    private var next = 0

    fun mask(s: String): String = masks.fold(s) { acc, (name, v) -> if (v.isEmpty()) acc else acc.replace(v, "<$name>") }

    @Synchronized override fun request(req: HttpRequest): HttpResult {
        requests.put(
            JSONObject().put("method", req.method).put("url", mask(req.url))
                .put("headers", JSONArray().also { a -> req.headers.forEach { (k, v) -> a.put(JSONArray().put(k).put(mask(v))) } })
                .put("body", req.body?.let { mask(String(it, Charsets.UTF_8)) } ?: JSONObject.NULL)
                .put("spacing", req.minSpacingMs).put("redirects", req.followRedirects).put("timeout", req.timeoutMs ?: JSONObject.NULL),
        )
        // An answer with `match` serves every request whose address holds it; the others are used in turn.
        val all = (0 until answers.length()).map { answers.getJSONObject(it) }
        val a = all.firstOrNull { it.has("match") && req.url.contains(it.getString("match")) }
            ?: all.filter { !it.has("match") }.getOrNull(next++) ?: return HttpResult.Failure(404, "", emptyMap())
        clock.addAndGet(a.optLong("ms", 0))
        val body = if (a.has("file")) File(fixtures, a.getString("file")).readText() else a.optString("body", "")
        val headers = a.optJSONObject("headers")?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } } ?: emptyMap()
        val status = a.optInt("status", 200)
        return when (a.optString("kind")) {
            "429" -> HttpResult.RateLimited(if (a.has("retry")) a.getLong("retry") else null)
            "net" -> HttpResult.NetworkError(a.getString("what"))
            else -> if (status in 200..299) HttpResult.Ok(status, body, headers) else HttpResult.Failure(status, body, headers)
        }
    }
}

private fun phase(dir: File, fixtures: File) {
    val case = JSONObject(File(dir, "case.json").readText())
    val t0 = Instant.parse(case.getString("now"))
    val secrets = sortedMapOf<String, String>()
    case.getJSONObject("secrets").let { o -> o.keys().forEach { secrets[it] = o.getString(it) } }
    val masks = (secrets.entries.map { it.key to it.value } +
        (case.optJSONObject("masks")?.let { m -> m.keys().asSequence().map { it to m.getString(it) }.toList() } ?: emptyList()))
        .sortedByDescending { it.second.length }
    val clock = java.util.concurrent.atomic.AtomicLong(0)
    val sleeps = JSONArray()
    io.github.robhannan.playtracker.core.host.Platform.now = { t0 }
    io.github.robhannan.playtracker.core.host.Platform.elapsed = { clock.get() }
    io.github.robhannan.playtracker.core.host.Platform.sleep = { ms -> synchronized(sleeps) { sleeps.put(ms) }; clock.addAndGet(ms) }
    val log = JSONArray()
    Journal.sink = { synchronized(log) { log.put(it) } }
    val store = object : SecretStore {
        override fun get(key: String) = synchronized(secrets) { secrets[key] }
        override fun has(key: String) = get(key) != null
        override fun put(key: String, value: String) { synchronized(secrets) { secrets[key] = value } }
        override fun remove(key: String) { synchronized(secrets) { secrets.remove(key) } }
    }
    val host = object : Host {
        override val db = Db(JdbcOpener(File(dir, "play.db"))) { t0 }
        override val secrets = store
        override val filesDir = dir
        override val debug = false
        override val buildSteamId = ""
        override fun bookSoon(why: String) {}
        override fun bookRefresh(console: Refresh.Console): Instant = t0
        override fun reencodeIcon(bytes: ByteArray): ByteArray? = null
    }
    host.db.writableDatabase
    case.optJSONArray("seed")?.let { seed -> for (i in 0 until seed.length()) host.db.writableDatabase.execSQL(seed.getString(i)) }
    val http = PhaseScript(fixtures, case.optJSONArray("answers") ?: JSONArray(), masks, clock)
    io.github.robhannan.playtracker.core.host.IgdbPhase.searchHttp = http
    io.github.robhannan.playtracker.core.host.SgdbPhase.reportHttp = http
    val psn = case.optJSONObject("psn")?.let { p ->
        io.github.robhannan.playtracker.core.ach.PsnHandoff(
            p.getString("access"), io.github.robhannan.playtracker.core.sources.PsnParse.parsePage(if (p.has("body")) p.getString("body") else File(fixtures, p.getString("titles")).readText()).titles, t0,
        )
    }
    val xbox = case.optJSONObject("xbox")?.let { x ->
        io.github.robhannan.playtracker.core.ach.XboxHandoff(
            io.github.robhannan.playtracker.core.sources.XboxParse.parseTitles(if (x.has("body")) x.getString("body") else File(fixtures, x.getString("titles")).readText()), x.getString("xuid"),
            if (x.isNull("remaining")) null else x.optInt("remaining"), t0,
        )
    }
    val args = case.optJSONObject("args") ?: JSONObject()
    val rx = case.optLong("rx", 0)
    val wall = case.optLong("wall", 60_000)
    fun invalid(block: () -> Any?): Any? = try { block() } catch (e: io.github.robhannan.playtracker.core.InvalidObservation) { JSONObject().put("error", e.message) }
    fun failed(block: () -> Any?): Any? = try { block() } catch (e: Exception) { JSONObject().put("error", e.javaClass.simpleName) }
    val result: Any? = when (case.getString("phase")) {
        "ach" -> failed { io.github.robhannan.playtracker.core.host.AchPhase.run(host, http, store, psn, xbox, rx, wall, t0) }
        "sgdb" -> failed { io.github.robhannan.playtracker.core.host.SgdbPhase.run(host, http, store, rx, wall, t0); null }
        "igdb" -> failed { io.github.robhannan.playtracker.core.host.IgdbPhase.run(host, http, store, rx, wall, t0) }
        "ask" -> invalid {
            JSONObject().put("body", io.github.robhannan.playtracker.core.host.IgdbPhase.ask(host, args.getString("endpoint"), args.getString("query")) { it })
        }
        "configured" -> io.github.robhannan.playtracker.core.host.IgdbPhase.configured(host)
        "saved" -> {
            val ids = args.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getLong(it) } }
            io.github.robhannan.playtracker.core.host.IgdbPhase.savedDetails(host, ids); null
        }
        "saved-one" -> { io.github.robhannan.playtracker.core.host.IgdbPhase.savedDetail(host, args.getLong("id")); null }
        "saved-art" -> {
            val entry = io.github.robhannan.playtracker.core.report.WantToPlay(
                args.getString("title"), igdbId = if (args.has("igdb")) args.getLong("igdb") else null, year = if (args.has("year")) args.getInt("year") else null,
            )
            io.github.robhannan.playtracker.core.host.SgdbPhase.savedArt(host, entry, if (args.has("steam")) args.getString("steam") else null); null
        }
        "art" -> invalid {
            val role = io.github.robhannan.playtracker.core.art.ArtRole.entries.first { it.wire == args.getString("role") }
            JSONObject().put("images", JSONArray(io.github.robhannan.playtracker.core.host.SgdbPhase.artOptions(host, args.getLong("id"), role).map { it.payload() }))
        }
        "cover" -> {
            val asked = JSONArray()
            io.github.robhannan.playtracker.core.host.ReplayCover.connect = { u ->
                asked.put(u)
                object : java.net.HttpURLConnection(java.net.URL(u)) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    // A refused connection fails when the answer is read, as HttpsURLConnection connects lazily.
                    override fun getResponseCode(): Int = if (args.optBoolean("fail")) throw java.io.IOException("refused") else args.getInt("status")
                    override fun getContentType(): String? = if (args.has("type")) args.getString("type") else null
                    override fun getContentLengthLong() = args.optLong("length", -1)
                    override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(args.getInt("size")) { (it % 251).toByte() })
                }
            }
            val r = io.github.robhannan.playtracker.core.host.ReplayCover.get(if (args.has("src")) args.getString("src") else null)
            val wire = r?.let { java.io.ByteArrayOutputStream().also { o -> it.writeTo(o) }.toByteArray() }
            val head = wire?.let { w -> String(w, Charsets.ISO_8859_1).substringBefore("\r\n\r\n") }
            JSONObject().put("asked", asked).put("head", head ?: JSONObject.NULL)
                .put("bytes", wire?.let { w -> w.size - head!!.length - 4 } ?: JSONObject.NULL)
                .put("sha", wire?.let { w -> MessageDigest.getInstance("SHA-256").digest(w).joinToString("") { "%02x".format(it) } } ?: JSONObject.NULL)
        }
        else -> error("unknown phase ${case.getString("phase")}")
    }
    val after = JSONObject().also { o -> secrets.forEach { (k, v) -> o.put(k, sha(v)) } }
    File(dir, "after.json").writeText(
        JSONObject().put("result", result ?: JSONObject.NULL).put("log", log).put("requests", http.requests).put("sleeps", sleeps)
            .put("elapsed", clock.get()).put("secrets", after).toString(),
    )
}
