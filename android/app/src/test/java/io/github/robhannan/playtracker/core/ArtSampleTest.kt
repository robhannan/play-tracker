package io.github.robhannan.playtracker.core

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
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * With REPORT_ART_SAMPLE_DIR set, writes sample pages that use made-up artwork: SVG placeholders (posters, wide images, a transparent logo)
 * referenced by relative paths (`art/...`), so the layout with posters can be looked at in a browser. Nothing real is used. Otherwise does nothing.
 */
class ArtSampleTest {
    private fun svg(w: Int, h: Int, c1: String, c2: String, label: String, size: Int) =
        """<svg xmlns="http://www.w3.org/2000/svg" width="$w" height="$h" viewBox="0 0 $w $h"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="$c1"/><stop offset="1" stop-color="$c2"/></linearGradient></defs><rect width="$w" height="$h" fill="url(#g)"/><circle cx="${w * 0.75}" cy="${h * 0.3}" r="${minOf(w, h) * 0.25}" fill="rgba(255,255,255,.12)"/><text x="${w / 2}" y="${h * 0.58}" font-family="sans-serif" font-weight="700" font-size="$size" fill="#fff" text-anchor="middle">$label</text></svg>"""

    private fun logo(text: String) =
        """<svg xmlns="http://www.w3.org/2000/svg" width="300" height="100" viewBox="0 0 300 100"><text x="150" y="64" font-family="Georgia,serif" font-weight="700" font-size="46" fill="#f3e9c6" stroke="#6b4a12" stroke-width="1.5" text-anchor="middle" letter-spacing="2">$text</text></svg>"""

    @Test fun writeArtSamples() {
        val out = System.getenv("REPORT_ART_SAMPLE_DIR")
        assumeTrue(out != null)
        val dir = File(out!!)
        val art = File(dir, "art").apply { mkdirs() }
        val pal = listOf("#3b2a7a" to "#d4527a", "#0f6b5c" to "#3aa6c9", "#7a3b1c" to "#e0a030", "#1f3a6b" to "#6a7bd0", "#5c1f2e" to "#c8553d", "#2b4a1f" to "#8fbf4a")
        val names = listOf("Hades II", "Astro Bot", "Balatro", "Crusader Kings III", "Mario Kart World", "Forza Horizon 5")
        val ids = listOf("1145350", "PPSA01325_00", "2379780", "1158310", "0100152000022000", "1879711")
        val plats = listOf("steam", "ps5", "steam", "steam", "switch2", "xbox")
        names.forEachIndexed { i, n ->
            val (a, b) = pal[i]
            File(art, "poster-$i.svg").writeText(svg(300, 450, a, b, n.split(' ').joinToString("") { it.take(1) }, 90))
            File(art, "backdrop-$i.svg").writeText(svg(640, 360, b, a, n, 40))
            File(art, "logo-$i.svg").writeText(logo(n.uppercase()))
        }
        File(art, "square.svg").writeText(svg(370, 370, "#0070d1", "#9b5de5", "AB", 110))
        fun poster(i: Int) = ArtRef("art/poster-$i.svg", 300, 450)
        fun backdrop(i: Int) = ArtRef("art/backdrop-$i.svg", 640, 360)
        fun logoRef(i: Int) = ArtRef("art/logo-$i.svg", 300, 100)

        val now = Instant.parse("2026-12-15T21:10:00Z")
        val games = names.mapIndexed { i, n -> ReportGame(i + 1, n, listOf(ReportKey(plats[i].let { if (it == "ps5") "psn" else if (it == "switch2") "nintendo" else it }, ids[i], "exact"))) }
        val totals = names.mapIndexed { i, _ -> ReportTotal(i + 1, plats[i], 300 + i * 200, 60 + i * 20, null, "2026-12-1${i % 5}", "2026-12-01") }
        val days = listOf(
            ReportDay(1, "steam", "2026-12-15", 120, true), ReportDay(2, "ps5", "2026-12-15", 85, true), ReportDay(3, "steam", "2026-12-14", 45, true),
            ReportDay(4, "steam", "2026-12-14", 60, true), ReportDay(5, "switch2", "2026-12-12", 140, true), ReportDay(6, "xbox", "2026-12-11", 0, false),
        )
        // Games 1 to 4 have art (the fourth only a wide image), the fifth and sixth keep their monograms.
        val artMap = mapOf(1 to GameArt(poster(0), backdrop(0), logoRef(0)), 2 to GameArt(poster(1)), 3 to GameArt(ArtRef("art/square.svg", 370, 370)), 4 to GameArt(backdrop = backdrop(3)))
        val sources = listOf(ReportSource("steam", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", true, null, 1), ReportSource("art", "2026-12-15T20:41:00Z", "2026-12-15T20:41:05Z", true, null, 8))
        File(dir, "report-art.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), artMap), "sample-csrf"))

        val tnow = Instant.parse("2026-12-16T12:00:00Z")
        fun detail(i: Int, a: GameArt?) = GameDetail(
            tnow, games[i], totals.filter { it.gameId == i + 1 }, days.filter { it.gameId == i + 1 },
            listOf(ReportSession(i + 1, plats[i], "2026-12-15T19:05:00Z", "2026-12-15T20:25:00Z", "exact")), 1,
            listOf(ReportFact(games[i].keys[0].source, ids[i], plats[i], names[i], "2026-12-15T20:41:00Z", 500, "2026-12-15T20:00:00Z", null, null, null, null)), a,
        )
        File(dir, "game-art-1.html").writeText(GamePage.render(detail(0, artMap[1]), "sample-csrf"))                                   // poster + backdrop + logo
        File(dir, "game-art-2.html").writeText(GamePage.render(detail(1, GameArt(poster(1), backdrop(1))), "sample-csrf"))             // no logo: text title over the backdrop
        File(dir, "game-art-3.html").writeText(GamePage.render(detail(2, artMap[3]), "sample-csrf"))                                    // a square poster only
        File(dir, "game-art-4.html").writeText(GamePage.render(detail(3, GameArt(backdrop = backdrop(3), logo = logoRef(3))), "sample-csrf"))   // logo and backdrop, monogram tile
    }
}
