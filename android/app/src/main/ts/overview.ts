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
  function showView(id: string): void {
    const games = id === "games" || id.startsWith("games?") || id === "hidden-games" || id === "q";
    const settings = id === "settings" || id === "sources";
    report.dataset.view = games ? "games" : settings ? "settings" : "home";
    const current = report.dataset.view === "home" ? (id === "activity" ? "activity" : "overview") : report.dataset.view;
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
})();
