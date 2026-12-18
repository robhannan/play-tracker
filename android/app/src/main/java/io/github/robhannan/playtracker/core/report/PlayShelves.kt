package io.github.robhannan.playtracker.core.report

import java.time.LocalDate

/** Compact summary shelves. Continue Playing reuses the library's cards before filtering reorders them. */
object PlayShelves {
    fun menu(title: String) = """<details class="play-actions"><summary aria-label="Actions for ${Html.esc(title)}"><svg viewBox="0 0 16 24" width="16" height="22" aria-hidden="true"><circle cx="8" cy="5" r="2"/><circle cx="8" cy="12" r="2"/><circle cx="8" cy="19" r="2"/></svg></summary>"""

    fun recentActivity(sb: StringBuilder, data: ReportData, today: LocalDate) {
        val daily = Heatmap.daily(data)
        fun active(day: LocalDate) = day in daily || day in data.importedDaily || day in data.unknownDays
        val week = (6 downTo 0).map { today.minusDays(it.toLong()) }
        val count = week.count(::active)
        if (count == 0) return
        val label = "Played $count of 7 days"
        sb.append("""<a class="play-week" href="#activity">${GameHeader.calendarCheck}$label<span aria-label="Last seven days">""")
        for (day in week) {
            val played = active(day)
            sb.append("""<i class="${if (played) "played" else "idle"}" title="${Fmt.dateLabel(day)} · ${if (played) "Played" else "No play"}"></i>""")
        }
        sb.append("""</span><b aria-hidden="true">›</b></a>""")
    }

    val JS = """
(function(){
 var template=document.getElementById('continue-row');
 if(!template)return;
 // The canonical game link encodes the same source|id used by the game page.
 function showPreferences(badge){
  var favourite=false,rating=null;
  try{
   var key=decodeURIComponent(badge.dataset.game.slice(${GameKey.PREFIX.length}));
   favourite=localStorage.getItem('playd:favourite:'+key)==='1';
   rating=localStorage.getItem('playd:rating:'+key);
  }catch(e){badge.hidden=true;return;}
  if(!/^[1-5]$/.test(rating))rating=null;
  badge.hidden=!favourite&&!rating;
  if(badge.hidden)return;
  badge.querySelector('.play-heart').hidden=!favourite;
  badge.querySelector('.play-rating').hidden=!rating;
  badge.querySelector('b').textContent=rating||'';
  badge.setAttribute('aria-label',[favourite?'Favourite':'',rating?'Rated '+rating+' out of 5':''].filter(Boolean).join(', '));
 }
 function refreshPreferences(){document.querySelectorAll('#continue .play-prefs[data-game]').forEach(showPreferences);}
 window.addEventListener('pageshow',function(e){if(e.persisted)refreshPreferences();});
 window.addEventListener('storage',function(e){
  if(!e.key||e.key.startsWith('playd:favourite:')||e.key.startsWith('playd:rating:'))refreshPreferences();
 });
 var cards=document.querySelectorAll('#totals > article');
 document.querySelectorAll('#continue [data-plays]').forEach(function(group){
  var items=JSON.parse(group.dataset.plays),offset=0;
  function append(){
   var end=Math.min(offset+10,items.length);
   for(;offset<end;offset++){
    var item=items[offset],card=cards[item[0]],row=template.content.firstElementChild.cloneNode(true);
    var name=card.querySelector('.gname').cloneNode(true),link=name.querySelector('a'),btn=row.querySelector('button');
    var tile=card.querySelector('.tile').cloneNode(true),time=card.querySelector('.gt');
    if(item[2]){
     var image=new Image();
     image.referrerPolicy='no-referrer';image.loading='lazy';image.alt='';
     image.onerror=function(){this.remove();};
     image.src=item[2];tile.appendChild(image);
    }
    row.prepend(tile);
    if(time){
     var badge=document.createElement('span');badge.className='play-time';badge.textContent=time.textContent;
     row.appendChild(badge);
    }
    row.querySelector('.gb').prepend(name);
    row.querySelector('.small').textContent=item[1]?'Last played '+item[1]:'Last played date unknown';
    if(link){
     btn.dataset.game=link.getAttribute('href');
     var prefs=row.querySelector('.play-prefs');
     prefs.dataset.game=btn.dataset.game;
     showPreferences(prefs);
     btn.setAttribute('aria-label',btn.textContent+' '+name.textContent+' · Continue Playing');
     row.querySelector('summary').setAttribute('aria-label','Actions for '+name.textContent);
    }else row.querySelector('details').remove();
    group.appendChild(row);
   }
  }
  append();
  group.addEventListener('scroll',function(){
   if(offset<items.length&&group.scrollWidth-group.clientWidth-group.scrollLeft<400)append();
  },{passive:true});
 });
 document.querySelectorAll('.play-strip').forEach(function(strip){
  var heading=strip.closest('section').querySelector('h2');
  var controls=document.createElement('span');controls.className='play-arrows';
  function arrow(direction,label){
   var b=document.createElement('button');b.type='button';b.textContent=direction<0?'‹':'›';b.setAttribute('aria-label',label);
   b.onclick=function(e){e.preventDefault();strip.scrollBy({left:direction*strip.clientWidth*.85,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'instant':'smooth'});};
   controls.appendChild(b);return b;
  }
  var prev=arrow(-1,'Previous games'),next=arrow(1,'Next games');
  heading.appendChild(controls);
  function update(){
   controls.hidden=strip.scrollWidth<=strip.clientWidth+1;
   prev.disabled=strip.scrollLeft<1;next.disabled=strip.scrollLeft+strip.clientWidth>=strip.scrollWidth-1;
  }
  strip.addEventListener('scroll',update,{passive:true});
  if(window.ResizeObserver)new ResizeObserver(update).observe(strip);
  update();
 });
 function closeMenus(except){
  document.querySelectorAll('.play-actions[open]').forEach(function(m){if(m!==except)m.open=false;});
 }
 document.addEventListener('click',function(e){closeMenus(e.target.closest('.play-actions'));});
 document.addEventListener('keydown',function(e){
  var m=document.querySelector('.play-actions[open]');
  if(m&&e.key==='Escape'){closeMenus();m.querySelector('summary').focus();}
 });
})();
"""

    const val CSS = """
.report>#want,.report>#continue{margin-top:22px;margin-bottom:0}
.report #continue h2,.report #want h2{align-items:center;min-height:34px;gap:9px;margin-bottom:10px}
#continue .sub,#want .sub{font-size:.76rem;background:var(--raised);border-radius:20px;padding:2px 8px;font-weight:600;letter-spacing:0}
#want-toggle{margin-left:auto;border:0;background:#7048d8;color:white;border-radius:22px;padding:7px 15px;font-size:.82rem}
.play-arrows:not([hidden]){display:inline-flex;gap:5px;margin-left:auto}
#want-toggle+.play-arrows{margin-left:0}
.play-arrows button{border-radius:50%;width:32px;height:32px;display:grid;place-items:center;background:var(--raised);color:var(--text);border:1px solid var(--border);padding:0;font:23px/1 system-ui}
.play-arrows button:disabled{opacity:.35}
.play-strip{display:flex;gap:var(--gap);--gap:clamp(9px,1.45vw,16px);overflow-x:auto;scroll-snap-type:x proximity;scrollbar-width:none;padding:2px 0 5px}
.play-strip::-webkit-scrollbar{display:none}
.play-strip.landscape{--width:calc((100% - 3 * var(--gap))/4);--ratio:16/9}
.play-strip.posters{--width:calc((100% - 5 * var(--gap))/6);--ratio:2/3}
.report .play-strip .gc{position:relative;display:block;flex:none;width:var(--width);padding:0;border:0;scroll-snap-align:start;container-type:inline-size}
.play-strip .gc>.tile{width:100%;height:auto;aspect-ratio:var(--ratio);border-radius:14px;overflow:hidden;font-size:1.5rem;background:linear-gradient(135deg,var(--pf,#69549a),#302345);color:white}
.play-strip .tile img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.play-strip .tile .warn{display:none}
.report .play-strip .gb{display:block;margin-top:7px}
.play-strip .gname,.play-strip .small{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;line-height:1.4}
.play-strip .gname{font-size:.91rem;font-weight:600}
.play-strip .small{font-size:.8rem}
.play-strip .gl:after{content:"";position:absolute;inset:0;z-index:1}
.play-strip .gc:focus-within{outline:2px solid var(--accent);outline-offset:-2px;border-radius:14px}
.play-actions{position:absolute;right:0;top:0;z-index:2}
.play-actions summary{display:grid;place-items:center;list-style:none;cursor:pointer;width:38px;height:38px;border-radius:0 14px 0 100%;background:radial-gradient(at right top,#0009,transparent 72%);color:white}
.play-actions summary::-webkit-details-marker{display:none}
.play-actions svg{fill:currentColor;filter:drop-shadow(0 1px 2px #000)}
.play-actions .edit{position:absolute;right:6px;top:34px;display:block;margin:0;background:var(--raised);border:1px solid var(--border);padding:4px;border-radius:12px;box-shadow:0 4px 18px #0005}
.play-actions .edit button{border:0;color:var(--text);background:transparent;min-width:76px;padding:9px}
.play-actions .edit button:hover{background:var(--accent-bg);color:var(--accent)}
.play-actions .msg:not(:empty){display:block;max-width:100px}
.play-prefs:not([hidden]),.play-time{position:absolute;left:8px;display:flex;align-items:center;height:22px;padding:0 8px;background:#121016d9;color:white;border-radius:16px;font-size:.75rem;font-weight:650;line-height:1;pointer-events:none}
.play-time{top:calc(56.25cqw - 30px)}
.play-prefs:not([hidden]){top:8px;gap:6px}
.play-prefs span:not([hidden]){display:flex;align-items:center;gap:3px}
.play-prefs svg{width:14px;height:14px;fill:currentColor;stroke:currentColor;stroke-linejoin:round}
.play-rating b{font-weight:inherit;font-variant-numeric:tabular-nums;text-box:trim-both cap alphabetic}
@supports not (text-box:trim-both cap alphabetic){.play-rating b{transform:translateY(.5px)}}
.play-heart svg{color:#fc8198}.play-rating svg{color:#ffce72}
.play-week{display:flex;align-items:center;gap:10px;margin:22px var(--pad);border-radius:22px;background:var(--raised);box-shadow:var(--shadow);padding:15px 18px;text-decoration:none;font-size:1rem;font-weight:700;color:var(--text)}
.play-week svg{width:24px;height:24px;flex:none;color:var(--accent)}
.play-week span{margin-left:auto;display:flex;gap:5px}
.play-week i{width:6px;height:19px;border-radius:6px;border:1px solid var(--border)}
.play-week .played{background:#8659ee;border-color:#8659ee}
.play-week i:last-child{outline:1px solid var(--muted);outline-offset:2px}
.play-week b{margin-left:5px;font-size:1.4rem;line-height:1;color:var(--muted)}
.report>.hero{padding-bottom:0}
@media(max-width:850px){
 .report nav a[href="#continue"],.report nav a[href="#want"]{display:none}
 .play-strip.landscape{--width:calc((100% - 2 * var(--gap))/3)}
 .play-strip.posters{--width:calc((100% - 3 * var(--gap))/4)}
}
@media(max-width:600px){
 .report .hbcap{padding:6px 4% 16px;gap:5px}.report .hbn{font-size:1.25rem}.report .hblogo{max-height:52px}
 .report .game-link{display:none}
 .play-strip.landscape{--width:calc(50% - 9px)}
 .play-strip.posters{--width:calc(33.333% - 9px)}
 .play-strip{margin-right:-4.34%;padding-right:4%}
 .play-strip .gname{font-size:.8rem}.play-strip .small{font-size:.73rem}
 .report>#continue,.report>#want{margin-top:14px}
 .play-week{padding:13px;gap:6px;margin-top:16px}
 .play-week span{gap:4px}
 .play-arrows button{width:28px;height:28px;font-size:20px}
}
@media(max-width:600px) and (pointer:coarse){.play-arrows:not([hidden]){display:none}}
"""
}
