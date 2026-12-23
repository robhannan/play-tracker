// The year heatmap's day card (Heatmap.kt): hover, focus or tap a day for its games. The data is the JSON in <template id="hmj">:
// g games [name, game page path after `pre` or "", image (a path on `cdn`, else a whole address) or "", 1 when the image is tile art, monogram],
// p platform chips [class, label, wide icon], d day index -> "game,chip,minutes,achievements,lastPlayed;...", and `max` rows listed per card.
// Nothing from the data is put in as markup.

(function () {
  type HeatData = {
    g: [string, string, string, number, string][];
    p: [string, string, number?][];
    d: Record<string, string>;
    cdn: string; pre: string; max: number;
  };
  type Cell = HTMLElement;

  const hm = document.getElementById("hm"), T = document.getElementById("hmt"), jd = document.getElementById("hmj") as HTMLTemplateElement | null;
  if (!hm || !T || !jd) return;
  let D: HeatData;
  try { D = JSON.parse(jd.content.textContent || ""); } catch (e) { return; }
  const C = hm.children as HTMLCollectionOf<Cell>, f = (hm.dataset.first || "").split("-");
  const t0 = Date.UTC(Number(f[0]), Number(f[1]) - 1, Number(f[2])), H = hm.closest(".heat")!, N = "http://www.w3.org/2000/svg";
  const W = "Sun Mon Tue Wed Thu Fri Sat".split(" "), M = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split(" ");
  /** The day index of each cell that has a card. */
  const idx = new Map<Element, number>();
  let cur: Cell | null = null, pin = false, rv: Cell | null = null, mute = false, last: Cell | null = null;

  function el<K extends keyof HTMLElementTagNameMap>(tag: K, cls?: string | null, text?: string | null): HTMLElementTagNameMap[K] {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }
  function fm(m: number): string { const h = Math.floor(m / 60), r = m % 60; return h ? r ? h + " h " + r + " m" : h + " h" : r + " m"; }
  function chip(p: [string, string, number?]): HTMLElement {
    const c = el("span", "chip " + p[0]);
    if (p[0] !== "px") {
      const s = document.createElementNS(N, "svg"), u = document.createElementNS(N, "use");
      s.setAttribute("class", "ci" + (p[2] ? " pw" : "")); s.setAttribute("aria-hidden", "true");
      u.setAttribute("href", "#pi-" + p[0]); s.appendChild(u); c.appendChild(s);
    }
    c.appendChild(document.createTextNode(p[1]));
    return c;
  }
  function ico(g: HeatData["g"][number]): HTMLElement {
    const s = el("span", "hm-ic"), u = g[2];
    s.appendChild(el("b", null, g[4]));
    if (u) {
      const m = new Image();
      m.className = g[3] ? "" : "ct"; m.alt = ""; m.width = m.height = 24; m.decoding = "async"; m.referrerPolicy = "no-referrer";
      m.onerror = () => { m.remove(); s.className += " na"; };
      m.src = u[0] === "/" ? D.cdn + u : u;
      s.appendChild(m);
    } else s.className += " na";
    return s;
  }
  function lab(i: number): string { const d = new Date(t0 + i * 864e5); return W[d.getUTCDay()] + " " + d.getUTCDate() + " " + M[d.getUTCMonth()]; }

  function build(i: number): void {
    const rows = D.d[i].split(";").map((r) => r.split(",").map(Number)), h = el("div", "hm-th");
    let tot = 0;
    rows.forEach((r) => { if (r[2] > 0) tot += r[2]; });
    T!.textContent = "";
    h.appendChild(el("span", null, lab(i))); h.appendChild(el("span", "hm-tot", tot ? fm(tot) : "time unknown")); T!.appendChild(h);
    rows.slice(0, D.max).forEach((r) => {
      const g = D.g[r[0]], w = el("div", "hm-tr"), n = el("div", "hm-tn"), t = el("div", "hm-tt"), x: string[] = [];
      const a = g[1] ? el("a", "hm-nm", g[0]) : el("b", "hm-nm", g[0]);
      if (g[1]) (a as HTMLAnchorElement).href = D.pre + g[1];
      n.appendChild(a);
      if (r[1]) { const c = el("span", "hm-ch"); c.appendChild(chip(D.p[r[1] - 1])); n.appendChild(c); }
      w.appendChild(ico(g)); w.appendChild(n);
      if (r[2] > 0) t.appendChild(el("strong", null, fm(r[2])));
      else {
        t.appendChild(el("span", "hm-un", "time unknown"));
        if (r[3]) x.push(r[3] + (r[3] == 1 ? " achievement" : " achievements"));
        if (r[4]) x.push("last played");
        if (x.length) t.appendChild(el("small", null, x.join(", ")));
      }
      w.appendChild(t); T!.appendChild(w);
    });
    if (rows.length > D.max) T!.appendChild(el("div", "hm-more", "+" + (rows.length - D.max) + " more"));
  }

  /** Under the day, or above it when there is no room below; on a phone the card takes the heatmap's width. */
  function place(c: Cell): void {
    const q = H.getBoundingClientRect(), r = c.getBoundingClientRect(), nr = innerWidth <= 640;
    T!.style.width = nr ? q.width - 16 + "px" : ""; T!.style.left = T!.style.top = "0px";
    const w = T!.offsetWidth, h = T!.offsetHeight;
    let y = r.bottom - q.top + 6;
    if (r.bottom + 6 + h > innerHeight && r.top - 6 - h >= 0) y = r.top - q.top - 6 - h;
    T!.style.left = (nr ? 8 : Math.max(8, Math.min(r.left - q.left + r.width / 2 - w / 2, q.width - w - 8))) + "px";
    T!.style.top = y + "px";
  }
  function unsel(): void { if (cur) { cur.classList.remove("sel"); cur.removeAttribute("aria-describedby"); } }
  function hide(): void { unsel(); cur = null; pin = false; T!.hidden = true; }
  function show(c: Cell, p?: boolean): void {
    unsel(); build(idx.get(c)!); T!.hidden = false; T!.className = "hm-tip" + (p ? " pin" : "");
    pin = !!p; cur = c; c.classList.add("sel"); c.setAttribute("aria-describedby", "hmt"); place(c);
  }
  const dayOf = (e: Event): Cell | null => { const c = e.target as Cell; return idx.has(c) ? c : null; };

  for (const k in D.d) {
    const c = C[Number(k)];
    if (!c) continue;
    idx.set(c, Number(k)); c.tabIndex = -1; c.setAttribute("role", "button"); c.setAttribute("aria-label", c.title); c.removeAttribute("title");
    last = c;
  }
  if (last) { last.tabIndex = 0; rv = last; }
  for (let i = 0; i < C.length; i++) {
    const e = C[i];
    if (!idx.has(e) && !e.title && !e.classList.contains("f")) e.title = lab(i) + ": " + (e.classList.contains("n") ? "no data (before tracking began)" : "no play");
  }

  hm.addEventListener("mouseover", (e) => { if (pin) return; const c = dayOf(e); if (c) show(c); else if (cur) hide(); });
  hm.addEventListener("mouseleave", () => { if (!pin) hide(); });
  hm.addEventListener("click", (e) => { const c = dayOf(e); if (!c) hide(); else if (pin && cur === c) hide(); else show(c, true); });
  document.addEventListener("click", (e) => { if (cur && !T.contains(e.target as Node) && !hm.contains(e.target as Node)) hide(); });
  hm.addEventListener("focusin", (e) => {
    const c = dayOf(e);
    if (mute || !c) return;
    if (rv && rv !== c) rv.tabIndex = -1;
    c.tabIndex = 0; rv = c; show(c, pin);
  });
  function away(e: FocusEvent): void { const n = e.relatedTarget as Node | null; if (!pin && !(n && (hm!.contains(n) || T!.contains(n)))) hide(); }
  hm.addEventListener("focusout", away); T.addEventListener("focusout", away);
  hm.addEventListener("keydown", (e) => {
    const c = dayOf(e), k = e.key, d = k === "ArrowDown" ? 1 : k === "ArrowUp" ? -1 : k === "ArrowRight" ? 7 : k === "ArrowLeft" ? -7 : 0;
    if (!c) return;
    if (d) {
      e.preventDefault();
      let j = idx.get(c)! + d;
      while (j >= 0 && j < C.length && !idx.has(C[j])) j += d;
      if (j >= 0 && j < C.length) C[j].focus();
    } else if (k === "Enter" || k === " ") { e.preventDefault(); if (pin && cur === c) hide(); else show(c, true); }
  });
  document.addEventListener("keydown", (e) => {
    if (e.key !== "Escape" || !cur) return;
    const c = cur, inside = T.contains(document.activeElement);
    hide();
    if (inside) { mute = true; c.focus(); mute = false; }
  });
  addEventListener("resize", () => { if (cur) place(cur); });
})();
