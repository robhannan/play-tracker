// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.goals.Goals
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Achievements on the pages (pure HTML from [AchRow]s): a small progress mark on a game card and the "Achievements" section of the detail page, one card
 * per distinct achievement list (progress bar, earned of total, per cent; PlayStation's four trophy grades; Xbox gamerscore; a completed badge; the last unlock).
 * Same tokens as the rest of the report, so light and dark follow the page.
 */
object AchView {
    /** Editions can share a PSN trophy list. Keep its newest snapshot, including its grade breakdown. */
    internal fun distinctLists(rows: List<AchRow>): List<AchRow> {
        if (rows.count { it.source == "psn" } < 2) return rows
        return rows.groupBy { row ->
            // a title with several trophy sets is one list by all its set ids (`nps`); one set by `np`
            if (row.source != "psn") null else row.detail?.let { d ->
                d.optJSONArray("nps")?.let { a -> (0 until a.length()).joinToString(",") { a.optString(it) } }?.takeIf { it.isNotBlank() }
                    ?: d.optString("np").takeIf { it.isNotBlank() && it != "null" }
            }
        }.flatMap { (id, snapshots) ->
            if (id == null) snapshots else listOf(snapshots.maxBy { it.fetchedAt })
        }
    }

    /** A game earns the trophy when any distinct reported list is complete. */
    fun perfect(rows: List<AchRow>?): Boolean = !rows.isNullOrEmpty() && distinctLists(rows).any { it.completed }

    private fun label(r: AchRow) = when (r.source) { "psn" -> "PlayStation"; else -> Fmt.achSource(r.source) }

    private fun counts(r: AchRow): String =
        if (r.total != null) "${r.earned} of ${r.total}" else "${r.earned} unlocked"

    /** The one row a game card summarises: a completed one, else the furthest along. Rows with nothing earned and not completed are not shown. */
    fun markRow(rows: List<AchRow>?): AchRow? =
        rows.orEmpty().filter { it.completed || it.earned > 0 }.let { l -> l.firstOrNull { it.completed } ?: l.maxByOrNull { it.percent } }

    /**
     * A rough "when played" for a game whose play time is unknown: the earliest first and latest last unlock over its rows that have unlock dates
     * (Xbox, `ach_dates`), as local dates ([io.github.robhannan.playtracker.core.LocalZone]), and the unlock days added up. Null when no row has dates. Never a play day (see `XboxDates`).
     */
    data class Span(val first: LocalDate, val last: LocalDate, val days: Int) {
        /** "2010–2012", or "2011" when both are in one year. */
        val years: String get() = if (first.year == last.year) "${first.year}" else "${first.year}\u2013${last.year}"
    }

    fun span(rows: List<AchRow>?, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): Span? {
        fun day(iso: String?) = iso?.let { Html.parseInstant(it) }?.atZone(zone)?.toLocalDate()
        val with = rows.orEmpty().filter { it.firstUnlock != null && it.lastUnlock != null }
        val firsts = with.mapNotNull { day(it.firstUnlock) }
        val lasts = with.mapNotNull { day(it.lastUnlock) }
        if (firsts.isEmpty() || lasts.isEmpty()) return null
        return Span(firsts.min(), lasts.max(), with.sumOf { it.unlockDays ?: 0 })
    }

    /** `<span class="ach">` for a game card, or nothing. */
    fun mark(sb: StringBuilder, rows: List<AchRow>?, manualPerfect: Boolean = false) {
        if (manualPerfect) {
            sb.append("""<span class="ach done" title="Marked by hand">${Overview.PERFECT} 100%</span>""")
            return
        }
        val lists = distinctLists(rows.orEmpty())
        val r = markRow(lists) ?: return
        val title = lists.filter { it.completed || it.earned > 0 }.joinToString("; ") { label(it) + ": " + counts(it) + (if (it.completed) ", 100%" else " (${it.percent}%)") }
        sb.append("<span class=\"ach").append(if (r.completed) " done" else "").append("\" title=\"").append(esc(title)).append("\">")
        if (r.completed) sb.append(Overview.PERFECT).append(" 100%")
        else sb.append("<i style=\"--p:").append(r.percent).append("%\"></i>").append(r.percent).append('%')
        sb.append("</span>")
    }

    /** The share of a list earned, 0 to 1 (finer than [AchRow.percent], which rounds down): a completed list is 1, a list of unknown size 0. */
    private fun fraction(r: AchRow): Double = when {
        r.completed -> 1.0
        r.total != null && r.total > 0 -> minOf(r.earned.toDouble() / r.total, 1.0)
        else -> 0.0
    }

    /**
     * The detail page's order: furthest along first (the shown per cent, then the exact share earned), then more earned, then the usual source order (Steam,
     * PlayStation, Xbox) and the list id, so equal lists keep a stable place.
     */
    internal fun ordered(lists: List<AchRow>): List<AchRow> = lists.sortedWith(
        compareByDescending<AchRow> { it.percent }.thenByDescending { fraction(it) }.thenByDescending { it.earned }
            .thenBy { when (it.source) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "android" -> 3; else -> 9 } }.thenBy { it.sourceGameId },
    )

    private fun lists(rows: List<AchRow>) = ordered(distinctLists(rows.filter { it.source != Goals.SOURCE }))

    private fun AchItem.unlock() = if (earned) earnedAt?.let(Html::parseInstant) else null

    private data class Entry(val item: AchItem, val unlocked: Instant?)

    private fun entries(r: AchRow, items: List<AchItem>) = items.asSequence()
        .filter { it.source == r.source && it.sourceGameId == r.sourceGameId }
        .map { Entry(it, it.unlock()) }

    fun section(sb: StringBuilder, all: List<AchRow>, zone: ZoneId, today: LocalDate, items: List<AchItem> = emptyList(), href: String? = null) {
        val rows = lists(all)
        if (rows.isEmpty()) return
        sb.append("""<section id="achievements"><h2>Achievements <span class="sub">""").append(Fmt.achSummary(rows)).append("</span>")
        if (href != null) sb.append("""<a class="achlink" href="${esc(href + GameKey.ACHIEVEMENTS)}">View all ›</a>""")
        sb.append("""</h2><div class="cards">""")
        for (r in rows) {
            val list = entries(r, items).toList()
            val latest = list.maxByOrNull { it.unlocked ?: Instant.MIN }
            // The summary can refresh before the individual unlocks: show them only when they hold as many unlocks as it does. (Its last-unlock time
            // can't be the test: PSN's is when the list last changed, a second or weeks after the newest trophy.)
            val current = list.count { it.item.earned } >= r.earned
            card(sb, r, zone, today, latest?.takeIf { it.unlocked != null && current })
        }
        sb.append("</div></section>")
    }

    fun page(d: GameDetail, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): String = buildString {
        val today = Weeks.today(d.now, zone)
        val name = esc(d.game.name)
        append("""<!DOCTYPE html><html lang="en-GB"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">""")
        append("""<meta name="color-scheme" content="light dark"><meta name="referrer" content="no-referrer">""").append(Favicon.LINK)
        append("<title>Achievements · ").append(name).append(" - Playd</title><style>").append(Html.CSS).append(CSS).append(AchIcon.CSS).append(AchFilter.CSS).append(Motion.CSS)
        append("</style></head><body>").append(Overview.marks).append("""<main class="achpage">""")
        append(Html.secondaryHeader("Achievements", GameKey.href(d.game) ?: "/", d.game.name))
        append(AchFilter.CONTROLS)
        val rows = lists(d.ach)
        if (rows.isEmpty()) append("<p>No achievements available.</p>")
        for (r in rows) {
            append("""<section data-platform="${esc(platformName(r))}">""")
            card(this, r, zone, today)
            val items = entries(r, d.achievementItems).sortedWith(
                compareByDescending<Entry> { it.item.earned }.thenByDescending { it.unlocked },
            ).toList()
            append("""<ul class="achlist">""")
            for ((item, unlocked) in items) {
                append("""<li data-earned="${if (item.earned) 1 else 0}" """)
                unlocked?.let { append("""data-time="${it.toEpochMilli()}" """) }
                item.rarity?.let { append("""data-rarity="$it" """) }
                append(">")
                AchIcon.img(this, item.icon, item.iconLocked, item.earned)
                append("<div><strong>").append(esc(item.name)).append("</strong>")
                item.description?.let { append("""<div class="adesc small muted">""").append(esc(it)).append("</div>") }
                append("""<div class="small""").append(if (item.earned) " ok" else " muted").append("""">""")
                append(if (item.earned) "Unlocked" else "Locked")
                unlocked?.let { append(" · ").append(esc(Fmt.dateLabel(it.atZone(zone).toLocalDate()))) }
                append("</div>")
                item.rarity?.let { append("""<div class="small muted">""").append(it.toString().removeSuffix(".0")).append("% of players</div>") }
                append("</div></li>")
            }
            append("</ul>")
            val missing = (r.total ?: r.earned) - items.size
            if (items.isEmpty()) append("""<p class="amissing muted">Individual achievements are unavailable.</p>""")
            else if (missing > 0) {
                val lockedOnly = r.source == "android" && items.size == r.earned
                append(if (lockedOnly) """<p class="amissing muted small" data-locked>""" else """<p class="amissing muted small">""").append(missing)
                if (lockedOnly) append(" locked · Google Play Games only lists unlocked achievements.")
                else append(" more without details.")
                append("</p>")
            }
            append("</section>")
        }
        append("</main><script>").append(AchFilter.JS).append(Motion.JS).append("</script></body></html>")
    }

    private fun platformName(r: AchRow) = r.detail?.optString("plat", "")?.takeIf { it.isNotEmpty() }?.let { Fmt.platform(it) } ?: label(r)

    private fun card(sb: StringBuilder, r: AchRow, zone: ZoneId, today: LocalDate, latest: Entry? = null) {
        val name = platformName(r)
        sb.append("<div class=\"card achc").append(if (r.completed) " done" else "").append("\"><h3>").append(esc(name))
        if (r.completed) sb.append(" <span class=\"pill gold\">").append(Overview.PERFECT).append("100%</span>")
        else if (r.baseOnly) sb.append(""" <span class="pill" title="All base game achievements earned">✓ Base game</span>""")
        sb.append("<span class=\"total\">").append(esc(counts(r))).append("</span></h3>")
        sb.append("<div class=\"meter\" role=\"progressbar\" aria-label=\"").append(esc(name)).append(" progress\" aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"")
            .append(r.percent).append("\"><i style=\"width:").append(r.percent).append("%\"></i></div>")
        sb.append("<p class=\"muted small\">").append(r.percent).append("%")
        val d = r.detail
        if (r.pointsTotal != null && r.pointsTotal > 0) sb.append(" · Gamerscore ").append(r.pointsEarned ?: 0).append(" of ").append(r.pointsTotal).append(" G")
        else if (r.pointsEarned != null && r.pointsEarned > 0) sb.append(" · Gamerscore ").append(r.pointsEarned).append(" G")
        if (r.total != null) r.scorePercent?.let { sb.append(" (").append(it).append("%)") }
        // Google Play Games: the XP of the unlocked achievements (only unlocked ones are listed, so there is no "of" figure)
        if (r.source == "android" && d != null && d.optLong("xp", 0L) > 0) sb.append(" · ").append(d.optLong("xp")).append(" XP")
        val last = r.lastUnlock?.let { Html.parseInstant(it) }?.atZone(zone)?.toLocalDate()
        if (latest == null && last != null && r.firstUnlock == null) sb.append(" · Last unlock ").append(Html.lastPlayed(last.toString(), today))
        sb.append("</p>")
        if (latest?.unlocked != null) {
            sb.append("""<div class="achlatest">""")
            AchIcon.img(sb, latest.item.icon, latest.item.iconLocked, true)
            sb.append("""<div><div class="muted small">Latest unlock · """)
                .append(Html.lastPlayed(latest.unlocked.atZone(zone).toLocalDate().toString(), today))
                .append("</div><strong>").append(esc(latest.item.name)).append("</strong></div></div>")
        }
        val sp = span(listOf(r), zone)
        if (sp != null) {
            sb.append("<p class=\"muted small\">First achievement ").append(esc(Fmt.dateLabel(sp.first))).append(" · last ").append(esc(Fmt.dateLabel(sp.last))).append("</p>")
        }
        if (r.source == "psn" && d != null && d.has("db")) {
            sb.append("<ul class=\"trophies\">")
            for ((cls, nm, e, t) in listOf(
                Quad("plat", "Platinum", d.optInt("p"), d.optInt("dp")), Quad("gold", "Gold", d.optInt("g"), d.optInt("dg")),
                Quad("silver", "Silver", d.optInt("s"), d.optInt("ds")), Quad("bronze", "Bronze", d.optInt("b"), d.optInt("db")),
            )) if (t > 0) sb.append("<li><i class=\"tr ").append(cls).append("\" aria-hidden=\"true\"></i>").append(nm).append(" <b>").append(e).append('/').append(t).append("</b></li>")
            sb.append("</ul>")
        }
        sb.append("</div>")
    }

    private data class Quad(val cls: String, val name: String, val earned: Int, val total: Int)

    const val CSS = """
#achievements{position:relative}#achievements h2{display:flex;align-items:baseline;flex-wrap:wrap;gap:4px 8px}
.achlink{margin-left:auto;font-size:.85rem;font-weight:500;text-decoration:none}.achlink:after{content:"";position:absolute;inset:0;border-radius:16px}
@media(hover:hover){.achlink:hover:after{outline:1px solid var(--accent)}}.achlink:focus-visible:after{outline:1px solid var(--accent)}
.achpage{max-width:760px}.achpage section{border:0;border-radius:var(--panel);box-shadow:none;padding:18px}.achpage section>.card{border:0;padding:0;background:none}.achlist{list-style:none;padding:0;margin:0}
.achlatest,.achlist li{display:flex;align-items:center;gap:12px;border-top:1px solid var(--border);padding-top:10px;margin-top:10px;overflow-wrap:anywhere}
.achlist .ai,.achlatest .ai{width:40px;height:40px}.achlist .ok{color:var(--ok)}
.ach{display:inline-flex;align-items:center;gap:5px;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--border);color:var(--muted);white-space:nowrap;font-weight:500;vertical-align:middle;font-variant-numeric:tabular-nums}
.ach i{display:inline-block;width:26px;height:5px;border-radius:3px;background:linear-gradient(90deg,var(--accent) var(--p,0%),var(--border) var(--p,0%))}
.ach.done{border-color:var(--gold);color:var(--gold);background:var(--gold-bg)}
.achc .pill.gold{display:inline-flex;align-items:center;gap:4px;align-self:center}.achc .pill.gold svg{width:15px;height:14px;flex:none}
.meter{height:8px;border-radius:4px;background:var(--border);overflow:hidden;margin:8px 0 2px}.meter i{display:block;height:100%;background:var(--accent);border-radius:4px}
.achc.done .meter i{background:var(--ok)}
.achc h3{display:flex;flex-wrap:wrap;gap:4px 8px;align-items:baseline;margin:0}.achc .total{margin-left:auto}
.trophies{list-style:none;margin:8px 0 0;padding:0;display:flex;flex-wrap:wrap;gap:4px 14px;font-size:.85rem}.trophies li{display:flex;align-items:center;gap:6px}
.trophies b{font-variant-numeric:tabular-nums}
.tr{display:inline-block;width:10px;height:10px;border-radius:50%}.tr.plat{background:#7aa7d9}.tr.gold{background:#d9a520}.tr.silver{background:#9ca3ad}.tr.bronze{background:#b87333}
"""
}
