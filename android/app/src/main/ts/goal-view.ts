// The goal editor's fields (GoalView.kt): a template fills the list; done, its time, "time not known" and the counts keep each other consistent.
// Saving is report.ts (goalsave, goallist).

document.addEventListener("change", (e) => {
  const t = e.target as HTMLInputElement | HTMLSelectElement;
  if (t instanceof HTMLSelectElement && t.id === "gltpl") {
    const o = t.selectedOptions[0];
    if (o && o.dataset.text != null) (document.getElementById("gltext") as HTMLTextAreaElement).value = o.dataset.text;
  }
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
