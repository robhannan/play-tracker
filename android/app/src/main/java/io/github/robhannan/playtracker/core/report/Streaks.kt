package io.github.robhannan.playtracker.core.report

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Play streaks (docs/PLAN.md, "Report: streaks"). One definition, used by the strip, the panel's tiles and the calendar:
 * an *active day* is a local day (Europe/London, the derive day boundary) with a `play_days` row on any platform; imports never create
 * play days, so they never make a day active. A day with a row but unknown minutes is active (played, length unknown).
 * Intensity is the day's minutes in four fixed levels ([level]), fixed so colours stay comparable over time.
 * No `android.*`, no I/O.
 */
object Streaks {
    /** How many days (ending today) the page holds: the SQL window and the embedded calendar data. */
    const val WINDOW_DAYS = 400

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

    /** A run of consecutive active days, [start] to [end] inclusive. */
    data class Run(val start: LocalDate, val end: LocalDate) {
        val length: Int get() = ChronoUnit.DAYS.between(start, end).toInt() + 1
    }

    data class Stats(
        /** Days in the current streak: consecutive active days ending today, or yesterday while today has no play yet (still alive). */
        val current: Int,
        val playedToday: Boolean,
        /** The most recent run that is not the current one. */
        val previous: Run?,
        /** The longest run in the window (all time once tracking is older than [WINDOW_DAYS]). */
        val longest: Run?,
        /** Runs of 2+ days, not the current one, whose first idle day fell in this month (and is not after today). */
        val droppedThisMonth: Int,
        val activeThisMonth: Int,
        val daysThisMonth: Int,
        val activeThisYear: Int,
    ) {
        val monthPercent: Int get() = if (daysThisMonth == 0) 0 else Math.round(activeThisMonth * 100.0 / daysThisMonth).toInt()
    }

    /** Minutes per active local day (key present = active) from the report's data: the 400-day aggregate, else the days it holds. */
    fun daily(data: ReportData): Map<LocalDate, Int> {
        data.daily?.let { return it }
        val out = HashMap<LocalDate, Int>()
        for (d in data.days) { val date = Fmt.parseDate(d.date) ?: continue; out.merge(date, d.minutes, Int::plus) }
        return out
    }

    fun runs(active: Collection<LocalDate>): List<Run> {
        val sorted = active.toSortedSet().toList()
        val out = ArrayList<Run>()
        var start: LocalDate? = null
        var prev: LocalDate? = null
        for (d in sorted) {
            if (start == null) { start = d } else if (d != prev!!.plusDays(1)) { out.add(Run(start, prev)); start = d }
            prev = d
        }
        if (start != null) out.add(Run(start, prev!!))
        return out
    }

    fun compute(daily: Map<LocalDate, Int>, today: LocalDate): Stats {
        val active = daily.keys.filter { !it.isAfter(today) }
        val runs = runs(active)
        val playedToday = today in daily
        val aliveEnd = if (playedToday) today else today.minusDays(1)
        val cur = runs.lastOrNull()?.takeIf { it.end == aliveEnd }
        val others = if (cur == null) runs else runs.filter { it !== cur }
        val monthStart = today.withDayOfMonth(1)
        // A run is dropped the day after it ends; that idle day must be in this month and already begun.
        val dropped = others.count { it.length >= 2 && !it.end.plusDays(1).isBefore(monthStart) && !it.end.plusDays(1).isAfter(today) }
        return Stats(
            current = cur?.length ?: 0, playedToday = playedToday, previous = others.lastOrNull(),
            longest = runs.maxWithOrNull(compareBy<Run> { it.length }.thenBy { it.end }),
            droppedThisMonth = dropped,
            activeThisMonth = active.count { !it.isBefore(monthStart) }, daysThisMonth = today.dayOfMonth,
            activeThisYear = active.count { it.year == today.year },
        )
    }

    /** The first day with data: the earlier of the first run of anything and the first play day; null when there is neither. */
    fun trackedSince(data: ReportData, daily: Map<LocalDate, Int>): LocalDate? =
        listOfNotNull(data.trackedSince?.let(Fmt::parseDate), daily.keys.minOrNull()).minOrNull()

    // ---- markup ----

    private fun days(n: Int) = if (n == 1) "1 day" else "$n days"

    /** What a day says about itself (the cell's title, aria-label and the line under the calendar). */
    fun dayText(d: LocalDate, kind: Char, minutes: Int): String = Fmt.dayLabel(d) + ": " + when (kind) {
        'f' -> "not yet"
        'n' -> "no data (before tracking began)"
        '0' -> "no play"
        else -> if (minutes > 0) Fmt.minutes(minutes) else "played, time unknown"
    }

    /** One day: 'n' before tracking, 'f' after today, else the level digit. */
    private fun kind(d: LocalDate, today: LocalDate, since: LocalDate?, daily: Map<LocalDate, Int>): Char = when {
        d.isAfter(today) -> 'f'
        since == null || d.isBefore(since) -> 'n'
        else -> '0' + level(daily[d] ?: 0, d in daily)
    }

    private fun cell(sb: StringBuilder, d: LocalDate, today: LocalDate, kind: Char, minutes: Int) {
        val text = Html.esc(dayText(d, kind, minutes))
        val cls = "c " + (if (kind == 'f') "f" else if (kind == 'n') "n" else "l$kind") + (if (d == today) " tod" else "")
        if (kind == 'f' || kind == 'n') sb.append("<span class=\"").append(cls).append("\" title=\"").append(text).append("\" aria-label=\"").append(text).append("\">").append(d.dayOfMonth).append("</span>")
        else sb.append("<button type=\"button\" class=\"").append(cls).append("\" title=\"").append(text).append("\" aria-label=\"").append(text).append("\">").append(d.dayOfMonth).append("</button>")
    }

    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

    private fun tile(sb: StringBuilder, label: String, value: String, sub: String) = Html.stat(sb, label, value, sub, false)

    private const val FLAME = "<svg class=\"flame\" viewBox=\"0 0 24 24\" width=\"26\" height=\"26\" aria-hidden=\"true\"><path d=\"M12.5 2c.6 3.6-3.6 5.6-3.6 10.2 0 1.5.7 2.6 1.6 3.2-.2-1.9.6-3.2 1.7-4.2.5 1.2 2.1 2 2.1 4.1 0 1.2-.5 2-1.1 2.5 2.3-.4 4.3-2.3 4.3-5.1 0-4-3.2-5.5-3.7-8.4-.6.4-1 .8-1.3 1.7z\"/><path d=\"M12 22c-3.4 0-6-2.4-6-5.8 0-1.9.9-3.1 1.7-4.1.2 1.7 1.1 2.6 2 3.1C9.6 13 11 11 12 9.5c.6 1.6 1.2 2 1.9 3.2.6 1 1.4 2 1.4 3.7C15.3 20.2 13.8 22 12 22z\" opacity=\".55\"/></svg>"
    private const val CHEVRON = "<svg class=\"chev\" viewBox=\"0 0 24 24\" width=\"20\" height=\"20\" aria-hidden=\"true\"><path d=\"M8 10l4 4 4-4\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></svg>"

    /** The streak strip and its panel (a `<details>`: works without script; `#streak` in the address opens it on load). */
    fun render(sb: StringBuilder, data: ReportData, today: LocalDate) {
        val daily = daily(data)
        val st = compute(daily, today)
        val since = trackedSince(data, daily)
        val sub = when { st.playedToday -> "Played today"; st.current > 0 -> "Play today to keep it going"; else -> "Play today to start one" }
        sb.append("<details id=\"streak\" class=\"streak\"><summary>").append(FLAME.replace("class=\"flame\"", "class=\"flame" + (if (st.current > 0) " on" else "") + "\""))
        sb.append("<span class=\"sk-t\"><strong>").append(if (st.current > 0) "${st.current}-day streak" else "No streak").append("</strong><span class=\"muted\">").append(Html.esc(sub)).append("</span></span>")
        sb.append("<span class=\"sk-pills\" role=\"img\" aria-label=\"Last 7 days\">")
        for (i in 6 downTo 0) {
            val d = today.minusDays(i.toLong())
            val k = kind(d, today, since, daily)
            val text = Html.esc(dayText(d, k, daily[d] ?: 0))
            sb.append("<i class=\"p ").append(if (k == 'n') "n" else "l$k").append(if (d == today) " tod" else "").append("\" title=\"").append(text).append("\">")
                .append("MTWTFSS"[d.dayOfWeek.value - 1]).append("</i>")
        }
        sb.append("</span>").append(CHEVRON).append("</summary><div class=\"sk-panel\"><h2>Daily streak activity</h2>")
        sb.append("<p class=\"muted small\">").append(if (since == null) "No play tracked yet." else "Tracking since " + Html.esc(Fmt.dateLabel(since)) + ". Days before that show as no data, not as no play.").append("</p>")

        sb.append("<div class=\"sk-grid\"><div class=\"sk-cal-wrap\">")
        sb.append("<div class=\"sk-head\"><button type=\"button\" class=\"quiet sk-nav\" data-sk=\"-1\" aria-label=\"Previous month\" hidden>&lsaquo;</button><h3 id=\"skm\">")
            .append(MONTHS[today.monthValue - 1]).append(' ').append(today.year).append("</h3><button type=\"button\" class=\"quiet sk-nav\" data-sk=\"1\" aria-label=\"Next month\" hidden>&rsaquo;</button></div>")
        sb.append("<div class=\"sk-dow\" aria-hidden=\"true\"><span>Mon</span><span>Tue</span><span>Wed</span><span>Thu</span><span>Fri</span><span>Sat</span><span>Sun</span></div><div class=\"sk-cal\" id=\"skc\">")
        val first = today.withDayOfMonth(1)
        for (i in 1 until first.dayOfWeek.value) sb.append("<span></span>")
        for (n in 1..today.lengthOfMonth()) {
            val d = first.plusDays((n - 1).toLong())
            cell(sb, d, today, kind(d, today, since, daily), daily[d] ?: 0)
        }
        sb.append("</div><p class=\"small sk-day\" id=\"sday\" aria-live=\"polite\">").append(Html.esc(dayText(today, kind(today, today, since, daily), daily[today] ?: 0))).append("</p>")
        sb.append("<div class=\"sk-leg small muted\" aria-label=\"Legend: minutes played in a day\"><span><i class=\"c l0\"></i>none</span><span><i class=\"c l1\"></i>&lt; 30 m</span><span><i class=\"c l2\"></i>30 m</span><span><i class=\"c l3\"></i>90 m</span><span><i class=\"c l4\"></i>3 h+</span><span><i class=\"c n\"></i>no data</span></div>")
        sb.append("</div><div class=\"sk-stats\">")
        tile(sb, "Current streak", days(st.current), sub)
        tile(sb, "Previous streak", st.previous?.let { days(it.length) } ?: "None", st.previous?.let { "Ended " + Fmt.dayLabel(it.end) } ?: "No earlier streak")
        tile(sb, "Longest streak", st.longest?.let { days(it.length) } ?: "None", st.longest?.let { if (it.end >= today.minusDays(1) && st.current == it.length) "Running now" else Fmt.dayLabel(it.start) + " to " + Fmt.dayLabel(it.end) } ?: "")
        tile(sb, "Dropped this month", st.droppedThisMonth.toString(), "streaks of 2+ days that ended")
        tile(sb, "Active days this month", "${st.activeThisMonth} (${st.monthPercent}%)", "of ${days(st.daysThisMonth)} so far")
        tile(sb, "Active days this year", st.activeThisYear.toString(), "in ${today.year}")
        sb.append("</div></div>")

        // Data for the script (month navigation, the year view): per day from the window's first day, a level character ('0'..'4') and the minutes.
        val start = today.minusDays((WINDOW_DAYS - 1).toLong())
        val lv = StringBuilder(WINDOW_DAYS); val mins = StringBuilder(WINDOW_DAYS * 3)
        for (i in 0 until WINDOW_DAYS) {
            val d = start.plusDays(i.toLong())
            lv.append(kind(d, today, since, daily))
            if (i > 0) mins.append(',')
            val m = daily[d] ?: 0
            if (m > 0) mins.append(m)
        }
        sb.append("<div id=\"sk\" hidden data-s=\"").append(start).append("\" data-today=\"").append(today).append("\" data-l=\"").append(lv).append("\" data-m=\"").append(mins).append("\"></div>")
        sb.append("<div class=\"sk-year\" id=\"sky\" hidden><h3>Last 12 months</h3><div class=\"sk-yscroll\" id=\"skys\"></div></div>")
        sb.append("</div></details>")
    }

    internal const val CSS = """
:root{--l0:var(--raised);--l1:#d9d0f7;--l2:#b2a0ee;--l3:#8566de;--l4:#5135a4}
@media (prefers-color-scheme:dark){:root{--l1:#2c2358;--l2:#4a3a99;--l3:#7561d6;--l4:#b5a8ff}}
.streak{background:var(--surface);border:1px solid var(--border);border-radius:16px;margin:12px 0;box-shadow:var(--shadow)}
.streak>summary{list-style:none;display:flex;align-items:center;gap:12px;padding:12px 14px;cursor:pointer;color:var(--text);font-size:1rem;flex-wrap:wrap}
.streak>summary::-webkit-details-marker{display:none}
.flame{fill:var(--muted);flex:none}.flame.on{fill:var(--accent)}
.sk-t{display:flex;flex-direction:column;min-width:0;flex:1 1 150px}.sk-t strong{font-size:1.15rem;font-weight:600}.sk-t span{font-size:.8rem}
.sk-pills{display:flex;gap:4px}
.p{display:flex;align-items:center;justify-content:center;width:26px;height:26px;border-radius:50%;background:var(--l0);border:1px solid var(--border);font-style:normal}
.p{font-size:.68rem;font-weight:600;color:var(--muted)}
.p.l1{background:var(--l1);border-color:var(--l1)}.p.l2{background:var(--l2);border-color:var(--l2)}.p.l3{background:var(--l3);border-color:var(--l3)}.p.l4{background:var(--l4);border-color:var(--l4)}
.p.l3{color:#fff}.p.l4{color:var(--surface)}
.p.n{border-style:dashed;background:transparent}
.p.tod{outline:2px solid var(--accent);outline-offset:2px}
.chev{flex:none;color:var(--muted);transition:transform .15s}.streak[open] .chev{transform:rotate(180deg)}
.sk-panel{padding:0 14px 16px;border-top:1px solid var(--border)}.sk-panel h2{font-size:1.05rem;margin:14px 0 4px}.sk-panel h3{font-size:.95rem;margin:0}
.sk-grid{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;margin-top:12px}
.sk-head{display:flex;align-items:center;justify-content:space-between;margin-bottom:8px}.sk-head h3{font-weight:600}
.sk-nav{padding:2px 12px;font-size:1.2rem;line-height:1.2}.sk-nav[disabled]{opacity:.35;cursor:default}
.sk-dow,.sk-cal{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:4px;max-width:420px}
.sk-dow span{text-align:center;font-size:.7rem;color:var(--muted)}
.c{display:flex;align-items:center;justify-content:center;aspect-ratio:1;border-radius:6px;font-size:.78rem;font-weight:500;padding:0;background:var(--l0);border:1px solid var(--border);color:var(--muted)}
button.c{cursor:pointer;font-weight:500}
.c.l0{color:var(--muted)}.c.l1{background:var(--l1);border-color:var(--l1);color:var(--text)}.c.l2{background:var(--l2);border-color:var(--l2);color:var(--text)}
.c.l3{background:var(--l3);border-color:var(--l3);color:#fff}.c.l4{background:var(--l4);border-color:var(--l4);color:var(--surface)}
.c.f{background:transparent;border-style:solid}.c.n{background:transparent;border-style:dashed;opacity:.7}
.c.tod{outline:2px solid var(--accent);outline-offset:1px}
.sk-day{margin:8px 0;min-height:1.4em}
.sk-leg{display:flex;flex-wrap:wrap;gap:4px 12px;align-items:center}.sk-leg span{display:inline-flex;align-items:center;gap:4px}.sk-leg .c{width:14px;aspect-ratio:auto;height:14px;border-radius:4px}
.sk-stats{display:grid;grid-template-columns:1fr 1fr;gap:8px;align-content:start}
.sk-year{margin-top:16px}.sk-yscroll{overflow-x:auto;padding:4px 2px 8px}
.sk-y{display:grid;grid-auto-flow:column;grid-template-rows:repeat(7,12px);grid-auto-columns:12px;gap:3px;width:max-content}
.sk-y i{display:block;width:12px;height:12px;border-radius:3px;background:var(--l0);border:1px solid var(--border);box-sizing:border-box}
.sk-y i.l1{background:var(--l1);border-color:var(--l1)}.sk-y i.l2{background:var(--l2);border-color:var(--l2)}.sk-y i.l3{background:var(--l3);border-color:var(--l3)}.sk-y i.l4{background:var(--l4);border-color:var(--l4)}
.sk-y i.n{background:transparent;border-style:dashed;opacity:.6}.sk-y i.f{visibility:hidden}.sk-y i.tod{outline:2px solid var(--accent);outline-offset:0}
@media (min-width:760px){.sk-grid{grid-template-columns:minmax(280px,420px) minmax(0,1fr);gap:24px}.sk-stats{grid-template-columns:1fr 1fr 1fr}}
@media (max-width:420px){.sk-pills{gap:3px}.p{width:24px;height:24px}.streak>summary{gap:10px}}
"""

    /** Month navigation, the year view and tap-for-minutes; reads the `#sk` data. Dates are plain calendar days (UTC only to do the arithmetic). */
    internal const val JS = """
var sk=document.getElementById('sk');
if(sk){(function(){
var S=Date.parse(sk.dataset.s),TD=sk.dataset.today,L=sk.dataset.l,M=sk.dataset.m.split(','),T=Date.parse(TD);
var DN=['Sun','Mon','Tue','Wed','Thu','Fri','Sat'],MN=['January','February','March','April','May','June','July','August','September','October','November','December'];
var cur=new Date(T);cur.setUTCDate(1);var first=new Date(S);first.setUTCDate(1);
function iso(t){return new Date(t).toISOString().slice(0,10);}
function mins(m){var h=Math.floor(m/60),r=m%60;return h?h+' h'+(r?' '+r+' m':''):r+' m';}
function info(t){var i=Math.round((t-S)/864e5),k=t>T?'f':(i>=0&&i<L.length?L[i]:'n'),m=i>=0&&i<M.length?+M[i]||0:0;
var d=new Date(t),tx=DN[d.getUTCDay()]+' '+d.getUTCDate()+' '+MN[d.getUTCMonth()].slice(0,3)+': '+(k==='f'?'not yet':k==='n'?'no data (before tracking began)':k==='0'?'no play':m?mins(m):'played, time unknown');
return {k:k,tx:tx,d:d.getUTCDate(),c:'c '+(k==='f'||k==='n'?k:'l'+k)+(t===T?' tod':'')};}
var cal=document.getElementById('skc'),hd=document.getElementById('skm'),bs=document.querySelectorAll('.sk-nav');
function esc(s){return s.replace(/&/g,'&amp;').replace(/"/g,'&quot;');}
function draw(){
var y=cur.getUTCFullYear(),mo=cur.getUTCMonth(),n=new Date(Date.UTC(y,mo+1,0)).getUTCDate(),h='';
for(var i=0;i<(cur.getUTCDay()+6)%7;i++)h+='<span></span>';
for(var d=1;d<=n;d++){var x=info(Date.UTC(y,mo,d)),a=' title="'+esc(x.tx)+'" aria-label="'+esc(x.tx)+'"';
h+=(x.k==='f'||x.k==='n')?'<span class="'+x.c+'"'+a+'>'+x.d+'</span>':'<button type="button" class="'+x.c+'"'+a+'>'+x.d+'</button>';}
cal.innerHTML=h;hd.textContent=MN[mo]+' '+y;
bs[0].disabled=cur.getTime()<=first.getTime();bs[1].disabled=cur.getTime()>=new Date(T).setUTCDate(1);}
for(var b=0;b<bs.length;b++){bs[b].hidden=false;bs[b].addEventListener('click',function(){cur.setUTCMonth(cur.getUTCMonth()+(+this.dataset.sk));draw();});}
draw();
var yr=document.getElementById('sky'),ys=document.getElementById('skys'),t0=new Date(T-364*864e5);t0=t0.getTime()-((t0.getUTCDay()+6)%7)*864e5;
var yh='<div class="sk-y">';for(var t=t0;t<=T+((7-((new Date(T).getUTCDay()+6)%7)-1))*864e5;t+=864e5){var z=info(t);yh+='<i class="'+(z.k==='f'||z.k==='n'?z.k:'l'+z.k)+(t===T?' tod':'')+'" title="'+esc(z.tx)+'"></i>';}
ys.innerHTML=yh+'</div>';yr.hidden=false;ys.scrollLeft=ys.scrollWidth;
document.getElementById('streak').addEventListener('click',function(e){var c=e.target.closest('[title]');if(c&&c.tagName!=='SUMMARY'&&c.closest('.sk-panel')){document.getElementById('sday').textContent=c.getAttribute('title');}});
})();}
var sd=document.getElementById('streak');if(sd&&location.hash==='#streak')sd.open=true;
"""
}
