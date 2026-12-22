// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.igdb.IgdbId
import io.github.robhannan.playtracker.core.igdb.IgdbInfo
import io.github.robhannan.playtracker.core.igdb.IgdbPlatforms
import io.github.robhannan.playtracker.core.igdb.IgdbRelated
import io.github.robhannan.playtracker.core.igdb.IgdbTtb
import io.github.robhannan.playtracker.core.report.Html.esc
import java.util.Locale

/** A stored IGDB match (`igdb_game`) of one of a game's keys. A user row with no [igdbId] and a [name] is a slug pin still to be looked up. */
data class IgdbMatchInfo(val source: String, val sourceGameId: String, val status: ArtStatus, val igdbId: Long?, val name: String?, val how: String? = null, val coverId: String? = null)

/**
 * IGDB data for one game's page: the match in use, its details ([info], null when not fetched yet or IGDB has nothing), and [library]: IGDB id to the key of the
 * game with that id in the user's library, so similar games and DLC that are also in the library link to their pages.
 */
class IgdbDetail(val match: IgdbMatchInfo?, val info: IgdbInfo?, val library: Map<Long, KeyRef> = emptyMap(), val matches: List<IgdbMatchInfo> = emptyList())

/** Choosing among a game's stored IGDB matches (one per key it has), and when they need the user. */
object IgdbPick {
    private fun sourceRank(s: String) = when (s) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "nintendo" -> 3; else -> 9 }
    private fun rank(m: IgdbMatchInfo) = when {
        m.status == ArtStatus.OK && m.igdbId != null && m.how == "user" -> 0
        m.status == ArtStatus.OK && m.igdbId != null -> 1
        m.how == "user" -> 2
        else -> 3
    }

    /** The match in use: the user's pin first, then any matched, then a pin that has not worked, then whatever else is stored. */
    fun select(matches: List<IgdbMatchInfo>): IgdbMatchInfo? =
        matches.minWithOrNull(compareBy({ rank(it) }, { sourceRank(it.source) }, { it.source }, { it.sourceGameId }))

    /** The badge reason: nothing while a match is in use, else a failed pin, else an ambiguous name. */
    fun attention(matches: List<IgdbMatchInfo>): SgdbAttention? = when {
        matches.any { it.status == ArtStatus.OK && it.igdbId != null } -> null
        matches.any { it.how == "user" && it.status == ArtStatus.FAILED } -> SgdbAttention.IGDB_FAILED_PIN
        matches.any { it.how == "ambiguous" && it.status != ArtStatus.OK } -> SgdbAttention.IGDB_AMBIGUOUS
        else -> null
    }
}

/** The "About" section of a game page (from IGDB) and the box to pick the IGDB game; everything escaped, links are plain, no external image or script. */
object IgdbView {
    private const val LONG_SUMMARY = 330

    /** A genre as a short token for the card attribute and the filter: lower case letters and digits, one hyphen between words. */
    fun slug(name: String): String = name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private fun hours(sec: Int): String {
        val h = sec / 3600.0
        return if (h < 1.0) "${maxOf(1, Math.round(sec / 60.0).toInt())} m" else if (h >= 10.0) "${Math.round(h)} h" else {
            val half = Math.round(h * 2) / 2.0
            if (half == Math.floor(half)) "${half.toInt()} h" else String.format(Locale.ROOT, "%.1f h", half)
        }
    }

    private fun safe(url: String?): String? = url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

    private fun link(sb: StringBuilder, href: String, text: String, cls: String = "") {
        sb.append("<a").append(if (cls.isEmpty()) "" else " class=\"$cls\"").append(" href=\"").append(esc(href)).append("\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">")
            .append(text).append("</a>")
    }

    private fun fact(sb: StringBuilder, label: String, value: String) {
        if (value.isEmpty()) return
        sb.append("<div class=\"f\"><dt>").append(label).append("</dt><dd>").append(value).append("</dd></div>")
    }

    private fun list(v: List<String>) = v.joinToString(", ") { esc(it) }

    private fun released(i: IgdbInfo): String {
        val d = i.releaseDate ?: return ""
        val first = esc(Fmt.dateLabel(d))
        val per = i.releases.filter { it.first in IgdbPlatforms.NAMES }
        if (per.size < 2) return first
        val sb = StringBuilder("<details class=\"rd\"><summary title=\"Dates by platform\">").append(first).append("</summary><ul>")
        for ((p, t) in per) {
            val day = java.time.Instant.ofEpochSecond(t).atZone(java.time.ZoneOffset.UTC).toLocalDate()
            sb.append("<li><span>").append(esc(IgdbPlatforms.NAMES[p]!!)).append("</span> ").append(esc(Fmt.dateLabel(day))).append("</li>")
        }
        return sb.append("</ul></details>").toString()
    }

    private fun rating(i: IgdbInfo): String {
        val parts = ArrayList<String>()
        if (i.criticScore != null) parts.add("Critics <b>${i.criticScore}</b>/100" + (i.criticCount?.let { " <span class=\"muted\">(${plural(it, "review")})</span>" } ?: ""))
        if (i.userScore != null) parts.add("Users <b>${i.userScore}</b>/100" + (i.userCount?.let { " <span class=\"muted\">(${plural(it, "rating")})</span>" } ?: ""))
        return parts.joinToString("<br>")
    }

    private fun plural(n: Int, w: String) = String.format(Locale.ROOT, "%,d", n) + " " + w + if (n == 1) "" else "s"

    private fun ttb(t: IgdbTtb?): String {
        if (t == null) return ""
        fun v(s: Int?) = if (s == null) "–" else hours(s)
        val who = t.count?.let { " <span class=\"muted\">(${plural(it, "player")})</span>" } ?: ""
        return "<span title=\"Main story, main story and extras, completionist\">${v(t.hastily)} · ${v(t.normally)} · ${v(t.completely)}</span>$who" +
            "<span class=\"lg2\">main · + extras · 100%</span>"
    }

    private fun related(sb: StringBuilder, label: String, items: List<IgdbRelated>, library: Map<Long, KeyRef>) {
        if (items.isEmpty()) return
        sb.append("<p class=\"rl\"><b>").append(label).append("</b> ")
        items.forEachIndexed { n, r ->
            if (n > 0) sb.append(" · ")
            val k = library[r.id]
            if (k == null) sb.append(esc(r.name)) else sb.append("<a class=\"gl2\" href=\"").append(esc(GameKey.href(k))).append("\">").append(esc(r.name)).append("</a>")
        }
        sb.append("</p>")
    }

    /** Nothing at all (no heading either) when there are no details to show. */
    fun summary(sb: StringBuilder, i: IgdbInfo?) {
        i?.summary?.let { s ->
            if (s.length > LONG_SUMMARY) {
                sb.append("<div class=\"sumw\"><input type=\"checkbox\" id=\"sumt\" class=\"sumt\" aria-label=\"Show the whole summary\"><p class=\"sum\">").append(esc(s))
                    .append("</p><label for=\"sumt\" class=\"sumb\"></label></div>")
            } else sb.append("<p class=\"sum1\">").append(esc(s)).append("</p>")
        }
    }

    fun about(sb: StringBuilder, d: IgdbDetail?) {
        val i = d?.info?.takeIf { it.hasContent } ?: return
        sb.append("<section class=\"about\" id=\"about\"><h2>About <span class=\"sub\">details from IGDB</span></h2>")
        val f = StringBuilder()
        fact(f, "Released", released(i))
        fact(f, "Developer", list(i.developers)); fact(f, "Publisher", list(i.publishers))
        fact(f, "Genres", list(i.genres)); fact(f, "Themes", list(i.themes)); fact(f, "Modes", list(i.modes)); fact(f, "Perspective", list(i.perspectives))
        fact(f, "Series", list(i.series)); fact(f, "Rating", rating(i)); fact(f, "Time to beat", ttb(i.ttb))
        if (f.isNotEmpty()) sb.append("<dl class=\"facts\">").append(f).append("</dl>")
        val links = StringBuilder()
        safe(i.igdbUrl)?.let { link(links, it, "IGDB") }
        safe(i.officialUrl)?.let { link(links, it, "Official site") }
        safe(i.steamUrl)?.let { link(links, it, "Steam") }
        safe(i.wikiUrl)?.let { link(links, it, "Wikipedia") }
        for (t in i.trailers) link(links, "https://www.youtube.com/watch?v=" + t.videoId, "▶ " + esc(t.name.ifBlank { "Trailer" }))
        if (links.isNotEmpty()) sb.append("<p class=\"lnks\">").append(links).append("</p>")
        val rel = StringBuilder()
        related(rel, "Expansions &amp; DLC", i.addons, d.library)
        related(rel, "Similar games", i.similar, d.library)
        if (rel.isNotEmpty()) sb.append("<div class=\"rel\">").append(rel).append("</div>")
        sb.append("</section>")
    }

    /** How the stored IGDB match came about, in the words of the box. */
    internal fun matchNote(m: IgdbMatchInfo?): String = when {
        m == null -> "no IGDB match yet"
        m.how == "user" && m.status == ArtStatus.FAILED -> "set by you, but IGDB has no game with this " + (if (m.igdbId == null) "address" else "id")
        m.how == "user" && m.igdbId == null -> "set by you, looked up on the next run"
        m.how == "user" -> "set by you"
        m.status == ArtStatus.NONE || m.status == ArtStatus.FAILED -> when (m.how) {
            "ambiguous" -> "ambiguous: several IGDB games have this name"
            "failed" -> "lookup failed, will retry"
            else -> "no IGDB match"
        }
        else -> when (m.how) {
            "steam" -> "matched by Steam id"; "psn" -> "matched by PlayStation id"; "xbox" -> "matched by Xbox 360 title id"
            "android" -> "matched by Android package name"
            "exact" -> "matched by name"; "near" -> "matched by a close name"; else -> "matched"
        }
    }

    /** The "Game details" box under Advanced: the current IGDB game and how it was found, a search link, and the form to set it by hand (an id or an igdb.com/games/ address). */
    fun box(sb: StringBuilder, d: IgdbDetail?, gameName: String, keys: List<ReportKey>) {
        val m = d?.match
        val i = d?.info
        val keysJson = esc(Html.keysJson(keys))
        sb.append("<section id=\"igdb\"><h2>Game details</h2><p class=\"small\" id=\"ignow\">IGDB game: ")
        if (m?.igdbId != null) {
            val url = safe(i?.igdbUrl)
            if (url != null) link(sb, url, m.igdbId.toString()) else sb.append(m.igdbId)
            if (!(i?.name ?: m.name).isNullOrEmpty()) sb.append(" · ").append(esc((i?.name ?: m.name)!!))
            sb.append(" · ")
        } else if (m?.how == "user" && !m.name.isNullOrEmpty()) sb.append(esc(m.name)).append(" · ")
        sb.append(esc(matchNote(m))).append(" · ")
        link(sb, IgdbId.searchUrl(gameName), "Search on IGDB")
        sb.append("</p><div class=\"edit sgform\"><label for=\"igid\">IGDB game</label><input id=\"igid\" type=\"text\" maxlength=\"200\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"ID or igdb.com/games/...\">")
        sb.append("<button type=\"button\" data-act=\"igpin\" data-keys=\"").append(keysJson).append("\">Use this</button><span class=\"msg\" role=\"status\"></span></div>")
        sb.append("<p class=\"muted small\">Game details come from <a href=\"https://www.igdb.com\" target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">IGDB.com</a>, used for this personal, non-commercial tracker.</p>")
        sb.append("</section>")
    }

    const val CSS = """
.sumw{position:relative;margin:0 0 12px}.sumw .sum{margin:0 0 4px;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:4;overflow:hidden}
.sumt{position:absolute;opacity:0;width:1px;height:1px;margin:0}.sumt:checked~.sum{display:block;-webkit-line-clamp:unset;overflow:visible}
.sumb{cursor:pointer;color:var(--accent);font-size:.85rem;font-weight:500}.sumb::before{content:"More"}.sumt:checked~.sumb::before{content:"Less"}.sumt:focus-visible~.sumb{outline:2px solid var(--accent);outline-offset:2px}
.facts{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:10px 16px;margin:0 0 12px}
.facts .f{min-width:0;border-top:1px solid var(--border);padding-top:6px}.facts dt{font-size:.74rem;color:var(--muted);margin:0 0 1px}.facts dd{margin:0;font-weight:500}
.facts dd .muted{font-weight:400;font-size:.82rem}.facts dd b{font-weight:600;font-variant-numeric:tabular-nums}
.lg2{display:block;font-size:.74rem;font-weight:400;color:var(--muted)}
details.rd>summary{display:inline;color:inherit;font-size:inherit;font-weight:500}
details.rd ul{list-style:none;margin:4px 0 0;padding:0;font-size:.82rem;font-weight:400}details.rd li span{color:var(--muted);display:inline-block;min-width:6.5em}
.lnks{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 12px}
.lnks a{text-decoration:none;font-size:.82rem;font-weight:500;padding:4px 12px;border-radius:999px;border:1px solid var(--border);background:var(--raised);color:var(--text)}
@media(hover:hover){.lnks a:hover{border-color:var(--accent);color:var(--accent)}}
.rel{display:grid;gap:6px;font-size:.85rem}.rl{margin:0;color:var(--muted)}.rl b{color:var(--text);font-weight:600;margin-right:4px}.rl .gl2{color:var(--accent)}
@media (max-width:640px){.facts{grid-template-columns:1fr 1fr}}
"""
}
