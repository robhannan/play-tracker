// The game page header (core/report/GameHeader.kt): the More menu, Share, and the rating, favourite and bookmark buttons.
// Browser preferences are kept in localStorage, keyed by a stable source key, never the rebuilt numeric game id.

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
  function display(pref: string, n: number): void {
    buttons.forEach((b) => {
      if (b.dataset.pref === pref) b.setAttribute("aria-pressed", String(Number(b.value) <= n));
    });
  }
  buttons.forEach((b) => {
    const pref = b.dataset.pref || "", storageKey = "playd:" + pref + ":" + head.dataset.key;
    try { b.setAttribute("aria-pressed", String(Number(b.value) <= Number(localStorage.getItem(storageKey)))); } catch (e) { /* storage blocked */ }
    b.onclick = () => {
      try {
        const n = localStorage.getItem(storageKey) === b.value ? 0 : Number(b.value);
        if (n) localStorage.setItem(storageKey, String(n)); else localStorage.removeItem(storageKey);
        display(pref, n);
        message.textContent = n ? "Saved in this browser." : "Removed from this browser.";
      } catch (e) {
        message.textContent = "Browser storage unavailable. Change not saved.";
      }
    };
  });
})();
