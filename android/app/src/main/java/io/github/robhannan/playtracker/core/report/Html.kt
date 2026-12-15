package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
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

    fun render(data: ReportData, csrf: String, zone: ZoneId = Totals.LONDON): String {
        val gamesById = data.games.associateBy { it.id }
        val today = Weeks.today(data.now, zone)
        val thisMonday = Weeks.monday(today)
        val lastMonday = thisMonday.minusDays(7)
        val daysByDate = data.days.groupBy { it.date }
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
        val thisGames = Weeks.dates(thisMonday).flatMap { daysByDate[it] ?: emptyList() }.map { it.gameId }.toSet().size
        val attention = data.sources.count { it.lastRunOk == false }

        val sb = StringBuilder(64 * 1024)
        sb.append("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        sb.append("<meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\">")
        sb.append("<meta name=\"csrf\" content=\"").append(esc(csrf)).append("\">")
        sb.append("<title>Play Tracker</title><style>").append(CSS).append("</style></head><body><main>")

        sb.append("<header><h1>Play Tracker</h1><p class=\"muted\">Updated ").append(esc(Fmt.dateTime(data.now, zone)))
            .append(" (").append(esc(zone.id)).append(")</p></header>")
        sb.append("<div class=\"stats\">")
        stat(sb, "This week", Fmt.minutes(thisTotal), if (thisGames == 1) "1 game" else "$thisGames games")
        stat(sb, "Last week", Fmt.minutes(lastTotal), "")
        stat(sb, "Games tracked", data.games.size.toString(), "")
        sb.append("</div>")
        if (attention > 0) {
            sb.append("<p class=\"banner bad\" role=\"alert\">").append(if (attention == 1) "1 source needs attention" else "$attention sources need attention")
                .append(". <a href=\"#sources\">See sources</a></p>")
        }
        if (data.items.isNotEmpty()) {
            sb.append("<p class=\"banner\"><a href=\"#resolve\">").append(data.items.size).append(if (data.items.size == 1) " item" else " items")
                .append(" to resolve</a></p>")
        }

        week(sb, "This week", thisMonday, today, true, daysByDate, gamesById, sessionsByDay)
        week(sb, "Last week", lastMonday, today, false, daysByDate, gamesById, sessionsByDay)
        resolveSection(sb, data, zone)
        gamesSection(sb, data, gamesById, today)
        sourcesSection(sb, data, zone)

        sb.append("<footer class=\"muted\">Days are local (").append(esc(zone.id)).append("); weeks run Monday to Sunday. Time comes from each platform's own totals, so a day's minutes are exact only where a session time is shown. Nothing on this page leaves your network.</footer>")
        sb.append("</main><script>").append(JS).append("</script></body></html>")
        return sb.toString()
    }

    /** The page for a request without a valid token: no data. */
    fun unauthorized(): String =
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\"><title>Play Tracker</title><style>$CSS</style></head><body><main>" +
            "<header><h1>Play Tracker</h1></header><p class=\"banner bad\" role=\"alert\">This page needs an access link.</p>" +
            "<p>Open the link from the SHIELD: Play Tracker, then <strong>Show phone link</strong>, and scan the code. " +
            "On the Mac, run <code>tools/open-report</code>.</p></main></body></html>"

    private fun stat(sb: StringBuilder, label: String, value: String, sub: String) {
        sb.append("<div class=\"stat\"><span class=\"muted\">").append(esc(label)).append("</span><strong>").append(esc(value)).append("</strong>")
        if (sub.isNotEmpty()) sb.append("<span class=\"muted\">").append(esc(sub)).append("</span>")
        sb.append("</div>")
    }

    private fun weekTotal(byDate: Map<String, List<ReportDay>>, monday: LocalDate): Int =
        Weeks.dates(monday).sumOf { d -> byDate[d]?.sumOf { it.minutes } ?: 0 }

    private fun parseInstant(s: String): Instant? = try { Instant.parse(s) } catch (e: java.time.format.DateTimeParseException) { null }

    // ---- weeks ----

    private fun week(
        sb: StringBuilder, title: String, monday: LocalDate, today: LocalDate, current: Boolean,
        byDate: Map<String, List<ReportDay>>, games: Map<Int, ReportGame>, sessions: Map<Triple<Int, String, String>, List<String>>,
    ) {
        val id = if (current) "this-week" else "last-week"
        val total = weekTotal(byDate, monday)
        sb.append("<section id=\"").append(id).append("\"><h2>").append(esc(title)).append(" <span class=\"sub\">")
            .append(esc(Fmt.dayLabel(monday))).append(" to ").append(esc(Fmt.dayLabel(monday.plusDays(6)))).append("</span>")
            .append("<span class=\"total\">").append(esc(Fmt.minutes(total))).append("</span></h2>")
        var shown = 0
        for (i in 0L..6L) {
            val d = monday.plusDays(i)
            if (d.isAfter(today)) break
            val rows = (byDate[d.toString()] ?: emptyList()).sortedWith(compareByDescending<ReportDay> { it.minutes }.thenBy { games[it.gameId]?.name ?: "" })
            shown++
            sb.append("<div class=\"day\"><h3>").append(esc(Fmt.dayLabel(d)))
            if (d == today) sb.append(" <span class=\"pill\">today</span>")
            sb.append("<span class=\"total\">").append(if (rows.isEmpty()) "" else esc(Fmt.minutes(rows.sumOf { it.minutes }))).append("</span></h3>")
            if (rows.isEmpty()) {
                sb.append("<p class=\"muted none\">No play recorded.</p>")
            } else {
                sb.append("<table class=\"rows wk\"><colgroup><col class=\"cg\"><col class=\"cp\"><col class=\"ct\"><col class=\"cs\"></colgroup><thead><tr><th>Game</th><th>Platform</th><th class=\"num\">Time</th><th>Session</th></tr></thead><tbody>")
                for (r in rows) {
                    val g = games[r.gameId]
                    sb.append("<tr><td data-l=\"Game\">").append(esc(g?.name ?: "Unknown game"))
                    if (g != null && g.keys.any { it.how == "name" }) sb.append(" <span class=\"pill name\">merged by name</span>")
                    sb.append("</td><td data-l=\"Platform\">").append(esc(Fmt.platform(r.platform))).append("</td><td class=\"num\" data-l=\"Time\">")
                    if (r.known) sb.append(esc(Fmt.minutes(r.minutes))) else sb.append("<span class=\"muted\">played, time unknown</span>")
                    sb.append("</td>")
                    val ss = sessions[Triple(r.gameId, r.platform, r.date)]
                    if (ss.isNullOrEmpty()) sb.append("<td class=\"empty\"><span class=\"muted\">–</span></td>")
                    else sb.append("<td data-l=\"Session\">").append(esc(ss.joinToString(", "))).append("</td>")
                    sb.append("</tr>")
                }
                sb.append("</tbody></table>")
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

    // ---- games ----

    private class Row(val game: ReportGame, val totals: List<ReportTotal>) {
        val lifetime: Int get() = totals.sumOf { it.lifetimeMinutes ?: 0 }
        val tracked: Int get() = totals.sumOf { it.trackedMinutes }
        val last: String? get() = totals.mapNotNull { it.lastPlayed }.maxOrNull()
    }

    private fun gamesSection(sb: StringBuilder, data: ReportData, byId: Map<Int, ReportGame>, today: LocalDate) {
        val totalsByGame = data.totals.groupBy { it.gameId }
        val rows = data.games.map { Row(it, (totalsByGame[it.id] ?: emptyList()).sortedBy { t -> t.platform }) }
            .sortedWith(compareByDescending<Row> { it.last ?: "" }.thenByDescending { it.lifetime + it.tracked }.thenBy { it.game.name.lowercase() })
        // Shown by default: tracked play, played in the last 90 days, and the top 20 by total; "Show all" reveals the rest.
        val cutoff = today.minusDays(90).toString()
        val top = rows.sortedByDescending { it.lifetime + it.tracked }.take(20).toSet()
        val shown = rows.filter { it.tracked > 0 || (it.last != null && it.last!! >= cutoff) || it in top }.toSet()
        sb.append("<section id=\"games\"><h2>Games <span class=\"sub\">").append(rows.size).append("</span></h2>")
        if (rows.isEmpty()) {
            sb.append("<p class=\"muted\">No games yet. They appear after the first collection run.</p></section>")
            return
        }
        sb.append("<div class=\"ctl\"><input id=\"q\" type=\"search\" placeholder=\"Filter games\" aria-label=\"Filter games\" autocomplete=\"off\">")
        if (shown.size < rows.size) sb.append("<button type=\"button\" id=\"all\" data-act=\"showall\">Show all ").append(rows.size).append("</button>")
        sb.append("</div>")
        sb.append("<table class=\"games rows\" id=\"totals\"><thead><tr><th>Game</th><th class=\"num\">Total</th><th class=\"num\">Before tracking</th><th class=\"num\">Tracked</th><th>Last played</th></tr></thead><tbody>")
        rows.forEach { r ->
            val g = r.game
            sb.append("<tr data-n=\"").append(esc(g.name.lowercase())).append('"').append(if (r !in shown) " class=\"more\"" else "").append("><td data-l=\"Game\" class=\"g\"><span class=\"gname\">")
                .append(esc(g.name)).append("</span>")
            val nameKeys = g.keys.filter { it.how == "name" }
            val userKeys = g.keys.filter { it.how == "user" }
            if (nameKeys.isNotEmpty()) sb.append(" <span class=\"pill name\">merged by name</span>")
            if (userKeys.isNotEmpty()) sb.append(" <span class=\"pill\">edited by you</span>")
            if (r.totals.isNotEmpty()) {
                sb.append("<span class=\"plats\">")
                for (t in r.totals) {
                    val all = (t.lifetimeMinutes ?: 0) + t.trackedMinutes
                    sb.append("<span>").append(esc(Fmt.platform(t.platform))).append(' ').append(esc(Fmt.minutes(all))).append("</span>")
                }
                sb.append("</span>")
            }
            if (nameKeys.isNotEmpty() || userKeys.isNotEmpty()) edit(sb, g, nameKeys, userKeys)
            sb.append("</td><td class=\"num\" data-l=\"Total\">").append(esc(Fmt.minutes(r.lifetime + r.tracked))).append("</td>")
            if (r.totals.any { it.lifetimeMinutes != null }) sb.append("<td class=\"num\" data-l=\"Before tracking\">").append(esc(Fmt.minutes(r.lifetime))).append("</td>")
            else sb.append("<td class=\"num empty\"><span class=\"muted\">–</span></td>")
            sb.append("<td class=\"num\" data-l=\"Tracked\">").append(esc(Fmt.minutes(r.tracked))).append("</td>")
            if (r.last != null) sb.append("<td data-l=\"Last played\">").append(lastPlayed(r.last, today)).append("</td></tr>")
            else sb.append("<td class=\"empty\"><span class=\"muted\">–</span></td></tr>")
        }
        sb.append("</tbody></table>")
        sb.append("<p class=\"muted small\">Total is time before tracking began plus time tracked since. \"Last played\" is the latest tracked day; games not played since tracking began show a dash.</p>")

        // Merge two games by hand.
        sb.append("<details class=\"merge\"><summary>Merge two games by hand</summary><div class=\"ctl\">")
        sb.append("<select id=\"ma\" aria-label=\"First game\">")
        for (g in data.games.sortedBy { it.name.lowercase() }) {
            val k = g.keys.firstOrNull() ?: continue
            sb.append("<option value=\"").append(esc(keyStr(k.ref))).append("\" data-g=\"").append(g.id).append("\">").append(esc(g.name)).append("</option>")
        }
        sb.append("</select><select id=\"mb\" aria-label=\"Second game\"></select><button type=\"button\" data-act=\"merge\">Merge</button></div>")
        sb.append("<p class=\"msg\" role=\"status\"></p><p class=\"muted small\">Merging joins the two games and everything tracked for them. Undo it with \"Reset\" on the merged game.</p></details>")
        sb.append("</section>")
    }

    private fun edit(sb: StringBuilder, g: ReportGame, nameKeys: List<ReportKey>, userKeys: List<ReportKey>) {
        sb.append("<div class=\"edit\">")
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
        sb.append("<details class=\"keys\"><summary>keys</summary><ul>")
        for (k in g.keys) sb.append("<li>").append(esc(Fmt.source(k.source))).append(' ').append(esc(k.sourceGameId)).append(" <span class=\"muted\">").append(esc(k.how)).append("</span></li>")
        sb.append("</ul></details></div>")
    }

    private fun lastPlayed(last: String?, today: LocalDate): String {
        val d = last?.let { Fmt.parseDate(it) } ?: return "<span class=\"muted\">–</span>"
        val ago = today.toEpochDay() - d.toEpochDay()
        val rel = when {
            ago == 0L -> "today"; ago == 1L -> "yesterday"; ago in 2..13 -> "$ago days ago"; else -> null
        }
        return esc(Fmt.dateLabel(d)) + if (rel != null) " <span class=\"muted\">($rel)</span>" else ""
    }

    private fun keyStr(k: KeyRef) = k.source + "|" + k.sourceGameId

    private fun keysJson(keys: List<ReportKey>): String = JSONArray().also { a -> keys.forEach { a.put(keyStr(it.ref)) } }.toString()

    // ---- sources ----

    private fun sourcesSection(sb: StringBuilder, data: ReportData, zone: ZoneId) {
        sb.append("<section id=\"sources\"><h2>Sources</h2>")
        if (data.sources.isEmpty()) sb.append("<p class=\"muted\">No source has run yet.</p>")
        sb.append("<div class=\"cards\">")
        for (s in data.sources) {
            val bad = s.lastRunOk == false
            sb.append("<div class=\"card").append(if (bad) " bad" else "").append("\"><h3>").append(esc(Fmt.source(s.name)))
                .append(" <span class=\"pill ").append(if (bad) "bad" else if (s.lastRunOk == true) "ok" else "").append("\">")
                .append(if (bad) "needs attention" else if (s.lastRunOk == true) "ok" else "not run yet").append("</span></h3>")
            sb.append("<p>Last good run: ")
            val ok = s.lastOk?.let(::parseInstant)
            sb.append(if (ok != null) esc(Fmt.dateTime(ok, zone)) else "<span class=\"muted\">never</span>")
            if (s.lastRunOk == true && s.lastCount != null) sb.append(" <span class=\"muted\">(").append(s.lastCount).append(" new)</span>")
            sb.append("</p>")
            if (bad) {
                val at = s.lastRunAt?.let(::parseInstant)
                sb.append("<p class=\"err\">").append(if (at != null) "Failed " + esc(Fmt.dateTime(at, zone)) + ": " else "Failed: ").append(esc(s.error ?: "unknown error")).append("</p>")
                val fix = Fixes.forError(s.name, s.error)
                if (fix != null) sb.append("<p class=\"fix\"><strong>Fix:</strong> ").append(esc(fix)).append("</p>")
            }
            sb.append("</div>")
        }
        sb.append("</div></section>")
    }

    // ---- assets ----

    private const val CSS = """
:root{--bg:#f4f5f7;--surface:#fff;--text:#1a1d21;--muted:#576170;--border:#d9dde3;--accent:#1f4fc4;--accent-bg:#e8eefc;--ok:#17692e;--ok-bg:#e3f4e8;--bad:#a8200f;--bad-bg:#fdeae7;--shadow:0 1px 2px rgba(0,0,0,.06)}
@media (prefers-color-scheme:dark){:root{--bg:#0e1115;--surface:#171b21;--text:#e6e9ee;--muted:#9ba5b2;--border:#2a313a;--accent:#8fb0ff;--accent-bg:#1c2740;--ok:#6fd58a;--ok-bg:#16301f;--bad:#ff9a8c;--bad-bg:#3a1b17;--shadow:none}}
*{box-sizing:border-box}
html{-webkit-text-size-adjust:100%}
body{margin:0;background:var(--bg);color:var(--text);font:16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif;overflow-wrap:anywhere}
main{max-width:960px;margin:0 auto;padding:16px 14px 48px}
h1{font-size:1.6rem;margin:.2em 0 0}
h2{font-size:1.2rem;margin:0 0 .6em;display:flex;align-items:baseline;gap:.5em;flex-wrap:wrap}
h3{font-size:1rem;margin:0 0 .4em;display:flex;align-items:baseline;gap:.5em}
.sub{font-weight:400;font-size:.85rem;color:var(--muted)}
.total{margin-left:auto;font-variant-numeric:tabular-nums;font-weight:600}
.muted{color:var(--muted)}.small{font-size:.85rem}
section{background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:14px;margin:16px 0;box-shadow:var(--shadow)}
.stats{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin:12px 0}
.stat{background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:10px 12px;display:flex;flex-direction:column;min-width:0}
.stat strong{font-size:1.35rem;font-variant-numeric:tabular-nums}
.banner{border:1px solid var(--border);background:var(--accent-bg);border-radius:10px;padding:8px 12px;margin:10px 0}
.banner.bad{background:var(--bad-bg);color:var(--bad);border-color:var(--bad)}
a{color:var(--accent)}
.day{border-top:1px solid var(--border);padding:10px 0 2px}.day:first-of-type{border-top:0}
.none{margin:.2em 0 .6em}
table{width:100%;border-collapse:collapse}
table.wk{table-layout:fixed}.wk .cp{width:8.5rem}.wk .ct{width:7rem}.wk .cs{width:11rem}.wk td.num{white-space:normal}
th{text-align:left;font-size:.78rem;font-weight:600;color:var(--muted);padding:4px 8px;border-bottom:1px solid var(--border)}
td{padding:6px 8px;border-bottom:1px solid var(--border);vertical-align:top}
tr:last-child td{border-bottom:0}
.num{text-align:right;font-variant-numeric:tabular-nums;white-space:nowrap}
th.num{text-align:right}
.pill{display:inline-block;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--border);color:var(--muted);vertical-align:middle;white-space:nowrap}
.pill.name{border-color:var(--accent);color:var(--accent);background:var(--accent-bg)}
.pill.ok{border-color:var(--ok);color:var(--ok);background:var(--ok-bg)}
.pill.bad{border-color:var(--bad);color:var(--bad);background:var(--bad-bg)}
.plats{display:flex;flex-wrap:wrap;gap:2px 10px;font-size:.82rem;color:var(--muted);margin-top:2px}
.ctl{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin:8px 0}
select,input[type=search]{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:7px 10px;min-width:0;max-width:100%;flex:1 1 200px}
button{font:inherit;font-size:.9rem;color:#fff;background:var(--accent);border:1px solid var(--accent);border-radius:8px;padding:6px 14px;cursor:pointer}
@media (prefers-color-scheme:dark){button{color:#0e1115}}
button.quiet{background:transparent;color:var(--accent)}
button:disabled{opacity:.6;cursor:default}
button:focus-visible,select:focus-visible,input:focus-visible,summary:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
.edit{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:center;margin-top:6px}
.edit details{flex-basis:100%}
.edit label{display:block;font-size:.85rem;padding:2px 0}
.keys ul{margin:4px 0;padding-left:20px;font-size:.82rem}
summary{cursor:pointer;color:var(--accent);font-size:.85rem}
details.merge{margin-top:14px}
.msg{font-size:.85rem;margin:.2em 0;min-height:0}.msg.bad{color:var(--bad)}.msg.ok{color:var(--ok)}
tr.more{display:none}#totals.all tr.more{display:table-row}
[hidden]{display:none!important}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:10px}
.card{border:1px solid var(--border);border-radius:10px;padding:10px 12px}.card.bad{border-color:var(--bad)}
.card p{margin:.3em 0}.err{color:var(--bad)}
.item{border:1px solid var(--border);border-radius:10px;padding:10px 12px;margin:8px 0}
footer{font-size:.82rem;margin-top:20px}
code{font:.9em ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;background:var(--accent-bg);padding:1px 5px;border-radius:5px}
@media (max-width:640px){
 main{padding:10px 8px 40px}section{padding:12px 10px}.stats{gap:6px}.stat{padding:8px}.stat strong{font-size:1.1rem}
 table.rows thead{position:absolute;left:-9999px}
 table.rows,table.rows tbody{display:block}
 table.rows tr{display:grid;grid-template-columns:1fr 1fr;gap:2px 10px;padding:8px 0;border-bottom:1px solid var(--border)}
 table.rows tr:last-child{border-bottom:0}
 table.rows td{display:block;border:0;padding:0;text-align:left}
 table.rows td:first-child{grid-column:1/-1;font-weight:600}
 table.rows td[data-l]:not(:first-child)::before{content:attr(data-l) ": ";color:var(--muted);font-size:.78rem}
 table.rows td.num{text-align:left}
 table.rows td.empty{display:none}
 table.wk col{display:none}
 table.rows tr.more{display:none}table.rows#totals.all tr.more{display:grid}
}
@media print{button,.ctl,.edit,details.merge{display:none}}
"""

    private const val JS = """
(function(){
var csrf=document.querySelector('meta[name=csrf]').content;
function key(s){var i=s.indexOf('|');return {source:s.slice(0,i),source_game_id:s.slice(i+1)};}
function say(el,t,cls){var m=el.closest('.edit,.item,details.merge,section').querySelector('.msg');if(m){m.textContent=t;m.className='msg '+cls;}}
function post(body){return fetch('/v1/resolve',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json','X-CSRF':csrf},body:JSON.stringify(body)}).then(function(r){return r.json().catch(function(){return {};}).then(function(j){return {ok:r.ok,j:j};});});}
function send(btn,body){btn.disabled=true;say(btn,'Saving…','');post(body).then(function(r){if(r.ok){say(btn,'Saved, reloading…','ok');location.reload();}else{btn.disabled=false;say(btn,'Failed: '+(r.j.error||'error'),'bad');}}).catch(function(){btn.disabled=false;say(btn,'Failed: network error','bad');});}
document.addEventListener('click',function(e){
var b=e.target.closest('button[data-act]');if(!b)return;var a=b.dataset.act;
if(a==='split'||a==='reset'){send(b,{action:a,keys:JSON.parse(b.dataset.keys).map(key)});}
else if(a==='splitsel'){var ks=[].map.call(b.parentNode.querySelectorAll('input[data-k]:checked'),function(c){return key(c.dataset.k);});if(!ks.length){say(b,'Tick at least one key','bad');return;}send(b,{action:'split',keys:ks});}
else if(a==='merge'){var A=document.getElementById('ma'),B=document.getElementById('mb');if(A.selectedOptions[0].dataset.g===B.selectedOptions[0].dataset.g){say(b,'Pick two different games','bad');return;}send(b,{action:'merge',a:key(A.value),b:key(B.value)});}
else if(a==='assign'){var it=b.closest('.item');send(b,{action:'assign',interval:{device:it.dataset.device,start:it.dataset.start},game:key(it.querySelector('select').value)});}
else if(a==='showall'){var t=document.getElementById('totals');t.classList.toggle('all');b.textContent=t.classList.contains('all')?'Show fewer':'Show all';}
});
var A=document.getElementById('ma'),B=document.getElementById('mb');if(A&&B){B.innerHTML=A.innerHTML;if(B.options.length>1)B.selectedIndex=1;}
var q=document.getElementById('q'),t=document.getElementById('totals');
if(q&&t){q.addEventListener('input',function(){var v=q.value.trim().toLowerCase();t.classList.toggle('all',v!==''||(document.getElementById('all')&&document.getElementById('all').textContent==='Show fewer'));[].forEach.call(t.tBodies[0].rows,function(r){r.hidden=v!==''&&r.dataset.n.indexOf(v)<0;});});}
})();
"""
}
