// The goal editors (goal_view.rs). The list: one row per goal, Add goal, remove, and a template that replaces the rows ("The current list"
// puts back the rows the page came with). A goal's progress: done, its time, "time not known" and the counts keep each other consistent.
// Saving is report.ts (goalsave, goallist).

(function () {
  const rows = document.querySelector<HTMLOListElement>(".glrows");
  const blank = document.getElementById("glrow") as HTMLTemplateElement | null;
  if (!rows || !blank) return;
  const MAX = 40;
  const original = Array.from(rows.children).map((r) => r.cloneNode(true) as HTMLElement);
  const add = document.querySelector<HTMLButtonElement>("[data-act=goaladd]")!;
  const sync = () => { add.disabled = rows.children.length >= MAX; };
  const newRow = (): HTMLLIElement => (blank.content.firstElementChild as HTMLLIElement).cloneNode(true) as HTMLLIElement;
  type TemplateGoal = { name: string; story: boolean; total: number | null; icon: string };

  add.onclick = () => {
    if (rows.children.length >= MAX) return;
    const r = newRow();
    rows.appendChild(r);
    sync();
    r.querySelector("input")!.focus();
  };
  rows.addEventListener("click", (e) => {
    const rm = (e.target as Element).closest(".glrm");
    if (!rm) return;
    const r = rm.closest("li")!;
    // The last row empties instead, so there is always a row to type in.
    if (rows.children.length === 1) r.replaceWith(newRow());
    else {
      const next = (r.nextElementSibling || r.previousElementSibling)!.querySelector<HTMLButtonElement>(".glrm");
      r.remove();
      next?.focus();
    }
    sync();
  });
  document.getElementById("gltpl")!.addEventListener("change", (e) => {
    const o = (e.target as HTMLSelectElement).selectedOptions[0];
    if (!o) return;
    if (!o.dataset.goals) { rows.replaceChildren(...original.map((r) => r.cloneNode(true))); sync(); return; }
    const goals = JSON.parse(o.dataset.goals) as TemplateGoal[];
    rows.replaceChildren(...goals.map((g) => {
      const r = newRow();
      r.querySelector<HTMLInputElement>("input[name=name]")!.value = g.name;
      r.querySelector<HTMLInputElement>("input[name=total]")!.value = g.total == null ? "" : String(g.total);
      r.querySelector<HTMLSelectElement>("select[name=icon]")!.value = g.icon;
      r.querySelector<HTMLInputElement>("input[name=story]")!.checked = g.story;
      return r;
    }));
    sync();
  });
  sync();
})();

document.addEventListener("change", (e) => {
  const t = e.target as HTMLInputElement | HTMLSelectElement;
  const f = t.closest && t.closest(".gform");
  if (!f) return;
  const field = (name: string) => f.querySelector<HTMLInputElement>("input[name=" + name + "]")!;
  const at = field("at"), dn = field("done"), uk = field("unk");
  const now = (): string => { const d = new Date(); d.setMinutes(d.getMinutes() - d.getTimezoneOffset()); return d.toISOString().slice(0, 16); };
  const checked = t instanceof HTMLInputElement && t.checked;
  if (t.name === "unk" && checked) { at.value = ""; dn.checked = true; }
  if (t.name === "at" && at.value) uk.checked = false;
  if (t.name === "done" && checked && !at.value && !uk.checked) at.value = now();
  if (t.name === "count" || t.name === "total") {
    const c = parseInt(field("count").value, 10), n = parseInt(field("total").value, 10);
    if (c >= n && !dn.checked) { dn.checked = true; if (!at.value) at.value = now(); }
  }
});
