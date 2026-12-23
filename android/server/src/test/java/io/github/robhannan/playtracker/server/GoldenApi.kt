package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.*
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.DbStoryStore
import io.github.robhannan.playtracker.core.db.PhoneIconRows
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.PhoneIcons
import io.github.robhannan.playtracker.core.host.Platform
import io.github.robhannan.playtracker.core.host.ReceiverWrites
import io.github.robhannan.playtracker.core.host.ReportWeb
import io.github.robhannan.playtracker.core.report.*
import io.github.robhannan.playtracker.core.setup.SignInCode
import io.github.robhannan.playtracker.server.golden.Golden
import io.github.robhannan.playtracker.server.golden.GoldenData
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.TimeZone

/** Test-only socket adapter for the real ReceiverLogic and SQLite renderers. No scheduler, secrets store or HTTP client. */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.UK)
    TimeZone.setDefault(TimeZone.getTimeZone(Golden.ZONE))
    LocalZone.current = Golden.ZONE
    Journal.sink = {}
    Platform.elapsed = { 0L }
    val mode = args[0]
    val home = mode != "shield"
    val dir = File(args[1])
    check(dir.listFiles()?.isEmpty() == true)
    val seed = File(dir, "handmade.db")
    val original = Golden.handmadeDb(seed, GoldenData.observations(), Golden.defaultFixtures())
    if (mode == "saved") {
        original.insertObservations(listOf(
            WantToPlay("Harbour Lights", igdbId = 42).observation(Golden.NOW, "fixture-want"),
            PlayedChoice(43, "Lunar Field", true, platforms = setOf(8)).observation(Golden.NOW, "fixture-played"),
        ))
    }
    // Fail inside real transactions, after earlier statements have succeeded.
    original.writableDatabase.execSQL("CREATE TRIGGER fail_row BEFORE INSERT ON observations " +
        "WHEN NEW.dedupe_key = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
    original.writableDatabase.execSQL("CREATE TRIGGER fail_item BEFORE INSERT ON ach_items " +
        "WHEN NEW.ach_id = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
    (original.writableDatabase as AutoCloseable).close()
    seed.copyTo(File(dir, "rust.db"))
    val db = Db(JdbcOpener(seed.copyTo(File(dir, "kotlin.db")))) { Golden.NOW }
    val sql = db.readableDatabase
    val now = Golden.NOW
    val queued = java.util.concurrent.atomic.AtomicBoolean()
    val writes = ReceiverWrites(db, { now }) { queued.set(true) }
    val hooks = WebHooks(
        now = { now },
        page = { csrf ->
            val data = ReportQueries.load(sql, now, listOf("steam", "psn", "xbox", "nintendo", "derive"))
            Html.render(data, csrf, Golden.ZONE, Golden.shown(), if (home) Golden.status(db) else null)
        },
        resolve = { error("no writes") },
        game = { key, csrf ->
            ReportWeb.gamePage(sql, key, csrf, { now },
                { Db.savedIgdbDetail(sql, it) }, { entry, url -> db.savedArt(entry, url).second })
        },
        achievements = { key -> ReportQueries.loadGame(sql, now, key)?.let { AchView.page(it) } },
        replay = { year ->
            val input = ReportQueries.loadReplay(sql, now, year ?: Replay.defaultYear(now))
            ReplayPage.render(Replay.compute(input), input)
        },
        replayCover = { id ->
            val art = ReportQueries.loadArt(sql, id)[id]
            val url = (art?.poster ?: art?.backdrop)?.src
            if (url?.endsWith("/480/library_600x900.jpg") == true)
                Response(200, "", "image/jpeg", listOf("X-Content-Type-Options" to "nosniff"), stream = { it.write(byteArrayOf(0, -1, 42)) })
            else null
        },
        readIcon = { PhoneIconRows.read(sql, it) },
        storeIcon = { pkg, bytes -> PhoneIcons.store(sql, pkg, bytes, Icons::reencode) },
        gameSearch = { "fixture result for $it" },
    )
    ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
        println(server.localPort)
        kotlin.concurrent.thread(isDaemon = true) {
            while (readLine() == "drain") {
                val pending = queued.getAndSet(false)
                if (pending) {
                    DeriveRunner.rebuild(sql)?.let {
                        db.recordRun("derive", now.iso(), now.iso(), true, null, it.playDays, 0L)
                    }
                    StoryResults.recompute(DbStoryStore(sql), { 0L }, null, null)
                }
                println(if (pending) "derived" else "idle")
            }
        }
        while (true) server.accept().use { socket ->
            socket.soTimeout = 10_000
            val response = ReceiverLogic.handle(
                socket.getInputStream().buffered(), { Golden.TOKEN.takeUnless { mode == "unprovisioned" } },
                sink = writes::insert,
                export = { since, limit -> Export.page(db, since, limit) },
                gpg = writes::storeGpg,
                web = hooks,
                phoneToken = { "golden-phone-placeholder" }, signIn = if (home) { _ -> SignInCode.Result.Refused } else null,
            )
            if (!response.isNone) response.writeTo(socket.getOutputStream())
        }
    }
}
