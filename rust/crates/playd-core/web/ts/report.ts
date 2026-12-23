// The report's controls (Html.JS, on the report and on game pages): merge, split, reset, hide and restore, assign, artwork, IGDB and
// SteamGridDB pins, story and DLC completion, goals, and the "updated N minutes ago" line. Uses api.ts, sgdb-id.ts and igdb-id.ts.

(function () {
  type Body = Record<string, unknown>;
  type AchRef = { source: string; source_game_id: string; ach_id: string };

  const byId = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T | null;
  const finishToggle = byId<HTMLButtonElement>("finish-toggle");
  if (finishToggle) {
    const dateRow = byId("finish-date")!;
    const date = byId<HTMLInputElement>("stdate")!;
    const clear = byId<HTMLButtonElement>("finish-clear")!;
    const card = finishToggle.closest<HTMLElement>(".finish-card")!;
    const actions = card.querySelector<HTMLElement>(".finish-actions")!;
    const completed = actions.hidden;
    const savedDate = card.querySelector("time");
    const updateClear = () => { clear.disabled = !date.value; };
    date.oninput = updateClear;
    clear.onclick = () => { date.value = ""; updateClear(); date.focus(); };
    finishToggle.onclick = () => {
      const editing = dateRow.hidden;
      finishToggle.setAttribute("aria-expanded", String(editing));
      dateRow.hidden = !editing;
      if (savedDate) savedDate.hidden = editing;
      if (completed) actions.hidden = !editing;
      if (!editing) date.value = date.defaultValue;
      updateClear();
    };
  }

  const extra = byId<HTMLInputElement>("stextra");
  const picker = byId<HTMLSelectElement>("stach");
  const campaigns = byId("stcampaigns");

  function campaignFields(): void {
    if (!picker || !campaigns) return;
    const selected = Array.from(picker.selectedOptions);
    campaigns.hidden = selected.length < 2 || !document.querySelector<HTMLInputElement>("input[name=stneed][value=all]")!.checked;
    const box = campaigns.querySelector("div")!;
    box.textContent = "";
    if (campaigns.hidden) return;
    selected.forEach((option) => {
      const row = document.createElement("label"), field = document.createElement("input");
      row.textContent = option.textContent + " · " + (option.parentElement as HTMLOptGroupElement).label;
      field.type = "text"; field.maxLength = 120; field.placeholder = "Campaign name"; field.value = option.dataset.campaign || "";
      field.oninput = () => { option.dataset.campaign = field.value.trim(); };
      row.appendChild(field); box.appendChild(row);
    });
  }
  if (picker && campaigns) {
    picker.onchange = campaignFields;
    document.querySelectorAll<HTMLInputElement>("input[name=stneed]").forEach((r) => { r.onchange = campaignFields; });
  }
  if (extra) extra.onchange = () => {
    document.querySelectorAll<HTMLOptionElement>("#stach option[data-extra]").forEach((o) => {
      o.disabled = o.hidden = !extra.checked;
      if (o.disabled) o.selected = false;
    });
    campaignFields();
  };

  function say(el: Element, text: string, cls: string): void {
    const m = el.closest(".edit,.item,details.merge,section")?.querySelector(".msg");
    if (m) { m.textContent = text; m.className = "msg " + cls; }
  }

  const reload = byId<HTMLDialogElement>("reload")!;
  let saving: HTMLButtonElement | undefined;
  reload.oncancel = (event) => event.preventDefault();
  // A back/forward cache restore can bring back the previous page with its dialog still open.
  function resetSave() {
    if (!saving) return;
    saving.removeAttribute("aria-busy");
    saving.disabled = false;
    saving = undefined;
    reload.close();
  }
  window.addEventListener("pageshow", (event) => { if (event.persisted) resetSave(); });

  function send(btn: HTMLButtonElement, body: Body, url?: string, destination?: string): void {
    if (saving) return;
    saving = btn;
    btn.disabled = true;
    btn.setAttribute("aria-busy", "true");
    say(btn, "", "");
    reload.showModal();
    function failed(reason: string): void {
      resetSave();
      say(btn, "Failed: " + reason, "bad");
    }
    post(body, url).then((r) => {
      if (r.ok) {
        if (url === "/v1/story" || url === "/v1/discover" || body.pref === "platform") {
          try { sessionStorage.setItem("playedGameChanged", "1"); } catch { /* storage blocked */ }
        }
        const leave = () => {
          if (destination) location.assign(destination);
          else if (url === "/v1/want" && body.add === false && document.querySelector('.gamehead[data-key=""]')) location.replace("/#want");
          else if ((body.action === "split" || body.action === "hide") && location.pathname.indexOf("/game/") === 0) location.assign("/");
          else location.reload();
        };
        // A game page edit dialog added a history entry (game-header.ts): drop it first, so Back after the reload leaves the page.
        // Leave after the popstate event, not inside it: the phone app's Android WebView ignores a location.reload() made while
        // popstate is being dispatched (seen 2026-12-23, Chrome 159 WebView), which left the saving overlay up for good. The
        // timer covers a popstate that never comes.
        if ((history.state as { sheet?: boolean } | null)?.sheet) {
          let left = false;
          const once = () => { if (!left) { left = true; leave(); } };
          window.addEventListener("popstate", () => setTimeout(once, 0), { once: true });
          setTimeout(once, 1000);
          history.back();
        } else leave();
      } else {
        failed(r.j.error || "error");
      }
    }).catch(() => failed("network error"));
  }

  const editPlatform = byId<HTMLButtonElement>("edit-played") || byId<HTMLButtonElement>("edit-tracked");
  if (editPlatform) editPlatform.onclick = () => {
    const heading = document.querySelector(".gamehead h1")!;
    choosePlayedPlatforms(editPlatform, heading.querySelector("img")?.alt || heading.textContent || "", platforms => {
      const entry = byId<HTMLSelectElement>("tracked-platform")?.selectedOptions[0];
      if (entry) {
        send(editPlatform, { game: key(entry.dataset.key!), pref: "platform", trackedPlatform: entry.value, value: platforms }, "/v1/prefs");
      } else send(editPlatform, { editPlayed: editPlatform.dataset.id, platforms }, "/v1/discover");
    });
  };

  const form = byId<HTMLFormElement>("want-form");
  if (form) {
    const input = form.querySelector("input")!, submit = form.querySelector<HTMLButtonElement>("[type=submit]")!;
    const toggle = byId("want-toggle")!, box = byId("want-search")!;
    const results = byId("want-results")!, hits = byId("want-hits")!;
    const loading = byId("want-loading")!;
    let request = 0;
    function clearHits() {
      request++;
      loading.hidden = true;
      hits.textContent = "";
      results.hidden = true;
      submit.disabled = false;
      say(submit, "", "");
    }
    toggle.onclick = () => {
      box.hidden = !box.hidden;
      toggle.setAttribute("aria-expanded", String(!box.hidden));
      toggle.textContent = box.hidden ? "+ Add" : "Close";
      if (!box.hidden) input.focus();
    };
    input.oninput = clearHits;
    byId("want-close")!.onclick = () => { clearHits(); input.focus(); };
    form.onsubmit = async (e) => {
      e.preventDefault();
      if (!input.value.trim()) { say(submit, "Enter a game title", "bad"); input.focus(); return; }
      clearHits();
      const id = request;
      submit.disabled = true;
      loading.hidden = false;
      const unavailable = "Search unavailable. Try again later.";
      try {
        const r = await post({ title: input.value }, "/v1/want/search");
        if (id !== request) return;
        if (!r.ok) { say(submit, r.j.error || unavailable, "bad"); return; }
        if (!r.j.html) { say(submit, "No matches. Try a different name.", ""); return; }
        hits.innerHTML = r.j.html;
        results.hidden = false;
        say(submit, "", "");
      } catch {
        if (id === request) say(submit, unavailable, "bad");
      } finally {
        if (id === request) {
          loading.hidden = true;
          submit.disabled = false;
        }
      }
    };
  }

  const keysOf = (b: HTMLElement): KeyRef[] => (JSON.parse(b.dataset.keys || "[]") as string[]).map(key);
  async function showArtOptions(button: HTMLButtonElement, row: HTMLElement, sgdbId: number) {
    const results = row.querySelector<HTMLElement>(".art-results")!;
    const options = row.querySelector<HTMLElement>(".art-options")!;
    if (button.dataset.loaded) {
      results.hidden = !results.hidden;
      button.setAttribute("aria-expanded", String(!results.hidden));
      button.textContent = results.hidden ? button.dataset.label! : "Close";
      say(button, "", "");
      return;
    }
    const current = row.dataset.current, hero = row.dataset.hero;
    options.replaceChildren();
    function add(src: string, option: ArtOption, label: string) {
      const choice = document.createElement("button"), preview = document.createElement("img");
      choice.type = "button";
      choice.className = "quiet";
      choice.dataset.act = "art-select";
      choice.dataset.option = JSON.stringify(option);
      preview.alt = "";
      preview.referrerPolicy = "no-referrer";
      preview.onerror = () => {
        choice.remove();
        if (!options.childElementCount && !button.disabled) say(button, "No other images available.", "");
      };
      preview.src = src;
      choice.append(preview, label);
      options.append(choice);
    }
    if (hero && hero !== current) add(hero, { image: "backdrop" }, "Use backdrop");
    button.disabled = true;
    results.hidden = false;
    button.setAttribute("aria-expanded", "true");
    say(button, "Loading images…", "");
    try {
      const { ok, j } = await post({ sgdbId, role: row.dataset.role }, "/v1/art-options");
      if (!ok || !j.images) {
        say(button, j.error || "Could not load images.", "bad");
        return;
      }
      j.images.filter(o => o.image !== current && o.image !== hero)
        .forEach((option, i) => add(option.image, option, "Use image " + (i + 1)));
      say(button, options.childElementCount ? "Select an image to save it." : "No other images available.", "");
      button.dataset.loaded = "true";
      button.dataset.label = button.textContent!;
      button.textContent = "Close";
    } catch {
      say(button, "Could not load images. Try again.", "bad");
    } finally {
      button.disabled = false;
    }
  }

  const achOf = (o: HTMLOptionElement): AchRef => ({ source: o.dataset.s || "", source_game_id: o.dataset.g || "", ach_id: o.dataset.a || "" });
  const value = (root: ParentNode, sel: string) => root.querySelector<HTMLInputElement>(sel)!.value;

  const STORY: Record<string, string> = { storyach: "story_ach", storyno: "no_story", storynot: "not_finished", storyfin: "finished", storyreset: "reset" };
  const DLC: Record<string, string> = { dlctrack: "track", dlcfin: "finished", dlcnot: "not_finished", dlcremove: "remove", dlcreset: "reset" };

  /** The ending(s) picked in the Story picker, with also and need=all when there are several. */
  function endings(b: HTMLButtonElement, body: Body, need: ParentNode, max: number, none: string): boolean {
    const os = picker ? Array.from(picker.selectedOptions).map(achOf) : [];
    if (!os.length) { say(b, none, "bad"); return false; }
    if (os.length > max) { say(b, "Pick up to nine endings", "bad"); return false; }
    body.ach = os[0];
    if (os.length > 1) {
      body.also = os.slice(1);
      const nd = need.querySelector<HTMLInputElement>("input[name=stneed]:checked");
      if (nd && nd.value === "all") body.need = "all";
    }
    return true;
  }

  document.addEventListener("click", (e) => {
    const b = (e.target as Element).closest<HTMLButtonElement>("button[data-act]");
    if (!b) return;
    const a = b.dataset.act || "";
    if (a === "continue") {
      send(b, { drop: true, game: b.dataset.game }, "/v1/continue");
    } else if (a === "played") {
      send(b, { played: b.dataset.played, open: true }, "/v1/discover", b.dataset.page);
    } else if (a === "want") {
      send(b, JSON.parse(b.dataset.choice!), "/v1/want");
    } else if (a === "split" || a === "reset" || a === "hide" || a === "restore") {
      send(b, { action: a, keys: keysOf(b) });
    } else if (a === "primary") {
      send(b, { action: "primary", a: key(b.dataset.k || "") });
    } else if (a === "splitsel") {
      const ks = Array.from(b.parentElement!.querySelectorAll<HTMLInputElement>("input[data-k]:checked"), (c) => key(c.dataset.k || ""));
      if (!ks.length) { say(b, "Tick at least one key", "bad"); return; }
      send(b, { action: "split", keys: ks });
    } else if (a === "merge") {
      const box = b.closest<HTMLElement>("#merge")!, other = box.querySelector<HTMLButtonElement>(".merge-hit[aria-pressed=true]");
      if (!other) { say(b, "Choose a game first", "bad"); return; }
      send(b, { action: "merge", a: key(box.dataset.key!), b: key(other.dataset.k!) });
    } else if (a === "assign") {
      const it = b.closest<HTMLElement>(".item")!;
      send(b, { action: "assign", interval: { device: it.dataset.device, start: it.dataset.start }, game: key(it.querySelector("select")!.value) });
    } else if (a === "art-options" || a === "art-select") {
      const box = b.closest<HTMLElement>(".art-picker")!, row = b.closest<HTMLElement>(".art-row")!;
      const sgdbId = Number(box.dataset.id);
      if (a === "art-options") void showArtOptions(b, row, sgdbId);
      else {
        const option: ArtOption = b.dataset.option ? JSON.parse(b.dataset.option) : { image: "auto" };
        send(b, { ...option, use: "image", role: row.dataset.role, sgdbId, keys: keysOf(box) }, "/v1/art");
      }
    } else if (a === "artplat" || a === "artsgdb") {
      send(b, { use: a === "artplat" ? "platform" : "sgdb", keys: keysOf(b) }, "/v1/art");
    } else if (a === "igpin") {
      const tx = byId<HTMLInputElement>("igid")!.value.trim();
      if (!igid(tx)) { say(b, "Enter an IGDB id or an igdb.com/games/... address", "bad"); return; }
      send(b, { use: "igdb", igdbId: tx, keys: keysOf(b) }, "/v1/art");
    } else if (a === "sgpin") {
      const n = sgid(byId<HTMLInputElement>("sgid")!.value);
      if (!n) { say(b, "Enter a SteamGridDB id or a steamgriddb.com/game/... address", "bad"); return; }
      send(b, { use: "sgdb", sgdbId: n, keys: keysOf(b) }, "/v1/art");
    } else if (a === "perfect" || a === "reset_perfect") {
      send(b, { game: key(b.closest<HTMLElement>(".stctl")!.dataset.game || ""), action: a }, "/v1/story");
    } else if (Object.hasOwn(STORY, a)) {
      const w = b.closest<HTMLElement>(".stctl")!;
      const body: Body = { game: key(w.dataset.game || ""), action: STORY[a] };
      if (a === "storyach" && !endings(b, body, w, Infinity, "Pick an achievement first")) return;
      if (body.need === "all" && picker) {
        const names = Array.from(picker.selectedOptions, (o) => o.dataset.campaign || "");
        if (names.some(Boolean)) {
          if (!names.every(Boolean) || new Set(names.map((n) => n.toLowerCase())).size !== names.length) { say(b, "Give every campaign a different name", "bad"); return; }
          if (names.length > 9) { say(b, "Choose up to nine campaigns", "bad"); return; }
          body.campaigns = names.map((n) => ({ name: n }));
        }
      }
      if (a === "storyfin") { const dv = byId<HTMLInputElement>("stdate")!.value; if (dv) body.date = dv; }
      send(b, body, "/v1/story");
    } else if (Object.hasOwn(DLC, a)) {
      const w = b.closest<HTMLElement>(".stctl")!, row = b.closest<HTMLElement>("li[data-dlc]");
      const nm = row ? row.dataset.dlc || "" : byId<HTMLInputElement>("dlcname")!.value.trim();
      if (!nm) { say(b, "Enter the campaign name first", "bad"); return; }
      const body: Body = { game: key(w.dataset.game || ""), action: "dlc", dlc: nm, mode: DLC[a] };
      if (a === "dlctrack" && !endings(b, body, document, 9, "Pick the ending in the Story picker first")) return;
      if (a === "dlcfin") { const dd = byId<HTMLInputElement>("dlcdate"); if (dd && dd.value) body.date = dd.value; }
      send(b, body, "/v1/story");
    } else if (a === "goalsave") {
      const f = b.closest<HTMLElement>(".gform")!;
      const done = f.querySelector<HTMLInputElement>("input[name=done]")!.checked;
      const gb: Body = { game: key(f.dataset.game || ""), action: "progress", goal: f.dataset.goal, done };
      // A story goal may have no count fields.
      const opt = (sel: string) => f.querySelector<HTMLInputElement>(sel)?.value ?? "";
      const gc = opt("input[name=count]"), gn = opt("input[name=total]"), ga = value(f, "input[name=at]");
      if (gc !== "") gb.count = parseInt(gc, 10);
      if (gn !== "") gb.total = parseInt(gn, 10);
      const gu = f.querySelector<HTMLInputElement>("input[name=unk]");
      if (done && gu && gu.checked) gb.time_unknown = true;
      else if (done && ga) { const gd = new Date(ga); if (!isNaN(gd.getTime())) gb.at = gd.toISOString(); }
      send(b, gb, "/v1/goals");
    } else if (a === "goallist" || a === "goalclear") {
      const gw = b.closest<HTMLElement>(".glctl")!;
      const gl: Body = { game: key(gw.dataset.game || ""), action: a === "goallist" ? "list" : "clear" };
      if (a === "goallist") {
        const goals: Body[] = [];
        for (const r of Array.from(gw.querySelectorAll<HTMLElement>(".glrow"))) {
          const name = value(r, "input[name=name]").trim(), total = value(r, "input[name=total]").trim();
          if (!name) continue;
          const g: Body = { name, group: r.querySelector<HTMLInputElement>("input[name=story]")!.checked ? "story" : "full" };
          if (r.dataset.id) g.id = r.dataset.id;
          const icon = r.querySelector<HTMLSelectElement>("select[name=icon]")!.value;
          if (icon) g.icon = icon;
          if (total) {
            const n = Number(total);
            if (!Number.isInteger(n) || n < 1 || n > 100000) { say(b, "A total must be a whole number from 1 to 100,000 (" + name + ")", "bad"); return; }
            g.total = n;
          }
          goals.push(g);
        }
        if (!goals.length) { say(b, "Add a goal first", "bad"); return; }
        gl.goals = goals;
      } else if (!confirm("Remove the goals and their progress?")) return;
      send(b, gl, "/v1/goals");
    }
  });

  // The game page's "Merge with another game" dialog: a live search over the library, loaded the first time it opens.
  const merge = byId("merge");
  if (merge) {
    const dialog = merge.closest("dialog")!, search = byId<HTMLInputElement>("merge-q")!, list = byId("merge-hits")!;
    const button = merge.querySelector<HTMLButtonElement>("[data-act=merge]")!;
    const fold = (s: string) => s.normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase();
    let hits: { row: HTMLElement; b: HTMLButtonElement; name: string }[] = [];
    let loading = false, loaded = false;
    const pick = (b?: HTMLButtonElement) => {
      hits.forEach((h) => h.b.setAttribute("aria-pressed", String(h.b === b)));
      button.disabled = !b;
      button.textContent = b ? "Merge with " + b.dataset.name : "Merge";
    };
    // Every typed word must appear in the name, ignoring case and accents. At most 30 rows show.
    const filter = () => {
      const words = fold(search.value).split(/\s+/).filter(Boolean);
      let shown = 0;
      hits.forEach((h) => {
        const show = words.length > 0 && shown < 30 && words.every((w) => h.name.includes(w));
        if (show) shown++;
        h.row.hidden = !show;
        if (!show && h.b.getAttribute("aria-pressed") === "true") pick();
      });
      say(search, words.length && !shown ? "No games match" : "", "");
    };
    const load = () => {
      if (!dialog.open || loading || loaded) return;
      loading = true;
      say(search, "", "");
      post({ key: merge.dataset.key }, "/v1/merge-options").then((r) => {
        if (!r.ok) throw new Error(r.j.error || "error");
        list.innerHTML = r.j.html || "";
        hits = Array.from(list.querySelectorAll<HTMLButtonElement>(".merge-hit"), (b) => ({ row: b.parentElement!, b, name: fold(b.dataset.name || "") }));
        loaded = true;
        search.disabled = false;
        search.placeholder = "Search your games";
        search.focus();
        filter();
      }).catch((e: Error) => {
        say(search, "Couldn't load games: " + (e.message === "Failed to fetch" ? "network error" : e.message), "bad");
      }).finally(() => { loading = false; });
    };
    search.oninput = filter;
    // Enter picks the first match.
    search.onkeydown = (e) => {
      if (e.key !== "Enter") return;
      e.preventDefault();
      const first = hits.find((h) => !h.row.hidden);
      if (first) pick(first.b);
    };
    list.onclick = (e) => {
      const b = (e.target as Element).closest<HTMLButtonElement>(".merge-hit");
      if (b) pick(b);
    };
    new MutationObserver(load).observe(dialog, { attributes: true, attributeFilter: ["open"] });
    load();
  }

  // "Updated N minutes ago", kept current while the page is open.
  const upd = byId("upd");
  const then = upd ? Date.parse(upd.getAttribute("datetime") || "") : NaN;
  if (upd && !isNaN(then)) {
    const ago = (): string => {
      const s = Math.floor((Date.now() - then) / 1000), m = Math.floor(s / 60), h = Math.floor(m / 60), d = Math.floor(h / 24);
      return s < 60 ? "just now" : m < 60 ? (m === 1 ? "1 minute ago" : m + " minutes ago")
        : h < 24 ? (h === 1 ? "1 hour ago" : h + " hours ago") : d === 1 ? "yesterday" : d + " days ago";
    };
    setInterval(() => { upd.textContent = ago(); }, 60000);
  }
})();
