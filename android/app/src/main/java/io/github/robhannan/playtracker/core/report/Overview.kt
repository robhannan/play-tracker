package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.Html.esc

/** Report-only layout. The detailed day rows remain available with or without JavaScript. */
internal object Overview {
    // Each SVG path appears just once even when the library contains hundreds of completed games.
    private fun symbol(id: String, svg: String) =
        svg.replaceFirst("<svg ", """<symbol id="$id" """).replace("</svg>", "</symbol>")

    val marks = """<svg width="0" height="0" aria-hidden="true" style="position:absolute"><defs>
        ${symbol("finished", BuildConfig.PLAYD_COMPLETED)}${symbol("collection-complete", BuildConfig.PLAYD_COLLECTION)}${symbol("perfect", BuildConfig.PLAYD_TROPHY)}${symbol("dlc-mark", BuildConfig.PLAYD_DLC)}
        </defs></svg>"""
    const val COLLECTION = """<svg aria-hidden="true"><use href="#collection-complete"/></svg>"""
    const val FINISHED = """<svg aria-hidden="true"><use href="#finished"/></svg>"""
    const val DLC = """<svg aria-hidden="true"><use href="#dlc-mark"/></svg>"""
    const val PERFECT = """<svg aria-hidden="true"><use href="#perfect"/></svg>"""

    private fun finished(data: ReportData, id: Int) = data.story[id]?.state == StoryState.FINISHED

    fun completion(sb: StringBuilder, data: ReportData) {
        val completed = data.games.count { finished(data, it.id) }
        val perfect = data.games.count { it.manualPerfect || AchView.perfect(data.ach[it.id]) }
        sb.append("""<div class="stat completed"><a href="#games" data-filter="w=f"><span class="muted">${FINISHED}Completed</span>
            <strong>$completed</strong></a><a href="#games" data-filter="c=done" class="perfect">${PERFECT}$perfect at 100%</a></div>""")
    }

    const val WEEK_SWITCH = """<div class="weekly"><div class="weekhead"><h2>Weekly play</h2>
        <div class="week-toggle" role="group" aria-label="Week" hidden>
        <button type="button" aria-controls="this-week">This week</button>
        <button type="button" aria-controls="last-week">Last week</button></div></div>"""

    fun shelf(sb: StringBuilder, days: List<ReportDay>, games: Map<Int, ReportGame>, both: Set<Int>, data: ReportData) {
        if (days.isEmpty()) {
            sb.append("""<p class="muted">No play recorded this week.</p>""")
            return
        }
        val groups = days.groupBy { it.gameId }.values.sortedByDescending { rows -> rows.sumOf { it.minutes } }
        sb.append("""<div class="shelf">""")
        for (rows in groups) {
            val id = rows.first().gameId
            val game = games[id]
            val name = game?.name ?: "Unknown game"
            val href = game?.let { GameKey.href(it) }
            val platforms = rows.map { it.platform }.distinct()
            val minutes = rows.sumOf { it.minutes }
            val time = when {
                rows.none { it.known } -> "Time unknown"
                rows.any { !it.known } -> Fmt.minutes(minutes) + " + ?"
                else -> Fmt.minutes(minutes)
            }
            if (href != null) sb.append("""<a class="cover" href="${esc(href)}">""") else sb.append("""<div class="cover">""")
            sb.append("""<span class="jacket">""")
            Html.tile(sb, name, platforms.first(), art = data.art[id]?.tile, attention = data.art[id]?.attention)
            if (game?.manualPerfect == true || AchView.perfect(data.ach[id])) sb.append("""<span class="seal gold">${PERFECT}100%</span>""")
            else if (finished(data, id)) {
                val collection = !data.story[id]?.campaigns.isNullOrEmpty()
                val icon = if (collection) COLLECTION else FINISHED
                sb.append("""<span class="seal">${icon}Completed</span>""")
            }
            sb.append("</span><b>").append(esc(name)).append("</b><span class=\"duration\">")
            for (p in platforms) {
                val label = esc(Fmt.platform(p, id in both))
                val icon = PlatformIcons.use(p)
                if (icon.isEmpty()) sb.append(label).append(' ')
                else sb.append("""<span class="${Html.pcls(p)}" role="img" title="$label" aria-label="$label">$icon</span>""")
            }
            sb.append(esc(time)).append("</span>").append(if (href != null) "</a>" else "</div>")
        }
        sb.append("</div>")
    }

    const val JS = """
(function(){
  var toggle=document.querySelector('.week-toggle'),buttons=toggle.querySelectorAll('button');
  function select(id){
    buttons.forEach(function(b){
      var key=b.getAttribute('aria-controls');
      b.setAttribute('aria-pressed',key===id);
      document.getElementById(key).hidden=key!==id;
    });
  }
  buttons.forEach(function(b){
    b.onclick=function(){select(b.getAttribute('aria-controls'));};
  });
  toggle.hidden=false;
  select(location.hash==='#last-week'?'last-week':'this-week');
  function follow(){
    var id=location.hash.slice(1);
    if(id==='sources')openSources();
    if(id.indexOf('games?')===0)document.getElementById('games').scrollIntoView();
    if(id==='last-week'||id==='this-week'){
      select(id);
      toggle.parentElement.scrollIntoView();
    }
  }
  function openSources(){
    var sources=document.getElementById('sources');
    if(sources.tagName==='DETAILS')sources.open=true;
  }
  document.querySelector('.sync').addEventListener('click',openSources);
  document.querySelectorAll('[data-filter]').forEach(function(link){
    if(link.dataset.filter==='w=f'&&!document.getElementById('gw'))return;
    link.href='#games?'+link.dataset.filter;
    link.addEventListener('click',function(e){
      if(!e.metaKey&&!e.ctrlKey&&!e.shiftKey)document.getElementById('games').scrollIntoView();
    });
  });
  document.querySelector('.hero a[href="#this-week"]').addEventListener('click',function(){select('this-week')});
  follow();
  window.addEventListener('hashchange',follow);
})();
"""

    const val CSS = """
.report{padding:0 0 40px;--pad:4%}
.report>section,.report>.weekly,.report>footer,.report>.quietsrc,.report>.banner,.report>.hero{margin-left:var(--pad);margin-right:var(--pad)}
.report>.hero{grid-template-columns:1.1fr 1.3fr 1fr 1fr;gap:0;margin-top:8px;margin-bottom:0;padding:14px 0 26px}
.report>.hero .stat,#heat,.report>section:not(#resolve):not(#sources),.weekly section,.report .gc{border:0;border-radius:0;box-shadow:none;background:none;padding:0}
.report>.hero .stat{gap:6px;padding:0 12px 0 clamp(14px,2.4vw,30px);border-left:1px solid var(--border)}
.report>.hero .stat:first-child{padding-left:0;grid-column:auto;border:0}
.report>.hero .stat:last-child{padding-right:0}
.report>.hero .stat strong{font-size:clamp(1.24rem,2.6vw,1.87rem);letter-spacing:-.6px;font-weight:700}
.report>.hero .stat span{font-size:.76rem}
.trend{white-space:nowrap;font-weight:600}
.trend.up{color:var(--ok)}.trend.down{color:var(--bad)}
@media(prefers-color-scheme:dark){.trend.up{color:#7eddb6}.trend.down{color:#ff94a1}}
.report>.hero .stat .metric-icon,.completed .muted,.completed .perfect,.seal{display:flex;align-items:center;gap:6px}
.report>.hero .stat>span:first-child{font-weight:500;font-size:.83rem}
.report>.hero .stat svg,.seal svg{width:17px;height:16px;flex:none;color:var(--accent)}
.report>.hero .stat .perfect svg{color:var(--gold)}
.report .hero .stat a{display:flex;flex-direction:column;gap:6px;text-decoration:none;color:inherit}
.report .hero .stat a:hover strong{color:var(--accent)}
.report .hero .completed a.perfect{flex-direction:row;font-size:.77rem;color:var(--gold);align-items:center}
.report .hero .completed a.perfect:hover{text-decoration:underline}
.report .hero .completed .muted{font-size:.83rem}
.metric-icon svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.report .stat.plat .bar{height:5px;margin-top:4px}
.weekly,.report>#activity,.report>#games{border-top:1px solid var(--border)!important;padding:24px 0!important;margin-top:0;margin-bottom:0}
.report h2{font-size:clamp(1.2rem,2.5vw,1.52rem);letter-spacing:-.5px;font-weight:700}
.weekhead{display:flex;align-items:center;justify-content:space-between;gap:8px}
.weekhead h2{margin:0}
.week-toggle{display:flex;gap:3px;border-radius:32px;background:var(--raised);padding:4px}
.week-toggle button{border:0;border-radius:24px;background:none;color:var(--muted);font-size:.77rem;padding:8px 14px}
.week-toggle button[aria-pressed=true]{background:#714dd6;color:white}
.weekly section{margin:0}
.weekly section h2{font-size:.88rem;letter-spacing:0;margin:8px 0 14px}
.weekly:has(.week-toggle:not([hidden])) section h2{font-size:0;gap:0;color:var(--muted)}
.weekly section h2 .sub,.weekly section h2 .total{font-size:.8rem;font-weight:400;margin:0}
.weekly section h2 .total:before{content:" · ";white-space:pre}
.shelf{display:flex;gap:2.3%;overflow-x:auto;scroll-snap-type:x proximity;padding:3px 0 8px;scrollbar-width:thin;scrollbar-color:var(--border) transparent}
.cover{flex:0 0 18.16%;min-width:0;scroll-snap-align:start;text-decoration:none;color:var(--text)}
.cover:focus-visible{outline-offset:-2px}
.jacket{display:block;position:relative;margin-bottom:14px}
.jacket .tile{width:100%;height:auto;aspect-ratio:2/3;border-radius:14px;font-size:1.7rem}
.cover:hover b{color:var(--accent)}
.seal{position:absolute;left:50%;bottom:0;transform:translate(-50%,35%);background:white;color:#18171e;border-radius:20px;box-shadow:0 2px 6px #0004;padding:3px 8px;font-size:clamp(.53rem,1.2vw,.66rem);text-transform:uppercase;font-weight:800;gap:4px}
.seal.gold{background:#ffce72}.seal svg,.gbadge svg{width:15px;height:13px;color:inherit}
.cover>b{display:block;text-overflow:ellipsis;overflow:hidden;white-space:nowrap;font-size:.93rem}
.duration{display:flex;align-items:center;flex-wrap:wrap;gap:4px 6px;color:var(--muted);font-size:.84rem;margin-top:4px}
.duration .ci{display:block;fill:var(--pf,var(--accent));width:16px;height:16px}.duration .pw{width:26px}
.breakdown{margin-top:10px}.breakdown summary{font-weight:600}.breakdown[open] summary{margin-bottom:16px}
#heat{position:relative;gap:10px}
#heat>.muted:first-child{font-size:.84rem}
.hm-y i{border-radius:3px}.hm-y,.hm-m{gap:clamp(1px,.32vw,4px)}
.report .glist{display:block}
.report .gc{border-top:1px solid var(--border);padding:13px 0;align-items:center}
.report .gc .tile{width:42px;height:62px;border-radius:7px}
.report .gb{display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:center;gap:5px 10px}
.report .gh{display:contents}.report .gt{grid-area:1/2/3/3}
.report .gbadge,.report .gm{grid-column:1;margin:0}
.report .gb>.bar{grid-column:1/-1;height:5px;margin:2px 0}
.report .gm:not([open])+.bar{display:none}
.report .guide{margin-top:14px}
.report .gc .gbadge{display:flex;align-items:center;flex-wrap:wrap;gap:5px}
.report .gc .gbadge .sty{margin:0}
@media(min-width:661px){
 .report .gb{grid-template-columns:minmax(0,1fr) auto auto}
 .report .gt{grid-area:1/3/3/4;min-width:84px}
 .report .gbadge{grid-area:1/2/3/3}
 .report .gm[open]{grid-column:1/-1;grid-row:3}
}
.report .gname{font-size:.96rem}
.report .gm summary{display:flex;align-items:center;flex-wrap:wrap;list-style:none;color:var(--muted);font-size:.8rem}
.report .gm summary::-webkit-details-marker{display:none}
.report .gm summary:after{content:"›";transform:rotate(90deg);margin-left:7px}
.report .gm[open] summary:after{transform:rotate(-90deg)}
.report .gm .ci{width:15px;height:15px;vertical-align:-3px;fill:var(--pf,var(--accent));margin-right:5px}
.report .gm .pw{width:25px}
.report #all{display:block;margin:16px auto;background:none;border:0;color:var(--accent)}
.report .fstat{margin:0}.report .fx{display:grid;grid-template-columns:1fr auto;align-items:baseline}
.quick,.fx:has(#gfd[open]) #gfd{grid-column:1/-1}
.fstat{justify-self:end}
.report .gc .sty,.report .gc .ach.done{gap:4px;border:0;color:#18171e;background:white;text-transform:uppercase;font-weight:750;font-size:.65rem}
.report .gc .ach.done{background:#ffce72}.report .gc .ach.partial{font-weight:500}
@media(max-width:660px){
 .report>.hero{grid-template-columns:1fr 1fr;row-gap:18px;padding-top:0}
 .report>.hero .stat:nth-child(3){padding-left:0;border:0}
 .report>.hero .stat span{font-size:.71rem}
 .report>.hero .stat>span:first-child{font-size:.79rem}
 .shelf{gap:13px}.cover{flex-basis:max(106px,35%)}.cover>b{font-size:.84rem}
 .jacket .tile{border-radius:12px}
 .week-toggle button{padding:8px 10px;font-size:.72rem}
 .hm-y i{border-radius:1px}
 .report .gt{white-space:normal;max-width:100px;font-size:.86rem}
 .report .gm[open]{grid-column:1/-1;grid-row:3}
}
@media print{.week-toggle{display:none}.weekly section[hidden]{display:block!important}.shelf{flex-wrap:wrap}}
"""
}
