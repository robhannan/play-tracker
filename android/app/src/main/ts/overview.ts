// The report overview (Overview.kt): the this week / last week toggle, links into the games filter, and following #-links.

(function () {
  const toggle = document.querySelector<HTMLElement>(".week-toggle")!, buttons = toggle.querySelectorAll("button");
  const breakdown = toggle.closest("details")!;
  const counts = breakdown.querySelectorAll<HTMLElement>(".week-count");
  function select(id: string): void {
    counts.forEach((count) => { count.hidden = count.dataset.week !== id; });
    buttons.forEach((b) => {
      const k = b.getAttribute("aria-controls")!;
      b.setAttribute("aria-pressed", String(k === id));
      document.getElementById(k)!.hidden = k !== id;
    });
  }
  // Switching weeks regrows the day bars at once; opening the breakdown waits for it to open (Motion.kt).
  buttons.forEach((b) => { b.onclick = () => { breakdown.classList.add("switched"); select(b.getAttribute("aria-controls")!); }; });
  breakdown.addEventListener("toggle", () => { if (!breakdown.open) breakdown.classList.remove("switched"); });
  toggle.hidden = false;
  select(location.hash === "#last-week" ? "last-week" : "this-week");

  // A hero carousel (Hero.library, DiscoverView): one slide shows; swipe, tap a dot or use the arrow keys to move. [first] opens another slide.
  function carousel(spotlights: HTMLElement, first = 0): void {
    const slides = Array.from(spotlights.firstElementChild!.children) as HTMLElement[];
    const dots = spotlights.querySelector<HTMLElement>(".spotlight-dots")!;
    const buttons = dots.querySelectorAll("button");
    let current = 0;
    function move(step: number, animate = true): void {
      const next = (current + step + slides.length) % slides.length;
      if (next === current) return;
      const restoreFocus = slides[current].contains(document.activeElement);
      slides[current].hidden = true;
      buttons[current].setAttribute("aria-pressed", "false");
      current = next;
      const slide = slides[next];
      slide.hidden = false;
      buttons[next].setAttribute("aria-pressed", "true");
      if (restoreFocus) (slide.querySelector<HTMLElement>("a,button") || buttons[next]).focus({ preventScroll: true });
      if (animate && slide.animate && !matchMedia("(prefers-reduced-motion: reduce)").matches) {
        slide.animate({ transform: [step > 0 ? "translateX(12%)" : "translateX(-12%)", "none"], opacity: [0.45, 1] },
          { duration: 260, easing: "cubic-bezier(.2,.8,.2,1)" });
      }
    }
    dots.hidden = false;
    if (first > 0 && first < slides.length) move(first, false);
    buttons.forEach((button, i) => button.addEventListener("click", () => move(i - current)));
    spotlights.addEventListener("keydown", e => {
      if (e.altKey || e.metaKey || e.ctrlKey || (e.key !== "ArrowLeft" && e.key !== "ArrowRight")) return;
      e.preventDefault();
      move(e.key === "ArrowRight" ? 1 : -1);
      if (dots.contains(e.target as Node)) buttons[current].focus({ preventScroll: true });
    });
    let start: PointerEvent | undefined;
    let dragged = false;
    spotlights.addEventListener("dragstart", e => e.preventDefault());
    spotlights.addEventListener("pointerdown", e => {
      dragged = false;
      start = e.isPrimary && e.button === 0 && !dots.contains(e.target as Node) ? e : undefined;
    });
    spotlights.addEventListener("pointercancel", () => { start = undefined; });
    spotlights.addEventListener("pointerup", e => {
      if (!start || e.pointerId !== start.pointerId) return;
      const dx = e.clientX - start.clientX, dy = e.clientY - start.clientY;
      start = undefined;
      dragged = Math.hypot(dx, dy) > 10;
      if (Math.abs(dx) >= 36 && Math.abs(dx) > Math.abs(dy) * 1.3) move(dx < 0 ? 1 : -1);
    });
    // A drag can finish on the game link. Keep real taps and keyboard activation intact.
    spotlights.addEventListener("click", e => {
      if (dragged && e.detail > 0) { e.preventDefault(); e.stopPropagation(); }
      dragged = false;
    }, true);
  }
  const spotlights = document.getElementById("spotlights");
  if (spotlights) carousel(spotlights);

  function openSources(): void {
    const sources = document.getElementById("sources");
    if (sources instanceof HTMLDetailsElement) sources.open = true;
  }
  const report = document.querySelector<HTMLElement>("main.report")!;
  const dock = document.querySelector<HTMLElement>(".dock")!;
  const discover = document.getElementById("discover-content")!;
  const status = document.getElementById("discover-status")!;
  const dialog = document.getElementById("pick-dialog") as HTMLDialogElement;
  let loaded = false, loading = false, gamesChanged = false;
  async function loadDiscover(action: { dismiss?: string; restore?: string; unplay?: string } = {}): Promise<void> {
    if (loading) return;
    const searchRequest = dialog.dataset.origin === "search" && action.dismiss ? request : undefined;
    loading = true;
    status.textContent = "";
    try {
      const { ok, j } = await post(action, "/v1/discover");
      if (!ok || !j.html) throw new Error();
      const undo = action.unplay ? "unplay" : "restore";
      const selector = '[data-list="' + undo + '"]';
      const previous = discover.querySelector<HTMLDetailsElement>(selector + "[open]");
      const top = previous?.getBoundingClientRect().top;
      const buttons = Array.from(previous?.querySelectorAll<HTMLButtonElement>("[data-" + undo + "]") ?? []);
      const index = buttons.findIndex(button => button.dataset[undo] === action[undo]);
      // Open before insertion so restoring one title doesn't replay the disclosure animation.
      const next = document.createElement("template");
      next.innerHTML = j.html;
      next.content.querySelectorAll<HTMLDetailsElement>("[data-list]").forEach(section => {
        section.open = !!discover.querySelector('[data-list="' + section.dataset.list + '"][open]');
      });
      const list = next.content.querySelector<HTMLDetailsElement>(selector);
      // Keep the hero on the same slide after a reload, so a decision about one shelf doesn't jump the carousel back.
      const slide = Array.from(discover.querySelector(".spotlights")?.firstElementChild?.children ?? []).findIndex(el => !(el as HTMLElement).hidden);
      discover.replaceChildren(next.content);
      const hero = discover.querySelector<HTMLElement>(".spotlights");
      if (hero) carousel(hero, Math.max(slide, 0));
      if (action[undo] && report.dataset.view === "discover") {
        if (list && top !== undefined) {
          const remaining = list.querySelectorAll<HTMLButtonElement>("[data-" + undo + "]");
          remaining[Math.min(index, remaining.length - 1)]?.focus({ preventScroll: true });
          window.scrollBy(0, list.getBoundingClientRect().top - top);
        } else {
          status.textContent = action.unplay ? "No games marked as played." : "All games restored.";
        }
      }
      loaded = true;
      if (searchRequest === request && !search.hidden) {
        clearSearch();
        panel.hidden = false;
        message.textContent = "Marked as not interested.";
      }
      // The Games filter indexes server-rendered cards once. Refresh on the next visit, including a tab switch during the write.
      if (action.unplay) {
        gamesChanged = true;
        if (report.dataset.view === "games") location.reload();
      }
    } catch {
      if (!loaded) discover.replaceChildren();
      const feedback = searchRequest === request && !search.hidden ? message : status;
      feedback.textContent = "Couldn’t update Discover. ";
      const retry = document.createElement("button");
      retry.textContent = "Try again";
      retry.onclick = () => loadDiscover(action);
      feedback.append(retry);
    } finally {
      loading = false;
    }
  }
  discover.addEventListener("change", (event) => {
    const select = event.target;
    if (!(select instanceof HTMLSelectElement)) return;
    discover.querySelectorAll<HTMLElement>("[data-period]").forEach(el => { el.hidden = el.dataset.period !== select.value; });
  });
  discover.addEventListener("click", (event) => {
    const button = (event.target as Element).closest("button");
    if (!button || loading) return;
    if (button.dataset.unplay) void loadDiscover({ unplay: button.dataset.unplay });
    if (button.dataset.restore) void loadDiscover({ restore: button.dataset.restore });
    if (button.dataset.open) showPick(button.dataset.open, "discover");
  });
  function showPick(id: string, origin: "search" | "discover"): void {
    dialog.dataset.origin = origin;
    const template = document.getElementById((origin === "search" ? "search-pick-" : "pick-") + id) as HTMLTemplateElement;
    dialog.querySelector("div")!.replaceChildren(template.content.cloneNode(true));
    dialog.showModal();
  }
  dialog.addEventListener("click", (event) => {
    const button = (event.target as Element).closest("button");
    if (!button || loading) return;
    const { dismiss } = button.dataset;
    if (dismiss) {
      dialog.close();
      void loadDiscover({ dismiss });
    }
  });
  function showView(id: string): void {
    const games = id === "games" || id.startsWith("games?") || id === "hidden-games" || id === "q";
    if (games && gamesChanged) {
      location.reload();
      return;
    }
    const settings = id === "settings" || id === "sources";
    report.dataset.view = games ? "games" : settings ? "settings" : id === "discover" ? "discover" : "home";
    if (id === "discover" && !loaded) void loadDiscover();
    if (id !== "discover" && dialog.open) dialog.close();
    const current = report.dataset.view === "home" ? "overview" : report.dataset.view;
    dock.querySelectorAll("a").forEach((link) => {
      if (link.hash === "#" + current) link.setAttribute("aria-current", "location");
      else link.removeAttribute("aria-current");
    });
  }
  const search = document.getElementById("dock-search") as HTMLFormElement;
  const open = document.getElementById("search-toggle")!;
  const tabs = dock.querySelector("div")!;
  const input = search.querySelector("input")!;
  const submit = search.querySelector<HTMLButtonElement>("[type=submit]")!;
  const panel = search.querySelector("section")!;
  const message = panel.querySelector("p")!;
  const hits = document.getElementById("search-hits")!;
  let request = 0;
  let searchTimer: number | undefined;
  let searching = false, queued = false;
  function clearSearch(): void {
    window.clearTimeout(searchTimer);
    queued = false;
    request++;
    submit.disabled = false;
    hits.replaceChildren();
    message.textContent = "";
    panel.hidden = true;
  }
  function positionSearch(): void {
    const viewport = window.visualViewport;
    if (!viewport || search.hidden) return;
    const inset = Math.max(0, window.innerHeight - viewport.height - viewport.offsetTop);
    dock.style.bottom = inset ? (inset + 8) + "px" : "";
    panel.style.maxHeight = Math.min(520, viewport.height - 110) + "px";
  }
  function closeSearch(): void {
    clearSearch();
    search.hidden = true;
    tabs.hidden = open.hidden = false;
    open.setAttribute("aria-expanded", "false");
    dock.style.bottom = "";
    open.focus({ preventScroll: true });
  }
  open.hidden = false;
  open.onclick = () => {
    tabs.hidden = open.hidden = true;
    open.setAttribute("aria-expanded", "true");
    search.hidden = false;
    positionSearch();
    input.focus();
    input.select();
  };
  window.visualViewport?.addEventListener("resize", positionSearch);
  window.visualViewport?.addEventListener("scroll", positionSearch);
  search.querySelector<HTMLButtonElement>("[type=button]")!.onclick = closeSearch;
  search.onkeydown = e => {
    if (e.key === "Escape") { e.preventDefault(); closeSearch(); }
  };
  function scheduleSearch(e: Event): void {
    clearSearch();
    if (e instanceof InputEvent && e.isComposing) return;
    if (input.value.trim()) searchTimer = window.setTimeout(runSearch, 175);
  }
  input.oninput = scheduleSearch;
  input.addEventListener("compositionend", scheduleSearch);
  search.onsubmit = e => {
    e.preventDefault();
    if (!submit.disabled) void runSearch();
  };
  async function runSearch(): Promise<void> {
    clearSearch();
    const title = input.value.trim();
    if (!title) { input.focus(); return; }
    const id = request;
    submit.disabled = true;
    panel.hidden = false;
    message.textContent = "Searching IGDB…";
    // The receiver accepts one IGDB lookup at a time. Keep only the latest pending title.
    if (searching) { queued = true; return; }
    searching = true;
    const unavailable = "Search unavailable. Try again later.";
    try {
      const { ok, j } = await post({ title }, "/v1/search");
      if (id !== request) return;
      if (!ok) { message.textContent = j.error || unavailable; return; }
      hits.innerHTML = j.html || "";
      message.textContent = j.html ? "" : "No matches. Try a different name.";
      panel.scrollTop = 0;
    } catch {
      if (id === request) message.textContent = unavailable;
    } finally {
      searching = false;
      if (id === request) submit.disabled = false;
      if (queued) void runSearch();
    }
  }
  hits.onclick = e => {
    const button = (e.target as Element).closest<HTMLButtonElement>("button[data-open]");
    if (button?.dataset.open) showPick(button.dataset.open, "search");
  };
  function follow(): void {
    const id = location.hash.slice(1);
    const previous = report.dataset.view;
    showView(id);
    if (id === "sources") openSources();
    // Native fragment navigation runs before hashchange, while the destination may still be hidden.
    if (id.startsWith("games?") || (previous && previous !== report.dataset.view)) {
      const target = id.startsWith("games?") ? "games" : id || "overview";
      document.getElementById(target)?.scrollIntoView();
    }
    if (id === "last-week" || id === "this-week") {
      select(id);
      breakdown.open = true;
      breakdown.scrollIntoView();
    }
  }
  document.querySelectorAll('a[href="#sources"]').forEach((link) => link.addEventListener("click", openSources));
  document.querySelectorAll<HTMLAnchorElement>("a[data-filter]").forEach((link) => {
    if (link.dataset.filter === "w=f" && !document.getElementById("gw")) return;
    link.href = "#games?" + link.dataset.filter;
  });
  document.querySelector('.hero a[href="#this-week"]')!.addEventListener("click", () => { select("this-week"); breakdown.open = true; });
  follow();
  window.addEventListener("hashchange", follow);
  window.addEventListener("playd-preference", () => {
    loaded = false;
    if (report.dataset.view === "discover") void loadDiscover();
  });
  // A rating edited on a game page can change recommendations when Back restores this document.
  window.addEventListener("pageshow", (event) => {
    // Back can restore a report rendered before a completion changed.
    try {
      const changed = sessionStorage.getItem("playedGameChanged");
      sessionStorage.removeItem("playedGameChanged");
      if (changed && event.persisted) { location.reload(); return; }
    } catch { /* storage blocked */ }
    if (!event.persisted) return;
    loaded = false;
    if (report.dataset.view === "discover") void loadDiscover();
  });
})();
