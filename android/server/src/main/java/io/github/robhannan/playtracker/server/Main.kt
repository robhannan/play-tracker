// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.host.Collect
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.ReceiverServer
import io.github.robhannan.playtracker.core.LocalZone
import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.host.ServerActions
import io.github.robhannan.playtracker.core.report.ServerPanel
import java.io.File
import kotlin.system.exitProcess

/**
 * Playd on a home server (WP15). Settings come from the environment, so a compose file can set them; none of them is a secret:
 * - `PLAYD_DATA`: the data directory (database, encrypted secrets, collect.json); default `/data`.
 * - `PLAYD_KEY_FILE`: the secrets key; default `/run/secrets/playd_key` if present, else `/keys/playd.key` (made on first start). Never inside the data.
 * - `PLAYD_PORT`: the receiver's port; default 8473.
 * - `PLAYD_DEBUG=1`: read the debug flag files in the data directory, as the SHIELD's debug build does.
 * - `PLAYD_URL`: the address (or addresses, separated by spaces or commas) people open the report at, like `http://192.168.1.20:8473`, for Settings'
 *   sign-in and phone pairing codes. Inside a container the app can't see the host's address; without it those use the address the browser used.
 *
 * Commands ([USAGE]); everything but `serve` prints to this terminal only, never to the log ([Cli]).
 */
fun main(args: Array<String>) {
    when (args.firstOrNull() ?: "serve") {
        "serve" -> serve()
        "token" -> token()
        "setup-code" -> println(Cli.setupCode(store()))
        "secret" -> secret(args.drop(1))
        "golden" -> golden(args.drop(1))
        "help", "--help", "-h" -> println(USAGE)
        else -> usage()
    }
}

private const val USAGE = """usage: playd [command]
  serve                 run the receiver and the hourly collect run (the default)
  setup-code            print a one-time code that signs a browser in to the report (15 minutes)
  token                 print the receiver token (for the Mac agent and the tools)
  secret set <key>      store a key or token: the value comes from stdin, or a hidden prompt in a terminal
  secret list           the names of the stored secrets
  secret delete <key>   remove a stored secret
  golden <out-dir> [--fixtures <dir>]
                        write the golden corpus for the Rust port (development only: rust/golden/README.md)"""

private fun usage(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}

private fun secret(args: List<String>) {
    val store = store()
    try {
        when (args.firstOrNull()) {
            "set" -> { val key = args.getOrNull(1) ?: usage(); println(Cli.secretSet(store, key, Cli.readValue(key))) }
            "list" -> store.keys().forEach(::println)
            "delete" -> println(Cli.secretDelete(store, args.getOrNull(1) ?: usage()))
            else -> usage()
        }
    } catch (e: IllegalArgumentException) {
        fail(e.message)
    }
}

/** The secrets store of an installed server, for the commands: the key must exist already (`serve` makes it on first start). */
private fun store(): FileSecrets {
    val config = try { Config(System.getenv()) } catch (e: IllegalArgumentException) { fail(e.message) }
    return try {
        FileSecrets(File(config.data, "secrets"), FileSecrets.loadKey(config.keyFile, create = false))
    } catch (e: Exception) {
        fail("${e.message ?: e.javaClass.simpleName} (start the server once first)")
    }
}

private class Config(env: Map<String, String>) {
    val data = File(env["PLAYD_DATA"]?.takeIf { it.isNotBlank() } ?: "/data").absoluteFile
    val keyFile = FileSecrets.keyFile(env["PLAYD_KEY_FILE"], data)
    val port = env["PLAYD_PORT"]?.toIntOrNull() ?: ReceiverServer.PORT
    val debug = env["PLAYD_DEBUG"] == "1"
    val urls = ServerPanel.baseUrls(env["PLAYD_URL"])

    /** Only the server's own default key is made; a key the user named or supplied must exist. */
    val makeKey = env["PLAYD_KEY_FILE"].isNullOrBlank() && keyFile.path == File(FileSecrets.MADE_KEY).absolutePath

    fun secrets() = FileSecrets(File(data, "secrets"), FileSecrets.loadKey(keyFile, makeKey))
}

private fun serve() {
    StdoutJournal.install()
    ServerPlatform.install()
    val config = try { Config(System.getenv()) } catch (e: IllegalArgumentException) { fail(e.message) }
    config.data.mkdirs()
    val secrets = try { config.secrets() } catch (e: Exception) { fail(e.message ?: e.javaClass.simpleName) }
    secrets.ensureToken(SecretStore.RECEIVER_TOKEN)
    secrets.ensureToken(SecretStore.PHONE_TOKEN)

    lateinit var scheduler: Scheduler
    val host = ServerHost(config.data, secrets, config.debug, { scheduler }, config.urls)
    scheduler = Scheduler(File(config.data, "collect.json"), { psn, catchUp -> Collect.run(host, psn, catchUp) })

    // "A date" is local to the Settings zone, else TZ; set before the start-up derive, which rebuilds when the zone changed since the last one.
    LocalZone.current = ServerActions.startZone(host, host.server)
    Journal.log("time zone: ${LocalZone.current.id}")

    // As the SHIELD's service: open the database first (a migration runs here), then bring the derived tables up to date in the background.
    try { host.db.writableDatabase } catch (e: Exception) { fail("cannot open ${File(config.data, "play.db")}: ${e.message}") }
    Thread({ runCatching { DeriveRunner.runNow(host) }.onFailure { Journal.log("start-up derive failed: ${it.javaClass.simpleName}") } }, "derive-start").start()

    val receiver = ReceiverServer(host, config.port)
    if (!receiver.start()) fail("the receiver could not listen on port ${config.port}")
    scheduler.start()
    Runtime.getRuntime().addShutdownHook(Thread {
        Journal.log("stopping")
        receiver.stop()
        scheduler.stop()
    })
    Journal.log("Playd server running: data ${config.data}, port ${config.port}" + (if (config.urls.isEmpty()) "" else ", address ${config.urls.joinToString(" ")}"))
}

/** `golden <out-dir> [--fixtures <dir>]`: the corpus ([io.github.robhannan.playtracker.server.golden.Golden]); the fixtures default to the repo's. */
private fun golden(args: List<String>) {
    val out = args.firstOrNull()?.takeIf { !it.startsWith("--") } ?: usage()
    val i = args.indexOf("--fixtures")
    val fixtures = if (i >= 0) File(args.getOrNull(i + 1) ?: usage()) else io.github.robhannan.playtracker.server.golden.Golden.defaultFixtures()
    try {
        io.github.robhannan.playtracker.server.golden.Golden.run(File(out), fixtures)
    } catch (e: IllegalArgumentException) {
        fail(e.message)
    }
    println("golden corpus written to $out")
}

private fun token() {
    val t = store().get(SecretStore.RECEIVER_TOKEN) ?: fail("no receiver token yet: start the server once")
    println(t)
}

private fun fail(msg: String?): Nothing {
    System.err.println("playd: ${msg ?: "failed"}")
    exitProcess(1)
}
