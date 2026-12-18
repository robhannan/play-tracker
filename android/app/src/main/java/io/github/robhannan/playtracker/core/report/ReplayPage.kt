package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.derive.Totals
import java.time.ZoneId

/**
 * The year's Replay (`GET /replay`, `?y=2025` for another year): a story of full-screen slides in the manner of the music and video services' year-end
 * recaps, built from [ReplayStats]. One self-contained document like the report: inline CSS and JS, images only from the allow-listed art hosts, every
 * outside string through [Html.esc]. Without JS it is a plain scroll of slides (each snaps into place); the script adds the progress bar, tap and key
 * navigation, and the reveal and count-up animations (skipped under reduced motion).
 */
object ReplayPage {
    const val PATH = "/replay"
    const val COVER = "$PATH/cover/"

    /** `/replay?y=<year>`. */
    fun href(year: Int): String = "$PATH?y=$year"

    /** The year asked for in [target] (`?y=2025`), or null for the default; only a four-digit year from 1990 to next year is accepted. */
    fun yearParam(target: String, now: java.time.Instant, zone: ZoneId = Totals.LONDON): Int? {
        val q = target.substringAfter('?', "")
        val y = q.split('&').firstOrNull { it.startsWith("y=") }?.removePrefix("y=") ?: return null
        if (y.length != 4 || !y.all { it.isDigit() }) return null
        val n = y.toInt()
        return n.takeIf { it in 1990..(now.atZone(zone).year + 1) }
    }

    private fun esc(s: String?) = Html.esc(s)

    /** Platform colours for the dark slides (the report's dark-mode chip colours). */
    private fun colour(p: String): String = when (p) {
        "steam" -> "#af92ff"; "deck" -> "#ffb879"; "mac" -> "#80baff"; "ps5" -> "#70deeb"; "ps4" -> "#919cff"; "switch2" -> "#ff8193"; "switch" -> "#ffa183"
        "xbox" -> "#b2dc75"; "pc" -> "#71d6a0"; "android" -> "#40e6ba"; else -> "#b3afbe"
    }

    private val SHORT_MONTHS = listOf("J", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")

    fun render(s: ReplayStats, input: ReplayInput, zone: ZoneId = Totals.LONDON): String {
        val sb = StringBuilder(48 * 1024)
        sb.append("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">")
        sb.append("<meta name=\"color-scheme\" content=\"dark\"><meta name=\"theme-color\" content=\"#0b0a10\"><meta name=\"referrer\" content=\"no-referrer\">").append(Favicon.LINK)
        sb.append("<title>").append(s.year).append(" Replay - Playd</title><style>").append(CSS).append("</style></head><body>").append(PlatformIcons.sprite())
        sb.append("<div class=\"bar\" id=\"bar\" aria-hidden=\"true\"></div>")
        sb.append("<a class=\"x\" href=\"/\" aria-label=\"Close Replay, back to report\" title=\"Back to report\"><svg viewBox=\"0 0 16 16\" width=\"18\" height=\"18\" aria-hidden=\"true\"><path d=\"M3.5 3.5l9 9m0-9-9 9\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\"/></svg></a>")
        sb.append("<main class=\"deck\" id=\"deck\">")
        val art = input.art
        if (s.games.isEmpty()) {
            empty(sb, s, input)
        } else {
            intro(sb, s, zone)
            time(sb, s)
            library(sb, s, art)
            topGame(sb, s, art)
            topFive(sb, s, art)
            if (s.platforms.isNotEmpty()) platforms(sb, s)
            rhythm(sb, s)
            s.busiestDay?.let { busiestDay(sb, s, it, input, art) }
            s.hours?.let { clock(sb, s, it, zone) }
            if (s.newGames.isNotEmpty()) newGames(sb, s, art)
            if (s.unlocks > 0) achievements(sb, s, art)
            if (s.finished.isNotEmpty() || s.completed.isNotEmpty()) finished(sb, s, art)
            s.persona?.let { persona(sb, s, it) }
            summary(sb, s, input, art, zone)
        }
        sb.append("</main><script>").append(JS).append(ReplayDownload.JS).append("</script></body></html>")
        return sb.toString()
    }

    private fun open(sb: StringBuilder, theme: String, label: String) {
        sb.append("<section class=\"s ").append(theme).append("\" aria-label=\"").append(esc(label)).append("\"><div class=\"in\">")
    }

    private fun close(sb: StringBuilder) { sb.append("</div></section>") }

    /** A reveal step: [d] is its order on the slide (staggered by the CSS). */
    private fun rv(d: Int) = " rv\" style=\"--d:$d"

    private fun kicker(sb: StringBuilder, text: String, d: Int = 0) { sb.append("<p class=\"k").append(rv(d)).append("\">").append(esc(text)).append("</p>") }

    /** The big number: [n] counts up when it is a plain integer. */
    private fun big(sb: StringBuilder, n: String, unit: String, d: Int = 1) {
        val count = if (n.all { it.isDigit() } && n.length in 1..6) " data-n=\"$n\"" else ""
        sb.append("<p class=\"big").append(rv(d)).append("\"><b").append(count).append(">").append(esc(n)).append("</b> <span>").append(esc(unit)).append("</span></p>")
    }

    private fun line(sb: StringBuilder, html: String, d: Int, cls: String = "t") { sb.append("<p class=\"").append(cls).append(rv(d)).append("\">").append(html).append("</p>") }

    private fun plural(n: Int, one: String, many: String = one + "s") = "$n ${if (n == 1) one else many}"

    private fun time(m: Int, unknown: Boolean): String = if (m == 0 && unknown) "time unknown" else Fmt.minutes(m) + if (unknown && m > 0) " + ?" else ""

    private fun gameName(g: ReportGame): String {
        val href = GameKey.href(g)
        return if (href == null) esc(g.name) else "<a href=\"" + esc(href) + "\">" + esc(g.name) + "</a>"
    }

    /** A poster tile: the monogram on the game's platform colour, the artwork over it when it loads. */
    private fun poster(sb: StringBuilder, g: ReplayGame?, game: ReportGame, art: GameArt?, cls: String, d: Int? = null) {
        val c = colour(g?.platforms?.firstOrNull() ?: "")
        sb.append("<span data-cover=\"$COVER${game.id}\" class=\"po ").append(cls).append(if (d != null) rv(d) + ";--c:$c" else "\" style=\"--c:$c").append("\"><b aria-hidden=\"true\">").append(esc(Html.monogram(game.name))).append("</b>")
        val ref = art?.poster ?: art?.backdrop
        if (ref != null) {
            sb.append("<img src=\"").append(esc(ref.src)).append("\" width=\"").append(ref.width).append("\" height=\"").append(ref.height).append("\" alt=\"\"")
                .append(Html.imgAttrs(Html.ON_ERROR_DROP)).append(">")
        }
        sb.append("</span>")
    }

    private fun emblem(sb: StringBuilder, mark: String, accent: String) {
        if (mark.isEmpty()) return
        sb.append("<div class=\"emblem").append(rv(0)).append(";--ink:").append(accent).append("\" aria-hidden=\"true\">")
        sb.append("""<svg class="orbit" viewBox="-180 -115 360 230" fill="none" stroke="currentColor">
            <g transform="rotate(-18)">
                <ellipse rx="174" ry="64" opacity=".35"/>
                <ellipse rx="155" ry="79" opacity=".7"/>
                <circle cx="-155" r="5" fill="currentColor"/>
                <circle cx="174" r="3" fill="white"/>
            </g>
            <path fill="white" stroke="none" d="M-106-90q0 18 15 18-15 0-15 18 0-18-15-18 15 0 15-18M108 34q0 25 21 25-21 0-21 25 0-25-21-25 21 0 21-25"/>
        </svg>""")
        sb.append(mark).append("</div>")
    }

    private fun illustration(sb: StringBuilder, svg: String) {
        sb.append("<div class=\"art").append(rv(0)).append("\" aria-hidden=\"true\">")
        sb.append("""<svg class="stars" viewBox="0 0 240 100" fill="currentColor">
            <path d="M34 10Q34 26 48 26Q34 26 34 42Q34 26 20 26Q34 26 34 10M195 46Q195 67 214 67Q195 67 195 88Q195 67 176 67Q195 67 195 46"/>
            <circle cx="54" cy="75" r="3"/><circle cx="184" cy="18" r="4"/><circle cx="226" cy="39" r="2"/><circle cx="13" cy="57" r="2"/>
        </svg>""").append(svg).append("</div>")
    }

    private fun intro(sb: StringBuilder, s: ReplayStats, zone: ZoneId) {
        open(sb, "t0", "Introduction")
        emblem(sb, BuildConfig.PLAYD_REPLAY, "#c4abff")
        sb.append("<div class=\"logo").append(rv(0)).append("\">").append(BuildConfig.PLAYD_LOGO).append("</div>")
        sb.append("<h1 class=\"yr").append(rv(1)).append("\">").append(s.year).append("</h1>")
        sb.append("<p class=\"rp").append(rv(2)).append("\">Replay</p>")
        line(sb, if (s.partial) "Your year in games, so far." else "Your year in games.", 3)
        sb.append("<p class=\"hint").append(rv(4)).append("\"><span class=\"js-only\">Tap to continue</span><span class=\"no-js\">Scroll to continue</span></p>")
        close(sb)
    }

    private fun time(sb: StringBuilder, s: ReplayStats) {
        open(sb, "t1", "Time played")
        illustration(sb, ReplayArt.dial(s.activeDays, s.daysInYear))
        if (s.minutes > 0) {
            kicker(sb, "This year you played for")
            val (n, unit) = Replay.big(s.minutes)
            big(sb, n, unit + if (s.hasUnknown || s.approximate) "+" else "")
            val pct = Math.round(s.activeDays * 100.0 / s.daysInYear.coerceAtLeast(1))
            line(sb, "across <b>${plural(s.activeDays, "day")}</b>, $pct% of the year${if (s.partial) " so far" else ""}.", 2)
            val per = s.minutes / s.activeDays.coerceAtLeast(1)
            if (per > 0) line(sb, "That's about <b>${esc(Fmt.minutes(per))}</b> on a day you played.", 3, "t dim")
        } else {
            kicker(sb, "This year you played on")
            big(sb, "${s.activeDays}", if (s.activeDays == 1) "day" else "days")
            line(sb, "The platforms didn't say for how long, but the achievements and last-played dates did say when.", 2, "t dim")
        }
        close(sb)
    }

    private fun library(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        open(sb, "t2", "Games played")
        illustration(sb, BuildConfig.PLAYD_COLLECTION)
        kicker(sb, "You picked up")
        big(sb, "${s.games.size}", if (s.games.size == 1) "game" else "games")
        val plats = s.platforms.size
        if (plats > 1) line(sb, "on <b>${plural(plats, "platform")}</b>.", 2)
        sb.append("<div class=\"wall").append(if (s.games.size <= 4) " fan" else "").append(rv(3)).append("\" aria-hidden=\"true\">")
        for (g in s.games.take(15)) poster(sb, g, g.game, art[g.game.id], "w")
        sb.append("</div>")
        close(sb)
    }

    private fun topGame(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        val g = s.games.first()
        val a = art[g.game.id]
        val bg = a?.backdrop ?: a?.poster
        sb.append("<section class=\"s t3 hero\" aria-label=\"Game of the year\">")
        if (bg != null) {
            sb.append("<img class=\"bg").append(if (a?.backdrop == null) " blur" else "").append("\" src=\"").append(esc(bg.src)).append("\" width=\"").append(bg.width).append("\" height=\"").append(bg.height)
                .append("\" alt=\"\" aria-hidden=\"true\"").append(Html.imgAttrs(Html.ON_ERROR_DROP)).append(">")
        }
        sb.append("<div class=\"in\">")
        illustration(sb, ReplayArt.crown)
        kicker(sb, "Your game of the year")
        val logo = a?.logo
        if (logo != null) {
            val h = 160
            val w = maxOf(1, Math.round(h.toDouble() * logo.width / maxOf(logo.height, 1)).toInt())
            sb.append("<h2 class=\"gt").append(rv(1)).append("\"><img class=\"lg\" src=\"").append(esc(logo.src)).append("\" width=\"").append(w).append("\" height=\"").append(h).append("\"")
                .append(Html.imgAttrs(Html.ON_ERROR_LOGO)).append(" alt=\"").append(esc(g.game.name)).append("\"></h2>")
        } else {
            sb.append("<h2 class=\"gt").append(rv(1)).append("\">").append(esc(g.game.name)).append("</h2>")
        }
        val facts = ArrayList<String>()
        if (g.minutes > 0) facts.add("<b>" + esc(time(g.minutes, g.unknown)) + "</b>")
        facts.add("<b>${plural(g.days, "day")}</b>")
        if (g.months > 1) facts.add("in <b>${plural(g.months, "month")}</b>")
        line(sb, facts.joinToString(" · "), 2)
        if (s.minutes > 0 && g.minutes > 0) line(sb, "${Math.round(g.minutes * 100.0 / s.minutes)}% of everything you played.", 3, "t dim")
        chips(sb, g.platforms, 4)
        GameKey.href(g.game)?.let { sb.append("<p class=\"").append(rv(5)).append("\"><a class=\"btn\" href=\"").append(esc(it)).append("\">See the game</a></p>") }
        close(sb)
    }

    private fun chips(sb: StringBuilder, platforms: List<String>, d: Int) {
        if (platforms.isEmpty()) return
        val both = Fmt.pcBoth(platforms)
        sb.append("<p class=\"chips").append(rv(d)).append("\">")
        for (p in platforms) sb.append("<span class=\"chip\" style=\"--c:").append(colour(p)).append("\">").append(PlatformIcons.use(p)).append(esc(Fmt.platform(p, both))).append("</span>")
        sb.append("</p>")
    }

    private fun topFive(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        val top = s.games.take(Replay.TOP)
        if (top.size < 2) return
        open(sb, "t4", "Top games")
        sb.append("<div class=\"ranking\">").append(ReplayArt.crown)
        kicker(sb, "Your top ${top.size}")
        sb.append("</div>")
        sb.append("<ol class=\"top\">")
        val max = top.maxOf { it.minutes }.coerceAtLeast(1)
        top.forEachIndexed { i, g ->
            sb.append("<li class=\"").append(rv(i + 1)).append("\"><span class=\"n\">").append(i + 1).append("</span>")
            poster(sb, g, g.game, art[g.game.id], "sm")
            sb.append("<span class=\"tb\"><span class=\"tn\">").append(gameName(g.game)).append("</span><span class=\"tm\">")
            sb.append(esc(if (g.minutes > 0) time(g.minutes, g.unknown) else plural(g.days, "day"))).append("</span>")
            if (g.minutes > 0) sb.append("<i class=\"meter\" style=\"--v:").append(String.format(java.util.Locale.ROOT, "%.3f", g.minutes.toDouble() / max)).append("\"></i>")
            sb.append("</span></li>")
        }
        sb.append("</ol>")
        close(sb)
    }

    private fun platforms(sb: StringBuilder, s: ReplayStats) {
        open(sb, "t5", "Platforms")
        val byTime = s.platforms.any { it.minutes > 0 }
        val top = s.platforms.first()
        val both = Fmt.pcBoth(s.platforms.map { it.platform })
        emblem(sb, PlatformIcons.use(top.platform), colour(top.platform))
        kicker(sb, if (s.platforms.size == 1) "One platform did it all" else "Where you played")
        sb.append("<h2 class=\"gt").append(rv(1)).append(";color:").append(colour(top.platform)).append("\">").append(esc(Fmt.platform(top.platform, both))).append("</h2>")
        line(sb, "${if (s.platforms.size == 1) "Total" else "Most of your"} ${if (byTime) "time" else "days"}: <b>${esc(if (byTime) Fmt.minutes(top.minutes) else plural(top.days, "day"))}</b> over ${plural(top.games, "game")}.", 2)
        if (s.platforms.size > 1) {
            val total = (if (byTime) s.platforms.sumOf { it.minutes } else s.platforms.sumOf { it.days }).coerceAtLeast(1)
            sb.append("<div class=\"stack").append(rv(3)).append("\" role=\"img\" aria-label=\"")
            sb.append(esc(s.platforms.joinToString(", ") { Fmt.platform(it.platform, both) + " " + (if (byTime) Fmt.minutes(it.minutes) else plural(it.days, "day")) })).append("\">")
            for (p in s.platforms) {
                val v = if (byTime) p.minutes else p.days
                if (v <= 0) continue
                sb.append("<i style=\"--c:").append(colour(p.platform)).append(";flex:").append(v).append("\"></i>")
            }
            sb.append("</div><ul class=\"legend").append(rv(4)).append("\">")
            for (p in s.platforms) {
                val v = if (byTime) p.minutes else p.days
                sb.append("<li><i style=\"--c:").append(colour(p.platform)).append("\">").append(PlatformIcons.use(p.platform)).append("</i>").append(esc(Fmt.platform(p.platform, both)))
                    .append("<span>").append(if (v > 0) "${Math.round(v * 100.0 / total)}%" else "–").append("</span></li>")
            }
            sb.append("</ul>")
        }
        close(sb)
    }

    private fun rhythm(sb: StringBuilder, s: ReplayStats) {
        open(sb, "t6", "Your rhythm")
        kicker(sb, "Your year, month by month")
        val byTime = s.months.any { it > 0 }
        val values = if (byTime) s.months else s.monthDays
        val max = values.max().coerceAtLeast(1)
        val bm = s.busiestMonth
        if (bm != null) {
            sb.append("<h2 class=\"gt").append(rv(1)).append("\">").append(Replay.monthName(bm)).append("</h2>")
            val days = plural(s.monthDays[bm - 1], "day")
            line(sb, "was your biggest month: " + (if (byTime) "<b>${esc(Fmt.minutes(s.months[bm - 1]))}</b> over $days." else "<b>$days</b> of play."), 2)
        }
        sb.append("<div class=\"months").append(rv(3)).append("\" role=\"img\" aria-label=\"").append(esc((1..12).joinToString(", ") { Replay.monthName(it) + " " + if (byTime) Fmt.minutes(values[it - 1]) else plural(values[it - 1], "day") })).append("\">")
        for (m in 1..12) {
            sb.append("<span").append(if (m == bm) " class=\"pk\"" else "").append("><i style=\"--step:$m;--v:").append(String.format(java.util.Locale.ROOT, "%.3f", values[m - 1].toDouble() / max)).append("\"></i><b>").append(SHORT_MONTHS[m - 1]).append("</b></span>")
        }
        sb.append("</div>")
        val facts = ArrayList<String>()
        Replay.favouriteWeekday(s)?.let { facts.add("<b>${Replay.weekdayName(it)}s</b> were your day") }
        s.streak?.takeIf { it.days >= 2 }?.let { facts.add("your longest streak was <b>${it.days} days</b> (${esc(Fmt.dateLabel(it.from).substringBeforeLast(' '))} to ${esc(Fmt.dateLabel(it.to).substringBeforeLast(' '))})") }
        if (facts.isNotEmpty()) line(sb, facts.joinToString("; ").replaceFirstChar { it.uppercase() } + ".", 4, "t dim")
        close(sb)
    }

    private fun busiestDay(sb: StringBuilder, s: ReplayStats, d: ReplayDay, input: ReplayInput, art: Map<Int, GameArt>) {
        open(sb, "t7", "Biggest day")
        illustration(sb, ReplayArt.calendar(d.date.dayOfMonth))
        kicker(sb, "Your biggest day")
        sb.append("<h2 class=\"gt").append(rv(1)).append("\">").append(esc(Fmt.dayLabel(d.date))).append("</h2>")
        val (n, unit) = Replay.big(d.minutes)
        big(sb, n, unit, 2)
        val byId = s.games.associateBy { it.game.id }
        val names = d.games.mapNotNull { id -> byId[id] }
        if (names.isNotEmpty()) {
            sb.append("<div class=\"row").append(rv(3)).append("\">")
            for (g in names.take(4)) {
                sb.append("<span class=\"rg\">")
                poster(sb, g, g.game, art[g.game.id], "xs")
                sb.append("<span>").append(gameName(g.game)).append("</span></span>")
            }
            sb.append("</div>")
        }
        close(sb)
    }

    private fun clock(sb: StringBuilder, s: ReplayStats, hours: List<Int>, zone: ZoneId) {
        open(sb, "t8", "Time of day")
        val (peak, phrase) = Replay.peak(hours)
        illustration(sb, if (peak in 6..17) ReplayArt.sun else ReplayArt.moon)
        kicker(sb, "When you played")
        sb.append("<h2 class=\"gt").append(rv(1)).append("\">").append(esc(phrase.replaceFirstChar { it.uppercase() })).append("</h2>")
        line(sb, "Your sessions peaked around <b>${two(peak)}:00</b>.", 2)
        val max = hours.max().coerceAtLeast(1)
        sb.append("<div class=\"hours").append(rv(3)).append("\" role=\"img\" aria-label=\"Session time by hour of the day, peaking at ").append(two(peak)).append(":00\">")
        for (h in 0..23) {
            sb.append("<i").append(if (h == peak) " class=\"pk\"" else "").append(" style=\"--step:$h;--v:").append(String.format(java.util.Locale.ROOT, "%.3f", hours[h].toDouble() / max)).append("\"></i>")
        }
        sb.append("</div><p class=\"axis").append(rv(3)).append("\" aria-hidden=\"true\"><span>00</span><span>06</span><span>12</span><span>18</span><span>24</span></p>")
        s.longestSession?.let { (sess, mins) ->
            val game = s.games.firstOrNull { it.game.id == sess.gameId }?.game
            val start = Html.parseInstant(sess.start)
            if (game != null && start != null) {
                line(sb, "Longest sitting: <b>${esc(Fmt.minutes(mins))}</b> of ${gameName(game)} on ${esc(Fmt.dayLabel(start.atZone(zone).toLocalDate()))}.", 4, "t dim")
            }
        }
        line(sb, "From ${plural(s.sessionCount, "timed session")}.", 5, "t dim small")
        close(sb)
    }

    private fun two(n: Int) = if (n < 10) "0$n" else "$n"

    private fun newGames(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        open(sb, "t9", "New games")
        illustration(sb, BuildConfig.PLAYD_DLC)
        kicker(sb, "New to you this year")
        big(sb, "${s.newGames.size}", if (s.newGames.size == 1) "new game" else "new games")
        val best = s.newGames.first()
        line(sb, "The one that stuck: ${gameName(best.game)}${if (best.minutes > 0) ", <b>" + esc(time(best.minutes, best.unknown)) + "</b>" else ""}.", 2)
        sb.append("<div class=\"shelf").append(if (s.newGames.size <= 4) " fan" else "").append(rv(3)).append("\">")
        for (g in s.newGames.take(6)) poster(sb, g, g.game, art[g.game.id], "md")
        sb.append("</div>")
        close(sb)
    }

    private fun achievements(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        open(sb, "t10", "Achievements")
        illustration(sb, BuildConfig.PLAYD_TROPHY)
        kicker(sb, "Achievements and trophies")
        big(sb, "${s.unlocks}", "unlocked")
        line(sb, "across ${plural(s.unlockGames, "game")}.", 2)
        val r = s.rarest
        if (r != null) {
            val g = s.games.firstOrNull { it.game.id == r.gameId }
            sb.append("<div class=\"rare").append(rv(3)).append("\">")
            if (r.icon != null) sb.append("<img src=\"").append(esc(r.icon)).append("\" width=\"64\" height=\"64\" alt=\"\"").append(Html.imgAttrs(Html.ON_ERROR_DROP)).append(">")
            sb.append("<span><span class=\"rl\">Your rarest</span><b>").append(esc(r.name)).append("</b>")
            if (g != null) sb.append("<span class=\"rs\">").append(gameName(g.game)).append("</span>")
            sb.append("<span class=\"rs\">Only ").append(esc(rarity(r.rarity!!))).append(" of players have it</span></span></div>")
        }
        s.unlockDay?.takeIf { it.second >= 3 }?.let { (d, n) -> line(sb, "Best haul: <b>$n</b> on ${esc(Fmt.dayLabel(d))}.", 4, "t dim") }
        close(sb)
    }

    private fun rarity(r: Double): String = when {
        r < 1.0 -> String.format(java.util.Locale.ROOT, "%.1f%%", r)
        else -> "${Math.round(r)}%"
    }

    private fun finished(sb: StringBuilder, s: ReplayStats, art: Map<Int, GameArt>) {
        open(sb, "t11", "Finished")
        illustration(sb, BuildConfig.PLAYD_COMPLETED)
        kicker(sb, "You saw it through")
        val n = s.finished.size
        if (n > 0) big(sb, "$n", if (n == 1) "story finished" else "stories finished") else big(sb, "${s.completed.size}", "at 100%")
        sb.append("<ul class=\"fin\">")
        var i = 2
        for ((g, d) in s.finished.take(6)) {
            sb.append("<li class=\"").append(rv(i++)).append("\">")
            poster(sb, g, g.game, art[g.game.id], "xs")
            sb.append("<span>").append(gameName(g.game)).append("</span><span class=\"when\">").append(esc(Fmt.dateLabel(d).substringBeforeLast(' '))).append("</span></li>")
        }
        sb.append("</ul>")
        if (n > 0 && s.completed.isNotEmpty()) {
            line(sb, "And <b>${plural(s.completed.size, "game")}</b> at 100%: " + s.completed.take(4).joinToString(", ") { gameName(it.game) } + if (s.completed.size > 4) " and more." else ".", i, "t dim")
        } else if (n == 0) {
            line(sb, s.completed.take(4).joinToString(", ") { gameName(it.game) } + if (s.completed.size > 4) " and more." else ".", i, "t dim")
        }
        close(sb)
    }

    private fun persona(sb: StringBuilder, s: ReplayStats, p: ReplayPersona) {
        open(sb, "t12 p-" + p.key, "Your player type")
        illustration(sb, ReplayArt.persona(p.key, s.platforms.firstOrNull()?.platform))
        kicker(sb, "Your ${s.year} player type")
        sb.append("<h2 class=\"pt").append(rv(1)).append("\">").append(esc(p.title)).append("</h2>")
        line(sb, esc(p.why), 2)
        close(sb)
    }

    private fun summary(sb: StringBuilder, s: ReplayStats, input: ReplayInput, art: Map<Int, GameArt>, zone: ZoneId) {
        open(sb, "t13", "Summary")
        sb.append("<div class=\"card").append(rv(0)).append("\">")
        sb.append("<div class=\"ch\"><span class=\"logo sm\">").append(BuildConfig.PLAYD_LOGO).append("</span><b>").append(BuildConfig.PLAYD_REPLAY).append(s.year).append(" Replay</b>")
        sb.append("""<button class="save" type="button" data-year="${s.year}" aria-label="Download Replay card as PNG" title="Download Replay card as PNG">
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M12 3v12m-5-5 5 5 5-5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/></svg></button></div>""")
        val top = s.games.first()
        sb.append("<div class=\"cg\">")
        poster(sb, top, top.game, art[top.game.id], "lg")
        sb.append("<div><span class=\"cl\">Top games</span><ol>")
        for (g in s.games.take(Replay.TOP)) sb.append("<li>").append(esc(g.game.name)).append("</li>")
        sb.append("</ol></div></div><dl class=\"cs\">")
        fun cell(label: String, value: String) { sb.append("<div><dt>").append(esc(label)).append("</dt><dd>").append(esc(value)).append("</dd></div>") }
        if (s.minutes > 0) cell("Time played", Replay.big(s.minutes).let { "${it.first} ${it.second}" } + if (s.hasUnknown || s.approximate) "+" else "")
        cell("Days played", "${s.activeDays}")
        cell("Games", "${s.games.size}")
        s.platforms.firstOrNull()?.let {
            sb.append("<div><dt>Top platform</dt><dd>").append(PlatformIcons.use(it.platform)).append(esc(Fmt.platform(it.platform))).append("</dd></div>")
        }
        if (s.unlocks > 0) cell("Achievements", "${s.unlocks}")
        s.persona?.let { cell("Player type", it.title.removePrefix("The ")) }
        sb.append("</dl><div class=\"strip\" aria-hidden=\"true\">")
        for (g in s.games.drop(1).take(4)) poster(sb, g, g.game, art[g.game.id], "xs")
        sb.append("</div></div>")
        sb.append("""<div id="save-status" role="status"></div>""")
        years(sb, s.year, input.years)
        sb.append("<p class=\"foot").append(rv(2)).append("\">").append(esc(footnote(s, input, zone))).append("</p>")
        sb.append("<p class=\"").append(rv(3)).append("\"><a class=\"btn ghost\" href=\"/\">Back to report</a></p>")
        close(sb)
    }

    private fun years(sb: StringBuilder, year: Int, years: List<Int>) {
        val others = years.filter { it != year }.sortedDescending()
        if (others.isEmpty()) return
        sb.append("<nav class=\"yrs").append(rv(1)).append("\" aria-label=\"Other years\"><span>Replay another year</span>")
        for (y in others) sb.append("<a href=\"").append(href(y)).append("\">").append(y).append("</a>")
        sb.append("</nav>")
    }

    /** Where the numbers came from, in one sentence or three. */
    internal fun footnote(s: ReplayStats, input: ReplayInput, zone: ZoneId): String {
        val parts = ArrayList<String>()
        if (s.sources.tracked > 0) parts.add(plural(s.sources.tracked, "day") + " tracked live")
        if (s.sources.imported > 0) parts.add(plural(s.sources.imported, "day") + " from Sony's data report (times approximate)")
        if (s.sources.evidenceOnly > 0) parts.add(plural(s.sources.evidenceOnly, "day") + " known only from achievements or last-played dates (no time counted)")
        val since = input.trackedSince?.takeIf { it.year == s.year && it.dayOfYear > 1 }
        val head = if (s.partial) "${s.year} so far, to ${Fmt.dateLabel(input.now.atZone(zone).toLocalDate()).substringBeforeLast(' ')}. " else ""
        val track = if (since != null) " Live tracking began on ${Fmt.dateLabel(since)}; play before then counts only where a platform or import recorded it." else ""
        return head + (if (parts.isEmpty()) "" else "Built from " + parts.joinToString(", ") + ".") + track + " Days are local (${zone.id})."
    }

    private fun empty(sb: StringBuilder, s: ReplayStats, input: ReplayInput) {
        open(sb, "t0", "Nothing yet")
        emblem(sb, BuildConfig.PLAYD_REPLAY, "#c4abff")
        sb.append("<div class=\"logo").append(rv(0)).append("\">").append(BuildConfig.PLAYD_LOGO).append("</div>")
        sb.append("<h1 class=\"yr").append(rv(1)).append("\">").append(s.year).append("</h1>")
        line(sb, "Nothing recorded for ${s.year}${if (s.partial) " yet" else ""}.", 2)
        years(sb, s.year, input.years)
        sb.append("<p class=\"").append(rv(3)).append("\"><a class=\"btn ghost\" href=\"/\">Back to report</a></p>")
        close(sb)
    }

    internal const val CSS = """
*{box-sizing:border-box}
html,body{margin:0;height:100%;background:#0b0a10;color:#fff}
body{font:16px/1.4 Roboto,system-ui,-apple-system,"Segoe UI","Helvetica Neue",Arial,sans-serif;-webkit-text-size-adjust:100%;overflow:hidden}
a{color:inherit}
.deck{position:fixed;inset:0;overflow-y:auto;overflow-anchor:none;scroll-snap-type:y mandatory;scrollbar-width:none;overscroll-behavior:contain}
.deck::-webkit-scrollbar{display:none}
.s{position:relative;min-height:var(--slide-height,100%);scroll-snap-align:start;scroll-snap-stop:always;display:flex;align-items:center;justify-content:center;overflow:hidden;overflow:clip;padding:max(44px,calc(20px + env(safe-area-inset-top))) 22px max(20px,env(safe-area-inset-bottom));isolation:isolate}
.in{position:relative;width:100%;max-width:560px;min-width:0;overflow-wrap:anywhere}
.s::before{content:"";position:absolute;inset:-20%;z-index:-1;background:var(--g);filter:saturate(1.1)}
.s::after{content:"";position:absolute;inset:0;z-index:-1;pointer-events:none}
.t2::after,.t9::after{background:radial-gradient(circle,#fff6 1.6px,transparent 2px) 0 0/18px 18px;mask-image:linear-gradient(155deg,#000,transparent 40%,transparent 70%,#000)}
.t4::after{background:repeating-linear-gradient(-55deg,#ffe88355 0 12px,transparent 12px 25px);mask-image:linear-gradient(220deg,#000,transparent 45%,transparent 75%,#000)}
.t6::after,.t7::after,.t13::after{background:repeating-radial-gradient(ellipse at 95% 0,#ffdbff38 0 2px,transparent 3px 17px);mask-image:linear-gradient(#000,transparent 45%,transparent 65%,#000)}
.t8::after{background:radial-gradient(circle at 20% 20%,#fff9 1px,transparent 2px) 0 0/81px 97px,radial-gradient(circle at 60% 70%,#80baff 1px,transparent 2px) 0 0/113px 71px;mask-image:linear-gradient(#000,transparent 65%,#000)}
.t11::after{background:repeating-conic-gradient(#c4ffde44 0 25%,transparent 0 50%) 0 0/48px 48px;mask-image:linear-gradient(165deg,#000,transparent 30%,transparent 75%,#000)}
.t12::after{background:repeating-conic-gradient(from 12deg at 60% 40%,#fff2 0deg 4deg,transparent 4deg 12deg)}
.t0{--g:radial-gradient(120% 80% at 20% 10%,#6a3cff 0,#2a1170 45%,#0b0a10 100%)}
.t1{--g:linear-gradient(160deg,#ff5f6d 0,#c2185b 55%,#4a0b3a 100%)}
.t2{--g:linear-gradient(200deg,#00c6a7 0,#0b6e6e 55%,#062a2f 100%)}
.t3{--g:linear-gradient(180deg,#141221 0,#0b0a10 100%)}
.t4{--g:linear-gradient(170deg,#ffd23f 0,#ff8f1f 50%,#8a2b0d 100%);color:#1a0d00}
.t5{--g:linear-gradient(160deg,#16222f 0,#0e1621 60%,#06090e 100%)}
.t6{--g:radial-gradient(120% 80% at 75% 10%,#128270 0,#07494c 55%,#051c32 100%);color:#fff}
.t7{--g:linear-gradient(160deg,#ff8193 0,#7b2ff7 60%,#1c0b3d 100%)}
.t8{--g:radial-gradient(120% 90% at 80% 0,#1f3b8f 0,#0d1440 50%,#04050f 100%)}
.t9{--g:linear-gradient(170deg,#40e6ba 0,#37cbb0 50%,#117c79 100%);color:#02150f}
.t10{--g:linear-gradient(160deg,#f2c14e 0,#edb32f 55%,#a75806 100%);color:#1c1200}
.t11{--g:linear-gradient(200deg,#64c094 0,#1d6b4a 55%,#06251a 100%)}
.t12{--g:conic-gradient(from 200deg at 60% 40%,#ff5f6d,#ffd23f,#40e6ba,#6a3cff,#ff5f6d)}
.t12 .in{text-align:center;background:rgba(11,10,16,.85);border-radius:28px;padding:32px 26px;backdrop-filter:blur(8px);-webkit-backdrop-filter:blur(8px)}
.t13{--g:radial-gradient(100% 70% at 50% 0,#2a1170 0,#0b0a10 70%)}
.k{font-size:1.05rem;font-weight:700;letter-spacing:.02em;margin:0 0 6px;opacity:.85}
.big{margin:0;line-height:.95;font-weight:900;letter-spacing:-.04em}
.big b{display:inline-block;font-size:clamp(4.5rem,22vw,9rem);font-variant-numeric:tabular-nums}
.big span{display:block;font-size:clamp(1.6rem,7vw,2.6rem);letter-spacing:-.02em;margin-top:4px}
.t{font-size:1.2rem;margin:16px 0 0;font-weight:500}
.t b{font-weight:800}
.dim{opacity:.82;font-size:1.02rem}
.small{font-size:.85rem}
.gt{font-size:clamp(2.2rem,10vw,4rem);line-height:1;font-weight:900;letter-spacing:-.03em;margin:4px 0 0}
.gt .lg{display:block;max-width:100%;width:auto;height:auto;max-height:150px;filter:drop-shadow(0 4px 24px rgba(0,0,0,.6))}
.yr{font-size:clamp(5rem,30vw,11rem);line-height:.85;font-weight:900;letter-spacing:-.06em;margin:24px 0 0;background:linear-gradient(90deg,#fff,#c9bcff 60%,#ff8193);-webkit-background-clip:text;background-clip:text;color:transparent}
.rp{font-size:clamp(2rem,10vw,3.6rem);font-weight:800;letter-spacing:-.02em;margin:0}
.hint{margin-top:48px;font-size:.9rem;opacity:.7;text-transform:uppercase;letter-spacing:.12em}
.logo svg{display:block;width:150px;height:auto;--accent:#a08efe;--btnfg:#0f0e11;--text:#fff;color:#fff}
.logo.sm svg{width:84px}
.no-js{display:inline}.js-only{display:none}
.js .no-js{display:none}.js .js-only{display:inline}
.bar{position:fixed;z-index:5;top:0;left:0;right:0;display:flex;gap:4px;padding:calc(10px + env(safe-area-inset-top)) 56px 0 12px;pointer-events:none}
.bar i{flex:1;height:3px;border-radius:2px;background:rgba(255,255,255,.3);overflow:hidden}
.bar i.d,.bar i.c{background:rgba(255,255,255,.95)}
.x{position:fixed;z-index:6;top:calc(2px + env(safe-area-inset-top));right:8px;width:40px;height:40px;display:flex;align-items:center;justify-content:center;border-radius:50%;color:#fff;background:rgba(0,0,0,.25);text-decoration:none}
.x:hover{background:rgba(0,0,0,.45)}
.btn{display:inline-block;margin-top:20px;padding:10px 22px;border-radius:999px;background:#fff;color:#0b0a10;font-weight:700;text-decoration:none}
.btn.ghost{background:transparent;color:inherit;border:2px solid currentColor}
.po{position:relative;flex:none;display:inline-flex;align-items:center;justify-content:center;overflow:hidden;border-radius:10px;background:var(--c,#586069);color:#0f1115;font-weight:800;box-shadow:0 6px 20px rgba(0,0,0,.35)}
.po img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.po img[src^="/v1/android-icon/"]{object-fit:contain;background:#fff}
.po.w{width:100%;aspect-ratio:2/3;font-size:1rem}
.po.sm{width:48px;height:68px;font-size:.95rem}
.po.xs{width:36px;height:50px;border-radius:7px;font-size:.8rem}
.po.md{width:100%;aspect-ratio:2/3;font-size:1.2rem}
.po.lg{width:clamp(84px,26vw,130px);aspect-ratio:2/3;height:auto;border-radius:14px;font-size:1.8rem}
.wall{display:grid;grid-template-columns:repeat(5,1fr);gap:8px;margin-top:28px;transform:rotate(-4deg)}
.shelf{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-top:24px}
.hero .bg{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-1;opacity:.55}
.hero .bg.blur{filter:blur(24px) saturate(1.3);transform:scale(1.15)}
.hero::after{background:linear-gradient(180deg,#0b0a1022,#0b0a10bd 44%,#0b0a10ef)}
.chips{display:flex;flex-wrap:wrap;gap:6px;margin:16px 0 0}
.chip{font-size:.8rem;font-weight:700;padding:2px 10px;border-radius:999px;background:var(--c);color:#0f1115}
.top{list-style:none;margin:16px 0 0;padding:0;display:grid;gap:12px}
.top li{display:flex;align-items:center;gap:14px}
.top .n{width:1.4em;font-size:2.2rem;font-weight:900;letter-spacing:-.04em;text-align:right;flex:none}
.tb{flex:1;min-width:0;display:flex;flex-direction:column;gap:3px}
.tn{font-weight:800;font-size:1.1rem;line-height:1.2;overflow-wrap:anywhere}
.tn a,.rs a,.fin a,.rg a,.t a{text-decoration:none;border-bottom:2px solid currentColor}
.tm{font-weight:600;opacity:.8;font-size:.92rem}
.meter{display:block;height:6px;border-radius:3px;background:currentColor;opacity:.6;width:calc(var(--v)*100%);min-width:6px}
.stack{display:flex;height:22px;border-radius:11px;overflow:hidden;margin-top:24px;gap:2px}
.stack i{background:var(--c)}
.legend{list-style:none;padding:0;margin:14px 0 0;display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,155px),1fr));gap:8px 16px}
.legend li{display:flex;align-items:center;gap:6px;font-size:.92rem;font-weight:600}
.legend i{flex:none;color:var(--c)}
.legend i:empty{width:12px;height:12px;border-radius:50%;background:currentColor}
.ci{display:block;width:1.4em;height:1.4em;fill:currentColor}
.ci.pw{width:2.45em}
.chip,.ch b{display:inline-flex;align-items:center;gap:.35em}
.ch b svg{width:1.6em;height:1.6em;flex:none}
.emblem{position:relative;display:grid;place-items:center;width:min(100%,calc(var(--vh,1vh)*50),440px);aspect-ratio:36/23;margin:0 auto clamp(14px,calc(var(--vh,1vh)*3),38px);color:var(--ink)}
.emblem::before{content:"";position:absolute;inset:-30%;background:radial-gradient(ellipse,currentColor,transparent 67%);opacity:.35}
.emblem svg{position:absolute;width:36%;height:56%;color:white}
.emblem .pw{width:49%}
.emblem .orbit{width:100%;height:100%;color:inherit}
.t5 .gt{font-size:clamp(3rem,16vw,6rem);overflow-wrap:anywhere}
.t5 .k,.t5 .gt,.t5 .t,.t0{text-align:center}
.t0 .logo svg{margin:auto;width:112px}
.t0 .yr{margin-top:14px}
.t0 .hint{margin-top:18px}

@media(prefers-reduced-motion:no-preference){
.on .orbit{animation:orbit-in 1.3s cubic-bezier(.16,1,.3,1) both}
@keyframes orbit-in{from{transform:rotate(-35deg) scale(.65)}}
}
.legend span{margin-left:auto;opacity:.75;font-variant-numeric:tabular-nums}
.months{display:grid;grid-template-columns:repeat(12,1fr);gap:5px;height:180px;margin-top:42px;align-items:end}
.months span{display:flex;flex-direction:column;justify-content:flex-end;align-items:center;height:100%;gap:6px}
.months i{position:relative;flex:none;display:block;width:100%;height:calc(var(--v)*(100% - 26px));min-height:3px;border-radius:5px 5px 2px 2px;background:currentColor;opacity:.4}
.months .pk i{opacity:1;color:#ffe083;box-shadow:0 0 18px #ffd23f66}
.months .pk i::before{content:"★";position:absolute;bottom:100%;left:50%;transform:translateX(-50%);font-size:1.6rem}
.t6 .gt{color:#ffe083;font-size:clamp(2.2rem,11vw,4.2rem)}
.t6 .dim{opacity:1}
.months b{font-size:.75rem;font-weight:700;opacity:.8}
.hours{display:flex;align-items:flex-end;gap:3px;height:140px;margin-top:24px}
.hours i{flex:1;height:calc(var(--v)*100%);min-height:2px;border-radius:3px 3px 1px 1px;background:#80baff;opacity:.55}
.hours i.pk{opacity:1;background:#ffd23f;box-shadow:0 0 20px #ffd23f88}
.hours i:nth-child(n+7):nth-child(-n+18):not(.pk){background:#ffbd80}
.axis{display:flex;justify-content:space-between;margin:6px 0 0;font-size:.75rem;opacity:.65;font-variant-numeric:tabular-nums}
.row{display:flex;flex-wrap:wrap;gap:12px 18px;margin-top:22px}
.rg{display:flex;align-items:center;gap:10px;font-weight:700}
.rare{display:flex;align-items:center;gap:16px;margin-top:24px;padding:16px;border-radius:18px;text-align:left;background:#2c1421;color:#fff;border:1px solid #ffe093}
.rare img{width:64px;height:64px;border-radius:12px;flex:none;box-shadow:0 6px 18px rgba(0,0,0,.3)}
.rare>span{display:flex;flex-direction:column;gap:2px;min-width:0}
.rl{font-size:.8rem;text-transform:uppercase;letter-spacing:.1em;font-weight:700;opacity:.75}
.rare b{font-size:1.25rem;line-height:1.2}
.rs{font-size:.92rem;font-weight:600;opacity:.85}
.fin{list-style:none;margin:20px 0 0;padding:0;display:grid;gap:10px}
.fin li{display:flex;align-items:center;gap:12px;font-weight:700;font-size:1.05rem}
.fin .when{margin-left:auto;opacity:.75;font-weight:600;font-size:.9rem;white-space:nowrap}
.pt{font-size:clamp(2.6rem,12vw,4.6rem);line-height:.95;font-weight:900;letter-spacing:-.04em;margin:8px 0 0;background:linear-gradient(90deg,#ffd23f,#ff8193 50%,#a08efe);-webkit-background-clip:text;background-clip:text;color:transparent}
.card{position:relative;isolation:isolate;overflow:hidden;background:linear-gradient(145deg,#5123cc,#96144e 72%,#c34318);border-radius:28px;padding:22px;box-shadow:0 20px 60px rgba(0,0,0,.5)}
.ch{display:flex;align-items:center;justify-content:space-between;gap:12px;font-size:1.15rem}
.save{display:none;border:1px solid #ffffff66;border-radius:50%;width:44px;height:44px;flex:none;color:white;background:#160d453d;cursor:pointer}
.js .save{display:grid;place-items:center}
.save:hover,.save:focus-visible{background:#ffffff38}
.save:disabled{opacity:.55;cursor:wait}
.ch b{margin-left:auto}
@media(max-width:380px){.ch{gap:6px;font-size:1rem}.ch .logo svg{width:68px}.card{padding:16px}}
.ch .logo svg{--accent:#fff;--btnfg:#6a3cff}
.cg{display:flex;gap:18px;margin-top:18px;align-items:flex-start}
.cl,.cs dt{font-size:.75rem;text-transform:uppercase;letter-spacing:.1em;font-weight:700;opacity:.8}
.cg ol{margin:6px 0 0;padding-left:1.3em;font-weight:800;line-height:1.35}
.cg li{overflow-wrap:anywhere}
.cs{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;margin:20px 0 0}
.cs div{min-width:0}
.cs dd{margin:2px 0 0;font-size:1.35rem;font-weight:900;letter-spacing:-.02em;overflow-wrap:anywhere}
.yrs{display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin-top:22px}
.yrs span{width:100%;font-weight:700;opacity:.8;font-size:.9rem}
.yrs a{padding:6px 14px;border-radius:999px;border:2px solid rgba(255,255,255,.5);text-decoration:none;font-weight:700}
.yrs a:hover{background:#fff;color:#0b0a10}
.foot{margin-top:20px;font-size:.82rem;opacity:.7;line-height:1.45}
.art{position:relative;display:grid;place-items:center;height:clamp(80px,calc(var(--vh,1vh)*17),140px);margin:0 auto 22px}
.art svg{position:absolute;width:100%;height:100%}
.art .stars{opacity:.8}
.art .ci{width:40%;height:86%}
.art .pw{width:46%}
.t1,.t2,.t3,.t7,.t8,.t9,.t10{text-align:center}
.t1 .art,.t3 .art,.t8 .art{color:#ffdf87}
.t1 .art{height:clamp(100px,calc(var(--vh,1vh)*22),180px)}
.t1::after,.t10::after{background:repeating-conic-gradient(from 6deg at 50% 35%,transparent 0deg 10deg,#fff1 10deg 14deg)}
.t2 .art,.t9 .art,.t11 .art,.t8 .art{height:clamp(58px,calc(var(--vh,1vh)*11),94px);margin-bottom:14px}
.t2 .art{color:#a9ffe2}
.t11 .art{color:#baffc3}
.t12 .art{color:#ffd788}
.t3 .lg{margin:auto}
.t3 .chips,.row{justify-content:center}
.ranking{display:flex;gap:14px;align-items:center}
.ranking svg{width:2.6rem;height:2.6rem}
.ranking .k{font-size:clamp(2rem,9vw,3.4rem);font-weight:900;letter-spacing:-.04em;margin:0;opacity:1}
.top li{padding:6px 14px 6px 0;border-radius:16px;background:#ffefbc52}
.top li:first-child{background:#241335;color:#ffe89e;box-shadow:0 8px 20px #71340042}
.top li:first-child .meter{opacity:1}
.top .n{font-style:italic}
.top .po{transform:rotate(-4deg)}
.wall,.shelf{margin-inline:auto}
.wall{max-width:min(100%,calc(var(--vh,1vh)*54))}
.shelf{max-width:min(100%,calc(var(--vh,1vh)*34))}
.fan{display:flex;justify-content:center;align-items:center;transform:none;margin-top:32px;gap:0}
.fan .po{width:36%;max-width:calc(var(--vh,1vh)*15);border:2px solid #ffffffa6;transform:rotate(-7deg)}
.fan .po+.po{margin-left:-10%}
.fan .po:nth-child(even){transform:rotate(6deg) translateY(-4%)}
.fan .po:only-child{width:55%;max-width:calc(var(--vh,1vh)*20);box-shadow:5px 5px #ffebad,10px 10px #171326,0 18px 36px #0005}
.fan .po:first-child{z-index:1}
.shelf:not(.fan) .po:first-child{outline:3px solid #ffec8c;transform:rotate(-5deg)}
.t7 .art svg:last-child{transform:rotate(-7deg)}
.t7 .big{color:#ffe49d;margin-top:18px}
.rg{background:#16073966;padding:6px 14px 6px 6px;border-radius:12px;max-width:100%;text-align:left}
.rl{color:#ffdc68;opacity:1}
.fin li{border-bottom:1px solid #ffffff40;padding-bottom:6px}
.fin li::after{content:"✓";font-size:1.2rem;color:#baffc3}
.card::before{content:"";position:absolute;z-index:-1;inset:-40%;background:repeating-radial-gradient(circle at 85% 25%,transparent 0 17px,#ffffff12 18px 20px)}
.cs{border-top:1px dashed #fff8;padding-top:16px}
.cs .ci{display:inline-block;width:1.05em;height:1em;vertical-align:-.1em;margin-right:.2em}
.cs .pw{width:1.7em}
.strip{display:flex;gap:10px;margin-top:18px;justify-content:center}
.strip:empty{display:none}
.strip .po{width:21%;height:auto;aspect-ratio:2/3;max-width:68px;transform:rotate(-4deg)}
.strip .po:nth-child(even){transform:rotate(4deg)}
@media(prefers-reduced-motion:no-preference){
.on .sweep{animation:draw 1.2s ease-out both}
.on .stars{animation:spark 1.1s ease-out both}
.hero.on .bg:not(.blur){animation:focus-in 3s ease-out both}
@keyframes draw{from{stroke-dasharray:0 100}}
@keyframes spark{from{opacity:0;transform:scale(.45) rotate(-18deg)}}
@keyframes focus-in{from{transform:scale(1.12)}}
}
.js .rv{opacity:0;transform:translateY(28px) scale(.98)}
.js .on .rv{opacity:1;transform:none;transition:opacity .6s ease calc(var(--d,0)*.14s),transform .7s cubic-bezier(.2,.8,.2,1) calc(var(--d,0)*.14s)}
.js .wall:not(.fan).rv{transform:rotate(-4deg) translateY(40px)}
.js .on .wall:not(.fan).rv{transform:rotate(-4deg)}
.js .on .meter,.js .on .months i,.js .on .hours i{animation:grow .9s cubic-bezier(.2,.8,.2,1) both;animation-delay:calc(.42s + var(--step,0)*.025s)}
@keyframes grow{from{transform:scale(var(--sx,1),var(--sy,0))}}
.meter{transform-origin:left;--sx:0;--sy:1}
.months i,.hours i{transform-origin:bottom}
@media (min-width:760px){.s{padding-inline:40px}.wall{grid-template-columns:repeat(5,1fr)}.shelf{max-width:100%;grid-template-columns:repeat(6,1fr)}}
@media (prefers-reduced-motion:reduce){.js .rv,.js .on .rv{opacity:1;transform:none;transition:none}.js .on .meter,.js .on .months i,.js .on .hours i{animation:none}.deck{scroll-behavior:auto}}
"""

    /**
     * Progress segments, tap (right two thirds forward, left third back) and keys, the reveal of each slide as it comes into view, and the count-up of
     * the big numbers. Links and buttons keep their own clicks.
     */
    internal const val JS = """
(function(){
var d=document,deck=d.getElementById('deck'),bar=d.getElementById('bar');
d.documentElement.className+=' js';
var ss=[].slice.call(deck.querySelectorAll('.s')),cur=0;
var reduce=window.matchMedia&&matchMedia('(prefers-reduced-motion: reduce)').matches;
ss.forEach(function(){bar.appendChild(d.createElement('i'));});
var segs=[].slice.call(bar.children);
function mark(i){cur=i;segs.forEach(function(e,k){e.className=k<i?'d':(k==i?'c':'');});}
function count(s){[].forEach.call(s.querySelectorAll('[data-n]'),function(e){
 if(e.dataset.done||reduce)return;e.dataset.done=1;var n=+e.dataset.n,t0=null,dur=Math.min(1600,400+n*4);
 if(n<10)return;function f(t){if(!t0)t0=t;var p=Math.min(1,(t-t0)/dur);e.textContent=Math.round(n*(1-Math.pow(1-p,3)));if(p<1)requestAnimationFrame(f);}
 e.textContent='0';requestAnimationFrame(f);});}
// Observe a narrow band at the centre. A long slide may never be 50% visible.
var io;
function watchSlides(){
 if(io)io.disconnect();
 var edge=Math.max(0,Math.floor(deck.clientHeight/2)-1);
 io=new IntersectionObserver(function(es){es.forEach(function(e){
  if(e.isIntersecting){e.target.classList.add('on');mark(ss.indexOf(e.target));count(e.target);}
 });},{root:deck,rootMargin:'-'+edge+'px 0px'});
 ss.forEach(function(s){io.observe(s);});
}
// Moving the browser chrome mid-swipe must not move every snap point under the finger.
// Keep the old layout through momentum scrolling, then preserve the slide and its reading position.
var viewport=window.visualViewport,fitTimer,slideHeight=0,touching=false,pending=false;
function fit(){
 if(touching||(viewport&&viewport.scale!==1))return;
 pending=false;
 var height=Math.round(viewport?viewport.height:window.innerHeight);
 if(!height||height===slideHeight)return;
 var top=deck.scrollTop,mid=top+(slideHeight||deck.clientHeight)/2;
 var slide=ss.find(function(s){return s.offsetTop+s.offsetHeight>mid;})||ss[ss.length-1];
 var inset=Math.max(0,top-slide.offsetTop);
 slideHeight=height;
 deck.style.setProperty('--slide-height',height+'px');
 deck.style.setProperty('--vh',height/100+'px');
 deck.scrollTop=slide.offsetTop+Math.min(inset,Math.max(0,slide.offsetHeight-height));
 watchSlides();
}
function scheduleFit(){
 clearTimeout(fitTimer);
 if(!touching)fitTimer=setTimeout(fit,150);
}
function resized(){pending=true;scheduleFit();}
function touchState(e){touching=e.touches.length>0;if(pending)scheduleFit();}
['touchstart','touchend','touchcancel'].forEach(function(type){deck.addEventListener(type,touchState,{passive:true});});
deck.addEventListener('scroll',function(){if(pending)scheduleFit();},{passive:true});
window.addEventListener('resize',resized);
if(viewport)viewport.addEventListener('resize',resized);
fit();
if(!io)watchSlides();
function go(i){
 var slide=ss[Math.max(0,Math.min(ss.length-1,i))];
 deck.scrollTo({top:slide.offsetTop,behavior:reduce?'auto':'smooth'});
}
// A touch ending a scroll can still generate a click. Only a stationary tap turns a page.
var press;
deck.addEventListener('pointerdown',function(e){press={x:e.clientX,y:e.clientY,top:deck.scrollTop};});
deck.addEventListener('pointercancel',function(){press=null;});
deck.addEventListener('click',function(e){
 if(e.target.closest('a,button,nav'))return;
 if(window.PointerEvent&&e.detail&&(!press||Math.abs(press.top-deck.scrollTop)>5||Math.hypot(e.clientX-press.x,e.clientY-press.y)>10))return;
 go(e.clientX-deck.getBoundingClientRect().left<deck.clientWidth/3?cur-1:cur+1);
});
d.addEventListener('keydown',function(e){var k=e.key;
 if(e.target.closest('button')&&(k==' '||k=='Enter'))return;
 if(k=='ArrowRight'||k=='ArrowDown'||k==' '||k=='PageDown'||k=='Enter'&&!e.target.closest('a')){e.preventDefault();go(cur+1);}
 else if(k=='ArrowLeft'||k=='ArrowUp'||k=='PageUp'){e.preventDefault();go(cur-1);}
 else if(k=='Home'){e.preventDefault();go(0);}else if(k=='End'){e.preventDefault();go(ss.length-1);}
 else if(k=='Escape'){location.href='/';}});
deck.focus&&deck.setAttribute('tabindex','-1');
})();
"""
}
