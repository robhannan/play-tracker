// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.igdb.IgdbId
import io.github.robhannan.playtracker.core.derive.Totals
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Visual design: the layout and feel (dark-first surfaces, near-black cards on a slightly lighter page, purple emphasis, red for
 * problems, 8/12/16 px radii, 4-8-12-16-24 px spacing, Roboto-like type at weight 600 for titles, poster-style tiles, history as day
 * groups) follow the open-source Trakt web client (github.com/trakt/trakt-web, `projects/client/src/style/`: `palette/` (one file per hue),
 * `theme/modes.scss`, `theme/global.css`, `sizing/index.css`, `typography/index.css`). That project is GPL-3.0-or-later, so no CSS or
 * code was copied: only colour tones were read from its palette and converted to sRGB, the CSS is written fresh, and the name, logo and
 * icons are not used. Light mode is derived from the same palette (Trakt ships one too). See docs/PLAN.md, WP9 Findings.
 *
 * The report page (WP9): one self-contained HTML document from query results. Inline CSS and a little inline JS, nothing
 * fetched from anywhere else. Every piece of text that came from outside (game names, errors, ids) goes through [esc].
 * No `android.*`, no I/O: the receiver supplies [ReportData] and a CSRF value.
 */
object Html {
    fun esc(s: String?): String {
        if (s == null) return ""
        var out: StringBuilder? = null
        for (i in s.indices) {
            val rep = when (s[i]) {
                '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; '"' -> "&quot;"; '\'' -> "&#39;"
                else -> null
            }
            if (rep != null && out == null) out = StringBuilder(s.length + 16).append(s, 0, i)
            if (out != null) { if (rep != null) out.append(rep) else out.append(s[i]) }
        }
        return out?.toString() ?: s
    }


    /** Ids of the games that have both a 'steam' and a 'pc' platform (from totals and days alike); their PC labels name the source. */
    private fun pcBothGames(data: ReportData): Set<Int> {
        val plats = HashMap<Int, MutableSet<String>>()
        for (t in data.totals) plats.getOrPut(t.gameId) { HashSet() }.add(t.platform)
        for (d in data.days) plats.getOrPut(d.gameId) { HashSet() }.add(d.platform)
        return plats.filterValues { Fmt.pcBoth(it) }.keys
    }

    /**
     * [setup]: what Settings may show for each [io.github.robhannan.playtracker.core.setup.Setup.SHOWN_KEYS] key (plain values in full, secrets masked, null
     * when unset); null leaves the setup cards out (the bench and most tests).
     */
    fun render(data: ReportData, csrf: String, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current, setup: Map<String, String?>? = null, server: ServerStatus? = null): String {
        val gamesById = data.games.associateBy { it.id }
        val today = Weeks.today(data.now, zone)
        val thisMonday = Weeks.monday(today)
        val lastMonday = thisMonday.minusDays(7)
        val daysByDate = data.days.groupBy { it.date }
        val both = pcBothGames(data)
        val sessionsByDay = HashMap<Triple<Int, String, String>, MutableList<String>>()
        for (s in data.sessions) {
            val gid = s.gameId ?: continue
            val start = parseInstant(s.start) ?: continue
            val end = s.end?.let(::parseInstant)
            val range = Fmt.clock(start, zone) + (if (end != null) "–" + Fmt.clock(end, zone) else "–")
            sessionsByDay.getOrPut(Triple(gid, s.platform, start.atZone(zone).toLocalDate().toString())) { ArrayList() }.add(range)
        }

        val thisTotal = weekTotal(daysByDate, thisMonday)
        val lastTotal = weekTotal(daysByDate, lastMonday)
        val thisGames = weekGames(daysByDate, thisMonday)
        val attention = data.sources.count { it.lastRunOk == false }

        val historical = historicalGames(data)
        val sb = StringBuilder(64 * 1024)
        sb.append("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\">").append(Favicon.LINK)
        sb.append("<meta name=\"csrf\" content=\"").append(esc(csrf)).append("\">")
        sb.append("<title>Playd</title><style>").append(CSS).append(AchView.CSS).append(StoryView.CSS).append(GameFilter.CSS).append(PlatformCharts.CSS).append(Heatmap.CSS).append(Hero.CSS).append(Overview.CSS).append(RatingPrompt.CSS).append(DiscoverView.CSS).append(BulkPlayedView.CSS).append(PlayShelves.CSS).append(Motion.CSS).append("</style></head><body>")
        val iconIds = historical.flatMapTo(mutableSetOf()) { it.platforms }
        data.games.flatMapTo(iconIds) { it.xboxPlatforms }
        for (prefs in data.gamePrefs.values) prefs.platformOverrides.values.forEach(iconIds::addAll)
        sb.append(PlatformIcons.sprite()).append(LibraryIcons.sprite(iconIds))
        sb.append(Overview.marks).append(Overview.reload).append("<main class=\"report\" id=\"overview\">")

        // "Updated" is the data's age: the latest successful run of any source (not the render time, which is always now); with no successful run yet
        // there is nothing to date.
        val updated = data.sources.mapNotNull { it.lastOk?.let(::parseInstant) }.maxOrNull()
        val updatedHtml = if (updated == null) "No data collected yet" else
            "Updated <time id=\"upd\" datetime=\"" + esc(updated.toString()) + "\" title=\"" + esc(Fmt.dateTime(updated, zone) + " (" + zone.id + ")") + "\">" + esc(Fmt.ago(updated, data.now)) + "</time>"
        val title = "<div><h1>${Brand.PLAYD_LOGO}</h1></div>"
        val status = when {
            attention > 0 -> "warning"
            updated == null -> "waiting"
            else -> "ready"
        }
        val nav = """<nav aria-label="Sections"><a href="#overview">Overview</a><a href="#continue">Continue Playing</a><a href="#want">Start Playing</a><a href="#activity">Activity</a><a href="${ReplayPage.PATH}" class="replay">${Brand.PLAYD_REPLAY}${Replay.defaultYear(data.now, zone)} Replay</a>
            <a href="#sources" class="sync $status" aria-label="Sources" title="Sources"><span>$updatedHtml</span></a></nav>"""
        val lastPlayed = Hero.lastPlayed(data, zone)
        Hero.header(sb, data, lastPlayed, today, both, title, nav)

        // Hero strip.
        sb.append("<div class=\"hero\">")
        val comparison = when {
            thisTotal == 0 && lastTotal == 0 -> if (thisGames == 1) "1 game" else "$thisGames games"
            thisTotal == lastTotal -> "Same as last week"
            else -> "vs last week"
        }
        stat(sb, "This week", Fmt.minutes(thisTotal), comparison, true, GameHeader.calendar, "#this-week", thisTotal - lastTotal)
        totalTile(sb, data.totals)
        PlatformCharts.gamesTile(sb, data)
        val completed = Overview.completedCount(data, historical.count { it.pageKey in data.playedCompletions })
        Overview.completion(sb, data, completed)
        sb.append("</div>")
        if (attention > 0) {
            sb.append("<p class=\"banner bad\" role=\"alert\">").append(if (attention == 1) "1 source needs attention" else "$attention sources need attention")
                .append(". <a href=\"#sources\">See sources</a></p>")
        }
        if (data.items.isNotEmpty()) {
            sb.append("<p class=\"banner\"><a href=\"#resolve\">").append(data.items.size).append(if (data.items.size == 1) " item" else " items")
                .append(" to resolve</a></p>")
        }

        val totalsByGame = data.totals.groupBy { it.gameId }
        val rows = data.games.map { Row(it.withOverrides(data.gamePrefs[it.id]), (totalsByGame[it.id] ?: emptyList()).sortedBy { t -> t.platform }, AchView.span(data.ach[it.id], zone), data.reportedLast[it.id]) }
            .sortedWith(compareByDescending<Row> { it.sortLast ?: "" }.thenByDescending { it.lifetime + it.tracked }.thenBy { it.game.name.lowercase() })
        val recent = ContinuePlaying.recent(data, zone)
        continueSection(sb, data, rows, today, ContinuePlaying.active(data, recent))
        val prompts = RatingPrompt.candidates(data, recent, historical, zone, totalsByGame)
        prompts.forEach { RatingPrompt.render(sb, it) }
        sb.append("""<details class="breakdown"><summary class="play-week">${GameHeader.calendarCheck}""")
        PlayShelves.weekSummary(sb, thisMonday, today, daysByDate)
        PlayShelves.weekSummary(sb, lastMonday, today, daysByDate)
        sb.append("</summary>").append(Overview.WEEK_SWITCH)
        week(sb, "This week", thisMonday, today, true, daysByDate, gamesById, sessionsByDay, both, data)
        week(sb, "Last week", lastMonday, today, false, daysByDate, gamesById, sessionsByDay, both, data)
        sb.append("</details>")
        wantSection(sb, data, today)

        sb.append("<section id=\"activity\"><h2>Activity</h2>")
        Heatmap.render(sb, data, today, both)
        sb.append("</section>")
        if (data.items.isNotEmpty()) resolveSection(sb, data, zone)
        sb.append("""<section id="discover"><h2>Discover</h2><div id="discover-content">${Overview.LOADER}</div>
            <p id="discover-status" class="msg" role="status"></p></section>""")
        val spotlight = LibrarySpotlight.slides(data, today, lastPlayed?.game?.id, historical, totalsByGame)
        gamesSection(sb, data, today, both, zone, rows, historical, completed, spotlight)
        sb.append("""<section id="settings"><h2>Settings</h2><h3>Sources</h3>""")
        sourceStatus(sb, data, zone, attention)
        accounts(sb, data, setup)
        if (server != null) ServerPanel.render(sb, server, data.now, zone)
        sb.append("</section>")

        sb.append("<footer class=\"muted\">Days are local (").append(esc(zone.id)).append("); weeks run Monday to Sunday. Time comes from each platform's own totals, so a day's minutes are exact only where a session time is shown. Game artwork loads from SteamGridDB, IGDB and the platforms' image servers.</footer>")
        sb.append("</main>").append(Overview.toolbar())
        sb.append("""<dialog id="pick-dialog" aria-labelledby="pick-name"><form method="dialog"><button aria-label="Close"><svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true"><path d="M5 5 15 15M5 15 15 5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg></button></form><div></div></dialog>""")
        sb.append(BulkPlayedView.dialog())
        sb.append("<script>").append(WebScripts.PLAY_SHELVES).append(WebScripts.WANT_ORDER).append(JS).append(Heatmap.JS).append(PlatformCharts.JS).append(Overview.JS).append(WebScripts.BULK_PLAYED).append(if (prompts.isEmpty()) "" else WebScripts.PREFERENCE_CONTROLS + WebScripts.RATING_PROMPT).append(Motion.JS).append(if (setup == null && server == null) "" else WebScripts.SETTINGS).append("</script></body></html>")
        return sb.toString()
    }

    /** The way back to the report: an SVG arrow (the `&larr;` glyph sat low in some fonts, e.g. on iOS) centred with the text. */
    private const val BACK_ICON = "<svg viewBox=\"0 0 16 16\" width=\"14\" height=\"14\" aria-hidden=\"true\"><path d=\"M13 8H3M7.5 3.5 3 8l4.5 4.5\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.8\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></svg>"
    const val BACK = "<a class=\"back\" href=\"/\">${BACK_ICON}Back to report</a>"

    internal fun secondaryHeader(title: String, href: String? = null, label: String = "Back to report") = buildString {
        append("""<header class="secondary">""")
        if (href != null) append("""<a href="${esc(href)}">${BACK_ICON}${esc(label)}</a>""")
        append(Brand.PLAYD_LOGO).append("</header><h1>").append(esc(title)).append("</h1>")
    }

    /** The page for a game that no longer exists, or an address that is not a game: no data, a way back. */
    fun notFound(): String =
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\">${Favicon.LINK}<title>Game not found - Playd</title><style>$CSS</style></head><body><main class=\"utility\">" +
            secondaryHeader("Game not found") + "<p class=\"banner\">There is no game at this address. Games can be merged or split, so an old link can stop working.</p>" +
            "<p>$BACK</p></main></body></html>"

    /** The page for a request without a valid token: no data. */
    fun unauthorized(): String =
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\">${Favicon.LINK}<title>Playd</title><style>$CSS</style></head><body><main class=\"utility\">" +
            secondaryHeader("Access link required") + "<p class=\"banner bad\" role=\"alert\">This page needs an access link.</p>" +
            "<p>Open Playd on the SHIELD and scan the code from <strong>Show phone link</strong> for local access " +
            "or <strong>Show Tailscale link</strong> with Tailscale connected. " +
            "On the Mac, run <code>tools/open-report</code>.</p></main></body></html>"

    /**
     * The home server's page for a browser without the cookie (WP15 step 4): a code from `playd setup-code` signs it in ([io.github.robhannan.playtracker.core.setup.SignInCode],
     * `POST /v1/sign-in`, `sign-in.ts`). The first sign-in ever shows the receiver token once, for the Mac agent; after that the page just reloads.
     */
    fun signIn(): String =
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\">${Favicon.LINK}<title>Sign in - Playd</title><style>$CSS</style></head><body><main class=\"utility\">" +
            secondaryHeader("Sign in") +
            "<p>On the computer that runs Playd, get a sign-in code:</p><pre><code>docker exec playd playd setup-code</code></pre>" +
            "<p class=\"muted small\">A code works once, for 15 minutes. Without Docker, run <code>playd setup-code</code> where Playd is installed.</p>" +
            "<form class=\"setup\" data-sign-in><label class=\"setup-field\"><span>Code</span><input name=\"code\" autocomplete=\"one-time-code\" " +
            "autocapitalize=\"characters\" spellcheck=\"false\" placeholder=\"ABCD-EFGH\" required></label>" +
            "<p><button type=\"submit\" class=\"signin-btn\">Sign in</button> <span class=\"setup-msg\" role=\"status\"></span></p></form>" +
            "<section data-first-token hidden><p class=\"banner\" role=\"status\">Signed in. This is the first sign-in, so here is the receiver token once.</p>" +
            "<p>The Mac agent and the tools send data with it. Keep it private: it opens everything. <code>playd token</code> prints it again.</p>" +
            "<pre style=\"white-space:pre-wrap;word-break:break-all\"><code data-token></code></pre><p><a href=\"/#settings\">Continue to Settings</a> to add your accounts and keys.</p></section>" +
            "<script>${WebScripts.SIGN_IN}</script></main></body></html>"

    /**
     * The "Total playtime" tile: every game's time on every platform (lifetime before tracking plus tracked, as on the game cards), in whole hours ("Over …"
     * when any figure is a lower bound); under it the same in days, and how many games have play of unknown length (they add nothing to the sum).
     */
    internal fun totalTile(sb: StringBuilder, totals: List<ReportTotal>) {
        val minutes = totals.sumOf { (it.lifetimeMinutes ?: 0) + it.trackedMinutes }
        val atLeast = totals.any { it.lifetimeAtLeast }
        val h = minutes / 60
        // "Over 5,413 hours" when a figure is a lower bound, else "5,413 hours" (the user's wording; the cards keep the short "h+").
        val hours = if (h == 1) "1 hour" else String.format(java.util.Locale.UK, "%,d hours", h)
        val value = if (h > 0) (if (atLeast) "Over $hours" else hours) else Fmt.minutes(minutes, atLeast)
        val days = minutes / (60 * 24)
        val unk = totals.filter { it.unknown }.map { it.gameId }.toSet().size
        val sub = listOfNotNull(
            if (days > 0) "about " + (if (days == 1) "1 day" else String.format(java.util.Locale.UK, "%,d days", days)) else null,
            if (unk > 0) "plus " + (if (unk == 1) "1 game" else "$unk games") + " of unknown length" else null,
        ).joinToString(" · ")
        stat(sb, "Total playtime", value, sub, false, GameHeader.clock, "#activity")
    }

    internal fun stat(sb: StringBuilder, label: String, value: String, sub: String, lead: Boolean, icon: String? = null, href: String? = null, delta: Int = 0) {
        sb.append("<div class=\"stat").append(if (lead) " lead" else "").append("\">")
        if (href != null) sb.append("<a href=\"").append(esc(href)).append("\">")
        if (icon != null) sb.append("<span class=\"metric-icon\">").append(icon)
        sb.append("<span class=\"muted\">").append(esc(label)).append("</span>")
        if (icon != null) sb.append("</span>")
        sb.append("<strong>").append(esc(value)).append("</strong>")
        if (sub.isNotEmpty()) {
            sb.append("""<span class="muted">""")
            if (delta != 0) {
                val up = delta > 0
                val time = Fmt.minutes(kotlin.math.abs(delta))
                val direction = if (up) "up" else "down"
                sb.append("""<span class="trend $direction" role="img" aria-label="$direction $time">${if (up) "↗" else "↘"}&#xfe0e; $time</span> """)
            }
            sb.append(esc(sub)).append("</span>")
        }
        if (href != null) sb.append("</a>")
        sb.append("</div>")
    }

    private fun weekTotal(byDate: Map<String, List<ReportDay>>, monday: LocalDate): Int =
        Weeks.dates(monday).sumOf { d -> byDate[d]?.sumOf { it.minutes } ?: 0 }

    private fun weekGames(byDate: Map<String, List<ReportDay>>, monday: LocalDate): Int =
        Weeks.dates(monday).flatMap { byDate[it] ?: emptyList() }.map { it.gameId }.toSet().size

    internal fun parseInstant(s: String): Instant? = try { Instant.parse(s) } catch (e: java.time.format.DateTimeParseException) { null }

    // ---- platforms and tiles ----

    private val PLATFORMS = setOf("steam", "ea", "deck", "mac", "ps5", "ps4", "switch2", "switch", "xbox", "pc", "android")

    /** A CSS class for a platform id: only known ids, anything else gets the neutral colour (never raw text into a class). */
    internal fun pcls(p: String): String = if (p in PLATFORMS) p else "px"

    internal fun chip(sb: StringBuilder, platform: String, both: Boolean, editions: Set<Int> = emptySet()) {
        if (editions.size > 1) {
            sb.append("""<span class="platform-chips">""")
            for (id in editions) chip(sb, platform, both, setOf(id))
            sb.append("</span>")
            return
        }
        val edition = editions.singleOrNull()
        val p = edition?.let(PlayedPlatforms::colour) ?: platform
        sb.append("<span class=\"chip ").append(pcls(p)).append("\">").append(edition?.let(PlayedPlatforms::compact) ?: PlatformIcons.use(p)).append(esc(edition?.let(PlayedPlatforms::name) ?: Fmt.platform(p, both))).append("</span>")
    }

    /** Up to two initials, a stand-in for a poster. */
    internal fun monogram(name: String): String {
        val out = StringBuilder()
        var atStart = true
        var i = 0
        while (i < name.length && out.codePointCount(0, out.length) < 2) {
            val cp = name.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) { if (atStart) out.appendCodePoint(Character.toUpperCase(cp)); atStart = false } else atStart = true
        }
        return if (out.isEmpty()) "?" else out.toString()
    }

    /**
     * What a failed image does (an `onerror` attribute: the pages' CSP allows inline script): a tile drops its image and shows the monogram under it
     * (`.na`), a logo heading turns back into the game's name, a backdrop just goes. The art hosts are not ours, so an image can always be missing (Steam's
     * deterministic URLs 404 for old apps).
     */
    internal const val ON_ERROR_TILE = "this.parentNode.classList.add('na');this.remove()"
    /** The big poster's: its sharper copy failed, so it falls back once to the tile's own address (`data-src`), then to the monogram. */
    internal const val ON_ERROR_LARGE = "var s=this.dataset.src;if(s){delete this.dataset.src;this.src=s}else{$ON_ERROR_TILE}"
    internal const val ON_ERROR_LOGO = "var h=this.parentNode;h.className='';h.textContent=this.alt"
    internal const val ON_ERROR_DROP = "this.remove()"

    /** The attributes every artwork `<img>` has: lazy, async decoded, and no Referer sent to the image host. */
    internal fun imgAttrs(onerror: String) = " loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"$onerror\""

    /**
     * The game's tile: its poster (loaded from the art host, lazy, its size set so nothing shifts, alt text the game's name) over the platform colour and the
     * monogram, which shows when the image fails; else the plain monogram tile. [big] is the detail page's larger poster: it loads the art's sharper
     * [ArtRef.large] when there is one, falling back to [ArtRef.src].
     */
    internal fun tile(sb: StringBuilder, name: String, platform: String, big: Boolean = false, art: ArtRef? = null, attention: SgdbAttention? = null) {
        if (art != null) {
            var w = 42; var h = 62
            if (big) {
                if (art.height * 5 >= art.width * 6) { w = 120; h = 180 }                  // a portrait poster
                else { w = 150; h = maxOf(60, Math.round(150.0 * art.height / maxOf(art.width, 1)).toInt()) }   // a square or wide image at its own shape
            }
            sb.append("<span class=\"tile art ").append(if (big) "big " else "").append(pcls(platform)).append("\" style=\"--w:").append(w).append("px;--h:").append(h).append("px\">")
            val large = art.large?.takeIf { big && it != art.src }
            sb.append("<img src=\"").append(esc(large ?: art.src)).append("\"")
            if (large != null) sb.append(" data-src=\"").append(esc(art.src)).append("\"")
            sb.append(" width=\"").append(w).append("\" height=\"").append(h).append("\"").append(imgAttrs(if (large != null) ON_ERROR_LARGE else ON_ERROR_TILE))
            sb.append(" alt=\"").append(esc(name)).append("\"><b aria-hidden=\"true\">").append(esc(monogram(name))).append("</b>").append(badge(attention)).append("</span>")
            return
        }
        if (attention != null) {
            sb.append("<span class=\"tile ").append(if (big) "big " else "").append(pcls(platform)).append("\"><span aria-hidden=\"true\">").append(esc(monogram(name))).append("</span>").append(badge(attention)).append("</span>")
            return
        }
        sb.append("<span class=\"tile ").append(if (big) "big " else "").append(pcls(platform)).append("\" aria-hidden=\"true\">").append(esc(monogram(name))).append("</span>")
    }

    /**
     * The small mark in a tile's corner when the game's SteamGridDB or IGDB match needs the user (see [SgdbAttention]); nothing otherwise.
     * A question mark on a dark glass disc, in the sync dot's warning orange: "this needs your answer". (Two stacked frames, tried first, read as "copy".)
     */
    internal fun badge(a: SgdbAttention?): String =
        if (a == null) "" else "<i class=\"warn\" role=\"img\" title=\"${esc(a.label)}\" aria-label=\"${esc(a.label)}\">$PICK_ICON</i>"

    private const val PICK_ICON = "<svg viewBox=\"0 0 16 16\" aria-hidden=\"true\" focusable=\"false\"><path d=\"M5.3 5.6a2.7 2.7 0 1 1 3.9 2.4c-.8.4-1.2.9-1.2 1.8v.5\"/><circle cx=\"8\" cy=\"13\" r=\"1.05\"/></svg>"

    // ---- weeks ----

    private fun week(
        sb: StringBuilder, title: String, monday: LocalDate, today: LocalDate, current: Boolean,
        byDate: Map<String, List<ReportDay>>, games: Map<Int, ReportGame>, sessions: Map<Triple<Int, String, String>, List<String>>, both: Set<Int>,
        data: ReportData,
    ) {
        val art = data.art
        val id = if (current) "this-week" else "last-week"
        val total = weekTotal(byDate, monday)
        sb.append("<section id=\"").append(id).append("\"><h2>").append(esc(title)).append(" <span class=\"sub\">")
            .append(esc(Fmt.dayLabel(monday))).append(" to ").append(esc(Fmt.dayLabel(monday.plusDays(6)))).append("</span>")
            .append("<span class=\"total\">").append(esc(Fmt.minutes(total))).append("</span></h2>")
        PlatformCharts.dayBars(sb, monday, today, byDate, Fmt.pcBoth(byDate.values.flatten().map { it.platform }.toSet()))
        var shown = 0
        for (i in 6L downTo 0L) {
            val d = monday.plusDays(i)
            if (d.isAfter(today)) continue
            val rows = (byDate[d.toString()] ?: emptyList()).sortedWith(compareByDescending<ReportDay> { it.minutes }.thenBy { games[it.gameId]?.name ?: "" })
            shown++
            sb.append("<div class=\"day").append(if (rows.isEmpty()) " idle" else "").append("\"><h3>").append(esc(Fmt.dayLabel(d)))
            if (d == today) sb.append(" <span class=\"pill today\">today</span>")
            sb.append("<span class=\"total\">").append(if (rows.isEmpty()) "" else esc(Fmt.minutes(rows.sumOf { it.minutes }))).append("</span></h3>")
            if (rows.isEmpty()) {
                sb.append("<p class=\"muted none\">No play recorded.</p>")
            } else {
                sb.append("<ul class=\"rows\">")
                for (r in rows) {
                    val g = games[r.gameId]
                    val name = g?.name ?: "Unknown game"
                    sb.append("<li class=\"row\">")
                    tile(sb, name, r.platform, art = art[r.gameId]?.tile, attention = art[r.gameId]?.attention)
                    sb.append("<div class=\"rb\"><div class=\"rn\">"); nameLink(sb, g, name)
                    sb.append("</div><div class=\"rm\">")
                    chip(sb, r.platform, r.gameId in both)
                    val ss = sessions[Triple(r.gameId, r.platform, r.date)]
                    if (!ss.isNullOrEmpty()) sb.append(" <span class=\"muted\">").append(esc(ss.joinToString(", "))).append("</span>")
                    sb.append("</div></div><div class=\"rt\">")
                    if (r.known) sb.append(esc(Fmt.minutes(r.minutes))) else sb.append("<span class=\"muted\">played, time unknown</span>")
                    sb.append("</div></li>")
                }
                sb.append("</ul>")
            }
            sb.append("</div>")
        }
        if (shown == 0) sb.append("<p class=\"muted\">No days yet.</p>")
        sb.append("</section>")
    }

    // ---- items to resolve ----

    private fun resolveSection(sb: StringBuilder, data: ReportData, zone: ZoneId) {
        sb.append("<section id=\"resolve\"><h2>Items to resolve</h2>")
        if (data.items.isEmpty()) {
            sb.append("<p class=\"muted\">Nothing to resolve. When a console was on but the game can't be worked out, the time shows up here and you can name the game.</p>")
        } else {
            for (it in data.items) {
                val start = parseInstant(it.start)
                val end = it.end?.let(::parseInstant)
                val when_ = if (start == null) it.start else Fmt.dateTime(start, zone) + (if (end != null) "–" + Fmt.clock(end, zone) else "")
                sb.append("<div class=\"item\" data-device=\"").append(esc(it.device)).append("\" data-start=\"").append(esc(it.start)).append("\"><div><strong>")
                    .append(esc(Fmt.platform(it.device))).append("</strong> <span class=\"muted\">").append(esc(when_)).append("</span></div>")
                if (it.candidates.isEmpty()) {
                    sb.append("<p class=\"muted\">No candidate games for that day.</p>")
                } else {
                    sb.append("<div class=\"ctl\"><select aria-label=\"Game for this interval\">")
                    for (c in it.candidates) sb.append("<option value=\"").append(esc(keyStr(c.key))).append("\">").append(esc(c.gameName)).append("</option>")
                    sb.append("</select><button type=\"button\" data-act=\"assign\">Assign</button></div><p class=\"msg\" role=\"status\"></p>")
                }
                sb.append("</div>")
            }
        }
        sb.append("</section>")
    }

    private fun wantSection(sb: StringBuilder, data: ReportData, today: LocalDate) {
        sb.append("""<section id="want"><h2>Start Playing <span class="sub">${data.wantedGames.size}</span>
            ${if (data.wantedGames.size > 1) """<button type="button" id="want-reorder" role="switch" aria-checked="false" hidden><span class="knob" aria-hidden="true"></span>Reorder</button>""" else ""}
            <button type="button" id="want-toggle" aria-expanded="${data.wantedGames.isEmpty()}" aria-controls="want-search">${if (data.wantedGames.isEmpty()) "Close" else "+ Add"}</button></h2>
            <div id="want-search"${if (data.wantedGames.isEmpty()) "" else " hidden"}>
            <form class="edit" id="want-form"><input type="text" aria-label="Game title" placeholder="Search IGDB by title" required maxlength="${WantToPlay.MAX_TITLE}">
            <button type="submit">Search IGDB</button>
            <span class="msg" role="status"></span></form>
            <div id="want-loading" role="status" hidden>${Overview.LOADER}</div>
            <div id="want-results" hidden><div class="want-head"><strong>IGDB results</strong><button type="button" class="quiet" id="want-close">Close</button></div><div id="want-hits"></div></div></div>""")
        if (data.wantedGames.isEmpty()) {
            sb.append("""<p class="muted">Search IGDB and choose a game to add it here. This list won’t affect your stats.</p>""")
        } else {
            sb.append("""<div class="play-strip posters" tabindex="0" role="group" aria-label="Start Playing games">""")
            val names = data.games.groupBy { WantToPlay.key(it.name) }
            val editions = data.wantedGames.groupingBy { WantToPlay.key(it.title) }.eachCount()
            val ids = data.games.groupBy { data.art[it.id]?.igdbId }
            for (entry in data.wantedGames) {
                val byId = entry.igdbId?.let { ids[it] }
                val game = if (byId != null) byId.singleOrNull() else names[WantToPlay.key(entry.title)]?.singleOrNull()
                    ?.takeIf { entry.igdbId == null || (data.art[it.id]?.igdbId == null && editions[WantToPlay.key(entry.title)] == 1) }
                val art = game?.let { data.art[it.id] }
                val selected = art?.poster?.takeIf { ArtRole.POSTER in art.customRoles } ?: data.savedPosters[entry.pageKey]
                wantRow(sb, entry.copy(add = false), game, selected ?: entry.cover ?: art?.tile, WantToPlay.upcoming(entry, data.wantReleases, today))
            }
            sb.append("""</div><div id="want-status" role="status"></div>""")
        }
        sb.append("</section>")
    }

    internal fun wantResults(hits: List<io.github.robhannan.playtracker.core.igdb.IgdbCandidate>) = buildString {
        for (hit in hits) wantRow(this, WantToPlay.fromHit(hit))
    }

    private fun wantRow(sb: StringBuilder, choice: WantToPlay, game: ReportGame? = null, art: ArtRef? = choice.cover, upcoming: String? = null) {
        sb.append("""<div class="gc${if (upcoming != null) " upcoming" else ""}">""")
        tile(sb, choice.title, "", art = art)
        upcoming?.let { sb.append("""<span class="play-time want-soon">${esc(it)}</span>""") }
        sb.append("""<div class="gb"><span class="gname">""")
        nameLink(sb, game, choice.title, if (choice.add) null else choice.pageKey)
        sb.append("</span>")
        choice.year?.let { sb.append("""<span class="muted small">$it</span>""") }
        sb.append("</div>")
        if (!choice.add) {
            sb.append("""<button type="button" class="want-grip" data-id="${choice.pageKey.sourceGameId}" aria-label="Move ${esc(choice.title)} with left or right arrow" title="Drag or use left and right arrows"><svg width="16" height="20" viewBox="0 0 16 20" aria-hidden="true"><path d="M5 4h.1M11 4h.1M5 10h.1M11 10h.1M5 16h.1M11 16h.1" stroke="currentColor" stroke-width="3" stroke-linecap="round"/></svg></button>""")
            sb.append(PlayShelves.menu(choice.title))
        }
        wantButton(sb, choice, compact = true)
        if (!choice.add) sb.append("</details>")
        sb.append("</div>")
    }

    internal fun wantButton(sb: StringBuilder, choice: WantToPlay, compact: Boolean = false) {
        val action = if (choice.add) "Add" else "Drop"
        val label = if (choice.add) "Add to Start Playing" else "Drop from Start Playing"
        sb.append("""<div class="edit"><button type="button" class="quiet" data-act="want" data-choice="${esc(choice.payload().toString())}" aria-label="$label · ${esc(choice.title)}">${if (compact) action else label}</button><span class="msg" role="status"></span></div>""")
    }

    // ---- games ----

    private class Row(val game: ReportGame, val totals: List<ReportTotal>, val span: AchView.Span?, reportedLast: LocalDate?) {
        val filters = buildSet {
            for (t in totals) {
                val editions = game.editions(t.platform)
                if (editions.isEmpty()) add(t.platform)
                if (6 in editions) add("pc")
                addAll(PlayedPlatforms.filters(editions - 6))
            }
        }
        val lifetime: Int get() = totals.sumOf { it.lifetimeMinutes ?: 0 }
        val tracked: Int get() = totals.sumOf { it.trackedMinutes }
        val last: String? = (totals.mapNotNull { it.lastPlayed } + listOfNotNull(reportedLast?.toString())).maxOrNull()
        /** Only for ordering: last play, else the last achievement unlock (rough; games of unknown time). */
        val sortLast: String? get() = last ?: span?.last?.toString()
    }

    private fun continueSection(sb: StringBuilder, data: ReportData, rows: List<Row>, today: LocalDate, active: List<ContinuePlaying.Entry>) {
        sb.append("""<section id="continue"><h2>Continue Playing <span class="sub">${active.size}</span></h2>""")
        if (active.isEmpty()) {
            sb.append("""<p class="muted">No unfinished games to continue.</p>""")
        } else {
            // Reference existing cards by their initial position, before the Games filter changes their order.
            val positions = rows.mapIndexed { index, row -> row.game.id to index }.toMap()
            val items = JSONArray()
            for ((g, day) in active) {
                val label = day?.let { relative(today.toEpochDay() - it.toEpochDay()) ?: Fmt.dateLabel(it) }
                val item = JSONArray().put(positions.getValue(g.id)).put(label ?: "")
                data.art[g.id]?.let { art ->
                    val wide = art.wideImages
                    if (wide.isNotEmpty()) item.put(JSONArray(wide))
                }
                data.gamePrefs[g.id]?.let { prefs ->
                    if (prefs.favourite || prefs.rating > 0) item.put(3, prefs.favourite).put(prefs.rating)
                }
                items.put(item)
            }
            sb.append("""<div class="play-strip landscape" tabindex="0" role="group" aria-label="Continue Playing games" data-plays="${esc(items.toString())}">${Overview.LOADER}</div>""")
        }
        sb.append("""<template id="continue-row"><div class="gc"><div class="gb"><span class="muted small"></span></div>
            <span class="play-prefs" hidden role="img"><span class="play-heart">${GameHeader.heart}</span><span class="play-rating">${GameHeader.star}<b></b></span></span>
            ${PlayShelves.menu("")}<div class="edit"><button type="button" class="quiet" data-act="continue">Drop</button><span class="msg" role="status"></span></div></details></div></template>""")
        sb.append("</section>")
    }

    /** Prefer platform records. Match by name only when there is no IGDB id and the edition is unambiguous. */
    private fun historicalGames(data: ReportData): List<PlayedChoice> {
        if (data.playedGames.isEmpty()) return emptyList()
        val ids = data.art.values.mapNotNull { it.igdbId }.toSet()
        val unmatched = data.games.filter { data.art[it.id]?.igdbId == null }.map { WantToPlay.key(it.name) }.toSet()
        val hidden = data.hiddenGames.map { WantToPlay.key(it.name) }.toSet()
        val editions = data.playedGames.groupingBy { WantToPlay.key(it.title) }.eachCount()
        return data.playedGames.filterNot {
            val name = WantToPlay.key(it.title)
            it.igdbId in ids || name in hidden || (name in unmatched && editions[name] == 1)
        }.sortedBy { it.title.lowercase() }
    }

    private fun gamesSection(sb: StringBuilder, data: ReportData, today: LocalDate, both: Set<Int>, zone: ZoneId, rows: List<Row>, historical: List<PlayedChoice>, completed: Int, spotlight: List<LibrarySpotlight.Pick>) {
        val count = rows.size + historical.size
        sb.append("""<section id="games"><h2>Library</h2>""")
        if (count == 0) {
            if (data.hiddenGames.isEmpty()) sb.append("""<p class="muted">No games yet. They appear after the first collection run.</p>""")
            else hiddenGames(sb, data)
            sb.append("""<p>${BulkPlayedView.ENTRY_TEXT}</p>""")
            sb.append("</section>")
            return
        }
        val minutes = data.totals.sumOf { (it.lifetimeMinutes ?: 0) + it.trackedMinutes }
        val partial = historical.isNotEmpty() || rows.any { it.totals.isEmpty() } || data.totals.any { it.unknown || it.lifetimeAtLeast }
        val time = when {
            minutes == 0 && (data.totals.isEmpty() || partial) -> "Time unknown"
            minutes < 60 -> Fmt.minutes(minutes, partial)
            else -> String.format(java.util.Locale.UK, "%,d", minutes / 60) + (if (partial) "+" else "") + (if (minutes / 60 == 1) " hour" else " hours")
        }
        val percent = (completed * 100L / count).toInt()
        sb.append("""<p class="library-stats muted"><span>$count ${if (count == 1) "game" else "games"}</span><span>$time</span>""")
        sb.append("""<span title="$completed of $count games marked complete">$percent% completed</span></p>""")
        if (spotlight.isNotEmpty()) Hero.library(sb, spotlight, data)
        val briefs = data.igdb.values + historical.mapNotNull { data.playedIgdb[it.igdbId] }
        val genres = briefs.flatMap { it.genres }.groupBy { IgdbView.slug(it) }.filterKeys { it.isNotEmpty() }.map { it.key to it.value.first() }.sortedBy { it.second.lowercase() }
        val links = rows.associate { it.game.id to GameFilter.missing(data.art[it.game.id]) }
        // A played game always has its IGDB match; only SteamGridDB can be missing.
        val historicalLinks = historical.associate { it.pageKey to listOfNotNull("s".takeIf { _ -> it.artworkEntry.pageKey !in data.pageSgdbLinked }) }
        val platforms = rows.flatMap { it.filters }.toSet() + historical.flatMap { PlayedPlatforms.filters(it.platforms) }
        GameFilter.controls(sb, platforms, genres, briefs.any { it.released != null }, data.story.isNotEmpty() || historical.isNotEmpty(), (links.values + historicalLinks.values).flatten().toSet())
        sb.append("<div class=\"glist\" id=\"totals\"")
        GameFilter.listAttrs(sb, today)
        sb.append('>')
        rows.forEach { r ->
            val g = r.game
            val perPlat = r.totals.map { it to ((it.lifetimeMinutes ?: 0) + it.trackedMinutes) }
            val grand = perPlat.sumOf { it.second }
            sb.append("<article class=\"gc\" data-n=\"").append(esc(g.name.lowercase())).append('"')
            if (data.gamePrefs[g.id]?.favourite == true) sb.append(" data-fav")
            if (g.manualPerfect) sb.append(""" data-perfect="1"""")
            GameFilter.attrs(sb, r.totals, r.last, data.ach[g.id], data.igdb[g.id], data.story[g.id], zone, r.filters)
            links[g.id]?.takeIf { it.isNotEmpty() }?.let { sb.append(" data-o=\"").append(it.joinToString(" ")).append('"') }
            sb.append('>')
            tile(sb, g.name, perPlat.maxByOrNull { it.second }?.first?.platform ?: "", art = data.art[g.id]?.tile, attention = data.art[g.id]?.attention)
            sb.append("<div class=\"gb\"><div class=\"gh\"><span class=\"gname\">"); nameLink(sb, g, g.name); sb.append("</span>")
            val allUnk = Fmt.allUnknown(r.totals)
            val someUnk = Fmt.someUnknown(r.totals)
            if (allUnk) sb.append("<span class=\"gt unk\" title=\"").append(esc(Fmt.unknownWhy(r.totals.first().platform))).append("\">Time unknown</span></div>")
            else {
                sb.append("<span class=\"gt\">").append(esc(Fmt.total(r.totals)))
                if (someUnk) sb.append("<span class=\"unkm\" title=\"Play time on ").append(esc(r.totals.filter { it.unknown }.joinToString(" and ") { g.platformName(it.platform, g.id in both) })).append(" is unknown, so this is at least that much\"> + ?</span>")
                sb.append("</span></div>")
            }
            // Shared badges sit over grid artwork and beside the title in list view.
            val badge = StringBuilder().also { AchView.mark(it, data.ach[g.id], g.manualPerfect); StoryView.chip(it, data.story[g.id], zone) }
            if (badge.isNotEmpty()) sb.append("<div class=\"gbadge\">").append(badge).append("</div>")
            sb.append("<details class=\"gm muted\"><summary>")
            for ((platform, edition) in PlayedPlatforms.displayPlatforms(g, perPlat.map { it.first.platform })) {
                PlayedPlatforms.cardMark(sb, platform, Fmt.platform(platform, g.id in both), edition)
            }
            val date = r.last?.let(Fmt::parseDate)
            when {
                date != null -> sb.append(esc(relative(today.toEpochDay() - date.toEpochDay())?.replaceFirstChar { it.uppercase() } ?: Fmt.dateLabel(date)))
                r.span != null -> sb.append("Played ").append(esc(r.span.years)).append(" (approx.)")
            }
            sb.append("</summary>")
            val breakdown = mutableListOf<String>()
            if (date != null) breakdown += "Last played " + lastPlayed(r.last, today)
            else if (r.span != null) breakdown += "Estimated from the dates of earned achievements."
            if (!allUnk) {
                if (r.totals.any { it.lifetimeMinutes != null || it.lifetimeAtLeast }) breakdown += "Before tracking " + esc(Fmt.lifetime(r.totals))
                breakdown += "Tracked " + esc(Fmt.minutes(r.tracked))
            }
            sb.append(breakdown.joinToString(" · "))
            sb.append("</details>")
            if (perPlat.isNotEmpty()) {
                // The bar: a segment per platform with time, then a small hatched grey one per platform whose time is unknown (never a coloured one, so the bar
                // does not pretend it is zero). Hover, focus or tap a segment for its platform and time (PlatformCharts.JS, one template per segment, same order).
                // A platform with time but no minutes ("played a little while") gets a small segment in its colour, so every platform has one to hover.
                val segs = perPlat.filter { (t, m) -> m > 0 && !t.unknown } + perPlat.filter { (t, m) -> m <= 0 && !t.unknown } + perPlat.filter { it.first.unknown }
                sb.append("<div class=\"bar ptb\" role=\"group\" aria-label=\"Time per platform\">")
                for ((i, seg) in segs.withIndex()) {
                    val (t, m) = seg
                    val label = g.platformName(t.platform, g.id in both) + ": " + if (t.unknown) "time unknown" else Fmt.total(t, m)
                    sb.append("<i class=\"").append(if (t.unknown) "unk" else pcls(g.platformColour(t.platform))).append("\" style=\"flex:").append(if (t.unknown || m <= 0) maxOf(1, grand / 8) else m)
                        .append("\" role=\"img\" tabindex=\"0\" data-pt=\"").append(i).append("\" aria-label=\"").append(esc(label)).append("\"></i>")
                }
                sb.append("</div>")
                for ((t, m) in segs) {
                    sb.append("<template class=\"ptt\">"); chip(sb, t.platform, g.id in both, g.editions(t.platform))
                    if (t.unknown) sb.append(" <span class=\"muted\" title=\"").append(esc(Fmt.unknownWhy(t.platform))).append("\">time unknown</span>")
                    else sb.append(" <span>").append(esc(Fmt.total(t, m))).append("</span>")
                    sb.append("</template>")
                }
            }
            sb.append("</div></article>")
        }
        for (entry in historical) {
            val story = data.playedCompletions[entry.pageKey]
            sb.append("""<article class="gc" data-n="${esc(entry.title.lowercase())}" data-u="1"""")
            if (data.playedPrefs[entry.pageKey]?.favourite == true) sb.append(" data-fav")
            if (entry.platforms.isNotEmpty()) sb.append(""" data-p="${PlayedPlatforms.filters(entry.platforms).joinToString(" ")}"""")
            GameFilter.attrs(sb, emptyList(), null, null, data.playedIgdb[entry.igdbId], story = story, zone = zone)
            historicalLinks[entry.pageKey]?.takeIf { it.isNotEmpty() }?.let { sb.append(" data-o=\"").append(it.joinToString(" ")).append('"') }
            sb.append('>')
            tile(sb, entry.title, "", art = data.savedPosters[entry.artworkEntry.pageKey] ?: entry.coverId?.let(IgdbCover::ref))
            sb.append("""<div class="gb"><div class="gh"><span class="gname">""")
            nameLink(sb, null, entry.title, entry.pageKey)
            sb.append("""</span>
                <span class="gt unk">Time unknown</span></div>""")
            if (story != null) {
                sb.append("""<div class="gbadge">""")
                StoryView.chip(sb, story, zone)
                sb.append("</div>")
            }
            if (entry.platforms.isNotEmpty()) PlayedPlatforms.cardMarks(sb, entry.platforms)
            sb.append("</div></article>")
        }
        sb.append("</div>").append(GameFilter.EMPTY)
        sb.append("<details class=\"guide\"><summary>How playtime is counted</summary><p class=\"muted small\">Total is time before tracking began plus time tracked since. \"Last played\" is the latest day tracked here or reported by a platform. A \"+\" means at least that much (the Switch's Play Activity only gives \"N hours or more\"). \"Time unknown\" means the platform does not report it (many Xbox 360 era titles), which is not zero; for those, \"Played 2010–2012\" and the sort by first or last played use the dates of earned achievements, which are only a rough guide.</p></details>")

        // Merge two games by hand.
        sb.append("<details class=\"merge\"><summary>Merge two games by hand</summary><div class=\"ctl\">")
        sb.append("<select id=\"ma\" aria-label=\"First game\">")
        // Tracked games, and games added by hand (merging one into a tracked game folds it in; see Db.attachPlayed).
        val options = data.games.mapNotNull { g -> g.keys.firstOrNull()?.let { Triple(g.name, keyStr(it.ref), g.id.toString()) } } +
            historical.map { Triple(it.title, keyStr(it.pageKey), "") }
        for ((name, key, id) in options.sortedBy { it.first.lowercase() }) {
            sb.append("<option value=\"").append(esc(key)).append("\" data-g=\"").append(if (id.isEmpty()) esc(key) else id).append('"')
            if (id.isEmpty()) sb.append(" data-played")
            sb.append('>').append(esc(name)).append("</option>")
        }
        sb.append("</select><select id=\"mb\" aria-label=\"Second game\"></select><button type=\"button\" data-act=\"merge\">Merge</button></div>")
        sb.append("<p class=\"msg\" role=\"status\"></p><p class=\"muted small\">Merging joins the two games and everything tracked for them. Undo it with \"Reset\" on the merged game. A game added by hand is folded into the tracked one: its platforms join that game's, and its rating, favourite and Completed carry over when that game has none.</p></details>")
        hiddenGames(sb, data)
        sb.append("</section>")
    }

    private fun hiddenGames(sb: StringBuilder, data: ReportData) {
        if (data.hiddenGames.isNotEmpty()) {
            sb.append("""<details class="merge" id="hidden-games"><summary>Hidden games (${data.hiddenGames.size})</summary>""")
            for (game in data.hiddenGames) {
                val keys = esc(JSONArray(game.keys.map(::keyStr)).toString())
                val sources = game.keys.map { it.source }.distinct().joinToString(", ")
                sb.append("""<div class="edit"><strong>${esc(game.name)}</strong> <span class="muted">${esc(sources)}</span>""")
                sb.append("""<button type="button" data-act="restore" data-keys="$keys">Restore</button><span class="msg" role="status"></span></div>""")
            }
            sb.append("</details>")
        }
    }

    /** A game's name as a link to its detail page (plain text for a game with no keys). */
    private fun nameLink(sb: StringBuilder, g: ReportGame?, name: String, fallback: KeyRef? = null) {
        val href = g?.let(GameKey::href) ?: fallback?.let(GameKey::href)
        if (href == null) sb.append(esc(name)) else sb.append("<a class=\"gl\" href=\"").append(esc(href)).append("\">").append(esc(name)).append("</a>")
    }

    /** Split, choose keys and Reset (and the status line): the page's edit actions for one game, inside an element of class `edit`. */
    internal fun editButtons(sb: StringBuilder, nameKeys: List<ReportKey>, userKeys: List<ReportKey>) {
        if (nameKeys.isNotEmpty()) {
            sb.append("<button type=\"button\" data-act=\"split\" data-keys=\"").append(esc(keysJson(nameKeys))).append("\">Split</button>")
            if (nameKeys.size > 1) {
                sb.append("<details><summary>choose keys</summary>")
                for (k in nameKeys) {
                    sb.append("<label><input type=\"checkbox\" checked data-k=\"").append(esc(keyStr(k.ref))).append("\"> ")
                        .append(esc(Fmt.source(k.source))).append(' ').append(esc(k.sourceGameId)).append("</label>")
                }
                sb.append("<button type=\"button\" data-act=\"splitsel\">Split selected</button></details>")
            }
        }
        if (userKeys.isNotEmpty()) {
            sb.append("<button type=\"button\" class=\"quiet\" data-act=\"reset\" data-keys=\"").append(esc(keysJson(userKeys))).append("\">Reset</button>")
        }
        sb.append("<span class=\"msg\" role=\"status\"></span>")
    }

    internal fun lastPlayed(last: String?, today: LocalDate): String {
        val d = last?.let { Fmt.parseDate(it) } ?: return "<span class=\"muted\">–</span>"
        val rel = relative(today.toEpochDay() - d.toEpochDay())
        return esc(Fmt.dateLabel(d)) + if (rel != null) " <span class=\"muted\">($rel)</span>" else ""
    }

    /** "today", "yesterday", "3 weeks ago" for a date [ago] days back; null for a date in the future. */
    internal fun relative(ago: Long): String? = when {
        ago < 0L -> null
        ago == 0L -> "today"; ago == 1L -> "yesterday"; ago < 14L -> "$ago days ago"
        ago < 60L -> "${ago / 7} weeks ago"
        ago < 730L -> "${ago / 30} months ago"
        else -> "${ago / 365} years ago"
    }

    internal fun keyStr(k: KeyRef) = k.source + "|" + k.sourceGameId

    internal fun keysJson(keys: List<ReportKey>): String = JSONArray().also { a -> keys.forEach { a.put(keyStr(it.ref)) } }.toString()

    // ---- sources ----

    private fun sourceStatus(sb: StringBuilder, data: ReportData, zone: ZoneId, attention: Int) {
        val last = data.sources.mapNotNull { s -> s.lastOk?.let(::parseInstant) }.maxOrNull()
        // Collapsed while every source is fine; open when one needs attention (or none has run, so the empty state shows).
        sb.append("<details id=\"sources\" class=\"quietsrc\"").append(if (attention > 0 || data.sources.isEmpty()) " open" else "").append("><summary class=\"muted small\">")
        if (data.sources.isEmpty()) sb.append("No source has run yet")
        else if (attention > 0) sb.append("<span class=\"err\">").append(if (attention == 1) "1 source needs attention" else "$attention sources need attention").append("</span>")
        else sb.append(if (data.sources.size == 1) "1 source ok" else "All ${data.sources.size} sources ok")
        if (last != null) sb.append(" · last run ").append(esc(Fmt.dateTime(last, zone)))
        sb.append("</summary>")
        sourceCards(sb, data, zone)
        sb.append("</details>")
    }

    /** What the Accounts card says about the EA sign-in, from the EA source's last run: none yet, refused, or working. */
    internal enum class EaState { NONE, EXPIRED, OK }

    internal fun eaState(data: ReportData): EaState {
        val s = data.sources.firstOrNull { it.name == io.github.robhannan.playtracker.core.sources.EaSource.SOURCE } ?: return EaState.NONE
        val e = s.error
        if (s.lastRunOk == false && (e == io.github.robhannan.playtracker.core.sources.EaSource.LOGIN || e == "ea.session not set")) return EaState.EXPIRED
        return if (s.lastOk == null && s.lastRunOk != true) EaState.NONE else EaState.OK
    }

    /**
     * Settings, Accounts: sign-ins made from here. The EA button goes to [io.github.robhannan.playtracker.core.sources.EaSignIn.PAGE]: the phone app's report
     * screen catches that address and opens its EA sign-in screen; a browser gets a page saying to use the phone app (or the Mac tool).
     */
    private fun accounts(sb: StringBuilder, data: ReportData, setup: Map<String, String?>?) {
        val state = eaState(data)
        val (pill, cls, text, button) = when (state) {
            EaState.NONE -> listOf("not signed in", "", "Sign in to bring in your EA app playtime. Games you also own on Steam are left to Steam.", "Sign in to EA")
            EaState.EXPIRED -> listOf("needs a new sign-in", "bad", "EA no longer accepts the saved sign-in, so EA playtime is not being updated.", "Sign in again")
            EaState.OK -> listOf("signed in", "ok", "EA playtime is checked every hour.", "Sign in again")
        }
        sb.append("<h3>Accounts and keys</h3><div class=\"cards\"><div class=\"card").append(if (state == EaState.EXPIRED) " bad" else "").append("\" id=\"account-ea\"><h3>EA app <span class=\"pill ")
            .append(cls).append("\">").append(pill).append("</span></h3><p>").append(esc(text)).append("</p>")
        sb.append("<p><a class=\"signin-btn\" href=\"").append(io.github.robhannan.playtracker.core.sources.EaSignIn.PAGE).append("\">").append(button).append("</a></p>")
        sb.append("<p class=\"muted small\">Sign-in opens in the Playd phone app. On the Mac, <code>swift tools/auth-ea.swift</code> does the same.</p></div>")
        if (setup != null) for (i in io.github.robhannan.playtracker.core.setup.Setup.INTEGRATIONS) setupCard(sb, data, i, setup)
        sb.append("</div>")
    }

    /** The pill for an integration: not set (a value missing), needs attention (its source's last run failed), working, or saved (nothing has run with it yet). */
    internal fun setupState(data: ReportData, i: io.github.robhannan.playtracker.core.setup.Setup.Integration, setup: Map<String, String?>): Triple<String, String, String?> {
        val keys = i.fields.map { it.key }.ifEmpty { listOf(io.github.robhannan.playtracker.core.setup.NintendoSignIn.KEY) }
        if (keys.any { setup[it] == null }) return Triple("not set", "", null)
        val run = i.source?.let { s -> data.sources.firstOrNull { it.name == s } }
        return when (run?.lastRunOk) {
            false -> Triple("needs attention", "bad", run.error ?: "unknown error")
            true -> Triple("working", "ok", null)
            null -> Triple("saved", "ok", null)
        }
    }

    /**
     * One integration's setup card: a form with a field per value. A plain value is the field's value; a secret is never put in the page, only its mask as
     * the placeholder, and a field left empty keeps what is stored. The Nintendo card has the two-step sign-in instead (`settings.ts`).
     */
    private fun setupCard(sb: StringBuilder, data: ReportData, i: io.github.robhannan.playtracker.core.setup.Setup.Integration, setup: Map<String, String?>) {
        val (pill, cls, error) = setupState(data, i, setup)
        sb.append("<div class=\"card").append(if (cls == "bad") " bad" else "").append("\" id=\"setup-").append(i.id).append("\"><h3>").append(esc(i.name))
            .append(" <span class=\"pill ").append(cls).append("\">").append(pill).append("</span></h3>")
        if (error != null) sb.append("""<details class="diagnostic"><summary>Error details</summary><p class="err">Last run: ${esc(error)}</p></details>""")
        if (i.note != null) sb.append("<p>").append(esc(i.note)).append("</p>")
        if (i.fields.isEmpty()) {
            val shown = setup[io.github.robhannan.playtracker.core.setup.NintendoSignIn.KEY]
            sb.append("<p class=\"muted small\">Session token: ").append(if (shown == null) "not set" else "saved " + esc(shown)).append("</p>")
            sb.append("<p><button type=\"button\" class=\"signin-btn\" data-nintendo-start>").append(if (shown == null) "Start Nintendo sign-in" else "Sign in again").append("</button></p>")
            sb.append("<form class=\"setup\" data-nintendo-finish hidden><p><a data-nintendo-open target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">Open Nintendo's sign-in</a></p>")
            sb.append("<label class=\"setup-field\"><span>Select this account link</span><input name=\"link\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"")
                .append(esc(io.github.robhannan.playtracker.core.setup.NintendoSignIn.REDIRECT_URI)).append("#…\"></label>")
            sb.append("<p><button type=\"submit\" class=\"signin-btn\">Finish sign-in</button> <span class=\"setup-msg\" role=\"status\"></span></p></form>")
            sb.append("<p class=\"setup-msg\" data-nintendo-msg role=\"status\"></p></div>")
            return
        }
        sb.append("<form class=\"setup\" data-setup>")
        for (f in i.fields) {
            val shown = setup[f.key]
            sb.append("<label class=\"setup-field\"><span>").append(esc(f.label)).append("</span><input name=\"").append(esc(f.key))
                .append("\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" data-secret=\"").append(f.secret)
            if (f.secret) sb.append("\" placeholder=\"").append(if (shown == null) "Not set" else "Saved " + esc(shown) + " (type to replace)")
            else sb.append("\" placeholder=\"Not set\" value=\"").append(esc(shown ?: ""))
            sb.append("\"></label><p class=\"muted small\">").append(esc(f.hint)).append("</p>")
        }
        sb.append("<p><button type=\"submit\" class=\"signin-btn\">Save</button> <span class=\"setup-msg\" role=\"status\"></span></p></form></div>")
    }

    /** `GET /ea-signin` in a browser (no data): the EA sign-in needs the phone app, which reads EA's sign-in cookies that a web page cannot. */
    fun eaSignInHelp(): String =
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\">${Favicon.LINK}<title>Sign in to EA - Playd</title><style>$CSS</style></head><body><main class=\"utility\">" +
            secondaryHeader("Sign in to EA") +
            "<p>EA's sign-in can't be read by a web page, so it is done in the <strong>Playd app on your phone</strong>: open the report there, go to " +
            "Settings and choose <strong>Sign in to EA</strong>.</p>" +
            "<p>On the Mac, run <code>swift tools/auth-ea.swift</code> instead.</p><p>$BACK</p></main></body></html>"

    private fun sourceCards(sb: StringBuilder, data: ReportData, zone: ZoneId) {
        if (data.sources.isEmpty()) sb.append("<p class=\"muted\">No source has run yet.</p>")
        sb.append("<div class=\"cards\">")
        for (s in data.sources) {
            val bad = s.lastRunOk == false
            val icon = when (s.name) {
                "psn" -> "ps5"
                "nintendo" -> "switch"
                "gpg" -> "android"
                else -> s.name
            }
            sb.append("<div class=\"card").append(if (bad) " bad" else "").append("\">")
            if (icon in PlatformIcons.IDS) sb.append("""<span class="source-icon $icon">${PlatformIcons.use(icon)}</span>""")
            sb.append("<h3>").append(esc(Fmt.source(s.name)))
                .append(" <span class=\"pill ").append(if (bad) "bad" else if (s.lastRunOk == true) "ok" else "").append("\">")
                .append(if (bad) "needs attention" else if (s.lastRunOk == true) "ok" else "not run yet").append("</span></h3>")
            // A source the receiver is sent to (the phone app; the Mac's Google Play Games push) has sends, not runs: each accepted batch is one runs row (Receiver.kt).
            sb.append(if (s.name == "android" || s.name == "gpg") "<p>Last send: " else "<p>Last good run: ")
            val ok = s.lastOk?.let(::parseInstant)
            sb.append(if (ok != null) esc(Fmt.dateTime(ok, zone)) else "<span class=\"muted\">never</span>")
            if (s.lastRunOk == true && s.lastCount != null) sb.append(" <span class=\"muted\">(").append(s.lastCount).append(" new)</span>")
            sb.append("</p>")
            if (bad) {
                sb.append("<details class=\"diagnostic\"><summary>Error details</summary>")
                val at = s.lastRunAt?.let(::parseInstant)
                sb.append("<p class=\"err\">").append(if (at != null) "Failed " + esc(Fmt.dateTime(at, zone)) + ": " else "Failed: ").append(esc(s.error ?: "unknown error")).append("</p>")
                val fix = Fixes.forError(s.name, s.error)
                if (fix != null) sb.append("<p class=\"fix\"><strong>Fix:</strong> ").append(esc(fix)).append("</p>")
                sb.append("</details>")
            }
            sb.append("</div>")
        }
        sb.append("</div>")
    }

    // ---- assets ----

    // Palette: tones of the Trakt web client's dark and light themes (near-black cards on a slightly lighter page, grey-violet text,
    // purple emphasis, red for problems), converted to sRGB by hand. Platform fills are the brands' own hues (each class sets --pf fill and
    // --pt text; all 4.5:1 or better): steam #2A475E (grey blue) and deck #66C0F4 (bright blue) are from Steam's palette (colorswall.com/palette/193, user's choice);
    // mac #86868B is Apple's neutral grey; ps5 #0070D1 and ps4 #003791 are PlayStation's UI and logo blues; switch2 #E60012 is
    // Nintendo red and switch #FF3C28 is the Switch's neon red Joy-Con; xbox #107C10 is Xbox green and pc #52B043 the lighter
    // Xbox-brand green (the Xbox PC app); ea is magenta (EA's red would sit on top of the two Nintendo reds; 8.7:1 dark, 6.8:1 light); android leans towards mint to distinguish it from both Xbox greens; px is neutral for unknown ids. a platform is always also named in text, so colour is never the only cue.
    internal const val CSS = PlayedPlatforms.CSS + """
:root{--bg:${Brand.LIGHT_BG};--surface:#fcfbfe;--raised:#f6f4f9;--text:${Brand.LIGHT_TEXT};--muted:#5c5961;--border:#dddbe2;--accent:${Brand.LIGHT_ACCENT};--accent-bg:#ece9ff;--btn:#6438d0;--btnfg:${Brand.LIGHT_BTNFG};--ok:#0d6f4a;--ok-bg:#e3faed;--gold:#8a6100;--gold-bg:#fdf3d4;--bad:#8f1f22;--bad-bg:#fee9e6;--shadow:0 1px 2px rgba(32,30,35,.08);--r:12px;--page-title:1.8rem;--control:44px;--panel:20px}
@media (prefers-color-scheme:dark){:root{--bg:${Brand.DARK_BG};--surface:#0f0e11;--raised:#1b1a1f;--text:${Brand.DARK_TEXT};--muted:#a3a1a9;--border:#2f2d33;--accent:${Brand.DARK_ACCENT};--accent-bg:#241a4a;--btn:#a08efe;--btnfg:${Brand.DARK_BTNFG};--ok:#64c094;--ok-bg:#0f2a1e;--gold:#f2c14e;--gold-bg:#2e2410;--bad:#f0877f;--bad-bg:#2a1213;--shadow:none}}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html{-webkit-text-size-adjust:100%}
body{margin:0;background:var(--bg);color:var(--text);font:15px/1.45 Roboto,system-ui,-apple-system,"Segoe UI","Helvetica Neue",Arial,sans-serif;overflow-wrap:anywhere}
main{max-width:1080px;margin:0 auto;padding:16px 12px 48px}
header{display:flex;flex-wrap:wrap;align-items:flex-end;justify-content:space-between;gap:8px 16px;margin-bottom:12px}
h1{font-size:1.6rem;font-weight:600;margin:0}
header h1 svg{display:block;width:5.6em;max-width:100%;height:auto}
header p{margin:2px 0 0;font-size:.85rem}
nav{display:flex;flex-wrap:wrap;gap:6px}
nav a{text-decoration:none;font-size:.85rem;font-weight:500;padding:5px 12px;border-radius:999px;border:1px solid var(--border);background:var(--surface);color:var(--text)}
@media(hover:hover){nav a:hover{border-color:var(--accent);color:var(--accent)}}
h2{font-size:1.15rem;font-weight:600;margin:0 0 12px;display:flex;align-items:baseline;gap:8px;flex-wrap:wrap}
h3{font-size:.95rem;font-weight:600;margin:0 0 8px;display:flex;align-items:baseline;gap:8px}
.sub{font-weight:400;font-size:.85rem;color:var(--muted)}
.total{margin-left:auto;font-variant-numeric:tabular-nums;font-weight:600}
.muted{color:var(--muted)}.small{font-size:.85rem}
section{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:16px;margin:16px 0;box-shadow:var(--shadow)}
.hero{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin:12px 0}
.stat{background:var(--surface);border:1px solid var(--border);border-radius:var(--r);padding:12px;display:flex;flex-direction:column;gap:2px;min-width:0}
.stat.lead{border-color:var(--accent);background:linear-gradient(160deg,var(--accent-bg),var(--surface) 70%)}
.stat span{font-size:.8rem}
.stat strong{font-size:1.5rem;font-weight:600;line-height:1.2;font-variant-numeric:tabular-nums}
.banner{border:1px solid var(--border);background:var(--accent-bg);border-radius:var(--r);padding:8px 12px;margin:8px 0}
.banner.bad{background:var(--bad-bg);color:var(--bad);border-color:var(--bad)}
a{color:var(--accent)}
.cols{display:block}.quietsrc{margin:16px 0 0}.quietsrc>summary{cursor:pointer;padding:4px 0}.quietsrc[open]>summary{margin-bottom:8px}
.day{position:relative;margin:0 0 12px 12px;padding:0 0 0 16px;border-left:2px solid var(--border)}
.day::before{content:"";position:absolute;left:-6px;top:4px;width:10px;height:10px;border-radius:50%;background:var(--accent)}
.day.idle::before{background:var(--border)}
.day:last-child{margin-bottom:0}
.none{margin:0 0 4px}
ul.rows{list-style:none;margin:0;padding:0;display:grid;gap:6px}
.row{display:flex;align-items:center;gap:12px;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:8px 12px 8px 8px}
.rb{flex:1;min-width:0}
.rn{font-weight:600}
.rm{display:flex;flex-wrap:wrap;align-items:center;gap:2px 8px;font-size:.82rem;margin-top:2px}
.rt{font-variant-numeric:tabular-nums;font-weight:600;text-align:right;max-width:40%}
.rt .muted{font-weight:400;font-size:.8rem}
.tile{position:relative}
.tile i.warn{--wb:16px;position:absolute;z-index:1;right:3px;top:3px;width:var(--wb);height:var(--wb);display:grid;place-items:center;border-radius:50%;background:#161321eb;box-shadow:0 0 0 1px #ff956859,0 1px 3px #0006;color:#ff9568;-webkit-backdrop-filter:blur(6px);backdrop-filter:blur(6px);pointer-events:auto}
.tile i.warn svg{width:62%;height:62%;fill:none;stroke:currentColor;stroke-width:1.7;stroke-linejoin:round;stroke-linecap:round}
.tile i.warn svg circle{fill:currentColor;stroke:none}
.tile.big i.warn{--wb:26px;right:10px;top:10px}
.tile.art{position:relative;overflow:hidden;width:var(--w,42px);height:var(--h,62px)}
.tile.art.big{width:var(--w);height:var(--h)}
.tile.art img{position:absolute;inset:0;display:block;width:100%;height:100%;object-fit:cover}
.tile.art img[src^="/v1/android-icon/"]{object-fit:contain}
.tile.art b{display:none;font-weight:600}.tile.art.na b{display:inline}
.tile{flex:none;width:44px;height:44px;border-radius:10px;display:flex;align-items:center;justify-content:center;font-weight:600;font-size:1rem;letter-spacing:.02em;color:#fff;background:#586069}
.platform-chips{display:inline-flex;flex-wrap:wrap;gap:4px 8px}
.chip{display:inline-block;font-size:.72rem;font-weight:600;line-height:1.55;padding:0 8px;border-radius:999px;color:#fff;background:#586069;white-space:nowrap}
.chip .ci{width:1.1em;height:1.1em;vertical-align:-.2em;margin:0 4px 0 -2px;fill:currentColor}.chip .ci.pw{width:2em}
.play-time .steam,.steam{--pf:#af92ff;--pt:#0f1115}.play-time .deck,.deck{--pf:#ffb879;--pt:#0f1115}.play-time .mac,.mac{--pf:#80baff;--pt:#0f1115}.play-time .ps5,.ps5{--pf:#70deeb;--pt:#0f1115}.play-time .ps4,.ps4{--pf:#919cff;--pt:#0f1115}
.play-time .switch2,.switch2{--pf:#ff8193;--pt:#0f1115}.play-time .switch,.switch{--pf:#ffa183;--pt:#0f1115}.play-time .xbox,.xbox{--pf:#b2dc75;--pt:#0f1115}.play-time .pc,.pc{--pf:#71d6a0;--pt:#0f1115}.play-time .ea,.ea{--pf:#ff86d6;--pt:#0f1115}.play-time .android,.android{--pf:#40e6ba;--pt:#0f1115}.play-time .px,.px{--pf:#b3afbe;--pt:#0f1115}
@media(prefers-color-scheme:light){
.steam{--pf:#6843bd;--pt:#fff}.deck{--pf:#a65417;--pt:#fff}.mac{--pf:#206cab;--pt:#fff}.ps5{--pf:#007180;--pt:#fff}.ps4{--pf:#434db0;--pt:#fff}
.switch2{--pf:#bc294b;--pt:#fff}.switch{--pf:#b34120;--pt:#fff}.xbox{--pf:#51751c;--pt:#fff}.pc{--pf:#198045;--pt:#fff}.ea{--pf:#a3237f;--pt:#fff}.android{--pf:#00765b;--pt:#fff}.px{--pf:#586069;--pt:#fff}
}
.tile,.chip,.bar i,i.d{color:var(--pt,#fff);background:var(--pf,#586069)}
.pill{display:inline-block;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--border);color:var(--muted);vertical-align:middle;white-space:nowrap;font-weight:500}
.pill.name{border-color:var(--accent);color:var(--accent);background:var(--accent-bg)}
.pill.today{border-color:var(--accent);background:var(--accent);color:var(--btnfg)}
.pill.ok{border-color:var(--ok);color:var(--ok);background:var(--ok-bg)}
.pill.gold{border-color:var(--gold);color:var(--gold);background:var(--gold-bg)}
.back{display:inline-flex;align-items:center;gap:6px;text-decoration:none;font-size:.88rem;font-weight:500;line-height:1.3;padding:5px 12px;border-radius:999px;border:1px solid var(--border);background:var(--surface);color:var(--text)}@media(hover:hover){.back:hover{border-color:var(--accent);color:var(--accent)}}.back svg{flex:none;display:block}
.pill.bad{border-color:var(--bad);color:var(--bad);background:var(--bad-bg)}
#want-form{margin-bottom:16px;max-width:650px;gap:10px}
#want-form input{flex:1;min-width:0}
#want-results{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:0 16px;margin-bottom:20px}
.want-head{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 0}
#want-hits .gc .tile{width:52px;height:74px}
#want-hits .gb{display:flex;flex-direction:column;align-items:flex-start;gap:3px;overflow-wrap:anywhere}
#want-hits .edit{margin:0;flex-direction:column;align-items:flex-end;gap:0;max-width:45%}
#want-hits .msg:not(:empty){margin-top:6px;text-align:right}
#want-search:has(#want-results:not([hidden])) + p{display:none}
@media(max-width:540px){#want-form input,#want-form button{flex-basis:100%}#want-form .msg:empty{display:none}}
.glist{display:grid;grid-template-columns:repeat(auto-fill,minmax(320px,1fr));gap:8px}
.gc{display:flex;gap:12px;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px;min-width:0}
.gb{flex:1;min-width:0;display:flex;flex-direction:column}
.gb>.bar{margin-top:auto}.gb>.gm{margin-bottom:8px}   /* the bar sits at the card's foot, so bars line up across a row */
.gh{display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:baseline;column-gap:10px}
.gbadge{margin-top:4px;line-height:1}
.gname{font-weight:600}
.gl{color:inherit;text-decoration:none}@media(hover:hover){.gl:hover{color:var(--accent);text-decoration:underline}}
.gt{font-weight:600;font-variant-numeric:tabular-nums;white-space:nowrap;text-align:right}
.gm{font-size:.8rem;margin-top:4px}
.bar{display:flex;gap:2px;height:6px;border-radius:3px;overflow:hidden;margin:8px 0 6px}
.bar i{display:block;min-width:3px}
.bar i.unk,i.d.unk{background:repeating-linear-gradient(135deg,var(--border) 0 3px,transparent 3px 6px);color:var(--muted)}
.unkm,.unkt,.gt.unk{color:var(--muted);font-weight:500}.gt.unk{font-size:.8rem}
.plats{display:flex;flex-wrap:wrap;gap:2px 12px;font-size:.78rem;color:var(--muted)}
.lg{display:inline-flex;align-items:center;gap:5px;white-space:nowrap}
.d{display:inline-block;width:8px;height:8px;border-radius:50%}
.ctl{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin:8px 0}
select,input[type=search],input[type=text],input[type=date],input[type=number]{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--border);border-radius:var(--r);height:var(--control);padding:8px 12px;min-width:0;max-width:100%;flex:1 1 200px}
button{font:inherit;font-size:.88rem;font-weight:600;color:var(--btnfg);background:var(--btn);border:1px solid var(--btn);border-radius:24px;padding:8px 16px;cursor:pointer}
.edit>button:not(.link){min-height:var(--control)}
button.quiet{background:transparent;color:var(--accent);border-color:var(--border)}
button:disabled{opacity:.6;cursor:default}
/* The dialog blocks duplicate edits immediately. Fast requests never paint a loading state. */
@keyframes playd-wait{from{opacity:0}to{opacity:1}}
#reload[open],.widget-loader{animation:playd-wait 200ms steps(1,end)}
#reload{position:fixed;inset:0;margin:0;width:100%;height:100%;max-width:none;max-height:none;border:0;padding:0;background:#07060bc2;backdrop-filter:blur(2px);cursor:progress}
#reload[open]{display:grid;place-items:center}
#reload::backdrop{background:transparent}
#reload svg{width:84px;height:84px}
.widget-loader{display:block;width:44px;height:44px;margin:30px auto;pointer-events:none}
@keyframes playd-reserve{from{height:0}to{height:104px}}
#want-loading{overflow:hidden;animation:playd-reserve 200ms steps(1,end)}
button:focus-visible,select:focus-visible,input:focus-visible,summary:focus-visible,a:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
.edit{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:center;margin-top:8px}
.edit details{flex-basis:100%}
.edit label{display:block;font-size:.85rem;padding:2px 0}
.edit.sgform label{display:inline;padding:0}
.edit.sgform input{flex:1 1 220px;padding:6px 10px}
.keys ul{margin:4px 0;padding-left:20px;font-size:.82rem}
summary{cursor:pointer;color:var(--accent);font-size:.85rem}
details.merge{margin-top:14px}
.msg{font-size:.85rem;margin:.2em 0;min-height:0}.msg.bad{color:var(--bad)}.msg.ok{color:var(--ok)}
[hidden]{display:none!important}
.cards{display:grid;gap:8px}
.card{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px 12px}
.signin-btn{display:inline-flex;align-items:center;min-height:44px;padding:0 18px;border-radius:24px;background:var(--btn);color:var(--btnfg);text-decoration:none;font-weight:600;border:0;font:inherit;font-weight:600;cursor:pointer}
.setup-field{display:flex;flex-direction:column;gap:4px;margin:10px 0 2px;font-weight:500}
.setup-field input{font:inherit;font-weight:400;padding:9px 10px;min-height:var(--control);border:1px solid var(--border);border-radius:var(--r);background:var(--surface);color:var(--text);width:100%}
.setup-msg{font-size:.85rem}.setup-msg.bad{color:var(--bad)}.card.bad{border-color:var(--bad)}
.card p{margin:4px 0 0;font-size:.88rem}.err{color:var(--bad)}
.item{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px 12px;margin:8px 0}
.secondary{display:grid;grid-template-columns:minmax(0,1fr) auto minmax(0,1fr);align-items:center;gap:8px;margin:0 0 22px;min-height:44px}
.secondary>svg{grid-column:2;width:90px;height:auto}
.secondary a{display:block;line-height:44px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;background:none;border:none;padding:0;color:var(--text);text-decoration:none;font-weight:600}
.secondary a svg{vertical-align:middle;margin-right:6px}
.secondary a:hover{color:var(--accent)}
.secondary+h1{font-size:var(--page-title);letter-spacing:-.5px;font-weight:700;margin-bottom:16px}
main.utility{max-width:560px;padding:clamp(24px,8vw,68px) 20px}
.utility .back:hover{background:var(--btn);color:var(--btnfg);text-decoration:underline}
.utility .back{min-height:var(--control);background:var(--btn);color:var(--btnfg);border:none;padding-inline:18px}
:is(.tracking,.adv,.diagnostic,.quietsrc)>summary{display:block;list-style:none;position:relative;min-height:var(--control);padding:12px 28px 12px 0;font-weight:600;color:var(--text)}
:is(.tracking,.adv,.diagnostic,.quietsrc)>summary::-webkit-details-marker{display:none}
:is(.tracking,.adv,.diagnostic,.quietsrc,.pl,.mon)>summary:after{content:"";display:block;width:7px;height:7px;border:solid var(--muted);border-width:0 2px 2px 0;transform:rotate(45deg);flex:none;margin:0 4px 3px}
:is(.tracking,.adv,.diagnostic,.quietsrc)>summary:after{position:absolute;right:4px;top:18px}
:is(.tracking,.adv,.diagnostic,.quietsrc,.pl,.mon)[open]>summary:after{transform:rotate(225deg);margin-bottom:-3px}
button.quiet[data-act=hide],.play-actions .edit button:is([data-act=continue],[aria-label^="Drop from"]){color:var(--bad);border-color:var(--bad);background:var(--bad-bg)}
footer{font-size:.82rem;margin-top:20px}
code{font:.9em ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;background:var(--accent-bg);padding:1px 5px;border-radius:5px}
@media (min-width:900px){
 main{padding:24px 20px 56px}
 .cols{display:grid;grid-template-columns:minmax(0,1fr) 340px;gap:16px;align-items:start}.cols.one{display:block}
 .cols section:first-child{margin-top:0}
 .col+.col section:first-child{margin-top:0}
}
@media (max-width:640px){
 main{padding:10px 8px 40px}section{padding:12px 10px;border-radius:14px}
 .hero{grid-template-columns:1fr 1fr}.hero .lead{grid-column:1/-1}.stat strong{font-size:1.25rem}
 .glist{grid-template-columns:1fr}
 .day{margin-left:8px;padding-left:12px}
 .rt{max-width:34%}
}
@media print{button,.ctl,.edit,details.merge,nav{display:none}}
"""

    /** The report's shared script, in this order: `src/main/ts/` api.ts, sgdb-id.ts, igdb-id.ts, report.ts, game-filter.ts (compiled by `tsc` at build time). */
    internal val JS: String get() = WebScripts.API + WebScripts.SGDB_ID + WebScripts.IGDB_ID + WebScripts.PLAYED_PLATFORMS + WebScripts.REPORT + WebScripts.GAME_FILTER
}
