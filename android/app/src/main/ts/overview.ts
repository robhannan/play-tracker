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
  async function loadDiscover(action: { dismiss?: string; restore?: string; played?: string; platforms?: number[]; unplay?: string } = {}): Promise<void> {
    if (loading) return;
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
      discover.replaceChildren(next.content);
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
      // The Games filter indexes server-rendered cards once. Refresh on the next visit, including a tab switch during the write.
      if (action.played || action.unplay) {
        gamesChanged = true;
        if (report.dataset.view === "games") location.reload();
      }
    } catch {
      if (!loaded) discover.replaceChildren();
      status.textContent = "Discover couldn’t update. ";
      const retry = document.createElement("button");
      retry.textContent = "Try again";
      retry.onclick = () => loadDiscover(action);
      status.append(retry);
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
    if (button.dataset.open) {
      const template = document.getElementById("pick-" + button.dataset.open) as HTMLTemplateElement;
      dialog.querySelector("div")!.replaceChildren(template.content.cloneNode(true));
      dialog.showModal();
    }
  });
  dialog.addEventListener("click", (event) => {
    const button = (event.target as Element).closest("button");
    if (!button || loading) return;
    const { dismiss, played } = button.dataset;
    if (played) {
      choosePlayedPlatforms(button, dialog.querySelector("#pick-name")!.textContent!, platforms => {
        dialog.close();
        void loadDiscover({ played, platforms });
      });
    } else if (dismiss) {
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
    if (id !== "discover" && dialog.open) {
      (document.getElementById("played-picker") as HTMLDialogElement).close();
      dialog.close();
    }
    const current = report.dataset.view === "home" ? "overview" : report.dataset.view;
    dock.querySelectorAll("a").forEach((link) => {
      if (link.hash === "#" + current) link.setAttribute("aria-current", "location");
      else link.removeAttribute("aria-current");
    });
  }
  // Focus during the tap so mobile keyboards open even when the input was hidden.
  dock.querySelector('a[href="#q"]')?.addEventListener("click", (e) => {
    if (!(e instanceof MouseEvent) || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
    e.preventDefault();
    if (report.dataset.view !== "games") location.hash = "games";
    showView("games");
    document.getElementById("q")!.focus();
  });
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
