//! `report/DiscoverView.kt`, the part the main report uses: its CSS. The Discover content itself is R3c's.

pub const CSS: &str = r#"
.dismissed summary svg{margin-left:auto;color:var(--muted)}
.dismissed[open] summary svg{transform:rotate(180deg)}
.dismissed>div{display:flex;align-items:center;gap:10px;justify-content:space-between;border-top:1px solid var(--border);font-size:.9rem;padding:4px 0}
.dismissed button{background:none;border:0;color:var(--accent);padding:0 4px 0 10px;min-height:44px;font-size:.84rem}
.dismissed button:hover{text-decoration:underline}
#chart-period{flex:0 1 auto;font-size:.85rem;font-weight:500}
#discover button[data-open]:hover b{color:var(--accent)}
#discover .discover-strip button{min-width:0;overflow-wrap:anywhere}
#discover h3{font-size:1.2rem;margin:24px 0 12px;justify-content:space-between;flex-wrap:wrap}
#discover .spotlight{position:relative;isolation:isolate;overflow:hidden;border-radius:18px;color:white;background:linear-gradient(135deg,#5e4998,#17132b)}
/* Every slide shares one grid cell, so the carousel keeps the tallest slide's height while browsing. */
#discover .spotlights{position:relative;user-select:none;-webkit-user-select:none}
.spotlights>div:first-child{display:grid}
#discover .spotlights .spotlight{grid-area:1/1;touch-action:pan-y pinch-zoom}
#discover .spotlights .spotlight[hidden]{display:block!important;visibility:hidden}
.spotlight>img,.spotlight:before{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.spotlight:before{content:"";background:linear-gradient(90deg,#0c0918f5,#0c0918b8 52%,#0c091822);z-index:-1}
.spotlight>div{padding:clamp(20px,4vw,44px);max-width:620px}
.spotlight strong{color:#d4caff;text-transform:uppercase;letter-spacing:1.6px;font-size:.75rem}
#discover .spotlight h3{font-size:clamp(1.9rem,4vw,3rem);line-height:1.1;letter-spacing:-1px;margin:12px 0}
.spotlight .synopsis{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
.spotlight button{border-radius:24px;padding:9px 14px;background:#bbaaff;color:#150e27;border-color:transparent}
.spotlight button[data-open]{background:#151326a8;color:white;border-color:#ffffff66}
.discover-strip{display:flex;gap:var(--poster-gap);overflow-x:auto;scroll-snap-type:x proximity;padding:4px}
#discover button[data-open]:not(.spotlight button){color:inherit;background:none;border:0;text-align:left;padding:0}
.discover-strip button{flex:0 0 clamp(116px,30vw,158px);scroll-snap-align:start;display:flex;flex-direction:column;gap:4px}
.pick-cover{display:grid;place-items:center;position:relative;overflow:hidden;color:white;font-size:1.6rem;font-weight:700}
span.pick-cover{background:linear-gradient(145deg,#7153c1,#36256b)}
.pick-cover img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.discover-strip .pick-cover,.discover-chart .pick-cover{width:100%;aspect-ratio:var(--poster-ratio);border-radius:var(--poster-radius);margin-bottom:4px}
.discover-strip small{color:var(--muted);font-weight:400;font-size:.8rem}
.discover-chart:not([hidden]){display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,300px),1fr));gap:0 24px;margin-top:8px}
#discover .discover-chart button[data-open]{display:flex;align-items:center;gap:var(--row-gap);padding:var(--row-pad) 0;border-top:1px solid var(--border)}
.discover-chart em{color:var(--accent);font-size:1.1rem;min-width:40px}
.discover-chart .pick-cover{flex:none;font-size:.82rem;width:var(--thumb-width);margin:0;border-radius:var(--thumb-radius)}
.discover-chart small{margin-left:auto;color:var(--ok);white-space:nowrap}
#pick-dialog{color:var(--text);background:var(--surface);border:0;border-radius:22px;width:min(94%,540px);padding:0;overflow:hidden;box-shadow:0 24px 90px #0007}
#pick-dialog::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#pick-dialog form{position:absolute;top:12px;right:12px;z-index:2}
#pick-dialog form button{width:40px;height:40px;display:grid;place-items:center;background:var(--raised);color:var(--text);border:1px solid var(--border);border-radius:50%;padding:0}
#pick-dialog>div{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.pick-scroll{overflow:auto;overscroll-behavior:contain}
.pick-art{position:relative;isolation:isolate;overflow:hidden;background:radial-gradient(ellipse at top left,#57448c,#151027 80%);color:white}
.pick-art>img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.pick-art:after{content:"";position:absolute;inset:0;background:linear-gradient(transparent 12%,#09071385 44%,#090713f7);z-index:-1}
.pick-heading{display:flex;gap:16px;align-items:flex-end;padding:68px 20px 20px}
.pick-art>img+.pick-heading{padding-top:clamp(94px,24vw,136px)}
.pick-heading>.pick-cover{width:23%;aspect-ratio:264/374;object-fit:cover;border-radius:9px;box-shadow:0 3px 14px #0006;outline:1px solid #ffffff38;flex:none}
#pick-dialog h3{display:block;font-size:clamp(1.35rem,5.6vw,1.9rem);line-height:1.09;letter-spacing:-.55px;margin:5px 0 7px;text-shadow:0 1px 6px #0008}
.pick-heading small,.pick-heading div>span{font-size:.81rem;line-height:1.4;display:block;text-shadow:0 1px 5px #000}
.pick-heading small{font-weight:650;color:#e0d8ff}
.pick-body{padding:18px 20px;line-height:1.55}
.pick-body p{margin:16px 0 0}
.pick-body a{display:inline-block;margin-top:14px;font-size:.86rem;text-decoration:none;font-weight:600}
.pick-meta,.pick-meta span{display:flex;gap:8px;align-items:center;flex-wrap:wrap;font-size:.81rem;font-weight:600}
.pick-meta:empty{display:none}
.pick-score{margin-right:6px}
.pick-score b{display:grid;place-items:center;width:39px;height:39px;font-size:.95rem;border-radius:50%;background:radial-gradient(closest-side,var(--surface) 81%,transparent 84%),conic-gradient(var(--accent) var(--score),var(--border) 0)}
.pick-platform{padding:5px 10px;border-radius:8px;background:var(--raised);color:var(--text)}
.pick-platform svg{width:15px;height:15px;fill:currentColor}.pick-platform .pw{width:22px}
.pick-reason{padding:12px 15px;margin-top:16px;border-radius:13px;background:var(--accent-bg);font-weight:600;font-size:.91rem}
.pick-reason strong{display:block;color:var(--accent);font-size:.72rem;letter-spacing:1.1px;text-transform:uppercase;margin-bottom:3px}
.pick-reason b{white-space:nowrap;color:var(--gold);margin-left:4px}
.pick-actions{flex:none;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;border-top:1px solid var(--border);padding:14px 18px}
#pick-dialog .edit{margin:0;display:grid}
#pick-dialog .edit button{background:var(--btn);color:var(--btnfg);width:100%;border:0;border-radius:24px;min-height:44px;padding:6px 8px}
#pick-dialog .msg:empty{display:none}
#pick-dialog [data-dismiss]{grid-column:1/-1;color:var(--muted);border:0;padding:8px;min-height:44px}
@media(max-width:380px){.pick-actions{padding:10px}.pick-actions button{font-size:.81rem}.pick-heading{gap:12px;padding-inline:16px}}
@media(max-width:540px){
 .spotlight>div{padding-top:106px}
 .spotlight:before{background:linear-gradient(0deg,#0c0918 5%,#0c0918cf 58%,transparent)}
}
@media print{#discover{display:none}}
"#;
