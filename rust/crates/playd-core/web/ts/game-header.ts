// The game page header (game_header.rs): the More menu and the edit dialogs it opens, Share, and Play again, and the rating and favourite
// buttons.
// Uses api.ts (key, post), which Html.JS puts first on the game page.
//
// Choices are sent with one of the game's source keys, never the rebuilt numeric game id. Choices an older page kept in this browser's
// localStorage are moved to the SHIELD once (only for a choice the SHIELD has never had for this game), then removed from the browser.

(function () {
  const head = document.querySelector<HTMLElement>(".gamehead")!;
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

  // Edit dialogs (game_page.rs `sheet`): a link to a section inside one opens that dialog instead of jumping. Opening adds a history entry,
  // so the back button (or gesture) closes the dialog instead of leaving the page; report.ts drops that entry before it reloads after a save.
  const sheets = Array.from(document.querySelectorAll<HTMLDialogElement>("dialog.sheet"));
  const sheetState = () => (history.state as { sheet?: boolean } | null)?.sheet === true;
  const sheetFor = (hash: string): [HTMLDialogElement, HTMLElement] | null => {
    if (hash.length < 2) return null;
    const target = document.getElementById(decodeURIComponent(hash.slice(1)));
    const sheet = target?.closest<HTMLDialogElement>("dialog.sheet");
    return target && sheet ? [sheet, target] : null;
  };
  function openSheet(sheet: HTMLDialogElement, target: HTMLElement): void {
    if (sheet.open) return;
    sheets.forEach((s) => { if (s.open) s.close(); });
    sheet.showModal();
    sheet.scrollTop = 0;
    if (target !== sheet.querySelector("section")) target.scrollIntoView({ block: "start" });
    try { history.pushState({ sheet: true }, ""); } catch { /* history unavailable */ }
  }
  sheets.forEach((sheet) => {
    sheet.querySelector<HTMLButtonElement>(".sheet-close")!.onclick = () => sheet.close();
    sheet.addEventListener("close", () => { if (sheetState()) history.back(); });
    // A tap on the backdrop closes it, like the other dialogs' Cancel.
    sheet.addEventListener("click", (e) => {
      if (e.target !== sheet) return;
      const r = sheet.getBoundingClientRect();
      if (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom) sheet.close();
    });
  });
  window.addEventListener("popstate", () => sheets.forEach((s) => { if (s.open) s.close(); }));
  document.addEventListener("click", (e) => {
    const link = (e.target as Element).closest<HTMLAnchorElement>("a[href^='#']");
    const found = link && sheetFor(link.hash);
    if (!found) return;
    e.preventDefault();
    openSheet(found[0], found[1]);
  });
  // An address with a dialog's section (an old bookmark, or #art from elsewhere) opens that dialog.
  const atLoad = sheetFor(location.hash);
  if (atLoad) {
    try { history.replaceState(null, "", location.pathname + location.search); } catch { /* history unavailable */ }
    openSheet(atLoad[0], atLoad[1]);
  }

  // A Start Playing entry without a library key has no tracking or preference controls.
  if (!head.dataset.key) return;
  const menu = head.querySelector<HTMLDetailsElement>(".more");
  const toastEl = document.querySelector<HTMLElement>(".toast")!;
  let toastTimer: ReturnType<typeof setTimeout> | undefined;

  /** A short note at the bottom of the screen (role=status), only when a choice couldn't be saved. */
  function toast(text: string): void {
    toastEl.textContent = text;
    toastEl.classList.add("on");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.remove("on"), 6000);
  }

  if (menu) {
    const closeMenu = () => { menu.open = false; };
    document.addEventListener("click", (e) => {
      if (!menu.contains(e.target as Node)) closeMenu();
    });
    menu.addEventListener("keydown", (e) => {
      if (e.key === "Escape") { closeMenu(); menu.querySelector<HTMLElement>("summary")!.focus(); }
    });
    menu.addEventListener("click", (e) => {
      if ((e.target as Element).closest("a")) closeMenu();
    });
  }

  // A game marked played by hand (Remove from played, in the More menu): unmark it with the request Discover's Played list sends, then go
  // back to the library. Nothing is deleted; its rating and completion return if it is marked again. The question is asked on the page
  // because the phone app's WebView answers confirm() with false without showing it.
  const unplay = document.querySelector<HTMLButtonElement>("[data-unplay]");
  const ask = document.querySelector<HTMLElement>(".unplay-ask");
  if (unplay && ask) {
    const yes = ask.querySelector<HTMLButtonElement>("[data-unplay-yes]")!;
    const no = ask.querySelector<HTMLButtonElement>("[data-unplay-no]")!;
    const asking = (on: boolean) => {
      unplay.hidden = on;
      ask.hidden = !on;
      (on ? no : unplay).focus();
    };
    unplay.onclick = () => asking(true);
    no.onclick = () => asking(false);
    yes.onclick = async () => {
      yes.disabled = no.disabled = true;
      try {
        const r = await post({ unplay: unplay.dataset.unplay }, "/v1/discover");
        if (!r.ok) throw new Error(r.j.error || "");
        try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
        location.assign("/");
      } catch (e) {
        yes.disabled = no.disabled = false;
        const m = (e as Error).message;
        toast("Couldn't remove. " + (m === "Failed to fetch" || !m ? "Playd didn't answer." : m));
      }
    };
  }

  const buttons = head.querySelectorAll<HTMLButtonElement>("[data-pref]");
  const saved = (head.dataset.saved || "").split(" ");
  const max: Record<PrefName, number> = { rating: 5, favourite: 1 };

  const { current, display } = preferenceControls(buttons);

  // Shows the new value at once (the filled stars or heart are the confirmation); on failure puts back [before] and says why.
  function store(pref: PrefName, n: number, before: number, animate = false): Promise<void> {
    display(pref, n, animate ? before : undefined);
    return post({ game: key(head.dataset.key || ""), pref, value: n }, "/v1/prefs").then((r) => {
      if (!r.ok) throw new Error(r.j.error || "error");
      try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
    }).catch((e: Error) => {
      display(pref, before);
      toast("Couldn't save. " + (e.message === "Failed to fetch" || !e.message ? "Playd didn't answer." : e.message));
      throw e;
    });
  }

  buttons.forEach((b) => {
    b.onclick = () => {
      const pref = b.dataset.pref as PrefName;
      const before = current(pref);
      const n = before === Number(b.value) ? 0 : Number(b.value);
      store(pref, n, before, true).catch(() => {});
    };
  });

  // Play again (game_header.rs) puts the game on Start Playing or takes it off: shown at once, put back with a toast on failure.
  const again = head.querySelector<HTMLButtonElement>("#playagain");
  if (again) {
    const show = (on: boolean) => {
      again.setAttribute("aria-pressed", String(on));
      again.title = "Play again · " + (on ? "On Start Playing" : "Add to Start Playing");
    };
    again.onclick = () => {
      if (again.getAttribute("aria-busy") === "true") return;
      const on = again.getAttribute("aria-pressed") !== "true";
      show(on);
      again.setAttribute("aria-busy", "true");
      post({ ...JSON.parse(again.dataset.choice!), add: on }, "/v1/want").then((r) => {
        if (!r.ok) throw new Error(r.j.error || "");
        try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
      }).catch((e: Error) => {
        show(!on);
        toast("Couldn't save. " + (e.message === "Failed to fetch" || !e.message ? "Playd didn't answer." : e.message));
      }).finally(() => again.removeAttribute("aria-busy"));
    };
  }

  // One-time move of choices an older page kept in localStorage.
  (Object.keys(max) as PrefName[]).forEach((pref) => {
    const k = "playd:" + pref + ":" + head.dataset.key;
    const forget = () => { try { localStorage.removeItem(k); } catch (e) { /* storage blocked */ } };
    let v: number;
    try { v = Number(localStorage.getItem(k)); } catch (e) { return; }
    if (!(v >= 1 && v <= max[pref] && v % 1 === 0) || saved.indexOf(pref) >= 0) { forget(); return; }
    store(pref, v, 0).then(forget).catch(() => {});
  });
})();
