// The achievements page's search, status, platform filter and sort (AchFilter.kt).

(function () {
  type Row = { el: HTMLElement; name: string; text: string; earned: string; time: number; rarity: number };
  const byId = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
  const q = byId<HTMLInputElement>("aq"), status = byId<HTMLSelectElement>("astatus"), sort = byId<HTMLSelectElement>("asort"), platform = byId<HTMLSelectElement>("aplatform");
  const groups = Array.from(document.querySelectorAll<HTMLElement>(".achlist"), (list) => ({
    list, section: list.closest("section")!,
    rows: Array.from(list.children as HTMLCollectionOf<HTMLElement>, (el): Row => {
      const name = el.querySelector("strong")!.textContent || "";
      const desc = el.querySelector(".adesc");
      return {
        el, name, text: (name + " " + (desc ? desc.textContent : "")).toLowerCase(),
        earned: el.dataset.earned || "", time: Number(el.dataset.time), rarity: Number(el.dataset.rarity),
      };
    }),
  }));
  const total = groups.reduce((n, g) => n + g.rows.length, 0);
  if (!total) return;
  const platforms = new Set(groups.map((g) => g.section.dataset.platform || ""));
  if (platforms.size > 1) {
    platforms.forEach((p) => platform.add(new Option(p, p)));
    platform.parentElement!.hidden = false;
  }
  if (!groups.some((g) => g.rows.some((r) => Number.isFinite(r.rarity)))) {
    sort.querySelectorAll("[value=rare],[value=common]").forEach((o) => o.remove());
  }
  const names = new Intl.Collator("en-GB", { numeric: true, sensitivity: "base" });
  function compare(a: Row, b: Row): number {
    const mode = sort.value;
    if (mode === "az" || mode === "za") return names.compare(a.name, b.name) * (mode === "az" ? 1 : -1);
    const byDate = mode === "new" || mode === "old";
    const field = byDate ? "time" : "rarity";
    const x = a[field], y = b[field];
    if (Number.isFinite(x) && Number.isFinite(y)) return (mode === "new" || mode === "common") ? y - x : x - y;
    if (Number.isFinite(x)) return -1;
    if (Number.isFinite(y)) return 1;
    return byDate ? Number(b.earned) - Number(a.earned) : 0;
  }
  function reorder(): void {
    groups.forEach((g) => g.rows.slice().sort(compare).forEach((r) => g.list.appendChild(r.el)));
  }
  function filter(): void {
    const term = q.value.trim().toLowerCase();
    let count = 0;
    for (const g of groups) {
      const selected = !platform.value || platform.value === g.section.dataset.platform;
      let matches = 0;
      for (const r of g.rows) {
        r.el.hidden = (status.value !== "" && r.earned !== status.value) || !r.text.includes(term);
        if (!r.el.hidden) matches++;
      }
      // Keep the source's missing-details note when it explains an empty locked list.
      const note = g.section.querySelector<HTMLElement>(".amissing");
      if (note) note.hidden = !!term || (status.value === "1" && note.hasAttribute("data-locked"));
      g.section.hidden = !selected || (!matches && (!note || note.hidden));
      if (selected) count += matches;
    }
    byId("acount").textContent = count ? count + " of " + total + " listed" : "No listed achievements match.";
  }
  q.addEventListener("input", filter);
  status.addEventListener("change", filter);
  platform.addEventListener("change", filter);
  sort.addEventListener("change", reorder);
  byId("areset").addEventListener("click", () => {
    q.value = status.value = platform.value = "";
    sort.value = "new";
    reorder();
    filter();
  });
  if (sort.value !== "new") reorder();
  filter();
  byId("achfilters").hidden = false;
})();
