package io.github.robhannan.playtracker.core.report

/** Paint only the summary. Let the browser wrap and position the actual card text (including
 * long titles), then draw at export resolution without foreignObject or a screenshot service. */
internal object ReplayDownload {
    const val JS = """
(function(){
var button=document.querySelector('.card .save');
if(!button)return;
var status=document.getElementById('save-status');
function cover(tile){
 var img=tile.querySelector('img');
 if(!img)return Promise.resolve(null);
 return new Promise(function(resolve){
  var pic=new Image(),timer=setTimeout(function(){resolve(null);},12000);
  pic.onload=pic.onerror=function(){clearTimeout(timer);resolve(pic.naturalWidth?pic:null);};
  pic.src=img.src.startsWith('data:')||img.src.startsWith(location.origin+'/')?img.src:tile.dataset.cover;
 });
}
function paint(card,images){
 var box=card.getBoundingClientRect(),w=box.width,h=box.height;
 var canvas=document.createElement('canvas'),scale=Math.min(1200/w,4096/h);
 canvas.width=Math.round(w*scale);canvas.height=Math.round(h*scale);
 var c=canvas.getContext('2d');
 c.scale(scale,scale);
 function rounded(x,y,width,height,r){
  c.beginPath();c.roundRect(x,y,width,height,r);
 }
 rounded(0,0,w,h,28);c.clip();
 var g=c.createLinearGradient(0,0,w,h);
 g.addColorStop(0,'#5123cc');g.addColorStop(.72,'#96144e');g.addColorStop(1,'#c34318');
 c.fillStyle=g;c.fillRect(0,0,w,h);
 c.strokeStyle='#ffffff12';c.lineWidth=2;
 for(var r=19;r<2*(w+h);r+=20){
  c.beginPath();c.arc(w*1.13,h*.05,r,0,Math.PI*2);c.stroke();
 }
 var stats=card.querySelector('.cs').getBoundingClientRect();
 c.setLineDash([4,3]);c.strokeStyle='#ffffff88';c.lineWidth=1;
 c.beginPath();c.moveTo(stats.left-box.left,stats.top-box.top);c.lineTo(stats.right-box.left,stats.top-box.top);c.stroke();c.setLineDash([]);

 // The wordmark and Replay mark are paths and circles with inherited colours.
 function shape(el,m,style){
  c.save();c.transform(m.a,m.b,m.c,m.d,m.e-box.left,m.f-box.top);
  var path=new Path2D(el.getAttribute('d')||'');
  if(el.localName==='circle')path.arc(el.cx.baseVal.value,el.cy.baseVal.value,el.r.baseVal.value,0,Math.PI*2);
  if(style.fill!=='none'){c.fillStyle=style.fill;c.fill(path,style.fillRule);}
  if(style.stroke!=='none'){
   c.strokeStyle=style.stroke;c.lineWidth=parseFloat(style.strokeWidth);
   c.lineJoin=style.strokeLinejoin;c.lineCap=style.strokeLinecap;c.stroke(path);
  }
  c.restore();
 }
 card.querySelectorAll('.ch path,.ch circle').forEach(function(el){shape(el,el.getScreenCTM(),getComputedStyle(el));});
 var icon=card.querySelector('.ci');
 if(icon){
  var symbol=document.querySelector(icon.querySelector('use').getAttribute('href'));
  var v=symbol.viewBox.baseVal,b=icon.getBoundingClientRect(),k=Math.min(b.width/v.width,b.height/v.height);
  c.save();c.translate(b.left-box.left+b.width/2,b.top-box.top+b.height/2);c.scale(k,k);
  c.translate(-v.x-v.width/2,-v.y-v.height/2);c.fillStyle='white';
  c.fill(new Path2D(symbol.querySelector('path').getAttribute('d')),'evenodd');c.restore();
 }

 function font(style){
  c.font=style.fontWeight+' '+style.fontSize+' '+style.fontFamily;
  if('letterSpacing' in c)c.letterSpacing=style.letterSpacing==='normal'?'0px':style.letterSpacing;
  c.fillStyle=style.color;c.textBaseline='middle';
 }
 card.querySelectorAll('.ch b,.cl,li,dt,dd').forEach(function(el){
  var style=getComputedStyle(el),node=el.lastChild,range=document.createRange();
  font(style);c.globalAlpha=Number(style.opacity);
  // One draw per visual line, preserving kerning, Unicode and the inline platform icon.
  var line='',rect,index=0;
  function flush(){
   if(!rect)return;
   var x=rect.left-box.left,y=rect.top-box.top+rect.height/2;
   if(el.localName==='li'&&rect.top<el.getBoundingClientRect().top+rect.height){
    c.textAlign='right';c.fillText((Array.from(el.parentNode.children).indexOf(el)+1)+'. ',x,y);c.textAlign='left';
   }
   c.fillText(style.textTransform==='uppercase'?line.toUpperCase():line,x,y);
  }
  for(var ch of node.textContent){
   range.setStart(node,index);index+=ch.length;range.setEnd(node,index);
   var next=range.getBoundingClientRect();
   if(!rect||Math.abs(next.top-rect.top)>1){flush();line='';rect=next;}
   line+=ch;
  }
  flush();c.globalAlpha=1;
 });
 card.querySelectorAll('.po').forEach(function(tile,i){
  var b=tile.getBoundingClientRect(),style=getComputedStyle(tile),tw=tile.offsetWidth,th=tile.offsetHeight;
  c.save();c.translate(b.left-box.left+b.width/2,b.top-box.top+b.height/2);
  if(style.transform!=='none'){var m=new DOMMatrix(style.transform);c.transform(m.a,m.b,m.c,m.d,0,0);}
  rounded(-tw/2,-th/2,tw,th,parseFloat(style.borderRadius));
  var img=images[i],contain=tile.querySelector('img')&&getComputedStyle(tile.querySelector('img')).objectFit==='contain';
  c.fillStyle=contain?'white':style.backgroundColor;c.shadowColor='#0006';c.shadowBlur=12*scale;c.shadowOffsetY=5*scale;c.fill();
  c.shadowColor='transparent';c.clip();
  if(img){
   var ratio=(contain?Math.min:Math.max)(tw/img.naturalWidth,th/img.naturalHeight);
   var iw=img.naturalWidth*ratio,ih=img.naturalHeight*ratio;
   c.drawImage(img,-iw/2,-ih/2,iw,ih);
  }else{
   font(getComputedStyle(tile.querySelector('b')));c.textAlign='center';c.fillText(tile.textContent,0,0,tw);
  }
  c.restore();
 });
 return canvas;
}
button.addEventListener('click',async function(){
 button.disabled=true;status.textContent='Preparing PNG…';
 var copy;
 try{
  var card=button.closest('.card');
  var images=await Promise.all(Array.from(card.querySelectorAll('.po'),cover));
  copy=card.cloneNode(true);copy.querySelector('button').remove();copy.classList.remove('rv');
  copy.style.cssText='position:fixed;left:0;top:0;width:400px;padding:22px;visibility:hidden;pointer-events:none';
  document.body.appendChild(copy);
  var canvas=paint(copy,images);
  var blob=await new Promise(function(resolve){canvas.toBlob(resolve,'image/png');});
  if(!blob)throw Error();
  var link=document.createElement('a');
  link.download='Playd-Replay-'+button.dataset.year+'.png';link.href=URL.createObjectURL(blob);
  document.body.appendChild(link);link.click();link.remove();
  setTimeout(function(){URL.revokeObjectURL(link.href);},60000);
  status.textContent='';
 }catch(e){status.textContent='Could not save the card. Please try again.';}
 finally{if(copy)copy.remove();button.disabled=false;}
});
})();
"""
}
