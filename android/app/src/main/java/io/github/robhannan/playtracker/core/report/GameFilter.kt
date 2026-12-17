package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.LocalDate

/**
 * Sorting and filtering of the Games list, all in the browser (no request, no re-render). The server renders each card once with a few short
 * data attributes ([attrs]); the controls ([controls]) and the script ([JS]) work on those. State lives in the URL hash
 * (`#games?sort=total&dir=desc&p=ps5,switch2&c=done&t=10-50&s=30d&q=zelda`), never in storage, and the access token is not in the URL.
 * Without JS the controls stay hidden and the list is in its default order.
 *
 * Card attributes (a missing one means none/zero): `p` platform ids, space separated; `t` total minutes (lifetime + tracked); `k` tracked minutes;
 * `l` last played (date); `f` first played (date); `d` play days (summed over platforms); `a` best achievement percent; `c` completion: `1` = at least
 * one source with achievement data is completed, `0` = has achievement data, none completed; no `c` = no achievement data. `z` = every distinct list is complete.
 * `u` = `1` when the game's play time is **unknown** on every platform (not zero: such games sort last by total in both directions, match no playtime
 * range and only the "Unknown" option); `x` = `1` when `l`/`f` are approximate, taken from the first and last achievement unlock because nothing was
 * tracked (Xbox titles of unknown time; see `XboxDates`).
 * IGDB details (stored with the game, read in one query for the whole list): `w` story state (`f` finished, `n` not finished, `x` no story; no `w` = not known) and `e` the day the story was finished (`YYYY-MM-DD`, finished games with a known date only);
 * `g` genre tokens ([IgdbView.slug]), space separated; `r` first release date
 * (`YYYY-MM-DD`); a game without them has neither attribute, matches no genre and sorts last by release date.
 * Links ([missing]): `o` the links the game lacks, space separated: `s` no SteamGridDB match (choosing the platform art counts as linked), `i` no IGDB match,
 * `a` a match needs the user's pick (the tile's warning badge); no `o` = nothing missing. The "Metadata error" filter is shown only when some game lacks one.
 */
internal object GameFilter {
    internal val ORDER = listOf("ps5", "ps4", "switch2", "switch", "xbox", "steam", "pc", "deck", "mac", "android")

    /** The ` data-p=".." data-t=".."` run for one game's card; [totals] are all its platform totals. */
    fun attrs(sb: StringBuilder, totals: List<ReportTotal>, last: String?, ach: List<AchRow>?, igdb: IgdbBrief? = null, story: StoryBrief? = null, zone: java.time.ZoneId = io.github.robhannan.playtracker.core.derive.Totals.LONDON) {
        if (story != null && story.state != StoryState.UNKNOWN) {
            sb.append(" data-w=\"").append(when (story.state) { StoryState.FINISHED -> "f"; StoryState.NOT_FINISHED -> "n"; else -> "x" }).append('"')
            if (story.state == StoryState.FINISHED) StoryView.day(story.finishedAt, zone)?.let { sb.append(" data-e=\"").append(it).append('"') }
        }
        if (igdb != null) {
            val g = igdb.genres.map(IgdbView::slug).filter { it.isNotEmpty() }.distinct()
            if (g.isNotEmpty()) sb.append(" data-g=\"").append(esc(g.joinToString(" "))).append('"')
            if (igdb.released != null) sb.append(" data-r=\"").append(esc(igdb.released)).append('"')
        }
        if (totals.isNotEmpty()) sb.append(" data-p=\"").append(esc(totals.joinToString(" ") { it.platform })).append('"')
        val tracked = totals.sumOf { it.trackedMinutes }
        val total = totals.sumOf { it.lifetimeMinutes ?: 0 } + tracked
        if (total > 0) sb.append(" data-t=\"").append(total).append('"')
        if (tracked > 0) sb.append(" data-k=\"").append(tracked).append('"')
        last?.let { sb.append(" data-l=\"").append(esc(it)).append('"') }
        totals.flatMap { listOfNotNull(it.firstPlayed, it.trackedSince) }.map { it.take(10) }.filter { it.length == 10 }.minOrNull()
            ?.let { sb.append(" data-f=\"").append(esc(it)).append('"') }
            ?: AchView.span(ach)?.let { sb.append(" data-f=\"").append(it.first).append('"') }
        val span = if (last == null) AchView.span(ach, zone) else null
        if (Fmt.allUnknown(totals)) sb.append(" data-u=\"1\"")
        if (span != null) sb.append(" data-l=\"").append(span.last).append("\" data-x=\"1\"")
        val days = totals.sumOf { it.trackedDays }
        if (days > 0) sb.append(" data-d=\"").append(days).append('"')
        if (!ach.isNullOrEmpty()) {
            val lists = AchView.distinctLists(ach)
            if (lists.all { it.completed }) sb.append(" data-z=\"1\"")
            sb.append(" data-a=\"").append(lists.maxOf { if (it.completed) 100 else it.percent }).append("\" data-c=\"").append(if (lists.any { it.completed }) 1 else 0).append('"')
        }
    }

    /** Link tokens for the `o` attribute, in [LINKS] order: what [art] (null: nothing stored) is missing. */
    fun missing(art: GameArt?): List<String> = listOfNotNull(
        "s".takeIf { art?.sgdb == null },
        "i".takeIf { art?.igdb != true },
        "a".takeIf { art?.attention != null },
    )

    private val LINKS = listOf("s" to "No SteamGridDB", "i" to "No IGDB", "a" to "Needs a pick")

    /** Thresholds the script compares dates against, as attributes of the list. */
    fun listAttrs(sb: StringBuilder, today: LocalDate) {
        sb.append(" data-y=\"").append(today.year).append("-01-01\" data-m=\"").append(today.minusDays(30)).append('"')
    }

    /** One toggle per platform id present (a single "PC" unless both the Steam and Xbox PC platforms exist). */
    private fun chips(sb: StringBuilder, present: Set<String>) {
        val both = Fmt.pcBoth(present)
        sb.append("<div class=\"pfs\" role=\"group\" aria-label=\"Platforms\">")
        for (p in ORDER.filter { it in present } + present.filter { it !in ORDER }.sorted())
            sb.append("<button type=\"button\" class=\"pf\" aria-pressed=\"false\" data-p=\"").append(esc(p)).append("\"><i class=\"d ").append(Html.pcls(p)).append("\"></i>")
                .append(esc(Fmt.platform(p, both))).append("</button>")
        sb.append("</div>")
    }

    private fun select(sb: StringBuilder, id: String, label: String, opts: List<Pair<String, String>>) {
        sb.append("<label class=\"fl\"><span>").append(label).append("</span><select id=\"").append(id).append("\">")
        for ((v, t) in opts) sb.append("<option value=\"").append(v).append("\">").append(t).append("</option>")
        sb.append("</select></label>")
    }

    /** Controls for sorting and for the platform, completion, playtime and played filters, a count and a reset; hidden until the script runs. */
    fun controls(sb: StringBuilder, platforms: Set<String>, genres: List<Pair<String, String>> = emptyList(), release: Boolean = false, story: Boolean = false, links: Set<String> = emptySet()) {
        sb.append("""<div class="fx" id="gfx" hidden><div class="quick">
            <label class="search"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="M15 15L21 21"/></svg>
            <input id="q" type="search" placeholder="Search games" aria-label="Search games" autocomplete="off"></label>""")
        val choices = ORDER.filter { it in platforms } + platforms.filter { it !in ORDER }.sorted()
        val both = Fmt.pcBoth(platforms)
        select(sb, "device", "Platform", listOf("" to "All platforms") + choices.map { esc(it) to esc(Fmt.platform(it, both)) })
        if (story) select(sb, "gw", "Story", listOf("" to "All games", "f" to "Completed", "n" to "Not completed", "x" to "No story", "u" to "Not known"))
        select(sb, "gs", "Sort", listOf("last" to "Last played", "total" to "Total playtime", "tracked" to "Tracked playtime", "name" to "Name A–Z",
            "ach" to "Achievement progress", "first" to "First played", "days" to "Days played") + (if (release) listOf("release" to "Release date") else emptyList()) + (if (story) listOf("story" to "Completed (story)") else emptyList()))
        sb.append("""</div><details id="gfd"><summary>More filters<span id="gfn"></span></summary><div class="frow">""")
        sb.append("<button type=\"button\" id=\"gd\" class=\"quiet\"></button>")
        select(sb, "gc", "Achievements", listOf("" to "All", "perfect" to "100% on all lists", "done" to "100% on any list or by hand", "prog" to "In progress", "has" to "Has achievements", "none" to "No achievement data"))
        select(sb, "gt", "Playtime", listOf("" to "Any", "0-1" to "&lt; 1 h", "1-10" to "1–10 h", "10-50" to "10–50 h", "50-100" to "50–100 h", "100-" to "100 h+", "unk" to "Unknown"))
        select(sb, "gp", "Played", listOf("" to "Any time", "year" to "This year", "30d" to "Last 30 days", "never" to "Never tracked"))
        if (genres.isNotEmpty()) select(sb, "gg", "Genre", listOf("" to "All") + genres.map { it.first to esc(it.second) })
        if (links.isNotEmpty()) select(sb, "gl", "Metadata error", listOf("" to "All", "any" to "Missing any") + LINKS.filter { it.first in links })
        sb.append("</div>")
        if (platforms.isNotEmpty()) chips(sb, platforms)
        sb.append("</details>")
        sb.append("<p class=\"fstat small muted\"><span id=\"gcount\" role=\"status\" aria-live=\"polite\"></span> <button type=\"button\" id=\"grs\" class=\"quiet link\" hidden>Reset</button></p></div>")
    }

    /** Shown by the script when nothing matches (outside the list so the cards stay its only children). */
    const val EMPTY = "<p class=\"muted\" id=\"gempty\" hidden>No games match. <button type=\"button\" class=\"quiet link\" data-gr=\"1\">Reset filters</button></p>"

    const val CSS = """
.fx{margin:10px 0 12px}
.quick,.frow{display:flex;align-items:end;gap:9px;flex-wrap:wrap}
.quick label,.frow .fl{flex:1 1 130px;min-width:0}
.quick .search{position:relative;flex:2 1 170px}
.search svg{position:absolute;left:13px;top:11px;width:16px;height:16px;fill:none;stroke:var(--muted);stroke-width:2;pointer-events:none}
#q,.fl select{border:1px solid transparent;border-radius:22px;background-color:var(--raised);height:38px;font-size:.84rem;width:100%;color:var(--text)}
#q{padding-left:36px}
#q::placeholder{color:var(--muted)}
.fl{position:relative;display:flex;flex-direction:column;gap:4px;color:var(--muted);font-size:.75rem}
.fl select{appearance:none;-webkit-appearance:none;padding:0 34px 0 14px;flex:none;text-overflow:ellipsis}
.fl:after{content:"";position:absolute;right:16px;bottom:17px;width:6px;height:6px;border:solid currentColor;border-width:0 1.7px 1.7px 0;transform:rotate(45deg);pointer-events:none}
.quick .fl span{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
#gfd{margin-top:10px}#gfd>summary{font-weight:500;padding:4px 0}#gfd[open]>summary{margin-bottom:6px}
#gd{height:38px;border-radius:22px}
@media(max-width:710px){
 .quick,.frow{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
 .quick label:last-child{grid-area:1/2}
 .quick label:nth-child(2):nth-last-child(2){grid-column:1/-1}
 .fl select{font-size:.77rem;padding:0 30px 0 11px}
 .fl:after{right:13px}
 #q{font-size:.79rem;padding:0 5px 0 32px}
 .search svg{left:10px}
}
@media(forced-colors:active){.fl:after{display:none}.fl select{appearance:auto}}
.pfs{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0 2px}
button.pf{display:inline-flex;align-items:center;gap:6px;font-size:.8rem;font-weight:500;padding:3px 10px;border-radius:999px;background:transparent;color:var(--text);border:1px solid var(--border)}
button.pf[aria-pressed=true]{border-color:var(--accent);background:var(--accent-bg);color:var(--accent)}
button.link{border:0;padding:0 2px;font-weight:500;text-decoration:underline}.fstat{margin:6px 0 0}

@media print{.fx{display:none}}
"""

    const val JS = """
var gfd=document.getElementById('gfd'),gfn=document.getElementById('gfn'),gs=document.getElementById('gs'),gd=document.getElementById('gd'),gc=document.getElementById('gc'),gt=document.getElementById('gt'),gp=document.getElementById('gp'),gg=document.getElementById('gg'),gw=document.getElementById('gw'),gl=document.getElementById('gl'),fx=document.getElementById('gfx');
if(q&&t&&fx){
var device=document.getElementById('device'),multi=document.createElement('option');
multi.textContent='Multiple platforms';multi.disabled=true;
device.addEventListener('change',function(){
 pf.forEach(function(b){b.setAttribute('aria-pressed',b.dataset.p===device.value);});
 apply(true);
});
var DD={name:'asc'},cur='last:desc',sd='desc',pf=[].slice.call(fx.querySelectorAll('button.pf')),cnt=document.getElementById('gcount'),rs=document.getElementById('grs'),em=document.getElementById('gempty'),all=document.getElementById('all');
// el is the DOM element. e is the story completion day used by the sort.
var cards=[].map.call(t.children,function(e){var d=e.dataset;return {el:e,n:d.n,z:d.z,manual:d.perfect==='1',p:' '+(d.p||'')+' ',t:+d.t||0,k:+d.k||0,l:d.l||'',f:d.f||'',a:d.a===undefined?-1:+d.a,c:d.c===undefined?'':d.c,d:+d.d||0,u:d.u==='1',g:' '+(d.g||'')+' ',r:d.r||'',w:d.w||'',e:d.e||'',o:' '+(d.o||'')+' '};});
var FLD={last:'l',total:'t',tracked:'k',name:'n',ach:'a',first:'f',days:'d',release:'r',story:'e'};
function miss(c,f){return f==='l'||f==='f'||f==='r'||f==='e'?c[f]==='':f==='a'?c.a<0:f==='t'?c.u:false;}
function sortCards(key,dir){var f=FLD[key],m=dir==='asc'?1:-1;return cards.slice().sort(function(x,y){var mx=miss(x,f),my=miss(y,f);if(mx!==my)return mx?1:-1;var a=x[f],b=y[f];if(a!==b)return (a<b?-1:1)*m;if(key==='last'&&x.t!==y.t)return y.t-x.t;return x.n<y.n?-1:x.n>y.n?1:0;});}
function setSel(s,v){s.value=v;if(s.selectedIndex<0)s.selectedIndex=0;}
function setDir(d){sd=d;gd.textContent=d==='asc'?'↑ Asc':'↓ Desc';gd.setAttribute('aria-label','Sort direction: '+(d==='asc'?'ascending':'descending')+'. Press to reverse.');}
function picked(){return pf.filter(function(b){return b.getAttribute('aria-pressed')==='true';}).map(function(b){return b.dataset.p;});}
function fromHash(){var h=location.hash,o={};if(h.indexOf('#games?')===0)h.slice(7).split('&').forEach(function(kv){var i=kv.indexOf('=');if(i>0)o[kv.slice(0,i)]=kv.slice(i+1);});
var qq='';try{qq=decodeURIComponent(o.q||'');}catch(e){}
q.value=qq;setSel(gs,o.sort||'last');setDir(o.dir==='asc'||o.dir==='desc'?o.dir:(DD[gs.value]||'desc'));setSel(gc,o.c||'');setSel(gt,o.t||'');setSel(gp,o.s||'');if(gg)setSel(gg,o.g||'');if(gw)setSel(gw,o.w||'');if(gl)setSel(gl,o.o||'');
var ps=(o.p||'').split(',');pf.forEach(function(b){b.setAttribute('aria-pressed',ps.indexOf(b.dataset.p)>=0?'true':'false');});if(ps.length>1||o.dir||o.c||o.t||o.s||o.g||o.o)gfd.open=true;}
function toHash(){var a=[],ps=picked();
if(q.value.trim())a.push('q='+encodeURIComponent(q.value.trim()));if(gs.value!=='last'||sd!=='desc'){a.push('sort='+gs.value);if(sd!==(DD[gs.value]||'desc'))a.push('dir='+sd);}
if(ps.length)a.push('p='+ps.join(','));if(gc.value)a.push('c='+gc.value);if(gt.value)a.push('t='+gt.value);if(gp.value)a.push('s='+gp.value);if(gg&&gg.value)a.push('g='+gg.value);if(gw&&gw.value)a.push('w='+gw.value);if(gl&&gl.value)a.push('o='+gl.value);return a.length?'#games?'+a.join('&'):'';}
function keep(c,ps,lo,hi){if(ps.length&&!ps.some(function(p){return c.p.indexOf(' '+p+' ')>=0;}))return false;var v=gc.value;
if(v==='perfect'&&c.z!=='1'||v==='done'&&!c.manual&&c.c!=='1'||v==='prog'&&c.c!=='0'||v==='has'&&c.c===''||v==='none'&&c.c!=='')return false;
if(gt.value==='unk'){if(!c.u)return false;}else if(gt.value&&(c.u||c.t<lo||c.t>=hi))return false;if(gg&&gg.value&&c.g.indexOf(' '+gg.value+' ')<0)return false;if(gw&&gw.value&&(c.w||'u')!==gw.value)return false;if(gl&&gl.value&&(gl.value==='any'?c.o===' ':c.o.indexOf(' '+gl.value+' ')<0))return false;v=gp.value;
if(v==='year'&&c.l<t.dataset.y||v==='30d'&&c.l<t.dataset.m||v==='never'&&c.k>0)return false;return true;}
function apply(write){var s=q.value.trim().toLowerCase(),ps=picked(),r=gt.value.split('-'),lo=r[0]&&gt.value!=='unk'?r[0]*60:0,hi=gt.value&&r[1]?r[1]*60:Infinity;
var gv=gg?gg.value:'',wv=gw?gw.value:'',lv=gl?gl.value:'',active=!!(s||ps.length||gc.value||gt.value||gp.value||gv||wv||lv),n=0,want=gs.value+':'+sd;
if(ps.length>1){device.appendChild(multi);multi.selected=true;}
else{multi.remove();device.value=ps[0]||'';}
if(want!==cur){var fr=document.createDocumentFragment();sortCards(gs.value,sd).forEach(function(c){fr.appendChild(c.el);});t.appendChild(fr);cur=want;}
cards.forEach(function(c){var ok=(!s||c.n.indexOf(s)>=0)&&keep(c,ps,lo,hi);if(ok)n++;if(c.el.hidden===ok)c.el.hidden=!ok;});
t.classList.toggle('all',active||!!(all&&all.getAttribute('aria-expanded')==='true'));
var k=(ps.length>1?1:0)+(gc.value?1:0)+(gt.value?1:0)+(gp.value?1:0)+(gv?1:0)+(lv?1:0)+(sd!==(DD[gs.value]||'desc')?1:0);gfn.textContent=k?' · '+k+' on':'';
cnt.textContent=active?n+' of '+cards.length+' games':cards.length+' games';em.hidden=n>0;rs.hidden=!active&&want==='last:desc';
if(all)all.hidden=active;
if(write){var h=toHash();try{history.replaceState(null,'',h||location.pathname+location.search);}catch(e){location.hash=h;}}}
gfx=function(){apply(false);};
if(all)t.classList.add('compact');
fx.hidden=false;fromHash();apply(false);
q.addEventListener('input',function(){apply(true);});
gs.addEventListener('change',function(){setDir(DD[gs.value]||'desc');apply(true);});
[gc,gt,gp,gg,gw,gl].forEach(function(s){if(!s)return;s.addEventListener('change',function(){apply(true);});});
gd.addEventListener('click',function(){setDir(sd==='asc'?'desc':'asc');apply(true);});
fx.addEventListener('click',function(e){var b=e.target.closest('button.pf');if(!b)return;b.setAttribute('aria-pressed',b.getAttribute('aria-pressed')==='true'?'false':'true');apply(true);});
document.getElementById('games').addEventListener('click',function(e){if(!e.target.closest('#grs,[data-gr]'))return;q.value='';setSel(gs,'last');setDir('desc');setSel(gc,'');setSel(gt,'');setSel(gp,'');if(gg)setSel(gg,'');if(gw)setSel(gw,'');if(gl)setSel(gl,'');pf.forEach(function(b){b.setAttribute('aria-pressed','false');});apply(true);});
window.addEventListener('hashchange',function(){fromHash();apply(false);});
}
"""
}
