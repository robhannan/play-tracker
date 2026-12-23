package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Refresh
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
