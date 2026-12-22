package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.Replay
import io.github.robhannan.playtracker.core.report.ReplayInput
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.report.ReplayUnlock
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate

/**
 * Writes a sample Replay from made-up data (no real play history) when REPLAY_SAMPLE_OUT names a file, to look at in a browser. The posters are
 * inline SVG stand-ins so the sample needs no network. Otherwise it does nothing.
 */
class ReplaySampleTest {
    @Test fun writeSampleReplay() {
        val out = System.getenv("REPLAY_SAMPLE_OUT")
        assumeTrue(out != null)
        val now = Instant.parse("2026-12-18T21:10:00Z")
        val names = listOf(
            "Hades II" to "steam", "Astro Bot" to "ps5", "Mario Kart World" to "switch2", "Balatro" to "mac", "HELLDIVERS™ 2" to "ps5", "Crusader Kings III" to "steam",
            "Forza Horizon 5" to "xbox", "Breath of the Wild" to "switch", "Celeste" to "deck", "Monument Valley 3" to "android", "Stardew Valley" to "steam", "Tetris Effect" to "ps5",
            "Outer Wilds" to "steam", "Animal Well" to "switch2", "Pentiment" to "pc", "Vampire Survivors" to "android",
        )
        val games = names.mapIndexed { i, (n, p) -> ReportGame(i + 1, n, listOf(ReportKey(if (p == "ps5") "psn" else "steam", "${i + 1}", "exact"))) }
        val plat = names.mapIndexed { i, (_, p) -> i + 1 to p }.toMap()
        val rnd = java.util.Random(7)
        val days = ArrayList<ReportDay>()
        var d = LocalDate.parse("2026-01-02")
        while (d.isBefore(LocalDate.parse("2026-12-18"))) {
            if (rnd.nextInt(10) < 6) {
                val n = 1 + rnd.nextInt(2)
                repeat(n) {
                    // weight towards the first few games, and a summer of Hades
                    val gid = if (d.monthValue in 6..8 && rnd.nextBoolean()) 1 else 1 + (Math.abs(rnd.nextGaussian()) * 4).toInt().coerceAtMost(names.size - 1)
                    val wk = d.dayOfWeek.value >= 6
                    val known = plat[gid] != "xbox"
                    days.add(ReportDay(gid, plat[gid]!!, d.toString(), if (known) 20 + rnd.nextInt(if (wk) 220 else 110) else 0, known, if (d.isBefore(LocalDate.parse("2026-12-15")) && plat[gid] == "ps5") "import" else "delta"))
                }
            }
            d = d.plusDays(1 + rnd.nextInt(2).toLong())
        }
        val merged = days.groupBy { Triple(it.gameId, it.platform, it.date) }.map { (_, l) -> l[0].copy(minutes = l.sumOf { it.minutes }) }
        val sessions = (1..40).map { i ->
            val day = LocalDate.parse("2026-01-01").plusDays((i * 8).toLong())
            val startH = listOf(19, 20, 21, 22, 13, 21)[i % 6]
            val start = day.atTime(startH, (i * 7) % 60).atZone(java.time.ZoneId.of("Europe/London")).toInstant()
            ReportSession(if (i % 3 == 0) 4 else 1, if (i % 3 == 0) "mac" else "deck", start.toString(), start.plusSeconds((45 + (i * 13) % 150) * 60L).toString(), "exact")
        }
        val unlocks = (1..180).map { i ->
            val gid = 1 + (i % 7)
            ReplayUnlock(gid, "Achievement $i", LocalDate.parse("2026-01-05").plusDays((i * 2).toLong()).toString() + "T20:00:00Z", if (i == 77) 0.7 else 5.0 + (i % 60), null, "steam")
        }
        val evidence = unlocks.groupBy { LocalDate.parse(it.earnedAt.substring(0, 10)) }.mapValues { e -> e.value.map { HeatUnk(it.gameId, 1) } }
        val colours = listOf("#6a3cff", "#c2185b", "#ff8f1f", "#00c6a7", "#1f3b8f", "#b9f227", "#40e6ba", "#f2c14e")
        fun svg(name: String, i: Int, w: Int, h: Int): String {
            val c1 = colours[i % colours.size]; val c2 = colours[(i + 3) % colours.size]
            val body = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 $w $h'><defs><linearGradient id='g' x1='0' y1='0' x2='1' y2='1'><stop offset='0' stop-color='$c1'/><stop offset='1' stop-color='$c2'/></linearGradient></defs>" +
                "<rect width='$w' height='$h' fill='url(#g)'/><text x='50%' y='55%' font-family='system-ui' font-weight='800' font-size='${w / 9}' fill='white' text-anchor='middle'>${name.take(14).replace("&", "")}</text></svg>"
            return "data:image/svg+xml;utf8," + java.net.URLEncoder.encode(body, "UTF-8").replace("+", "%20")
        }
        val art = games.associate { g ->
            g.id to GameArt(poster = ArtRef(svg(g.name, g.id, 600, 900), 600, 900), backdrop = if (g.id == 1) ArtRef(svg(g.name, g.id + 2, 1920, 620), 1920, 620) else null)
        }
        val inp = ReplayInput(
            now, 2026, games, merged, sessions, unlocks, evidence,
            firstSeen = mapOf(1 to LocalDate.parse("2026-01-02"), 3 to LocalDate.parse("2026-02-02"), 5 to LocalDate.parse("2026-03-03"), 9 to LocalDate.parse("2026-04-01"), 14 to LocalDate.parse("2026-05-01")),
            finished = mapOf(1 to LocalDate.parse("2026-08-21"), 2 to LocalDate.parse("2026-03-14"), 8 to LocalDate.parse("2026-11-02")), completed = setOf(2, 9),
            art = art, years = listOf(2026, 2025, 2024, 2022, 2019), trackedSince = LocalDate.parse("2026-12-15"),
        )
        File(out).apply { parentFile?.mkdirs(); writeText(ReplayPage.render(Replay.compute(inp), inp)) }
    }
}
