package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.PsnAch
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.ach.TrophyCounts
import io.github.robhannan.playtracker.core.ach.TrophyTitle
import io.github.robhannan.playtracker.core.ach.XboxAch
import io.github.robhannan.playtracker.core.ach.XboxAchievement
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.report.AchView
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
import io.github.robhannan.playtracker.core.report.StoryDetail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Base64

/**
 * With REPORT_ACH_SAMPLE_DIR set, writes sample pages with achievements from made-up data (invented games and ids; art is inline SVG as data: URIs, so each page
 * previews on its own). Otherwise does nothing.
 */
class AchSampleTest {
    private fun uri(svg: String) = "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(svg.toByteArray())
    private fun svg(w: Int, h: Int, c1: String, c2: String, label: String, size: Int) =
        """<svg xmlns="http://www.w3.org/2000/svg" width="$w" height="$h" viewBox="0 0 $w $h"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="$c1"/><stop offset="1" stop-color="$c2"/></linearGradient></defs><rect width="$w" height="$h" fill="url(#g)"/><text x="${w / 2}" y="${h * 0.58}" font-family="sans-serif" font-weight="700" font-size="$size" fill="#fff" text-anchor="middle">$label</text></svg>"""

    @Test fun writeAchievementSamples() {
        val out = System.getenv("REPORT_ACH_SAMPLE_DIR")
        assumeTrue(out != null)
        val dir = File(out!!).apply { mkdirs() }
        val now = Instant.parse("2026-12-16T12:00:00Z")
        fun poster(a: String, b: String, l: String) = ArtRef(uri(svg(300, 450, a, b, l, 90)), 300, 450)
        fun backdrop(a: String, b: String, l: String) = ArtRef(uri(svg(640, 360, b, a, l, 40)), 640, 360)

        // A: one game on PlayStation (PS5 trophies) and Steam (merged); B: Xbox only (gamerscore, count total unknown); C: Steam completed; D: Steam partway; E: no data.
        val astro = TrophyTitle("NPWR00001_00", "trophy2", "Starfall Odyssey", "ps5", 62, TrophyCounts(14, 5, 2, 0), TrophyCounts(22, 9, 4, 1), "2026-12-14T21:30:00Z")
        val psn = PsnAch.toRow("PPSA00001_00", "ps5", astro, now)
        val steamA = AchRow("steam", "900001", 31, 52, null, null, "2026-12-09T19:12:00Z", null, "2026-12-16T11:00:00Z")
        val xbox = XboxAch.row("1000001", XboxAchievement(24, 0, 430, 1250, 34, false), now)!!
        val steamC = AchRow("steam", "900003", 40, 40, null, null, "2026-11-20T18:00:00Z", null, "2026-12-16T11:00:00Z")
        val steamD = AchRow("steam", "900004", 7, 35, null, null, "2026-12-15T22:40:00Z", null, "2026-12-16T11:00:00Z")
        val xboxDone = XboxAch.row("1000002", XboxAchievement(50, 50, 1000, 1000, 100, true), now)!!

        val games = listOf(
            ReportGame(1, "Starfall Odyssey", listOf(ReportKey("psn", "PPSA00001_00", "name"), ReportKey("steam", "900001", "name"))),
            ReportGame(2, "Harbour Racers", listOf(ReportKey("xbox", "1000001", "exact"))),
            ReportGame(3, "Tiny Tactics", listOf(ReportKey("steam", "900003", "exact"))),
            ReportGame(4, "Moss Garden", listOf(ReportKey("steam", "900004", "exact"))),
            ReportGame(5, "Lantern Hollow", listOf(ReportKey("nintendo", "0100AAAA00000000", "exact"))),
            ReportGame(6, "Cartographer", listOf(ReportKey("xbox", "1000002", "exact"))),
        )
        val plats = listOf("ps5", "xbox", "steam", "steam", "switch2", "xbox")
        val totals = listOf(
            ReportTotal(1, "ps5", 1500, 180, null, "2026-12-14", "2026-12-01"), ReportTotal(1, "steam", 240, 60, null, "2026-12-09", "2026-12-01"),
            ReportTotal(2, "xbox", 900, 90, null, "2026-12-12", "2026-12-01"), ReportTotal(3, "steam", 500, 0, null, null, null),
            ReportTotal(4, "steam", 300, 45, null, "2026-12-15", "2026-12-10"), ReportTotal(5, "switch2", 120, 30, null, "2026-12-11", "2026-12-08"),
            ReportTotal(6, "xbox", 2400, 0, null, null, null),
        )
        val days = listOf(
            ReportDay(1, "ps5", "2026-12-14", 120, true), ReportDay(1, "ps5", "2026-12-13", 60, true), ReportDay(1, "steam", "2026-12-09", 60, true),
            ReportDay(2, "xbox", "2026-12-12", 90, true), ReportDay(4, "steam", "2026-12-15", 45, true), ReportDay(5, "switch2", "2026-12-11", 30, true),
        )
        val art = mapOf(
            1 to GameArt(poster("#1f3a6b", "#6a7bd0", "SO"), backdrop("#1f3a6b", "#6a7bd0", "Starfall Odyssey")),
            2 to GameArt(poster("#0f6b5c", "#3aa6c9", "HR")), 3 to GameArt(poster("#7a3b1c", "#e0a030", "TT")), 4 to GameArt(poster("#2b4a1f", "#8fbf4a", "MG")),
        )
        val ach = mapOf(1 to listOf(psn, steamA), 2 to listOf(xbox), 3 to listOf(steamC), 4 to listOf(steamD), 6 to listOf(xboxDone))
        val sources = listOf(
            ReportSource("steam", "2026-12-16T11:00:00Z", "2026-12-16T11:00:00Z", true, null, 1),
            ReportSource("achievements", "2026-12-16T11:00:05Z", "2026-12-16T11:00:05Z", true, null, 6),
        )
        File(dir, "report-ach.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), art, ach), "sample-csrf"))

        fun detail(i: Int, rows: List<AchRow>, plat: List<String>) = GameDetail(
            now, games[i], totals.filter { it.gameId == i + 1 }, days.filter { it.gameId == i + 1 },
            listOf(ReportSession(i + 1, plat[0], "2026-12-14T19:05:00Z", "2026-12-14T21:05:00Z", "exact")), 1,
            games[i].keys.map { ReportFact(it.source, it.sourceGameId, plat[0], games[i].name, "2026-12-16T11:00:00Z", 500, "2026-12-14T21:00:00Z", null, null, null, null) },
            art[i + 1], rows, achievementItems = if (i == 0) listOf(
                AchItem("steam", "900001", "1", "First light", "Reach the observatory.", true, "2026-12-09T19:12:00Z", 48.2, false),
                AchItem("steam", "900001", "2", "Star chart", "Map every constellation.", false, null, 7.5, false),
            ) else emptyList(),
        )
        File(dir, "achievements.html").writeText(AchView.page(detail(0, ach.getValue(1), listOf("ps5"))))
        File(dir, "game-ach-1.html").writeText(GamePage.render(detail(0, ach.getValue(1), listOf("ps5")), "sample-csrf"))
        File(dir, "game-ach-2.html").writeText(GamePage.render(detail(1, ach.getValue(2), listOf("xbox")), "sample-csrf"))

        // F: one game on Steam, PS4 and PS5 (in that source order), complete only on PS5, so the achievements sort puts PS5 first; its story was marked finished by hand.
        val ps4F = PsnAch.toRow("CUSA00006_00", "ps4", TrophyTitle("NPWR00006_00", "trophy", "Clockwork Lighthouse", "ps4", 92, TrophyCounts(15, 5, 1, 1), TrophyCounts(16, 5, 2, 1), "2018-09-02T20:10:00Z"), now)
        val ps5F = PsnAch.toRow("PPSA00006_00", "ps5", TrophyTitle("NPWR00007_00", "trophy2", "Clockwork Lighthouse", "ps5", 100, TrophyCounts(16, 5, 2, 1), TrophyCounts(16, 5, 2, 1), "2021-03-11T21:40:00Z"), now)
        val steamF = AchRow("steam", "900006", 22, 23, null, null, "2024-07-19T18:25:00Z", null, "2026-12-16T11:00:00Z")
        val gameF = ReportGame(7, "Clockwork Lighthouse", listOf(ReportKey("steam", "900006", "name"), ReportKey("psn", "CUSA00006_00", "name"), ReportKey("psn", "PPSA00006_00", "name")))
        val totalsF = listOf(ReportTotal(7, "ps4", 1860, 0, null, "2018-09-05", "2018-08-20"), ReportTotal(7, "ps5", 960, 0, null, "2021-03-11", "2021-03-01"), ReportTotal(7, "steam", 420, 0, null, "2024-07-19", "2024-07-10"))
        val storyF = StoryDetail(StoryResult(StoryState.FINISHED, null, true, null, "2018-09-05", emptyList(), false, "marked finished by hand"), emptyList())
        File(dir, "game-ach-3.html").writeText(GamePage.render(GameDetail(
            now, gameF, totalsF, emptyList(), emptyList(), 0,
            gameF.keys.map { ReportFact(it.source, it.sourceGameId, if (it.source == "steam") "steam" else if (it.sourceGameId.startsWith("CUSA")) "ps4" else "ps5", gameF.name, "2026-12-16T11:00:00Z", 500, null, null, null, null, null) },
            GameArt(poster("#3b2a5c", "#c08a3e", "CL"), backdrop("#3b2a5c", "#c08a3e", "Clockwork Lighthouse")), listOf(steamF, ps4F, ps5F), story = storyF,
        ), "sample-csrf"))
    }
}
