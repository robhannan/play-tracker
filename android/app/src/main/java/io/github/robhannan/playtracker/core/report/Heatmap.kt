package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The year heatmap (docs/PLAN.md, "Report: heatmap"): one cell per local day (Europe/London, the derive day boundary) for the last 12 months, Monday to
 * Sunday rows and a column per week, coloured by the day's minutes on any platform. An *active day* has a `play_days` row; dated imports (Sony's data report)
 * only fill a day with no tracked play, coloured by their minutes like tracked play (the user treats the export as authoritative here), so days before tracking that the import knows are not "no data". A day with a row but unknown minutes is active (level 1). The levels are fixed ([level]) so colours stay comparable
 * over time. A day with no play at all but evidence that a game was played (achievements or trophies earned that day, `ach_items`; a platform's reported last-played time) is hatched ('a', "played, time unknown"). Each played cell's title is a short summary ("Sat 12 Sep: 2 h 41 m, 2 games"); the breakdown by game is a card the script shows on hover, tap or focus, from one embedded JSON blob
 * ([tipJson]). The grid and summary are server-rendered (no script needed to see them). No `android.*`, no I/O.
 */
object Heatmap {
    /** How many days (ending today) the page holds: the SQL window; enough for the 53 week columns (at most 371 days). */
    const val WINDOW_DAYS = 371

    /** Lower bounds, in minutes, of levels 2, 3 and 4 (level 1 is anything below the first, including unknown minutes). */
    val THRESHOLDS = intArrayOf(30, 90, 180)

    /** 0 = no play; 1 = under 30 m (or minutes unknown); 2 = 30 to 89 m; 3 = 90 to 179 m; 4 = 180 m and more. */
    fun level(minutes: Int, active: Boolean): Int = when {
        !active -> 0
        minutes >= THRESHOLDS[2] -> 4
        minutes >= THRESHOLDS[1] -> 3
        minutes >= THRESHOLDS[0] -> 2
        else -> 1
    }

    /** Minutes per active local day (key present = active) from the report's data: the window aggregate, else the days it holds. */
    fun daily(data: ReportData): Map<LocalDate, Int> {
        data.daily?.let { return it }
        val out = HashMap<LocalDate, Int>()
        for (d in data.days) { val date = Fmt.parseDate(d.date) ?: continue; out.merge(date, d.minutes, Int::plus) }
        return out
    }

    /** What the page calls the source of imported days in a cell's text and the legend (`play_days.basis = 'import'` is the Sony data report today). */
    const val IMPORT_SOURCE = "Sony data report"

    /** The first day with data: the earlier of the first run of anything and the first play day; null when there is neither. */
    fun trackedSince(data: ReportData, daily: Map<LocalDate, Int>): LocalDate? =
        listOfNotNull(data.trackedSince?.let(Fmt::parseDate), daily.keys.minOrNull()).minOrNull()

    /** The most games the day card lists (the script's constant is the same); the rest are "+N more". */
    const val MAX_LISTED = 8

    /** Per game play of each day: the report's window aggregate, else the days it holds (tracked only). */
    fun dayGames(data: ReportData): Map<LocalDate, List<HeatPlay>> {
        data.dayGames?.let { return it }
        val out = HashMap<LocalDate, MutableList<HeatPlay>>()
        for (d in data.days) {
            val date = Fmt.parseDate(d.date) ?: continue
            val l = out.getOrPut(date) { ArrayList() }
            val i = l.indexOfFirst { it.gameId == d.gameId && it.platform == d.platform }
            if (i < 0) l.add(HeatPlay(d.gameId, d.minutes, d.known, platform = d.platform)) else l[i] = l[i].copy(minutes = l[i].minutes + d.minutes, known = l[i].known || d.known)
        }
        return out
    }

    /** One hour (`yyyy-MM-ddTHH`, ISO UTC) of one game's evidence, as the aggregate queries give it: [count] unlocks in that hour (unused for last played). */
    class HourRow(val gameId: Int, val hour: String, val count: Int = 1)

    private fun londonDay(hour: String): LocalDate? =
        try { Instant.parse("$hour:00:00Z").atZone(Totals.LONDON).toLocalDate() } catch (e: java.time.format.DateTimeParseException) { null }

    /**
     * Hourly UTC evidence to local days: each hour bucket is converted on its own, so the day boundary is right across the clock changes (a clock change
     * happens on a whole hour); an unreadable hour is skipped. [ach] are unlock counts, [lastPlayed] the hours of platforms' reported last-played times (any
     * number per game: every distinct one the stored snapshots hold). One entry per game and day.
     */
    fun unknownDays(ach: List<HourRow>, lastPlayed: List<HourRow>): Map<LocalDate, List<HeatUnk>> {
        val sums = HashMap<LocalDate, HashMap<Int, HeatUnk>>()
        for (r in ach) { val day = londonDay(r.hour) ?: continue; sums.getOrPut(day) { HashMap() }.merge(r.gameId, HeatUnk(r.gameId, r.count)) { a, b -> a.copy(achievements = a.achievements + b.achievements) } }
        for (r in lastPlayed) { val day = londonDay(r.hour) ?: continue; sums.getOrPut(day) { HashMap() }.merge(r.gameId, HeatUnk(r.gameId, 0, true)) { a, _ -> a.copy(lastPlayed = true) } }
        return sums.mapValues { e -> e.value.values.toList() }
    }

    /**
     * A day's short text (the cell's `title` and `aria-label`): "Sat 12 Sep: 2 h 41 m, 2 games", "Thu 3 Dec: played, time unknown, 2 games", "no play",
     * "no data (before tracking began)". [games] is the number of distinct games the day's card lists.
     */
    fun dayTitle(d: LocalDate, kind: Char, minutes: Int, games: Int): String {
        val head = Fmt.dayLabel(d) + ": " + when (kind) {
            'n' -> "no data (before tracking began)"
            '0' -> "no play"
            'a' -> "played, time unknown"
            else -> if (minutes > 0) Fmt.minutes(minutes) else "played, time unknown"
        }
        return if (games > 0 && kind != 'n' && kind != '0') head + ", " + (if (games == 1) "1 game" else "$games games") else head
    }

    /** One line of a day's card: a game on a platform with its minutes (-1: played, time unknown), or a game with only evidence ([ach] unlocks, [last] played, no platform). */
    class TipRow(val gameId: Int, val platform: String, val minutes: Int, val ach: Int = 0, val last: Boolean = false)

    /** The card's rows for a day: known minutes busiest first, then plays of unknown length, then games with only evidence (most achievements first); ties by name. */
    fun tipRows(play: List<HeatPlay>, unk: List<HeatUnk>, name: (Int) -> String): List<TipRow> {
        val known = play.filter { it.minutes > 0 }.sortedWith(compareBy({ -it.minutes }, { name(it.gameId) }, { it.platform }))
        val unknown = play.filter { it.minutes <= 0 }.sortedWith(compareBy({ name(it.gameId) }, { it.platform }))
        return known.map { TipRow(it.gameId, it.platform, it.minutes) } + unknown.map { TipRow(it.gameId, it.platform, -1) } +
            unk.sortedWith(compareBy({ -it.achievements }, { name(it.gameId) })).map { TipRow(it.gameId, "", -1, it.achievements, it.lastPlayed) }
    }

    /**
     * The one JSON blob the card is built from, safe inside a `<template>` (an inert element, so the page keeps its single script) (`<`, `>`, `&` and the two line separators are `\u` escapes, so a
     * name can never close the script or open a comment). Kept small (it is most of the card's weight): `g` the games once, `[name, game page key (the part of
     * the address after /game/) or "", image (a path on the SteamGridDB CDN, else a whole address) or "", 1 when that image is the game's tile art, shown
     * cropped, rather than an icon, monogram]`; `p` the platform chips, `[platform id, label, 1 when the icon is wide]`, one per distinct label; `d` the days that
     * have rows, by cell index (days since the grid's first Monday), each a string of rows `g,p,m` joined by `;`: game index, 1 + chip index (0: none), minutes
     * (-1: played, time unknown), then for a game with only evidence `,achievements,1 if last played`.
     */
    fun tipJson(games: JSONArray, chips: JSONArray, days: JSONObject): String =
        JSONObject().put("g", games).put("p", chips).put("d", days).toString()
            .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    /** The CDN every SteamGridDB image is on; the card's data keeps a path for it and the script puts the host back. */
    private const val CDN = "https://cdn2.steamgriddb.com"

    /** One day: 'n' before tracking, 'a' for evidence of play without any play or time, else the level digit. */
    private fun kind(d: LocalDate, since: LocalDate?, daily: Map<LocalDate, Int>, imported: Map<LocalDate, Int>, hasUnk: Boolean): Char = when {
        d in daily && (since == null || !d.isBefore(since)) -> '0' + level(daily[d] ?: 0, true)
        (imported[d] ?: 0) > 0 && d !in daily -> '0' + level(imported[d] ?: 0, true)   // imported play only (Sony's data report): shown like tracked play, by the user's choice
        hasUnk -> 'a'   // no play at all, but evidence of play (achievements, last played): over "no data" and "no play"
        since == null || d.isBefore(since) -> 'n'
        else -> '0' + level(0, false)
    }

    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /**
     * The heatmap tile: label, month names above the grid, the cells (Monday first, the week of today last; days after today are invisible spacers),
     * and a caption (the count of days played) with the legend, then the empty day card and its JSON. [both]: ids of games on both PC platforms (their chips name the source).
     */
    fun render(sb: StringBuilder, data: ReportData, today: LocalDate, both: Set<Int> = emptySet()) {
        val daily = daily(data)
        val since = trackedSince(data, daily)
        val first = today.minusDays(364).let { it.minusDays((it.dayOfWeek.value - 1).toLong()) }   // the Monday on or before a year ago
        val weeks = (ChronoUnit.DAYS.between(first, today) / 7).toInt() + 1
        val played = daily.keys.count { !it.isBefore(first) && !it.isAfter(today) }
        val imported = data.importedDaily.filter { (d, m) -> m > 0 && d !in daily && !d.isBefore(first) && !d.isAfter(today) }
        val total = played + imported.size
        val plays = dayGames(data)
        val gamesById = data.games.associateBy { it.id }
        val names = gamesById.mapValues { it.value.name }
        fun nameOf(id: Int) = names[id] ?: "Unknown game"
        /** The tracked or imported play of a day (tracked wins, as in the colour), and the games with only evidence of play that day. */
        fun dayPlay(d: LocalDate) = plays[d]?.let { l -> l.filter { !it.imported }.ifEmpty { l } }.orEmpty()
        fun dayUnk(d: LocalDate): List<HeatUnk> { val ids = dayPlay(d).map { it.gameId }.toSet(); return data.unknownDays[d].orEmpty().filter { it.gameId !in ids } }
        val unkOnly = (0 until weeks * 7).count { i -> val d = first.plusDays(i.toLong()); !d.isAfter(today) && kind(d, since, daily, data.importedDaily, dayUnk(d).isNotEmpty()) == 'a' }
        val summary = (if (total == 1) "1 day played" else "$total days played") + " in the last 12 months" + if (unkOnly > 0) ", $unkOnly more with time unknown" else ""

        sb.append("<div class=\"stat heat\" id=\"heat\" role=\"group\" aria-label=\"Daily play, last 12 months. ").append(summary).append(".\"><span class=\"muted\">Last 12 months</span>")
        sb.append("<div class=\"hm\" style=\"--w:").append(weeks).append("\"><div class=\"hm-m\" aria-hidden=\"true\">")
        // A label where a month begins, and at the first column for the month already running; none that would crowd the one before or run off the right.
        val labels = ArrayList<Pair<Int, Int>>()
        for (w in 0 until weeks) {
            val monday = first.plusDays(w * 7L)
            val start = (0..6).map { monday.plusDays(it.toLong()) }.firstOrNull { it.dayOfMonth == 1 } ?: (if (w == 0) monday else null) ?: continue
            if (w > weeks - 3 || (labels.isNotEmpty() && w - labels.last().first < 4)) continue
            if (labels.size == 1 && labels[0].first == 0 && w < 4 && start.dayOfMonth == 1) labels.clear()   // the partial first month gives way to the next
            labels.add(w to start.monthValue)
        }
        for ((w, m) in labels) sb.append("<em style=\"grid-column:").append(w + 1).append("\">").append(MONTHS[m - 1]).append("</em>")
        sb.append("</div><div class=\"hm-y\" data-first=\"").append(first).append("\" id=\"hm\">")
        val gameIdx = LinkedHashMap<Int, Int>()
        val chipIdx = LinkedHashMap<String, Int>()
        val chips = JSONArray()
        val tipDays = JSONObject()
        for (w in 0 until weeks) for (r in 0..6) {
            val d = first.plusDays(w * 7L + r)
            if (d.isAfter(today)) { sb.append("<i class=\"f\"></i>"); continue }
            val unk = dayUnk(d)
            val k = kind(d, since, daily, data.importedDaily, unk.isNotEmpty())
            val rows = if (k == 'n' || k == '0') emptyList() else tipRows(dayPlay(d), unk, ::nameOf)
            if (rows.isNotEmpty()) {
                val str = StringBuilder()
                for (row in rows) {
                    var pi = 0
                    if (row.platform.isNotEmpty()) {
                        val pcBoth = row.gameId in both && (row.platform == "pc" || row.platform == "steam")
                        val label = Fmt.platform(row.platform, pcBoth)
                        pi = 1 + chipIdx.getOrPut(row.platform + "|" + label) {
                            chips.put(JSONArray().put(Html.pcls(row.platform)).put(label).put(if (PlatformIcons.use(row.platform).contains(" pw")) 1 else 0)); chips.length() - 1
                        }
                    }
                    if (str.isNotEmpty()) str.append(';')
                    str.append(gameIdx.getOrPut(row.gameId) { gameIdx.size }).append(',').append(pi).append(',').append(row.minutes)
                    if (row.ach > 0 || row.last) str.append(',').append(row.ach).append(',').append(if (row.last) 1 else 0)
                }
                tipDays.put((w * 7 + r).toString(), str.toString())
            }
            val text = Html.esc(dayTitle(d, k, daily[d] ?: data.importedDaily[d] ?: 0, rows.map { it.gameId }.toSet().size))
            sb.append("<i").append(if (k == '0' && d != today) "" else " class=\"" + (when (k) { 'n' -> "n"; 'a' -> "a"; else -> "l$k" }) + (if (d == today) " tod" else "") + "\"")
            // A day with no play (or before tracking) carries no title: they are the bulk of the cells and the script writes the same text from the date and class.
            if (!((k == '0' && d != today) || k == 'n')) sb.append(" title=\"").append(text).append("\"")
            sb.append("></i>")
        }
        val gameTable = JSONArray()
        for (id in gameIdx.keys) {
            val g = gamesById[id]; val art = data.art[id]
            val icon = art?.icon?.src; val tile = art?.tile?.src
            val img = (icon ?: tile ?: "").let { if (it.startsWith("$CDN/")) it.removePrefix(CDN) else it }
            gameTable.put(JSONArray().put(nameOf(id)).put(g?.let(GameKey::href)?.removePrefix(GameKey.PREFIX) ?: "").put(img).put(if (icon == null && tile != null) 1 else 0).put(Html.monogram(nameOf(id))))
        }
        sb.append("</div></div>")
        // The day card (filled and placed by the script) and its data, before the caption so a keyboard user tabs from a day into the card's links.
        sb.append("<div class=\"hm-tip\" id=\"hmt\" role=\"tooltip\" hidden></div>")
        sb.append("<template id=\"hmj\">").append(tipJson(gameTable, chips, tipDays)).append("</template>")
        sb.append("<div class=\"hm-f\"><span class=\"muted\" id=\"hmd\">").append(summary).append("</span>")
        sb.append("<span class=\"hm-leg muted\" aria-hidden=\"true\">Less <i></i><i class=\"l1\"></i><i class=\"l2\"></i><i class=\"l3\"></i><i class=\"l4\"></i> More")
        if (since != null && since.isAfter(first)) sb.append(" <i class=\"n\"></i> no data")
        if (unkOnly > 0) sb.append(" <i class=\"a\"></i> played, time unknown")
        sb.append("</span></div></div>")
    }

    internal const val CSS = """
:root{--l0:#e8e5ef;--l1:#d9d0f7;--l2:#b2a0ee;--l3:#8566de;--l4:#5135a4}
@media (prefers-color-scheme:dark){:root{--l0:#26242b;--l1:#2c2358;--l2:#4a3a99;--l3:#7561d6;--l4:#b5a8ff}}
.hero .heat{grid-column:1/-1;gap:8px}
.hm{width:100%}
.hm-m,.hm-y{display:grid;grid-template-columns:repeat(var(--w),minmax(0,1fr));gap:2px}
.hm-m{margin-bottom:3px;height:.9rem}
.hm-m em{font-style:normal;font-size:.7rem;line-height:.9rem;color:var(--muted);white-space:nowrap}
.hm-y{grid-template-rows:repeat(7,auto);grid-auto-flow:column}
.hm-y i,.hm-leg i{display:block;aspect-ratio:1;border-radius:1px;background:var(--l0)}
.hm-y i.l1,.hm-leg i.l1{background:var(--l1)}.hm-y i.l2,.hm-leg i.l2{background:var(--l2)}.hm-y i.l3,.hm-leg i.l3{background:var(--l3)}.hm-y i.l4,.hm-leg i.l4{background:var(--l4)}
.hm-y i.n,.hm-leg i.n{background:transparent;box-shadow:inset 0 0 0 1px var(--border)}
.hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient(135deg,var(--l3) 0 1px,var(--l0) 1px 3px)}
.hm-y i[title]{cursor:pointer}
.hm-y i[role=button]{cursor:pointer}.hm-y i:focus{outline:none}.hm-y i:focus-visible,.hm-y i.sel{outline:2px solid var(--text);outline-offset:1px;position:relative;z-index:1}
.hm-y i.f{visibility:hidden}.hm-y i.tod{outline:1.5px solid var(--accent);outline-offset:0}
.hm-f{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:4px 16px;font-size:.8rem}
.hm-leg{display:inline-flex;align-items:center;gap:3px}.hm-leg i{width:10px;height:10px;border-radius:2px}
@media (min-width:760px){.hm-m,.hm-y{gap:3px}.hm-y i{border-radius:3px}}
.hero .heat{position:relative}
.hm-tip{position:absolute;z-index:30;left:0;top:0;width:320px;max-width:calc(100% - 16px);box-sizing:border-box;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);box-shadow:0 10px 28px rgba(0,0,0,.3);padding:8px 12px;font-size:.85rem;line-height:1.35;pointer-events:none}
.hm-tip.pin{pointer-events:auto}
.hm-th{display:flex;justify-content:space-between;align-items:baseline;gap:12px;font-weight:600;padding-bottom:6px;margin-bottom:2px;border-bottom:1px solid var(--border)}
.hm-th .hm-tot{font-weight:500;color:var(--muted);white-space:nowrap}
.hm-tr{display:grid;grid-template-columns:24px minmax(0,1fr) auto;gap:0 10px;align-items:center;padding:5px 0}
.hm-ic{position:relative;overflow:hidden;width:24px;height:24px;border-radius:6px;background:var(--accent-bg);color:var(--accent);display:flex;align-items:center;justify-content:center;font-size:.62rem;font-weight:600}
.hm-ic b{display:none}.hm-ic.na b{display:inline}
.hm-ic img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;object-position:center top}.hm-ic img.ct{object-fit:contain;object-position:center}
.hm-tn{min-width:0}
.hm-nm{display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-weight:600;color:var(--text);text-decoration:none}a.hm-nm:hover{text-decoration:underline}
.hm-ch{display:block;margin-top:1px}.hm-ch .chip{font-size:.66rem;line-height:1.45;padding:0 6px}
.hm-tt{text-align:right;white-space:nowrap;display:flex;flex-direction:column;align-items:flex-end}
.hm-tt strong{font-size:.9rem;font-weight:600}.hm-tt small{font-size:.72rem;color:var(--muted)}.hm-un{color:var(--muted)}
.hm-more{color:var(--muted);font-size:.78rem;padding-top:4px}
"""

    /**
     * The day card. Hover shows it (it ignores the pointer, so it never gets in the way of the cells under it), a tap or click pins it (then its game links work;
     * a tap on the same day, a tap elsewhere or Escape closes it), keyboard focus on a day shows it too (arrow keys move between played days, Enter pins).
     * It is placed under the day (above when there is no room), centred and kept inside the tile; on a phone it is the tile's full width. Cells with a card lose
     * their `title` (the card replaces the browser's tooltip) and keep it as `aria-label`; cells with no play get their title here (the page leaves it out to save weight). Names and evidence go in with `textContent`; the only markup it builds is
     * its own elements.
     */
    internal const val JS = """
(function(){
var hm=document.getElementById('hm'),T=document.getElementById('hmt'),jd=document.getElementById('hmj'),D;
if(!hm||!T||!jd)return;
try{D=JSON.parse(jd.content.textContent)}catch(e){return}
var C=hm.children,f=hm.dataset.first.split('-'),t0=Date.UTC(+f[0],f[1]-1,+f[2]),H=hm.closest('.heat'),N='http://www.w3.org/2000/svg',cur,pin,rv,mute,last,
W='Sun Mon Tue Wed Thu Fri Sat'.split(' '),M='Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec'.split(' ');
function el(t,c,x){var e=document.createElement(t);if(c)e.className=c;if(x!=null)e.textContent=x;return e}
function fm(m){var h=Math.floor(m/60),r=m%60;return h?r?h+' h '+r+' m':h+' h':r+' m'}
function chip(p){var c=el('span','chip '+p[0]);if(p[0]!=='px'){var s=document.createElementNS(N,'svg'),u=document.createElementNS(N,'use');s.setAttribute('class','ci'+(p[2]?' pw':''));s.setAttribute('aria-hidden','true');u.setAttribute('href','#pi-'+p[0]);s.appendChild(u);c.appendChild(s)}c.appendChild(document.createTextNode(p[1]));return c}
function ico(g){var s=el('span','hm-ic'),u=g[2];s.appendChild(el('b',null,g[4]));
if(u){var m=new Image();m.className=g[3]?'':'ct';m.alt='';m.width=m.height=24;m.decoding='async';m.referrerPolicy='no-referrer';m.onerror=function(){m.remove();s.className+=' na'};m.src=u[0]==='/'?'${CDN}'+u:u;s.appendChild(m)}else s.className+=' na';return s}
function lab(i){var d=new Date(t0+i*864e5);return W[d.getUTCDay()]+' '+d.getUTCDate()+' '+M[d.getUTCMonth()]}
function build(i){var rows=D.d[i].split(';').map(function(r){return r.split(',').map(Number)}),tot=0,h=el('div','hm-th');
rows.forEach(function(r){if(r[2]>0)tot+=r[2]});T.textContent='';
h.appendChild(el('span',null,lab(i)));h.appendChild(el('span','hm-tot',tot?fm(tot):'time unknown'));T.appendChild(h);
rows.slice(0,${MAX_LISTED}).forEach(function(r){var g=D.g[r[0]],w=el('div','hm-tr'),n=el('div','hm-tn'),t=el('div','hm-tt'),a=g[1]?el('a','hm-nm',g[0]):el('b','hm-nm',g[0]),x=[];
if(g[1])a.href='${GameKey.PREFIX}'+g[1];n.appendChild(a);
if(r[1]){var c=el('span','hm-ch');c.appendChild(chip(D.p[r[1]-1]));n.appendChild(c)}
w.appendChild(ico(g));w.appendChild(n);
if(r[2]>0)t.appendChild(el('strong',null,fm(r[2])));else{t.appendChild(el('span','hm-un','time unknown'));if(r[3])x.push(r[3]+(r[3]==1?' achievement':' achievements'));if(r[4])x.push('last played');if(x.length)t.appendChild(el('small',null,x.join(', ')))}
w.appendChild(t);T.appendChild(w)});
if(rows.length>${MAX_LISTED})T.appendChild(el('div','hm-more','+'+(rows.length-${MAX_LISTED})+' more'))}
function place(c){var q=H.getBoundingClientRect(),r=c.getBoundingClientRect(),nr=innerWidth<=640;
T.style.width=nr?q.width-16+'px':'';T.style.left=T.style.top='0px';
var w=T.offsetWidth,h=T.offsetHeight,y=r.bottom-q.top+6;
if(r.bottom+6+h>innerHeight&&r.top-6-h>=0)y=r.top-q.top-6-h;
T.style.left=(nr?8:Math.max(8,Math.min(r.left-q.left+r.width/2-w/2,q.width-w-8)))+'px';T.style.top=y+'px'}
function unsel(){if(cur){cur.classList.remove('sel');cur.removeAttribute('aria-describedby')}}
function hide(){unsel();cur=null;pin=false;T.hidden=true}
function show(c,p){unsel();build(c.hmi);T.hidden=false;T.className='hm-tip'+(p?' pin':'');pin=!!p;cur=c;c.classList.add('sel');c.setAttribute('aria-describedby','hmt');place(c)}
for(var k in D.d){var c=C[k];if(!c)continue;c.hmi=+k;c.tabIndex=-1;c.setAttribute('role','button');c.setAttribute('aria-label',c.title);c.removeAttribute('title');last=c}
if(last){last.tabIndex=0;rv=last}
for(var i=0;i<C.length;i++){var e=C[i];if(e.hmi==null&&!e.title&&!e.classList.contains('f'))e.title=lab(i)+': '+(e.classList.contains('n')?'no data (before tracking began)':'no play')}
hm.addEventListener('mouseover',function(e){var c=e.target;if(pin)return;if(c.hmi!=null)show(c);else if(cur)hide()});
hm.addEventListener('mouseleave',function(){if(!pin)hide()});
hm.addEventListener('click',function(e){var c=e.target;if(c.hmi==null)hide();else if(pin&&cur===c)hide();else show(c,1)});
document.addEventListener('click',function(e){if(cur&&!T.contains(e.target)&&!hm.contains(e.target))hide()});
hm.addEventListener('focusin',function(e){var c=e.target;if(mute||c.hmi==null)return;if(rv&&rv!==c)rv.tabIndex=-1;c.tabIndex=0;rv=c;show(c,pin)});
function away(e){var n=e.relatedTarget;if(!pin&&!(n&&(hm.contains(n)||T.contains(n))))hide()}
hm.addEventListener('focusout',away);T.addEventListener('focusout',away);
hm.addEventListener('keydown',function(e){var c=e.target,k=e.key,d=k==='ArrowDown'?1:k==='ArrowUp'?-1:k==='ArrowRight'?7:k==='ArrowLeft'?-7:0;if(c.hmi==null)return;
if(d){e.preventDefault();var j=c.hmi+d;while(j>=0&&j<C.length&&C[j].hmi==null)j+=d;if(j>=0&&j<C.length)C[j].focus()}
else if(k==='Enter'||k===' '){e.preventDefault();if(pin&&cur===c)hide();else show(c,1)}});
document.addEventListener('keydown',function(e){if(e.key!=='Escape'||!cur)return;var c=cur,i=T.contains(document.activeElement);hide();if(i){mute=1;c.focus();mute=0}});
addEventListener('resize',function(){if(cur)place(cur)})
})();
"""
}
