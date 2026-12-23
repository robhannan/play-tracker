package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.*
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.Platform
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
            WantToPlay("Harbour Lights", igdbId = 42).observation(Golden.NOW).copy(dedupeKey = "fixture-want"),
            PlayedChoice(43, "Lunar Field", true, platforms = setOf(8)).observation(Golden.NOW).copy(dedupeKey = "fixture-played"),
        ))
    }
    (original.writableDatabase as AutoCloseable).close()
    seed.copyTo(File(dir, "rust.db"))
    val db = Db(JdbcOpener(seed.copyTo(File(dir, "kotlin.db"))))
    val sql = db.readableDatabase
    val now = Golden.NOW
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
        gameSearch = { "fixture result for $it" },
    )
    ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
        println(server.localPort)
        while (true) server.accept().use { socket ->
            socket.soTimeout = 10_000
            val response = ReceiverLogic.handle(
                socket.getInputStream().buffered(), { Golden.TOKEN.takeUnless { mode == "unprovisioned" } },
                sink = { rows ->
                    check(rows.none { it.dedupeKey == "fixture-failure" })
                    IngestResult(rows.size, 0)
                },
                web = hooks,
                phoneToken = { "golden-phone-placeholder" }, signIn = if (home) { _ -> SignInCode.Result.Refused } else null,
            )
            if (!response.isNone) response.writeTo(socket.getOutputStream())
        }
    }
}
