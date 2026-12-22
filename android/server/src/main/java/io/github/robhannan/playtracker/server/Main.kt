package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.host.Collect
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.ReceiverServer
import io.github.robhannan.playtracker.core.host.SecretStore
import java.io.File
import kotlin.system.exitProcess

/**
 * Playd on a home server (WP15). Settings come from the environment, so a compose file can set them; none of them is a secret:
 * - `PLAYD_DATA`: the data directory (database, encrypted secrets, collect.json); default `/data`.
 * - `PLAYD_KEY_FILE`: the secrets key; default `/run/secrets/playd_key` if present, else `/keys/playd.key` (made on first start). Never inside the data.
 * - `PLAYD_PORT`: the receiver's port; default 8473.
 * - `PLAYD_DEBUG=1`: read the debug flag files in the data directory, as the SHIELD's debug build does.
 *
 * Commands: `serve` (the default) runs the receiver and the collect schedule; `token` prints the receiver token, once, to this terminal and nowhere else.
 */
fun main(args: Array<String>) {
    when (args.firstOrNull() ?: "serve") {
        "serve" -> serve()
        "token" -> token()
        else -> {
            System.err.println("usage: server [serve | token]")
            exitProcess(2)
        }
    }
}

private class Config(env: Map<String, String>) {
    val data = File(env["PLAYD_DATA"]?.takeIf { it.isNotBlank() } ?: "/data").absoluteFile
    val keyFile = FileSecrets.keyFile(env["PLAYD_KEY_FILE"], data)
    val port = env["PLAYD_PORT"]?.toIntOrNull() ?: ReceiverServer.PORT
    val debug = env["PLAYD_DEBUG"] == "1"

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
    val host = ServerHost(config.data, secrets, config.debug) { scheduler }
    scheduler = Scheduler(File(config.data, "collect.json"), { psn, catchUp -> Collect.run(host, psn, catchUp) })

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
    Journal.log("Playd server running: data ${config.data}, port ${config.port}")
}

private fun token() {
    val config = try { Config(System.getenv()) } catch (e: IllegalArgumentException) { fail(e.message) }
    val secrets = try { FileSecrets(File(config.data, "secrets"), FileSecrets.loadKey(config.keyFile, create = false)) } catch (e: Exception) { fail(e.message ?: e.javaClass.simpleName) }
    val t = secrets.get(SecretStore.RECEIVER_TOKEN) ?: fail("no receiver token yet: start the server once")
    println(t)
}

private fun fail(msg: String?): Nothing {
    System.err.println("playd: ${msg ?: "failed"}")
    exitProcess(1)
}
