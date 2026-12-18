package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.LocalDate

/** The poster, game identity and shortcuts above the detailed report. */
internal object GameHeader {
    private fun icon(path: String) = """<svg aria-hidden="true" viewBox="0 0 24 24"><path d="$path"/></svg>"""

    val clock = icon("M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2")
    val calendar = icon("M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2ZM7 3v4M17 3v4M3 10h18")
    private val cup = icon("M6 3h12v6a6 6 0 0 1-12 0ZM6 5H2q0 7 5 7M18 5h4q0 7-5 7M12 15v5M8 21h8")
    private val history = icon("M3 4v6h6M3 10a9 9 0 1 1 2 8M12 7v5l3 2")
    private val bookmark = icon("M5 21V4q0-1 1-1h12q1 0 1 1v17l-7-4Z")
    private val video = icon("M2 12Q2 5 5 5Q12 4 19 5Q22 5 22 12T19 19Q12 20 5 19Q2 19 2 12ZM10 9v6l5-3Z")
    private val star = icon("M12 2l3.2 6.5 7.2 1-5.2 5.1 1.2 7.1L12 18.3l-6.4 3.4 1.2-7.1-5.2-5.1 7.2-1Z")
    private val heart = icon("M12 21S2 15 2 8.5C2 3 8 1 12 6 16 1 22 3 22 8.5 22 15 12 21 12 21Z")
    private val share = icon("M8 11 16 6M8 13l8 5M8 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0M22 5a3 3 0 1 1-6 0 3 3 0 1 1 6 0M22 19a3 3 0 1 1-6 0 3 3 0 1 1 6 0")

    fun render(sb: StringBuilder, d: GameDetail, platform: String, platforms: List<String>, time: String, last: LocalDate?) {
        val g = d.game
        val art = d.art
        val bd = art?.backdrop
        val logo = art?.logo
        val all = AchView.distinctLists(d.ach)
        val lists = all.filter { it.source != io.github.robhannan.playtracker.core.goals.Goals.SOURCE }
        val goals = d.goals
        val info = d.igdb?.info
        val key = GameKey.linkKey(g)?.let { Html.keyStr(it) }.orEmpty()
        sb.append("""<div class="gamehead" data-key="${esc(key)}">""")
        if (bd != null) {
            sb.append("""<img class="bdimg" src="${esc(bd.src)}" width="${bd.width}" height="${bd.height}" alt="" aria-hidden="true"""")
                .append(Html.imgAttrs(Html.ON_ERROR_DROP)).append(">")
        }
        sb.append("""<nav class="crumbs" aria-label="Game">${Html.BACK}${BuildConfig.PLAYD_LOGO}<button id="share" aria-label="Share game">$share<span>Share</span></button></nav>""")
        sb.append("<section class=\"band ").append(Html.pcls(platform)).append(if (bd != null || logo != null) " hasbd" else "").append("\">")
        sb.append("""<div class="poster">""")
        Html.tile(sb, g.name, platform, big = true, art = art?.tile, attention = art?.attention)
        if (g.manualPerfect) {
            sb.append("""<a class="seal perfect" href="#perfectctl" title="Marked by hand">${BuildConfig.PLAYD_TROPHY}100%</a>""")
        } else if (all.any { it.completed }) {
            sb.append("""<a class="seal perfect" href="${if (lists.any { it.completed }) "#achievements" else "#goals"}">${BuildConfig.PLAYD_TROPHY}100%</a>""")
        } else if (d.story?.result?.state == StoryState.FINISHED) {
            val icon = if (d.story.isCollection) Overview.COLLECTION else Overview.FINISHED
            sb.append("""<a class="seal" href="${if (goals?.story.isNullOrEmpty()) "#story" else "#goals"}">${icon}Completed</a>""")
        }
        sb.append("""</div><div class="bt">""")
        if (logo != null) {
            val w = minOf(280, logo.width, maxOf(1, logo.width * 90 / maxOf(logo.height, 1)))
            val h = maxOf(1, Math.round(w.toDouble() * logo.height / maxOf(logo.width, 1)).toInt())
            sb.append("""<h1 class="logoh"><img class="logo" src="${esc(logo.src)}" width="$w" height="$h"""")
                .append(Html.imgAttrs(Html.ON_ERROR_LOGO)).append(" alt=\"").append(esc(g.name)).append("\"></h1>")
        } else sb.append("<h1>").append(esc(g.name)).append("</h1>")
        if (info != null) {
            if (info.developers.isNotEmpty()) sb.append("<p>Developed by <b>").append(esc(info.developers.joinToString(", "))).append("</b></p>")
            val meta = listOfNotNull(info.releaseDate?.year?.toString()) + info.genres.take(2)
            if (meta.isNotEmpty()) sb.append("<p>").append(esc(meta.joinToString(" · "))).append("</p>")
        }
        if (platforms.isNotEmpty()) {
            sb.append("""<a class="devices" href="#platforms">""")
            for (p in platforms) sb.append(PlatformIcons.use(p))
            sb.append(if (platforms.size == 1) esc(Fmt.platform(platforms.first())) else "${platforms.size} platforms").append("</a>")
        }
        sb.append("""<div class="metrics"><span><small>Playtime</small>$clock${esc(time)}</span>""")
        if (last != null) sb.append("""<span><small>Last played</small>$calendar${esc(Fmt.dateLabel(last))}</span>""")
        if (lists.isNotEmpty()) {
            val total = lists.singleOrNull()?.total?.let { " / $it" }.orEmpty()
            sb.append("""<a href="#achievements"><small>Achievements</small>$cup${lists.sumOf { it.earned }}$total</a>""")
        }
        if (goals != null) sb.append("""<a href="#goals"><small>Goals</small>$cup${goals.done} / ${goals.goals.size}</a>""")
        sb.append("""</div><div class="tools"><a href="#history">$history Play history</a>""")
        preference(sb, "bookmark", "Bookmark", bookmark)
        info?.trailers?.firstOrNull()?.let {
            sb.append("""<a aria-label="Watch trailer" title="Watch trailer" href="https://www.youtube.com/watch?v=${esc(it.videoId)}" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">$video</a>""")
        }
        sb.append("""<details class="more"><summary aria-label="More actions">•••</summary><div>""")
        if (g.keys.isNotEmpty()) sb.append("""<a href="#storyctl">Edit story completion</a><a href="#perfectctl">Edit 100% completion</a><a href="#goalsctl">${if (goals == null) "Track goals" else "Edit goals"}</a>""")
        sb.append("""<a href="#art">Change artwork</a><a href="#igdb">Match game details</a><a href="#keys">Manage linked platforms</a><a href="#platform-facts">View source data</a></div></details></div></div>""")
        sb.append("""<div class="rating" role="group" aria-label="Your rating and favourite">""")
        for (n in 1..5) preference(sb, "rating", "Rate $n out of 5", star, n)
        preference(sb, "favourite", "Favourite", heart)
        sb.append("</div>")
        IgdbView.summary(sb, info)
        sb.append("""</section><div class="feedback" role="status"></div></div>""")
    }

    private fun preference(sb: StringBuilder, name: String, label: String, icon: String, value: Int = 1) {
        sb.append("""<button data-pref="$name" value="$value" aria-label="$label" title="$label (this browser)" aria-pressed="false">$icon</button>""")
    }

    // Browser preferences are keyed by a stable source key, never the rebuilt numeric game id.
    const val JS = """
(function(){
  var head=document.querySelector('.gamehead'), menu=head.querySelector('.more');
  var message=head.querySelector('.feedback');
  function closeMenu(){menu.open=false}
  document.addEventListener('click',function(e){
    if(!menu.contains(e.target))closeMenu();
  });
  menu.addEventListener('keydown',function(e){
    if(e.key==='Escape'){closeMenu();menu.querySelector('summary').focus()}
  });
  menu.addEventListener('click',function(e){
    var link=e.target.closest('a');
    if(!link)return;
    var target=document.getElementById(link.hash.slice(1));
    if(!target)return;
    if(target.closest('#advanced'))document.getElementById('advanced').open=true;
    closeMenu();
  });
  // Share the game name only. The report URL is private and may include sign-in parameters.
  document.getElementById('share').onclick=function(){
    var heading=head.querySelector('h1');
    var title=heading.querySelector('img')?.alt||heading.textContent;
    if(navigator.share)navigator.share({text:title}).catch(function(e){
      if(e.name!=='AbortError')window.prompt('Copy game title',title);
    });
    else window.prompt('Copy game title',title);
  };
  var buttons=head.querySelectorAll('[data-pref]');
  function display(pref,n){
    buttons.forEach(function(b){
      if(b.dataset.pref===pref)b.setAttribute('aria-pressed',Number(b.value)<=n);
    });
  }
  buttons.forEach(function(b){
    var pref=b.dataset.pref, key='playd:'+pref+':'+head.dataset.key;
    try{b.setAttribute('aria-pressed',Number(b.value)<=Number(localStorage.getItem(key)))}catch(e){}
    b.onclick=function(){
      try{
        var n=localStorage.getItem(key)===b.value?0:Number(b.value);
        if(n)localStorage.setItem(key,n);else localStorage.removeItem(key);
        display(pref,n);
        message.textContent=n?'Saved in this browser.':'Removed from this browser.';
      }catch(e){message.textContent='Browser storage unavailable. Change not saved.'}
    };
  });
})();
"""

    const val CSS = """
.gamehead{position:relative;isolation:isolate;background:#16151a;color:#fff;--text:#fff;--muted:#c3bfcc;--accent:#b59cff;--btnfg:#18171e;border-radius:20px;margin-bottom:20px;padding:0 5% 28px}
.bdimg{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;border-radius:inherit;filter:blur(24px);clip-path:inset(0 round 20px);opacity:.32;z-index:-2}
.gamehead:before{content:"";position:absolute;inset:0;border-radius:inherit;z-index:-1;background:linear-gradient(#16151a44,#16151a)}
.crumbs{display:grid;grid-template-columns:1fr auto 1fr;align-items:center;padding:16px 0 24px}
.crumbs>svg{width:90px;height:auto}
.gamehead button,.gamehead .back,.tools a,.devices,.metrics a,.tools summary{border:0;background:none;color:inherit;text-decoration:none;display:inline-flex;align-items:center;justify-content:center;gap:7px;padding:0;min-height:38px}
.crumbs .back{justify-self:start}#share{justify-self:end}
.gamehead button:hover,.gamehead a:hover,.tools summary:hover{color:var(--accent)}
.band{display:grid;grid-template-columns:31% minmax(0,1fr);grid-template-rows:auto auto 1fr;column-gap:6%;background:none;border:0;padding:0;margin:0;box-shadow:none}
.poster{position:relative;grid-row:1/3;align-self:center}
.poster .tile.big{width:100%;height:auto;border-radius:20px;font-size:3rem;box-shadow:0 12px 36px #0005}
.poster .tile.art.big img{position:static;height:auto}
.poster .tile.big:not(.art),.poster .tile.na{aspect-ratio:1;max-width:150px;margin:auto}
.seal{position:absolute;left:50%;bottom:0;transform:translate(-50%,50%);display:flex;align-items:center;gap:5px;background:#fff;color:#18171e;font-size:11px;text-transform:uppercase;font-weight:800;letter-spacing:.35px;padding:4px 10px;border-radius:22px;text-decoration:none;box-shadow:0 3px 12px #0003}
.gamehead .seal:hover{color:#5135a4}.seal.perfect{background:#ffce68}.seal svg{width:18px;height:16px}
.bt{align-self:center;grid-area:1/2}
.band h1{font-size:clamp(1.6rem,3vw,2.3rem);line-height:1.16;margin:0 0 12px}
.logo{display:block;max-width:100%;height:auto;object-fit:contain;filter:drop-shadow(0 1px 5px #0009)}
/* Steam fallback logos can be black on transparent: a thin light outline and soft glow keep them readable without washing out their colours. */
.logo[src*=".steamstatic.com/"]{filter:drop-shadow(0 0 .7px #fffd) drop-shadow(0 0 5px #fff4) drop-shadow(0 1px 4px #0006)}
.band p{color:var(--muted);margin:3px 0}.band .sumw{line-height:1.5}.band b{color:#fff}
.band .devices{color:var(--accent);font-size:.73rem;letter-spacing:.5px;font-weight:700;text-transform:uppercase;flex-wrap:wrap}
.devices svg{width:17px;height:17px;fill:currentColor}.devices svg.pw{width:30px}
.metrics,.rating,.tools{display:flex;align-items:center}
.metrics{gap:12px 6%;margin:12px 0 22px;font-size:clamp(.94rem,2vw,1.28rem);font-weight:650;flex-wrap:wrap}
.metrics>*{display:inline-flex;gap:7px;align-items:center;position:relative;padding-top:21px}
.metrics a{padding-top:21px;min-width:6em;justify-content:flex-start}.metrics small{position:absolute;top:0;left:0;color:var(--muted);font-size:.76rem;font-weight:500}
.metrics svg,.tools svg,.rating svg,#share svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round;width:20px;height:20px;flex:none}
.metrics svg{color:var(--accent)}.metrics a svg{color:#ffce68}
.tools{max-width:368px;background:#ffffff12;border-radius:40px;padding:7px;justify-content:space-between}
.tools>a:first-child{background:#714dd6;border-radius:30px;width:48%;font-size:.86rem;font-weight:600;color:#fff}
.tools>a:first-child:hover{background:#825dea}
.tools>*{width:16%}.tools summary{width:100%;cursor:pointer;letter-spacing:2px}.tools summary::-webkit-details-marker{display:none}
.more{position:relative}.more>div{position:absolute;right:0;top:100%;z-index:2;background:#292730;border:1px solid #ffffff30;border-radius:14px;padding:6px;box-shadow:0 6px 20px #0006;width:228px}
.more a{display:flex;justify-content:flex-start;padding:0 10px;font-size:.88rem}
.rating{grid-area:3/1;justify-content:center;margin-top:18px;align-self:start}
.rating button{width:min(16%,38px)}
.gamehead [aria-pressed=true] svg{fill:currentColor}
[data-pref=favourite]{margin-left:4px}.gamehead [data-pref=favourite][aria-pressed=true]{color:#fc8198}
.band>.sum1,.band>.sumw{grid-area:2/2/4;margin:20px 0 0;align-self:start}
.feedback{text-align:center;font-size:.83rem;color:var(--muted)}
@media(max-width:700px){
 .gamehead{padding:0 4% 20px}.band{display:flex;flex-direction:column;text-align:center}
 .crumbs{padding:8px 0 12px}.crumbs>svg{width:72px}.crumbs .back,#share{font-size:0;gap:0;min-width:38px}
 .crumbs .back svg{width:22px;height:22px}
 .poster{width:min(78%,300px);margin-bottom:14px}.poster:has(.seal){margin-bottom:22px}
 .bt{width:100%}.band h1{font-size:1.5rem}.logo,.tools{margin:auto}
 .band p{font-size:.87rem}.metrics{justify-content:center;gap:10px 4%;margin:6px 0 16px;font-size:.88rem}
 .metrics svg{width:16px;height:16px}.metrics>*{gap:4px}
 .metrics a{justify-content:center;min-width:5.3em}
 .metrics small{left:50%;transform:translateX(-50%);white-space:nowrap;font-size:.7rem}
 .rating{align-self:center;width:220px;margin-top:10px}
 .band>.sum1,.band>.sumw{text-align:left;margin-top:10px}
}
"""
}
