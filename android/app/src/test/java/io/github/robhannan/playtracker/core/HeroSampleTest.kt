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
        // Icon sheet: every icon at 24 px (the banner size is 18) and 48 px, light and dark; Switch and Switch 2 sit next to each other.
        val ids = listOf("switch", "switch2") + PlatformIcons.IDS.filter { it != "switch" && it != "switch2" }
        fun row(bg: String, fg: String): String {
            val sb = StringBuilder("<div style='background:$bg;color:$fg;padding:16px;display:flex;gap:28px;flex-wrap:wrap;align-items:flex-end'>")
            for (p in ids) {
                val big = PlatformIcons.svg(p, p, "big").let { if (p == "switch2") it else it }
                sb.append("<div style='text-align:center;font:12px sans-serif'><div style='height:48px;display:flex;align-items:center;justify-content:center'>").append(big).append("</div>")
                    .append("<div style='height:24px;display:flex;align-items:center;justify-content:center;margin-top:8px'>").append(PlatformIcons.svg(p, p, "sm")).append("</div>").append(p).append("</div>")
            }
            return sb.append("</div>").toString()
        }
        val css = "<style>.big{height:48px;width:48px}.big.pw{width:70px}.sm{height:18px;width:18px}.sm.pw{width:26px}</style>"
        File(dir, "icons.html").writeText("<!DOCTYPE html><meta charset=utf-8><body style='margin:0'>" + css + row("#fff", "#201e23") + row("#151418", "#fcfbfe") + "</body>")
    }
}
