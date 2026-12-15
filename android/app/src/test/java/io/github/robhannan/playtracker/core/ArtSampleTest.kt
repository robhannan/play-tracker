package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.art.SgdbStored
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportFact
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.SgdbInfo
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * With REPORT_ART_SAMPLE_DIR set, writes `report-sgdb.html` and `game-sgdb.html`: synthetic play data, but the artwork addresses are real SteamGridDB
 * thumbs of three well-known games (from the trimmed answers in test resources, chosen by [SgdbPick]), so a browser shows real art loaded from the CDN.
 * A fourth game has a broken image address (its monogram shows) and a fifth has none. Otherwise does nothing.
 */
class ArtSampleTest {
    private fun res(n: String) = javaClass.getResource("/sgdb/$n")!!.readText()

    private fun art(slug: String, sgdbId: Long, name: String): GameArt {
        fun pick(role: ArtRole, f: String): ArtRef? = SgdbPick.pick(role, SgdbParse.images(res("$f-$slug.json"))!!)?.let(::ref)
        return GameArt(pick(ArtRole.POSTER, "grids"), pick(ArtRole.BACKDROP, "heroes"), pick(ArtRole.LOGO, "logos"), SgdbInfo(sgdbId, name, false))
    }

    private fun ref(s: SgdbStored) = ArtRef(s.url, s.width, s.height)

    @Test fun writeSgdbSamples() {
        val out = System.getenv("REPORT_ART_SAMPLE_DIR")
        assumeTrue(out != null)
        val dir = File(out!!).apply { mkdirs() }
        val names = listOf("Portal 2", "Astro Bot", "The Legend of Zelda: Tears of the Kingdom", "Hades II", "Balatro")
        val keys = listOf("steam" to "620", "psn" to "PPSA01325_00", "nintendo" to "0100F2C0115B6000", "steam" to "1145350", "steam" to "2379780")
        val plats = listOf("steam", "ps5", "switch2", "steam", "steam")
        val sg = listOf(art("portal2", 17830, "Portal 2"), art("astro", 5454475, "Astro Bot"), art("totk", 5303117, "The Legend of Zelda: Tears of the Kingdom"))
        sg.forEach { a -> listOfNotNull(a.poster, a.backdrop, a.logo).forEach { check(ArtUrls.normalize(it.src) == it.src) { it.src } } }
        // Game 4: an address that 404s (the page falls back to the monogram and the text title); game 5: nothing at all.
        val broken = GameArt(
            ArtRef("https://cdn2.steamgriddb.com/thumb/0000000000000000000000000000dead.jpg", 600, 900), ArtRef("https://cdn2.steamgriddb.com/hero_thumb/0000000000000000000000000000dead.jpg", 1920, 620),
            ArtRef("https://cdn2.steamgriddb.com/logo_thumb/0000000000000000000000000000dead.png", 500, 150), SgdbInfo(1, "Hades II", false),
        )
        val artMap = mapOf(1 to sg[0], 2 to sg[1], 3 to sg[2], 4 to broken)

        val now = Instant.parse("2026-12-15T21:10:00Z")
        val games = names.mapIndexed { i, n -> ReportGame(i + 1, n, listOf(ReportKey(keys[i].first, keys[i].second, "exact"))) }
        val totals = names.mapIndexed { i, _ -> ReportTotal(i + 1, plats[i], 300 + i * 200, 60 + i * 20, null, "2026-12-1${i % 5}", "2026-12-01") }
        val days = listOf(
            ReportDay(1, "steam", "2026-12-15", 120, true), ReportDay(2, "ps5", "2026-12-15", 85, true), ReportDay(3, "switch2", "2026-12-14", 45, true),
            ReportDay(4, "steam", "2026-12-14", 60, true), ReportDay(5, "steam", "2026-12-12", 140, true),
        )
        val sources = listOf(ReportSource("steam", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", true, null, 1), ReportSource("sgdb", "2026-12-15T20:41:00Z", "2026-12-15T20:41:05Z", true, null, 12))
        File(dir, "report-sgdb.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), artMap), "sample-csrf"))

        val tnow = Instant.parse("2026-12-16T12:00:00Z")
        fun detail(i: Int) = GameDetail(
            tnow, games[i], totals.filter { it.gameId == i + 1 }, days.filter { it.gameId == i + 1 },
            listOf(ReportSession(i + 1, plats[i], "2026-12-15T19:05:00Z", "2026-12-15T20:25:00Z", "exact")), 1,
            listOf(ReportFact(keys[i].first, keys[i].second, plats[i], names[i], "2026-12-15T20:41:00Z", 500, "2026-12-15T20:00:00Z", null, null, null, null)), artMap[i + 1],
        )
        File(dir, "game-sgdb.html").writeText(GamePage.render(detail(0), "sample-csrf"))
        // A game whose art addresses 404: the text title, the monogram and no backdrop show instead.
        File(dir, "game-sgdb-broken.html").writeText(GamePage.render(detail(3), "sample-csrf"))
    }
}
