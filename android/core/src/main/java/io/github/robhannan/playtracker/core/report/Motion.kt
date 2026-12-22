// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * The report's subtle motion (docs/PLAN.md section 8, "Report: animations"): hover and press feedback, the shelf covers and the
 * banner's game link reacting to the pointer, bars growing in, disclosures and tooltips fading in, the week toggle's sliding
 * highlight, and images fading in as they load. All of it sits inside `prefers-reduced-motion: no-preference`, so reduced motion
 * keeps the page as it was, and only opacity, transform and clip-path animate. The overview, game and achievement pages add [CSS]
 * after their own styles and [JS] to their script.
 *
 * Images are hidden until loaded only once [JS] has put `imgfade` on the root, so a page or browser without the script shows them as
 * before. The game filter's cards and the week switch fade in from their own scripts (game-filter.ts, overview.ts).
 */
internal object Motion {
    /** Images that fade in once loaded: covers and icons in tiles, the heatmap tooltip's icons, banners, backdrops and logos. */
    private const val FADE = ".tile img,.hm-ic img,.hbimg,.hblogo,.bdimg,.logo"

    const val CSS = """
@media (prefers-reduced-motion:no-preference){
button,nav a,.back,.game-link,.fl select,#q{transition:background-color .15s,border-color .15s,color .15s,box-shadow .15s,filter .15s,transform .12s ease-out}
button:not(:disabled):active,nav a:active,.back:active,.hbcap:active .game-link{transform:scale(.97)}
.game-link span{transition:transform .2s ease-out}
@media(hover:hover){.hbcap:hover .game-link span{transform:translateX(3px)}}
$FADE{transition:opacity .45s ease,transform .35s cubic-bezier(.2,.8,.2,1)}
.imgfade :is($FADE):not(.in){opacity:0}
.hbimg{transition:opacity .9s ease,transform 1.4s cubic-bezier(.2,.8,.2,1)}
.imgfade .hbimg:not(.in){transform:scale(1.04)}
@media(hover:hover){
 .play-strip .gc:hover>.tile img:not(.play-blur),#totals .gc:has(.gl:hover)>.tile img{transform:scale(1.045)}
}
#totals .gc:has(.gl:focus-visible)>.tile img{transform:scale(1.045)}
@keyframes playd-reveal-x{from{clip-path:inset(0 100% 0 0)}}
@keyframes playd-rise{from{transform:scaleY(0)}}
.stat.plat .bar{animation:playd-reveal-x .7s cubic-bezier(.2,.8,.2,1) .15s both}
details[open] .sb{transform-origin:50% 100%;animation:playd-rise .9s cubic-bezier(.33,1,.68,1) var(--rise,.25s) both}
.breakdown.switched{--rise:0s}
.sc:nth-child(2) .sb{animation-delay:calc(var(--rise,.25s) + .07s)}.sc:nth-child(3) .sb{animation-delay:calc(var(--rise,.25s) + .14s)}
.sc:nth-child(4) .sb{animation-delay:calc(var(--rise,.25s) + .21s)}.sc:nth-child(5) .sb{animation-delay:calc(var(--rise,.25s) + .28s)}
.sc:nth-child(6) .sb{animation-delay:calc(var(--rise,.25s) + .35s)}.sc:nth-child(7) .sb{animation-delay:calc(var(--rise,.25s) + .42s)}
@keyframes playd-open{from{opacity:0;transform:translateY(-4px)}}
details[open]>:not(summary){animation:playd-open .22s ease-out}
@supports (interpolate-size:allow-keywords) and selector(::details-content){
 details:not(.play-actions){interpolate-size:allow-keywords}
 details:not(.play-actions)::details-content{block-size:0;opacity:0;overflow-y:clip;overflow-clip-margin:6px;transition:block-size .3s cubic-bezier(.2,.8,.2,1),opacity .2s ease,content-visibility .3s allow-discrete}
 details:not(.play-actions)[open]::details-content{block-size:auto;opacity:1}
 details:not(.play-actions)>summary{transition:margin .3s cubic-bezier(.2,.8,.2,1)}
 .breakdown[open]>section{animation:none}
}
@keyframes playd-menu{from{opacity:0;transform:scale(.94)}}
.play-actions[open]>.edit{transform-origin:top right;animation:playd-menu .16s ease-out}
@keyframes playd-tip{from{opacity:0;transform:translateY(3px) scale(.98)}}
.hm-tip:not([hidden]),.ptip:not([hidden]),.sc:focus::after{animation:playd-tip .14s ease-out}
.report[data-view]+.dock>div{position:relative}
.report[data-view]+.dock>div::before{content:"";position:absolute;inset:3px auto 3px 3px;width:calc((100% - 6px)/4);border-radius:999px;background:var(--accent-bg);pointer-events:none}
.report[data-view=discover]+.dock>div::before{transform:translateX(100%)}
.report[data-view=games]+.dock>div::before{transform:translateX(200%)}
.report[data-view=settings]+.dock>div::before{transform:translateX(300%)}
.report[data-view]+.dock div a{position:relative;background:none}
.dock>div::before,.week-toggle::before{transition:transform .28s cubic-bezier(.2,.8,.2,1)}
@supports selector(:has(a)){
 .week-toggle{position:relative;display:inline-grid;grid-template-columns:1fr 1fr}
 .week-toggle::before{content:"";position:absolute;left:4px;top:4px;bottom:4px;width:calc(50% - 5.5px);border-radius:24px;background:#714dd6}
 .week-toggle:has(button:last-child[aria-pressed=true])::before{transform:translateX(calc(100% + 3px))}
 .week-toggle button{position:relative}
 .week-toggle button[aria-pressed=true]{background:none}
}
}
"""

    /** Image fade-in: `src/main/ts/motion.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.MOTION
}
