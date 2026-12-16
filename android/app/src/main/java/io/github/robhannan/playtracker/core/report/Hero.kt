package io.github.robhannan.playtracker.core.report

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The report's header banner: the most recently played game's backdrop behind the title, with a "Last played" caption (platform icon, the game's
 * logo or name, how long ago) linking to its page. Without a game, or without any art for it, the header stays plain.
 */
object Hero {
    /** The game played last, on which platform, and on which local day. */
    data class Pick(val game: ReportGame, val platform: String, val date: LocalDate)

    /**
     * The most recently played game: the latest tracked play day (a `play_days` date, or a platform total's `lastPlayed`, which is the same date), ties
     * by the latest session start that day, then most minutes that day, then the lower game id. Only tracked play counts (imports and lifetime totals
     * have no date). Null when nothing has been played, or the game is unknown.
     */
    fun lastPlayed(data: ReportData, zone: ZoneId): Pick? {
        class Cand(val gameId: Int, val platform: String, val date: LocalDate) { var minutes = 0; var session: Instant = Instant.MIN }
        val m = HashMap<Triple<Int, String, LocalDate>, Cand>()
        fun cand(g: Int, p: String, d: LocalDate) = m.getOrPut(Triple(g, p, d)) { Cand(g, p, d) }
        for (d in data.days) { val date = Fmt.parseDate(d.date) ?: continue; cand(d.gameId, d.platform, date).minutes += d.minutes }
        for (t in data.totals) { val date = t.lastPlayed?.let { Fmt.parseDate(it) } ?: continue; cand(t.gameId, t.platform, date) }
        for (s in data.sessions) {
            val gid = s.gameId ?: continue
            val start = Html.parseInstant(s.start) ?: continue
            m[Triple(gid, s.platform, start.atZone(zone).toLocalDate())]?.let { if (start.isAfter(it.session)) it.session = start }
        }
        val known = data.games.associateBy { it.id }
        val best = m.values.filter { it.gameId in known }
            .maxWithOrNull(compareBy<Cand>({ it.date }, { it.session }, { it.minutes }).thenByDescending { it.gameId }.thenByDescending { it.platform }) ?: return null
        return Pick(known.getValue(best.gameId), best.platform, best.date)
    }

    /** The banner image: the backdrop (SteamGridDB hero, else a platform's wide image), else the poster blurred as a backdrop; null with no art. */
    fun image(art: GameArt?): Pair<ArtRef, Boolean>? =
        art?.backdrop?.let { it to false } ?: art?.poster?.let { it to true }

    /**
     * The whole `<header>`, banner or plain. [title] is the heading block and [nav] the section links, as the plain header has them.
     */
    fun header(sb: StringBuilder, data: ReportData, zone: ZoneId, today: LocalDate, both: Set<Int>, title: String, nav: String) {
        val pick = lastPlayed(data, zone)
        val img = pick?.let { image(data.art[it.game.id]) }
        if (pick == null || img == null) {
            sb.append("<header>").append(title).append(nav).append("</header>")
            return
        }
        val (ref, blurred) = img
        sb.append("<header class=\"hb\"><img class=\"hbimg").append(if (blurred) " pz" else "").append("\" src=\"").append(Html.esc(ref.src)).append("\" width=\"").append(ref.width)
            .append("\" height=\"").append(ref.height).append("\" alt=\"\" aria-hidden=\"true\" loading=\"eager\" fetchpriority=\"high\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"")
            .append(Html.ON_ERROR_DROP).append("\">")
        sb.append("<div class=\"hbtop\">").append(title).append(nav).append("</div>")
        val href = GameKey.href(pick.game)
        val label = Fmt.platform(pick.platform, pick.game.id in both)
        val ago = Html.relative(today.toEpochDay() - pick.date.toEpochDay()) ?: "today"
        sb.append(if (href != null) "<a class=\"hbcap\" href=\"" + Html.esc(href) + "\">" else "<span class=\"hbcap\">")
        sb.append("<span class=\"hbl\">Last played</span>").append(PlatformIcons.svg(pick.platform, label))
        val logo = data.art[pick.game.id]?.logo
        if (logo != null) {
            // The logo is wide and transparent: 28 px high, its own shape; the name is the alt text and replaces it if the image fails.
            val h = 28
            val w = maxOf(1, Math.round(h.toDouble() * logo.width / maxOf(logo.height, 1)).toInt())
            sb.append("<span class=\"hbn\"><img class=\"hblogo\" src=\"").append(Html.esc(logo.src)).append("\" width=\"").append(w).append("\" height=\"").append(h).append("\"")
                .append(Html.imgAttrs(Html.ON_ERROR_LOGO)).append(" alt=\"").append(Html.esc(pick.game.name)).append("\"></span>")
        } else {
            sb.append("<span class=\"hbn\">").append(Html.esc(pick.game.name)).append("</span>")
        }
        sb.append("<span class=\"hbt\">").append(Html.esc(ago)).append("</span>").append(if (href != null) "</a>" else "</span>").append("</header>")
    }

    const val CSS = """
.hb{position:relative;overflow:hidden;isolation:isolate;border-radius:var(--r);min-height:200px;padding:16px;flex-direction:column;flex-wrap:nowrap;align-items:stretch;justify-content:flex-start;gap:0;color:#fff;--text:#fff;--muted:#e6e3ee;--border:rgba(255,255,255,.4);background:#1b1a1f}
.hb::after{content:"";position:absolute;inset:0;z-index:-1;background:linear-gradient(180deg,rgba(0,0,0,.6),rgba(0,0,0,.2) 45%,rgba(0,0,0,.72))}
.hbimg{position:absolute;inset:0;width:100%;height:100%;max-width:none;object-fit:cover;object-position:50% 25%;z-index:-2}
.hbimg.pz{inset:-24px;width:calc(100% + 48px);height:calc(100% + 48px);filter:blur(14px) brightness(.65) saturate(1.1)}
.hbtop{display:flex;flex-wrap:wrap;align-items:flex-start;justify-content:space-between;gap:8px 16px;margin-bottom:16px}
.hb h1 svg{filter:drop-shadow(0 1px 6px rgba(0,0,0,.6))}.hb header p,.hb p{text-shadow:0 1px 4px rgba(0,0,0,.6)}
.hb nav a{background:rgba(0,0,0,.4);color:#fff;border-color:rgba(255,255,255,.4)}.hb nav a:hover{color:#fff;border-color:#fff}
.hbcap{align-self:flex-start;margin-top:auto;display:inline-flex;align-items:center;flex-wrap:wrap;gap:4px 8px;max-width:100%;padding:6px 12px;border-radius:999px;background:rgba(0,0,0,.5);color:#fff;text-decoration:none;font-size:.85rem}
a.hbcap:hover{background:rgba(0,0,0,.65)}a.hbcap:focus-visible{outline-color:#fff}
.hbcap .pi{width:18px;height:18px;flex:none}.hbcap .pi.pw{width:26px}.hbl{opacity:.8}.hbn{font-weight:600;min-width:0}.hbt{opacity:.85}
.hblogo{display:block;height:28px;width:auto;max-width:180px;object-fit:contain;filter:drop-shadow(0 1px 3px rgba(0,0,0,.6))}
@media (min-width:900px){.hb{min-height:260px;padding:20px 24px}.hb h1{font-size:2rem}}
"""
}
