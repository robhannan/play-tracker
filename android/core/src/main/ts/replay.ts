// The Replay slides (ReplayPage.kt): the progress bar, counting numbers up, keeping the slide in place when the browser chrome
// moves, and tap, swipe and key navigation.

(function () {
  const d = document, deck = d.getElementById("deck")!, bar = d.getElementById("bar")!;
  d.documentElement.className += " js";
  const ss = Array.from(deck.querySelectorAll<HTMLElement>(".s"));
  let cur = 0;
  const reduce = matchMedia("(prefers-reduced-motion: reduce)").matches;
  ss.forEach(() => bar.appendChild(d.createElement("i")));
  const segs = Array.from(bar.children);
  function mark(i: number): void { cur = i; segs.forEach((e, k) => { e.className = k < i ? "d" : (k == i ? "c" : ""); }); }
  function count(s: Element): void {
    s.querySelectorAll<HTMLElement>("[data-n]").forEach((e) => {
      if (e.dataset.done || reduce) return;
      e.dataset.done = "1";
      const n = Number(e.dataset.n), dur = Math.min(1600, 400 + n * 4);
      let t0: number | null = null;
      if (n < 10) return;
      function f(t: number): void {
        if (!t0) t0 = t;
        const p = Math.min(1, (t - t0) / dur);
        e.textContent = String(Math.round(n * (1 - Math.pow(1 - p, 3))));
        if (p < 1) requestAnimationFrame(f);
      }
      e.textContent = "0"; requestAnimationFrame(f);
    });
  }
  // Observe a narrow band at the centre. A long slide may never be 50% visible.
  let io: IntersectionObserver | undefined;
  function watchSlides(): void {
    if (io) io.disconnect();
    const edge = Math.max(0, Math.floor(deck.clientHeight / 2) - 1);
    io = new IntersectionObserver((es) => {
      es.forEach((e) => {
        if (e.isIntersecting) { e.target.classList.add("on"); mark(ss.indexOf(e.target as HTMLElement)); count(e.target); }
      });
    }, { root: deck, rootMargin: "-" + edge + "px 0px" });
    ss.forEach((s) => io!.observe(s));
  }
  // Moving the browser chrome mid-swipe must not move every snap point under the finger.
  // Keep the old layout through momentum scrolling, then preserve the slide and its reading position.
  const viewport = window.visualViewport;
  let fitTimer: ReturnType<typeof setTimeout> | undefined, slideHeight = 0, touching = false, pending = false;
  function fit(): void {
    if (touching || (viewport && viewport.scale !== 1)) return;
    pending = false;
    const height = Math.round(viewport ? viewport.height : window.innerHeight);
    if (!height || height === slideHeight) return;
    const top = deck.scrollTop, mid = top + (slideHeight || deck.clientHeight) / 2;
    const slide = ss.find((s) => s.offsetTop + s.offsetHeight > mid) || ss[ss.length - 1];
    const inset = Math.max(0, top - slide.offsetTop);
    slideHeight = height;
    deck.style.setProperty("--slide-height", height + "px");
    deck.style.setProperty("--vh", height / 100 + "px");
    deck.scrollTop = slide.offsetTop + Math.min(inset, Math.max(0, slide.offsetHeight - height));
    watchSlides();
  }
  function scheduleFit(): void { clearTimeout(fitTimer); if (!touching) fitTimer = setTimeout(fit, 150); }
  function resized(): void { pending = true; scheduleFit(); }
  function touchState(e: TouchEvent): void { touching = e.touches.length > 0; if (pending) scheduleFit(); }
  (["touchstart", "touchend", "touchcancel"] as const).forEach((type) => deck.addEventListener(type, touchState, { passive: true }));
  deck.addEventListener("scroll", () => { if (pending) scheduleFit(); }, { passive: true });
  window.addEventListener("resize", resized);
  if (viewport) viewport.addEventListener("resize", resized);
  fit();
  if (!io) watchSlides();
  function go(i: number): void {
    const slide = ss[Math.max(0, Math.min(ss.length - 1, i))];
    deck.scrollTo({ top: slide.offsetTop, behavior: reduce ? "auto" : "smooth" });
  }
  // A touch ending a scroll can still generate a click. Only a stationary tap turns a page.
  let press: { x: number; y: number; top: number } | null = null;
  deck.addEventListener("pointerdown", (e) => { press = { x: e.clientX, y: e.clientY, top: deck.scrollTop }; });
  deck.addEventListener("pointercancel", () => { press = null; });
  deck.addEventListener("click", (e) => {
    if ((e.target as Element).closest("a,button,nav")) return;
    if (window.PointerEvent && e.detail && (!press || Math.abs(press.top - deck.scrollTop) > 5 || Math.hypot(e.clientX - press.x, e.clientY - press.y) > 10)) return;
    go(e.clientX - deck.getBoundingClientRect().left < deck.clientWidth / 3 ? cur - 1 : cur + 1);
  });
  d.addEventListener("keydown", (e) => {
    const k = e.key, target = e.target as Element;
    if (target.closest("button") && (k == " " || k == "Enter")) return;
    if (k == "ArrowRight" || k == "ArrowDown" || k == " " || k == "PageDown" || k == "Enter" && !target.closest("a")) { e.preventDefault(); go(cur + 1); }
    else if (k == "ArrowLeft" || k == "ArrowUp" || k == "PageUp") { e.preventDefault(); go(cur - 1); }
    else if (k == "Home") { e.preventDefault(); go(0); }
    else if (k == "End") { e.preventDefault(); go(ss.length - 1); }
    else if (k == "Escape") { location.href = "/"; }
  });
  deck.setAttribute("tabindex", "-1");
})();
