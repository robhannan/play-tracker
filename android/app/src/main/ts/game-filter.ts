// The report's games list: search, sort, platform and the other filters, kept in the address as #games?... (GameFilter.kt; after report.ts in Html.JS).
// Hash state uses history.replaceState (no history entries) and is restored on load and on hashchange.

(function () {
  const byId = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T | null;
  const q = byId<HTMLInputElement>("q"), t = byId("totals"), fx = byId("gfx");
  if (!q || !t || !fx) return;
  const gfd = byId<HTMLDetailsElement>("gfd")!, gfn = byId("gfn")!, gd = byId("gd")!;
  const shortcuts = fx.querySelectorAll<HTMLButtonElement>("[data-shortcut]");
  let favourites = false;
  const layouts = fx.querySelectorAll<HTMLButtonElement>("[data-layout]");
  const gs = byId<HTMLSelectElement>("gs")!, gc = byId<HTMLSelectElement>("gc")!, gt = byId<HTMLSelectElement>("gt")!, gp = byId<HTMLSelectElement>("gp")!;
  // only when there is data for them
  const gg = byId<HTMLSelectElement>("gg"), gw = byId<HTMLSelectElement>("gw"), gl = byId<HTMLSelectElement>("gl");
  const device = byId<HTMLSelectElement>("device")!, multi = document.createElement("option");
  multi.textContent = "Multiple platforms"; multi.disabled = true;

  type SortKey = "last" | "total" | "tracked" | "name" | "ach" | "first" | "days" | "release" | "story";
  type Field = "l" | "t" | "k" | "n" | "a" | "f" | "d" | "r" | "e";
  /** One game card; [e] is the story completion day used by the sort. */
  type Card = {
    el: HTMLElement; n: string; z?: string; manual: boolean; p: string; t: number; k: number; l: string; f: string;
    a: number; c: string; d: number; u: boolean; g: string; r: string; w: string; e: string; o: string;
  };

  const DD: Partial<Record<string, "asc" | "desc">> = { name: "asc" };
  const defaultDir = (s: string) => DD[s] || "desc";
  const FLD: Record<SortKey, Field> = { last: "l", total: "t", tracked: "k", name: "n", ach: "a", first: "f", days: "d", release: "r", story: "e" };
  const pf = Array.from(fx.querySelectorAll<HTMLButtonElement>("button.pf"));
  const cnt = byId("gcount")!, rs = byId("grs")!, em = byId("gempty")!;
  let cur = "last:desc", sd: "asc" | "desc" = "desc";

  const cards: Card[] = Array.from(t.children as HTMLCollectionOf<HTMLElement>, (el) => {
    const d = el.dataset;
    return {
      el, n: d.n || "", z: d.z, manual: d.perfect === "1", p: " " + (d.p || "") + " ", t: Number(d.t) || 0, k: Number(d.k) || 0,
      l: d.l || "", f: d.f || "", a: d.a === undefined ? -1 : Number(d.a), c: d.c === undefined ? "" : d.c, d: Number(d.d) || 0,
      u: d.u === "1", g: " " + (d.g || "") + " ", r: d.r || "", w: d.w || "", e: d.e || "", o: " " + (d.o || "") + " ",
    };
  });

  device.addEventListener("change", () => {
    pf.forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.p === device.value)));
    apply(true);
  });

  /** Cards without a value for the sort field go last in either direction. */
  function miss(c: Card, f: Field): boolean {
    return f === "l" || f === "f" || f === "r" || f === "e" ? c[f] === "" : f === "a" ? c.a < 0 : f === "t" ? c.u : false;
  }
  function sortCards(sortKey: string, dir: string): Card[] {
    const f = FLD[sortKey as SortKey] || "l", m = dir === "asc" ? 1 : -1;
    return cards.slice().sort((x, y) => {
      const mx = miss(x, f), my = miss(y, f);
      if (mx !== my) return mx ? 1 : -1;
      const a = x[f], b = y[f];
      if (a !== b) return (a < b ? -1 : 1) * m;
      if (sortKey === "last" && x.t !== y.t) return y.t - x.t;
      return x.n < y.n ? -1 : x.n > y.n ? 1 : 0;
    });
  }
  function setSel(s: HTMLSelectElement, v: string): void { s.value = v; if (s.selectedIndex < 0) s.selectedIndex = 0; }
  function setDir(d: "asc" | "desc"): void {
    sd = d;
    gd.textContent = d === "asc" ? "↑ Asc" : "↓ Desc";
    gd.setAttribute("aria-label", "Sort direction: " + (d === "asc" ? "ascending" : "descending") + ". Press to reverse.");
  }
  function picked(): string[] { return pf.filter((b) => b.getAttribute("aria-pressed") === "true").map((b) => b.dataset.p || ""); }

  function layout(grid: boolean): void {
    t!.classList.toggle("covers", grid);
    layouts.forEach(b => b.setAttribute("aria-pressed", String((b.dataset.layout === "grid") === grid)));
  }

  // Move the covers from their previous positions. Only measure the first screenful of results.
  function switchLayout(grid: boolean): void {
    if (grid === t!.classList.contains("covers")) return;
    const motion = !!t!.animate && !matchMedia("(prefers-reduced-motion: reduce)").matches;
    const tiles = motion ? Array.from(t!.querySelectorAll<HTMLElement>(".gc:not([hidden]) > .tile")).slice(0, 24) : [];
    const before = tiles.map(tile => tile.getBoundingClientRect());
    // A rapid reversal starts at the current visual position, then measures the new layout without the old transform.
    tiles.forEach(tile => tile.getAnimations().forEach(animation => animation.cancel()));
    layout(grid);
    apply(true);
    const after = tiles.map(tile => tile.getBoundingClientRect());
    tiles.forEach((tile, i) => {
      const from = before[i], to = after[i];
      if (!to.width || !from.width || to.top >= innerHeight || to.bottom <= 0) return;
      const visible = from.top < innerHeight && from.bottom > 0;
      const start = visible
        ? `translate(${from.left - to.left}px,${from.top - to.top}px) scale(${from.width / to.width})`
        : "translateY(8px)";
      tile.animate({ transformOrigin: ["top left", "top left"], transform: [start, "none"], opacity: [visible ? 1 : 0, 1] },
        { duration: 310, easing: "cubic-bezier(.2,.8,.2,1)" });
      tile.nextElementSibling?.animate({ opacity: [0, 1] }, { delay: 80, duration: 190, fill: "backwards" });
    });
  }

  function fromHash(): void {
    const h = location.hash;
    const o: Record<string, string> = {};
    if (h.indexOf("#games?") === 0) {
      h.slice(7).split("&").forEach((kv) => { const i = kv.indexOf("="); if (i > 0) o[kv.slice(0, i)] = kv.slice(i + 1); });
    }
    layout(o.view !== "list");
    favourites = o.fav === "1";
    let qq = "";
    try { qq = decodeURIComponent(o.q || ""); } catch (e) { /* a broken escape leaves the search empty */ }
    q!.value = qq;
    setSel(gs, o.sort || "last");
    setDir(o.dir === "asc" || o.dir === "desc" ? o.dir : defaultDir(gs.value));
    setSel(gc, o.c || ""); setSel(gt, o.t || ""); setSel(gp, o.s || "");
    if (gg) setSel(gg, o.g || "");
    if (gw) setSel(gw, o.w || "");
    if (gl) setSel(gl, o.o || "");
    const ps = (o.p || "").split(",");
    pf.forEach((b) => b.setAttribute("aria-pressed", ps.indexOf(b.dataset.p || "") >= 0 ? "true" : "false"));
    if (ps.length > 1 || (o.c && o.c !== "done" && o.c !== "prog") || o.t || o.s || o.g || o.o) gfd.open = true;
  }

  function toHash(): string {
    const a: string[] = [], ps = picked();
    if (!t!.classList.contains("covers")) a.push("view=list");
    if (favourites) a.push("fav=1");
    if (q!.value.trim()) a.push("q=" + encodeURIComponent(q!.value.trim()));
    if (gs.value !== "last" || sd !== "desc") {
      a.push("sort=" + gs.value);
      if (sd !== defaultDir(gs.value)) a.push("dir=" + sd);
    }
    if (ps.length) a.push("p=" + ps.join(","));
    if (gc.value) a.push("c=" + gc.value);
    if (gt.value) a.push("t=" + gt.value);
    if (gp.value) a.push("s=" + gp.value);
    if (gg && gg.value) a.push("g=" + gg.value);
    if (gw && gw.value) a.push("w=" + gw.value);
    if (gl && gl.value) a.push("o=" + gl.value);
    return a.length ? "#games?" + a.join("&") : "#games";
  }

  function keep(c: Card, ps: string[], lo: number, hi: number): boolean {
    if (favourites && !c.el.hasAttribute("data-fav")) return false;
    if (ps.length && !ps.some((p) => c.p.indexOf(" " + p + " ") >= 0)) return false;
    const v = gc.value;
    if (v === "perfect" && c.z !== "1" || v === "done" && !c.manual && c.c !== "1" || v === "prog" && (c.manual || c.c !== "0") || v === "has" && c.c === "" || v === "none" && c.c !== "") return false;
    if (gt.value === "unk") { if (!c.u) return false; } else if (gt.value && (c.u || c.t < lo || c.t >= hi)) return false;
    if (gg && gg.value && c.g.indexOf(" " + gg.value + " ") < 0) return false;
    if (gw && gw.value && (c.w || "u") !== gw.value) return false;
    if (gl && gl.value && (gl.value === "any" ? c.o === "  " : c.o.indexOf(" " + gl.value + " ") < 0)) return false;
    const s = gp.value;
    if (s === "year" && c.l < (t!.dataset.y || "") || s === "30d" && c.l < (t!.dataset.m || "") || s === "never" && c.k > 0) return false;
    return true;
  }

  // Cards a change brings back fade in (Motion.kt); the first apply only sets up the page. Only the first 40 fade: the rest are off screen.
  let ready = false;
  function fadeIn(els: HTMLElement[]): void {
    if (!els.length || !els[0].animate || matchMedia("(prefers-reduced-motion: reduce)").matches) return;
    els.slice(0, 40).forEach((el) => el.animate({ opacity: [0, 1], transform: ["translateY(4px)", "none"] }, { duration: 220, easing: "ease-out" }));
  }

  function apply(write: boolean): void {
    const s = q!.value.trim().toLowerCase(), ps = picked(), r = gt.value.split("-");
    const lo = r[0] && gt.value !== "unk" ? Number(r[0]) * 60 : 0, hi = gt.value && r[1] ? Number(r[1]) * 60 : Infinity;
    const gv = gg ? gg.value : "", wv = gw ? gw.value : "", lv = gl ? gl.value : "";
    const active = !!(favourites || s || ps.length || gc.value || gt.value || gp.value || gv || wv || lv), want = gs.value + ":" + sd;
    let n = 0;
    if (ps.length > 1) { device.appendChild(multi); multi.selected = true; } else { multi.remove(); device.value = ps[0] || ""; }
    if (want !== cur) {
      const fr = document.createDocumentFragment();
      sortCards(gs.value, sd).forEach((c) => fr.appendChild(c.el));
      t!.appendChild(fr); cur = want;
    }
    const back: HTMLElement[] = [];
    cards.forEach((c) => {
      const ok = (!s || c.n.indexOf(s) >= 0) && keep(c, ps, lo, hi);
      if (ok) n++;
      if (c.el.hidden === ok) { c.el.hidden = !ok; if (ok) back.push(c.el); }
    });
    if (ready) fadeIn(back);
    ready = true;
    shortcuts.forEach(b => {
      const key = b.dataset.shortcut;
      const pressed = key === "fav" ? favourites : key === "finished" ? wv === "f" : gc.value === key;
      b.setAttribute("aria-pressed", String(pressed));
    });
    const k = (ps.length > 1 ? 1 : 0) + (gc.value && gc.value !== "done" && gc.value !== "prog" ? 1 : 0) + (gt.value ? 1 : 0) + (gp.value ? 1 : 0) + (gv ? 1 : 0) + (lv ? 1 : 0);
    gfn.textContent = k ? " · " + k + " on" : "";
    cnt.textContent = active ? n + " of " + cards.length : "";
    em.hidden = n > 0; rs.hidden = !active && want === "last:desc";
    if (write) {
      const h = toHash();
      try { history.replaceState(null, "", h); } catch (e) { location.hash = h; }
    }
  }

  fx.hidden = false; fromHash(); apply(false);
  q.addEventListener("input", () => apply(true));
  gs.addEventListener("change", () => { setDir(defaultDir(gs.value)); apply(true); });
  [gc, gt, gp, gg, gw, gl].forEach((s) => { if (s) s.addEventListener("change", () => apply(true)); });
  shortcuts.forEach(b => b.addEventListener("click", () => {
    const key = b.dataset.shortcut!;
    if (key === "fav") favourites = !favourites;
    else if (key === "finished") {
      if (gw) gw.value = gw.value === "f" ? "" : "f";
    } else gc.value = gc.value === key ? "" : key;
    apply(true);
  }));
  layouts.forEach(b => b.addEventListener("click", () => switchLayout(b.dataset.layout === "grid")));
  gd.addEventListener("click", () => { setDir(sd === "asc" ? "desc" : "asc"); apply(true); });
  fx.addEventListener("click", (e) => {
    const b = (e.target as Element).closest("button.pf");
    if (!b) return;
    b.setAttribute("aria-pressed", b.getAttribute("aria-pressed") === "true" ? "false" : "true");
    apply(true);
  });
  byId("games")!.addEventListener("click", (e) => {
    if (!(e.target as Element).closest("#grs,[data-gr]")) return;
    favourites = false;
    q!.value = ""; setSel(gs, "last"); setDir("desc"); setSel(gc, ""); setSel(gt, ""); setSel(gp, "");
    if (gg) setSel(gg, "");
    if (gw) setSel(gw, "");
    if (gl) setSel(gl, "");
    pf.forEach((b) => b.setAttribute("aria-pressed", "false"));
    apply(true);
  });
  window.addEventListener("hashchange", () => { fromHash(); apply(false); });
})();
