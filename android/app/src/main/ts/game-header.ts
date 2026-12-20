// The game page header (core/report/GameHeader.kt): the More menu, Share, and the rating, favourite and bookmark buttons.
// Uses api.ts (key, post), which Html.JS puts first on the game page.
//
// Choices are sent with one of the game's source keys, never the rebuilt numeric game id. Choices an older page kept in this browser's
// localStorage are moved to the SHIELD once (only for a choice the SHIELD has never had for this game), then removed from the browser.

type PrefName = "rating" | "favourite" | "bookmark";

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
      const link = (e.target as Element).closest("a");
      if (!link) return;
      const target = document.getElementById(link.hash.slice(1));
      if (!target) return;
      if (target.closest("#advanced")) (document.getElementById("advanced") as HTMLDetailsElement).open = true;
      closeMenu();
    });
  }

  const buttons = head.querySelectorAll<HTMLButtonElement>("[data-pref]");
  const saved = (head.dataset.saved || "").split(" ");
  const max: Record<PrefName, number> = { rating: 5, favourite: 1, bookmark: 1 };

  function sparkle(button: HTMLButtonElement, delay: number): void {
    for (let j = 0; j < 7; j++) {
      const spark = document.createElement("i");
      spark.className = "spark";
      button.append(spark);
      const turn = "rotate(" + j * 360 / 7 + "deg) ";
      spark.animate({
        transform: [turn + "translateY(-8px) scale(.2)", turn + "translateY(-17px)", turn + "translateY(-24px) scale(0)"],
        opacity: [0, 1, 0],
      }, { duration: 410, delay, fill: "both", easing: "ease-out" }).onfinish = () => spark.remove();
    }
  }

  function display(pref: PrefName, n: number, from?: number): void {
    buttons.forEach((b) => {
      if (b.dataset.pref !== pref) return;
      const value = Number(b.value);
      const pressed = value <= n;
      b.setAttribute("aria-pressed", String(pressed));
      if (pref === "bookmark") return;
      const icon = b.querySelector("svg")!;
      icon.getAnimations?.().forEach((a) => a.cancel());
      b.querySelectorAll(".spark").forEach((spark) => spark.remove());
      if (from === undefined || pressed === (value <= from) || !icon.animate ||
          matchMedia("(prefers-reduced-motion: reduce)").matches) return;

      if (pref === "favourite") {
        if (pressed) {
          icon.animate({ transform: ["scale(.55)", "scale(1.35)", "scale(.95)", "none"] }, { duration: 340, easing: "ease-out" });
          sparkle(b, 45);
        }
        return;
      }
      // Follow the rating in either direction, starting with the first star that changes.
      const delay = 55 * (pressed ? value - from - 1 : from - value);
      const frames = pressed
        ? { transform: ["rotate(-108deg) scale(.45)", "rotate(13deg) scale(1.25)", "rotate(-5deg)", "none"] }
        : { transform: ["rotate(144deg) scale(1)", "rotate(-13deg) scale(.75)", "rotate(5deg)", "none"],
            fill: ["#ffce68", "transparent"], stroke: ["#ffce68", "#fff"] };
      icon.animate(frames, { duration: 480, delay, fill: "backwards", easing: "ease-out" });
      if (pressed && value === n) sparkle(b, delay + 150);
    });
  }

  function current(pref: PrefName): number {
    let n = 0;
    buttons.forEach((b) => {
      if (b.dataset.pref === pref && b.getAttribute("aria-pressed") === "true") n = Math.max(n, Number(b.value));
    });
    return n;
  }

  // Shows the new value at once (the filled stars or heart are the confirmation); on failure puts back [before] and says why.
  function store(pref: PrefName, n: number, before: number, animate = false): Promise<void> {
    display(pref, n, animate ? before : undefined);
    return post({ game: key(head.dataset.key || ""), pref, value: n }, "/v1/prefs").then((r) => {
      if (!r.ok) throw new Error(r.j.error || "error");
      if (pref !== "bookmark") {
        try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
      }
    }).catch((e: Error) => {
      display(pref, before);
      toast("Couldn't save. " + (e.message === "Failed to fetch" || !e.message ? "The SHIELD didn't answer." : e.message));
      throw e;
    });
  }

  buttons.forEach((b) => {
    b.onclick = () => {
      const pref = b.dataset.pref as PrefName;
      const before = current(pref);
      const n = before === Number(b.value) ? 0 : Number(b.value);
      store(pref, n, before, pref !== "bookmark").catch(() => {});
    };
  });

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
