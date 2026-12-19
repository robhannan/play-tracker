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
  function follow(): void {
    const id = location.hash.slice(1);
    if (id === "sources") openSources();
    if (id.indexOf("games?") === 0) document.getElementById("games")!.scrollIntoView();
    if (id === "last-week" || id === "this-week") {
      select(id);
      breakdown.open = true;
      breakdown.scrollIntoView();
    }
  }
  document.querySelector(".sync")!.addEventListener("click", openSources);
  document.querySelectorAll<HTMLAnchorElement>("a[data-filter]").forEach((link) => {
    if (link.dataset.filter === "w=f" && !document.getElementById("gw")) return;
    link.href = "#games?" + link.dataset.filter;
    link.addEventListener("click", (e) => {
      if (!e.metaKey && !e.ctrlKey && !e.shiftKey) document.getElementById("games")!.scrollIntoView();
    });
  });
  document.querySelector('.hero a[href="#this-week"]')!.addEventListener("click", () => { select("this-week"); breakdown.open = true; });
  follow();
  window.addEventListener("hashchange", follow);
})();
