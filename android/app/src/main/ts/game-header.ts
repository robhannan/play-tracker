// The game page header (core/report/GameHeader.kt): the More menu, Share, and the rating, favourite and bookmark buttons.
// Uses api.ts (key, post), which Html.JS puts first on the game page.
//
// Choices are sent with one of the game's source keys, never the rebuilt numeric game id. Choices an older page kept in this browser's
// localStorage are moved to the SHIELD once (only for a choice the SHIELD has never had for this game), then removed from the browser.

type PrefName = "rating" | "favourite" | "bookmark";

(function () {
  const head = document.querySelector<HTMLElement>(".gamehead")!;
  const menu = head.querySelector<HTMLDetailsElement>(".more")!;
  const message = head.querySelector<HTMLElement>(".feedback")!;

  function closeMenu(): void { menu.open = false; }
  document.addEventListener("click", (e) => {
    if (!menu.contains(e.target as Node)) closeMenu();
  });
  menu.addEventListener("keydown", (e) => {
    if (e.key === "Escape") { closeMenu(); menu.querySelector<HTMLElement>("summary")!.focus(); }
  });
  menu.addEventListener("click", (e) => {
    const link = (e.target as Element).closest("a");
    if (!link) return;
    const target = document.getElementById(link.hash.slice(1));
    if (!target) return;
    if (target.closest("#advanced")) (document.getElementById("advanced") as HTMLDetailsElement).open = true;
    closeMenu();
  });

  // Share the game name only. The report URL is private and may include sign-in parameters.
  document.getElementById("share")!.onclick = () => {
    const heading = head.querySelector("h1")!;
    const title = heading.querySelector("img")?.alt || heading.textContent || "";
    if (navigator.share) {
      navigator.share({ text: title }).catch((e: Error) => {
        if (e.name !== "AbortError") window.prompt("Copy game title", title);
      });
    } else window.prompt("Copy game title", title);
  };

  const buttons = head.querySelectorAll<HTMLButtonElement>("[data-pref]");
  const saved = (head.dataset.saved || "").split(" ");
  const max: Record<PrefName, number> = { rating: 5, favourite: 1, bookmark: 1 };

  function display(pref: PrefName, n: number): void {
    buttons.forEach((b) => {
      if (b.dataset.pref === pref) b.setAttribute("aria-pressed", String(Number(b.value) <= n));
    });
  }

  function current(pref: PrefName): number {
    let n = 0;
    buttons.forEach((b) => {
      if (b.dataset.pref === pref && b.getAttribute("aria-pressed") === "true") n = Math.max(n, Number(b.value));
    });
    return n;
  }

  // Shows the new value at once; on failure puts back [before] and says why.
  function store(pref: PrefName, n: number, before: number, quiet = false): Promise<void> {
    display(pref, n);
    return post({ game: key(head.dataset.key || ""), pref, value: n }, "/v1/prefs").then((r) => {
      if (!r.ok) throw new Error(r.j.error || "error");
      if (!quiet) message.textContent = n ? "Saved." : "Removed.";
    }).catch((e: Error) => {
      display(pref, before);
      message.textContent = "Not saved: " + (e.message || "network error") + ".";
      throw e;
    });
  }

  buttons.forEach((b) => {
    b.onclick = () => {
      const pref = b.dataset.pref as PrefName;
      const before = current(pref);
      store(pref, before === Number(b.value) ? 0 : Number(b.value), before).catch(() => {});
    };
  });

  // One-time move of choices an older page kept in localStorage.
  (Object.keys(max) as PrefName[]).forEach((pref) => {
    const k = "playd:" + pref + ":" + head.dataset.key;
    const forget = () => { try { localStorage.removeItem(k); } catch (e) { /* storage blocked */ } };
    let v: number;
    try { v = Number(localStorage.getItem(k)); } catch (e) { return; }
    if (!(v >= 1 && v <= max[pref] && v % 1 === 0) || saved.indexOf(pref) >= 0) { forget(); return; }
    store(pref, v, 0, true).then(forget).catch(() => {});
  });
})();
