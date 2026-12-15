package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.PlatformIcons
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** With REPORT_HERO_SAMPLE_DIR set: `report-hero.html`, `report-hero-noart.html` and `icons.html` (synthetic play data, real SteamGridDB thumbs). */
class HeroSampleTest {
    private fun res(n: String) = javaClass.getResource("/sgdb/$n")!!.readText()
    private fun art(slug: String): GameArt {
        fun pick(role: ArtRole, f: String) = SgdbPick.pick(role, SgdbParse.images(res("$f-$slug.json"))!!)?.let { ArtRef(it.url, it.width, it.height) }
        return GameArt(pick(ArtRole.POSTER, "grids"), pick(ArtRole.BACKDROP, "heroes"), pick(ArtRole.LOGO, "logos"))
    }

    @Test fun write() {
        val out = System.getenv("REPORT_HERO_SAMPLE_DIR")
        assumeTrue(out != null)
        val dir = File(out!!).apply { mkdirs() }
        val now = Instant.parse("2026-12-15T21:10:00Z")
        val names = listOf("Portal 2", "Astro Bot", "The Legend of Zelda: Tears of the Kingdom", "Balatro")
        val keys = listOf("steam" to "620", "psn" to "PPSA01325_00", "nintendo" to "0100F2C0115B6000", "steam" to "2379780")
        val plats = listOf("steam", "ps5", "switch2", "mac")
        val games = names.mapIndexed { i, n -> ReportGame(i + 1, n, listOf(ReportKey(keys[i].first, keys[i].second, "exact"))) }
        val totals = names.mapIndexed { i, _ -> ReportTotal(i + 1, plats[i], 300 + i * 200, 60 + i * 20, null, "2026-12-1${5 - i}", "2026-12-01") }
        val days = names.mapIndexed { i, _ -> ReportDay(i + 1, plats[i], "2026-12-1${5 - i}", 120 - i * 20, true) }
        val sources = listOf(ReportSource("steam", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", true, null, 1))
        val artMap = mapOf(1 to art("portal2"), 2 to art("astro"), 3 to art("totk"))
        File(dir, "report-hero.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), artMap), "c"))
        File(dir, "report-hero-noart.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), emptyMap()), "c"))
        val sb = StringBuilder("<!DOCTYPE html><meta charset=utf-8><body style='margin:0;padding:16px;background:#222;color:#fff;font:14px sans-serif'><div style='display:flex;gap:24px;flex-wrap:wrap'>")
        for (p in PlatformIcons.IDS) sb.append("<div style='text-align:center'><div style='width:48px;height:48px;display:block'>").append(PlatformIcons.svg(p, p).replace("class=\"pi\"", "width=\"48\" height=\"48\"")).append("</div>$p</div>")
        File(dir, "icons.html").writeText(sb.append("</div>").toString())
    }
}
