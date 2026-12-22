// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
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
     * by the latest moment of play known that day, then most minutes that day, then the lower game id. That moment is the latest session's end (its
     * start while it is open); a day with no session (Nintendo's daily minutes, a platform total that grew) uses when the tracker saw the new play
     * ([ReportData.seenAt]) if that was on the day or the next, which is at or just after the play ended. Only tracked play counts (imports and lifetime
     * totals have no date). Null when nothing has been played, or the game is unknown.
     */
    fun lastPlayed(data: ReportData, zone: ZoneId): Pick? {
        class Cand(val gameId: Int, val platform: String, val date: LocalDate) { var minutes = 0; var session: Instant? = null }
        val m = HashMap<Triple<Int, String, LocalDate>, Cand>()
        fun cand(g: Int, p: String, d: LocalDate) = m.getOrPut(Triple(g, p, d)) { Cand(g, p, d) }
        for (d in data.days) { val date = Fmt.parseDate(d.date) ?: continue; cand(d.gameId, d.platform, date).minutes += d.minutes }
        for (t in data.totals) { val date = t.lastPlayed?.let { Fmt.parseDate(it) } ?: continue; cand(t.gameId, t.platform, date) }
        for (s in data.sessions) {
            val gid = s.gameId ?: continue
            val start = Html.parseInstant(s.start) ?: continue
            val last = s.end?.let { Html.parseInstant(it) }?.takeIf { it.isAfter(start) } ?: start
            m[Triple(gid, s.platform, start.atZone(zone).toLocalDate())]?.let { c -> if (c.session.let { it == null || last.isAfter(it) }) c.session = last }
        }
        fun moment(c: Cand): Instant = c.session ?: data.seenAt[c.gameId to c.platform]
            ?.takeIf { val day = it.atZone(zone).toLocalDate(); day == c.date || day == c.date.plusDays(1) } ?: Instant.MIN
        val known = data.games.associateBy { it.id }
        val best = m.values.filter { it.gameId in known }
            .maxWithOrNull(compareBy<Cand>({ it.date }, { moment(it) }, { it.minutes }).thenByDescending { it.gameId }.thenByDescending { it.platform }) ?: return null
        return Pick(known.getValue(best.gameId), best.platform, best.date)
    }

    /** The banner image: the backdrop (SteamGridDB hero, else a platform's wide image), else the poster blurred as a backdrop; null with no art. */
    fun image(art: GameArt?): Pair<ArtRef, Boolean>? =
        art?.backdrop?.let { it to false } ?: art?.poster?.let { it to true }

    /**
     * The whole `<header>`, banner or plain. [title] is the heading block and [nav] the section links, as the plain header has them.
     */
    fun header(sb: StringBuilder, data: ReportData, pick: Pick?, today: LocalDate, both: Set<Int>, title: String, nav: String) {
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
        sb.append("<span class=\"hbl\">Last played</span>")
        gameLogo(sb, pick.game.name, data.art[pick.game.id])
        sb.append("<span class=\"hbt\">").append(PlatformIcons.svg(pick.platform, label))
            .append(Html.esc(label)).append(" · ").append(Html.esc(ago)).append("</span>")
        if (href != null) sb.append("<span class=\"game-link\">Game details <span aria-hidden=\"true\">›</span></span></a>")
        else sb.append("</span>")
        sb.append("</header>")
    }

    private fun gameLogo(sb: StringBuilder, name: String, art: GameArt?) {
        val logo = art?.logo
        if (logo != null) {
            // Preserve the aspect ratio. The name replaces the logo if the image fails.
            val h = 128
            val w = maxOf(1, Math.round(h.toDouble() * logo.width / maxOf(logo.height, 1)).toInt())
            sb.append("<span class=\"hbn\"><img class=\"hblogo\" src=\"").append(Html.esc(logo.src)).append("\" width=\"").append(w).append("\" height=\"").append(h).append("\"")
                .append(Html.imgAttrs(Html.ON_ERROR_LOGO)).append(" alt=\"").append(Html.esc(name)).append("\"></span>")
        } else {
            sb.append("<span class=\"hbn\">").append(Html.esc(name)).append("</span>")
        }
    }

    internal fun library(sb: StringBuilder, slides: List<LibrarySpotlight.Pick>, data: ReportData) {
        if (slides.size == 1) return slide(sb, slides.first(), data, false)
        sb.append("""<div id="spotlights" role="group" aria-label="Library spotlights"><div aria-live="polite" aria-atomic="true">""")
        slides.forEachIndexed { i, pick -> slide(sb, pick, data, i != 0) }
        sb.append("""</div><div class="spotlight-dots" hidden>""")
        slides.forEachIndexed { i, pick ->
            val label = "${i + 1} of ${slides.size} · ${pick.title}"
            sb.append("""<button type="button" aria-label="$label" title="$label" aria-pressed="${i == 0}"></button>""")
        }
        sb.append("</div></div>")
    }

    private fun slide(sb: StringBuilder, pick: LibrarySpotlight.Pick, data: ReportData, hidden: Boolean) {
        val art = pick.art
        val wide = art?.backdrop?.src ?: art?.wideImages?.firstOrNull()
        val href = pick.href
        sb.append("""<div class="library-spotlight"${if (hidden) " hidden" else ""}>""")
        (wide ?: art?.poster?.src)?.let { src ->
            val cls = if (wide == null) "blurred" else "wide"
            sb.append("""<img class="$cls" src="${Html.esc(src)}" alt=""${Html.imgAttrs(Html.ON_ERROR_DROP)}>""")
        }
        if (href != null) sb.append("""<a href="${Html.esc(href)}">""")
        sb.append("""<div class="spotlight-copy"><strong>✦ ${Html.esc(pick.title)}</strong>""")
        gameLogo(sb, pick.name, art)
        sb.append("""<div class="spotlight-meta">${Html.esc(pick.caption)}""")
        pick.game?.let { AchView.mark(sb, data.ach[it.id], it.manualPerfect) }
        sb.append("</div></div>")
        if (href != null) sb.append("</a>")
        sb.append("</div>")
    }

    const val CSS = """
.report header{display:block;margin:0;border-radius:18px 18px 0 0}
.hb{position:relative;overflow:hidden;isolation:isolate;background:#181720;color:#fff;--text:#fff;--accent:#b59cff;--btnfg:#16151a;--muted:#d0cddc}
.hb:after{content:"";position:absolute;inset:0;z-index:-1;background:linear-gradient(90deg,#11111ce8,#13111d88 32%,transparent 75%),linear-gradient(#11121b99,transparent 35%,transparent 55%,var(--bg))}
.hbimg{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;object-position:63% 35%;z-index:-2}
.hbimg.pz{inset:-24px;width:calc(100% + 48px);height:calc(100% + 48px);filter:blur(16px) brightness(.72)}
.report header:not(.hb),.hbtop{display:flex;align-items:center;gap:4%;padding:16px 4%;flex-wrap:nowrap}
.report header h1 svg{width:clamp(76px,11vw,108px)}
.report nav{flex:1;align-items:center;gap:6px 2vw;flex-wrap:wrap}
.report nav a{white-space:nowrap;padding:8px 0;background:none;border:0;border-radius:0;font-size:.83rem}
.report nav a:first-child{box-shadow:inset 0 -2px var(--accent)}
.report nav a.replay{padding:5px 12px;border-radius:999px;background:linear-gradient(110deg,#6a3cff,#c2185b 60%,#ff8f1f);color:#fff;font-weight:700;white-space:nowrap}
.report nav a.replay svg{width:1.4em;height:1.4em;vertical-align:-.35em;margin-right:5px}
@media(hover:hover){.report nav a.replay:hover{color:#fff;filter:brightness(1.12)}}
.sync{display:flex;align-items:center;gap:9px;margin-left:auto}
.sync:before{content:"";background:#73dbb8;width:7px;height:7px;border-radius:50%;box-shadow:0 0 0 4px #73dbb820}
.sync.warning:before{background:var(--bad)}.sync.waiting:before{background:#aaa}
.hbcap{display:flex;align-items:flex-start;flex-direction:column;gap:14px;width:fit-content;max-width:70%;padding:3% 4% 5%;text-decoration:none;color:white;text-shadow:0 2px 8px #0009}
.hbl{color:#ded0ff;letter-spacing:1.2px;text-transform:uppercase;font-size:.71rem;font-weight:700}
.hbn{font-size:clamp(1.6rem,4vw,3rem);line-height:1.1;font-weight:700;max-width:100%}
.hblogo{display:block;width:auto;height:auto;max-width:min(36vw,300px);max-height:clamp(80px,14vw,148px);filter:drop-shadow(0 2px 6px #0008)}
.hblogo[src*=".steamstatic.com/"]{filter:drop-shadow(0 0 .7px #fffd) drop-shadow(0 0 5px #fff4) drop-shadow(0 1px 4px #0006)}
.hbt,.game-link{display:flex;align-items:center;gap:8px;font-size:.83rem}
.hbt .pi{width:20px;height:20px}.hbt .pw{width:30px}
.game-link{font-weight:600;background:#714dd6;border-radius:28px;padding:0 18px;min-height:39px;margin-top:6px;text-shadow:none;gap:14px}
.game-link span{font-size:1.3rem;line-height:1}@media(hover:hover){.hbcap:hover .game-link{background:#845ff0}}
@media(max-width:660px){
 .report nav a:first-child,.sync span{display:none}
 .report nav{justify-content:flex-end;gap:4px 12px}.report .sync{margin:0;padding:12px 6px}
 .report header:not(.hb),.hbtop{padding:9px 4%}
 .hbcap{padding:20px 4% 32px;max-width:82%}.hblogo{max-width:45vw;max-height:90px}
 .game-link{min-height:36px;padding:0 14px}
}
@media(max-width:360px){.report nav{gap:6px}.report nav a.replay{padding:5px 8px}.report nav a.replay svg{display:none}}
"""
}
