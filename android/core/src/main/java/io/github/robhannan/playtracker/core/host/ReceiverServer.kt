package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.Export
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ReceiverLogic
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.WebHooks
import io.github.robhannan.playtracker.core.ach.AchGpg
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.setup.SignInCode
import io.github.robhannan.playtracker.core.sources.EaSignIn
import io.github.robhannan.playtracker.core.sources.EaSource
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The receiver (4.4): one thread blocked in accept(), a short-lived thread per request, at most [MAX_CONCURRENT] at once. No timers. The HTTP handling is
 * core/ReceiverHttp.kt; this is the socket and what the routes store. The SHIELD runs it in a foreground service (android/Receiver.kt), the home server
 * from its main.
 */
class ReceiverServer(private val c: Host, private val port: Int = PORT) {
    private var server: ServerSocket? = null
    private val active = AtomicInteger(0)

    /** Starts listening unless already listening; false when the port could not be bound (logged). */
    @Synchronized
    fun start(): Boolean {
        if (server?.isClosed == false) return true
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
        } catch (e: Exception) {
            Journal.log("receiver cannot listen on $port: ${e.javaClass.simpleName}")
            return false
        }
        server = ss
        Journal.log("receiver listening on $port")
        val web = ReportWeb.hooks(c)
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                if (active.incrementAndGet() > MAX_CONCURRENT) { active.decrementAndGet(); runCatching { s.close() }; continue }
                Thread({ try { handle(s, web) } finally { active.decrementAndGet() } }, "receiver-req").start()
            }
        }, "receiver-accept").start()
        return true
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun handle(s: Socket, web: WebHooks) {
        val secrets = c.secrets
        val db = c.db
        val writes = ReceiverWrites(db, Instant::now) { DeriveRunner.request(c) }
        val stored = ReceiverSecrets(secrets, db, { UrlHttp(5_000, 8_000) }, Instant::now) { c.bookSoon(it) }
        s.use {
            try {
                it.soTimeout = 10_000
                val resp = ReceiverLogic.handle(
                    BufferedInputStream(it.getInputStream()),
                    { secrets.get(SecretStore.RECEIVER_TOKEN) },
                    writes::insert,
                    web,
                    { since, limit -> Export.page(db, since, limit).also { p -> Journal.log("export: ${p.count} row(s) after $since") } },
                    { secrets.get(SecretStore.PHONE_TOKEN) },
                    writes::storeGpg,
                    { console -> c.bookRefresh(console) },
                    eaSession = stored::storeEaSession,
                    signIn = if (c.signInByCode) { code -> stored.signIn(code, it.inetAddress.hostAddress) } else null,
                )
                if (resp.isNone) return@use
                if (resp.status == 401) Journal.log("receiver: 401 from ${it.inetAddress.hostAddress}")
                it.getOutputStream().apply { resp.writeTo(this); flush() }
            } catch (e: Exception) {
                Journal.log("receiver request failed: ${e.javaClass.simpleName}")
            }
        }
    }

    companion object {
        const val PORT = 8473
        private const val MAX_CONCURRENT = 8
    }
}

/** Shared by the socket receiver and the differential test with a controlled derive queue. */
class ReceiverWrites(private val db: Db, private val clock: () -> Instant, private val request: () -> Unit) {
    fun insert(list: List<Observation>) =
        db.insertObservations(list).also { r ->
            Journal.log("receiver: stored ${r.stored}, duplicates ${r.duplicates}")
            if (list.any { it.source == ReceiverLogic.PHONE_SOURCE }) {
                val now = clock().iso()
                runCatching { db.recordRun(ReceiverLogic.PHONE_SOURCE, now, now, true, null, r.stored, null) }
            }
            if (r.stored > 0) request()
            if (r.stored > 0 && list.any { it.kind == Kind.ART }) db.replayArt()
        }

    /**
     * `POST /v1/gpg` (WP14 part B): the Mac's Google Play Games push, stored in one transaction ([Db.commitGpg]), then a `runs` row for source `gpg` (the
     * Sources card's "Google Play Games" last send; count = achievements new to the db) and a derive request (which also brings the story results up to date,
     * new items or not). A failure records a failed run with the exception's class name only, and the receiver answers 500.
     */
    fun storeGpg(parsed: AchGpg.Parsed): Int {
        val started = clock().iso()
        val run = AchGpg.RUN_SOURCE
        val s = try {
            db.commitGpg(parsed)
        } catch (e: Exception) {
            runCatching { db.recordRun(run, started, clock().iso(), false, "not stored: ${e.javaClass.simpleName}", null, null) }
            Journal.log("gpg: not stored (${e.javaClass.simpleName}: ${e.message?.substringBefore(", while compiling")?.take(160)})")
            throw e
        }
        Journal.log("gpg: ${parsed.games} game(s), ${parsed.achievements} achievement(s) (${s.newItems} new), ${parsed.skipped} skipped, last played ${s.observations.stored} new")
        runCatching { db.recordRun(run, started, clock().iso(), true, null, s.newItems, null) }
        request()
        return s.observations.stored
    }
}

/** The receiver's secret writes (the phone's EA sign-in, sign-in codes), shared by the socket receiver and the differential test with fakes. */
class ReceiverSecrets(
    private val secrets: SecretStore, private val db: Db, private val http: () -> io.github.robhannan.playtracker.core.Http,
    private val clock: () -> Instant, private val bookSoon: (String) -> Unit,
) {
    /** A code from `playd setup-code` ([SignInCode]); the log says whether it worked and from where, never the code. */
    fun signIn(code: String, from: String?): SignInCode.Result {
        val store = object : SignInCode.Store {
            override fun get(key: String) = secrets.get(key)
            override fun put(key: String, value: String) = secrets.put(key, value)
            override fun remove(key: String) = secrets.remove(key)
        }
        return SignInCode.redeem(store, code, clock()).also { r ->
            Journal.log(if (r is SignInCode.Result.Ok) "sign-in: code accepted from $from${if (r.first) " (first sign-in)" else ""}" else "sign-in: code refused from $from")
        }
    }

    /**
     * `POST /v1/ea-session`: the phone's EA sign-in, checked with EA ([EaSignIn.accept]) and then kept in the secrets store. A good sign-in is recorded as
     * a good `ea` run (so Settings shows it signed in at once) and books a catch-up run, which brings in the EA playtime within minutes.
     */
    fun storeEaSession(body: String) {
        val ctx = SourceContext(http(), secrets, { Journal.log(it) }, clock)
        val jar = try {
            EaSignIn.accept(body, ctx)
        } catch (e: SourceException) {
            Journal.log("ea: sign-in from the phone not accepted (${e.message})")
            throw e
        }
        secrets.put(EaSource.KEY, jar.toString())
        val now = clock().iso()
        runCatching { db.recordRun(EaSource.SOURCE, now, now, true, null, null, null) }
        Journal.log("ea: new sign-in stored from the phone")
        runCatching { bookSoon("ea sign-in") }
    }
}
