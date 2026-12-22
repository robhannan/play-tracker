// "Add played games" in the Library (BulkPlayedView): browse a platform's games or paste a list, tick what you played, save them all as Played.
// The ticks live here until Save; the server only accepts games it showed (POST /v1/played/bulk). Uses api.ts.

(function () {
  const dialog = document.getElementById("bulk-dialog") as HTMLDialogElement | null;
  const open = document.getElementById("bulk-open") as HTMLButtonElement | null;
  if (!dialog || !open) return;
  const PAGE = 40;
  const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
  const selected = new Map<string, { platforms: number[]; completed: boolean }>();
  const grid = $<HTMLElement>("bulk-browse-grid"), more = $<HTMLButtonElement>("bulk-more");
  const browseForm = $<HTMLFormElement>("bulk-browse-form"), platform = $<HTMLSelectElement>("bulk-platform"), filter = $<HTMLInputElement>("bulk-filter");
  const pasteForm = $<HTMLFormElement>("bulk-paste-form"), text = $<HTMLTextAreaElement>("bulk-text"), fallback = $<HTMLSelectElement>("bulk-default");
  const matches = $<HTMLElement>("bulk-matches"), count = $<HTMLElement>("bulk-count"), save = $<HTMLButtonElement>("bulk-save");
  const browseMsg = $<HTMLElement>("bulk-browse").querySelector<HTMLElement>(".msg")!;
  const pasteMsg = $<HTMLElement>("bulk-paste").querySelector<HTMLElement>(".msg")!;
  let offset = 0, browseRequest = 0, pasteRequest = 0, started = false, saving = false, typing = 0;

  function cards(id?: string): HTMLElement[] {
    return Array.from(dialog!.querySelectorAll<HTMLElement>(id ? '.bulk-card[data-id="' + id + '"]' : ".bulk-card[data-id]"));
  }
  function pick(card: Element): HTMLButtonElement { return card.querySelector<HTMLButtonElement>(".bulk-pick")!; }
  function done(card: Element): HTMLButtonElement { return card.querySelector<HTMLButtonElement>(".bulk-done")!; }
  function platformsOf(card: HTMLElement): number[] {
    return (card.dataset.platforms || "").split(" ").filter(Boolean).map(Number);
  }
  function update(): void {
    const n = selected.size;
    count.textContent = "";
    count.className = "msg";
    save.disabled = !n || saving;
    save.textContent = n ? "Save " + n + (n === 1 ? " game" : " games") : "Save as played";
  }
  /** Shows a game's state on every card of it (a game can appear in the browse grid and in several pasted lines). */
  function show(id: string): void {
    const s = selected.get(id);
    for (const c of cards(id)) {
      pick(c).setAttribute("aria-pressed", String(!!s));
      done(c).setAttribute("aria-pressed", String(!!s?.completed));
    }
  }
  function set(card: HTMLElement, on: boolean): void {
    const id = card.dataset.id!;
    if (on) selected.set(id, { platforms: platformsOf(card), completed: selected.get(id)?.completed ?? false });
    else selected.delete(id);
    show(id);
  }
  /** New cards show what is already ticked; a pasted line's accepted match is ticked unless the person already unticked that game. */
  function adopt(root: ParentNode): void {
    root.querySelectorAll<HTMLElement>(".bulk-card[data-id]").forEach(card => {
      const id = card.dataset.id!;
      if (!selected.has(id) && pick(card).getAttribute("aria-pressed") === "true") selected.set(id, { platforms: platformsOf(card), completed: false });
    });
  }
  function insert(into: HTMLElement, html: string): void {
    const t = document.createElement("template");
    t.innerHTML = html;
    adopt(t.content);
    into.append(t.content);
    for (const id of selected.keys()) show(id);
    update();
  }

  async function browse(reset: boolean): Promise<void> {
    const id = ++browseRequest;
    if (reset) { offset = 0; grid.replaceChildren(); }
    more.hidden = true;
    browseMsg.className = "msg";
    browseMsg.textContent = "Loading…";
    try {
      const { ok, j } = await post({ browse: Number(platform.value), offset, filter: filter.value.trim() }, "/v1/played/bulk");
      if (id !== browseRequest) return;
      if (!ok) { browseMsg.textContent = j.error || "Couldn’t load games."; browseMsg.className = "msg bad"; return; }
      insert(grid, j.html || "");
      browseMsg.textContent = grid.childElementCount ? "" : "No games found.";
      more.hidden = !j.more;
      offset += PAGE;
    } catch {
      if (id === browseRequest) { browseMsg.textContent = "Couldn’t load games. Check the connection."; browseMsg.className = "msg bad"; }
    }
  }

  async function match(): Promise<void> {
    const id = ++pasteRequest;
    const body = { match: text.value, platform: fallback.value };
    matches.replaceChildren();
    pasteMsg.className = "msg";
    let start: number | null | undefined = 0;
    try {
      while (start !== null && start !== undefined) {
        pasteMsg.textContent = "Matching…";
        const { ok, j } = await post({ ...body, start }, "/v1/played/bulk");
        if (id !== pasteRequest) return;
        if (!ok) { pasteMsg.textContent = j.error || "Couldn’t match the list."; pasteMsg.className = "msg bad"; return; }
        insert(matches, j.html || "");
        start = j.next;
        if (start !== null && start !== undefined) pasteMsg.textContent = "Matched " + start + " of " + j.total + "…";
      }
      const lines = matches.querySelectorAll(".bulk-line").length;
      const found = matches.querySelectorAll(".bulk-state.ok").length;
      pasteMsg.textContent = found + " of " + lines + (lines === 1 ? " line" : " lines") + " matched. Check the rest and tap the right game.";
    } catch {
      if (id === pasteRequest) { pasteMsg.textContent = "Couldn’t match the list. Check the connection."; pasteMsg.className = "msg bad"; }
    }
  }

  dialog.addEventListener("click", event => {
    const target = event.target as Element;
    const card = target.closest<HTMLElement>(".bulk-card[data-id]");
    if (!card) return;
    const id = card.dataset.id!;
    if (target.closest(".bulk-done")) {
      const s = selected.get(id);
      if (s) { s.completed = !s.completed; show(id); }
      return;
    }
    if (!target.closest(".bulk-pick")) return;
    const on = !selected.has(id);
    const group = card.dataset.group;
    if (on && group) {
      dialog.querySelectorAll<HTMLElement>('.bulk-card[data-group="' + group + '"]').forEach(other => {
        if (other !== card && selected.has(other.dataset.id!)) set(other, false);
      });
    }
    set(card, on);
    update();
  });
  function showTab(tab: HTMLElement): void {
    dialog!.querySelectorAll<HTMLButtonElement>("[role=tab]").forEach(t => {
      t.setAttribute("aria-selected", String(t === tab));
      $<HTMLElement>(t.getAttribute("aria-controls")!).hidden = t !== tab;
    });
    // The browse grid loads the first time it is shown (the dialog can open on Paste a list).
    if (tab.id === "bulk-tab-browse" && !started) { started = true; void browse(true); }
  }
  dialog.querySelectorAll<HTMLButtonElement>("[role=tab]").forEach(tab => {
    tab.onclick = () => {
      showTab(tab);
      if (tab.id === "bulk-tab-paste") text.focus();
    };
  });
  browseForm.onsubmit = e => { e.preventDefault(); clearTimeout(typing); void browse(true); };
  // Filter as you type, once typing pauses: each search is one IGDB request.
  filter.oninput = () => { clearTimeout(typing); typing = window.setTimeout(() => void browse(true), 450); };
  platform.onchange = () => { clearTimeout(typing); filter.value = ""; void browse(true); };
  more.onclick = () => void browse(false);
  pasteForm.onsubmit = e => {
    e.preventDefault();
    if (!text.value.trim()) { pasteMsg.textContent = "Paste or type at least one game."; pasteMsg.className = "msg bad"; return; }
    void match();
  };
  dialog.querySelectorAll<HTMLButtonElement>(".bulk-close,.bulk-cancel").forEach(b => { b.onclick = () => dialog.close(); });
  // The back button (or gesture) closes the dialog instead of leaving the page: opening adds a history entry, back pops it.
  let reloadOnBack = false;
  window.addEventListener("popstate", () => {
    if (reloadOnBack) location.reload();
    else if (dialog.open) dialog.close();
  });
  dialog.addEventListener("close", () => {
    if ((history.state as { bulkDialog?: boolean } | null)?.bulkDialog) history.back();
  });
  function openDialog(): void {
    dialog!.showModal();
    try { history.pushState({ bulkDialog: true }, ""); } catch { /* history unavailable */ }
  }
  open.onclick = () => {
    openDialog();
    showTab($("bulk-tab-browse"));
  };
  // "No games match" in the Library offers to add what was searched for: the dialog opens on Paste a list with the search as its one line,
  // matched straight away on any platform, so the usual Matched / Pick the right game choices follow.
  const find = document.getElementById("bulk-find") as HTMLButtonElement | null;
  const search = document.getElementById("q") as HTMLInputElement | null;
  if (find && search) {
    const label = () => {
      const q = search.value.trim();
      find.hidden = !q;
      find.textContent = "+ Add “" + (q.length > 40 ? q.slice(0, 39) + "…" : q) + "” as played";
    };
    search.addEventListener("input", label);
    window.addEventListener("hashchange", () => setTimeout(label));
    setTimeout(label);
    find.onclick = () => {
      const q = search.value.trim();
      if (!q) return;
      openDialog();
      showTab($("bulk-tab-paste"));
      text.value = q;
      fallback.value = "";
      // The text is already there, so go straight to the choices (on a phone they start below the box).
      void match().then(() => { if (dialog.open && matches.firstElementChild) pasteMsg.scrollIntoView({ block: "start", behavior: "smooth" }); });
    };
  }
  // Saving shows the report's loading animation (#reload), as every other save does, and the page reloads under it.
  const loading = document.getElementById("reload") as HTMLDialogElement | null;
  function stopSaving(): void {
    saving = false;
    loading?.close();
    update();
  }
  window.addEventListener("pageshow", event => { if (event.persisted && saving) stopSaving(); });
  save.onclick = async () => {
    if (!selected.size || saving) return;
    saving = true;
    update();
    loading?.showModal();
    const games = Array.from(selected, ([id, s]) => s.completed ? { id: Number(id), platforms: s.platforms, completed: true } : { id: Number(id), platforms: s.platforms });
    try {
      const { ok, j } = await post({ save: games }, "/v1/played/bulk");
      if (!ok) throw new Error(j.error || "Couldn’t save.");
      try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
      // Drop the dialog's history entry first, so Back after the reload doesn't land on the same page again.
      if ((history.state as { bulkDialog?: boolean } | null)?.bulkDialog) { reloadOnBack = true; history.back(); }
      else location.reload();
    } catch (e) {
      stopSaving();
      count.textContent = e instanceof Error && e.message !== "Failed to fetch" ? e.message : "Couldn’t save. Try again.";
      count.className = "msg bad";
    }
  };
})();
