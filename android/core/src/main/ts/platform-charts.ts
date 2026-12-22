// The platform bars' tooltips (PlatformCharts.kt): hover, focus or tap a segment for its platform and time. Each bar has one
// <template class="ptt"> per segment, in the same order; the segment's data-pt is its index. The templates are the server's markup.

(function () {
  const tip = document.createElement("div");
  let cur: HTMLElement | null = null;
  tip.className = "ptip"; tip.setAttribute("role", "tooltip"); tip.hidden = true;
  document.body.appendChild(tip);

  function show(i: HTMLElement): void {
    if (cur === i && !tip.hidden) return;
    if (cur) cur.classList.remove("sel");
    cur = i; i.classList.add("sel");
    const tp = i.parentElement!.parentElement!.querySelectorAll<HTMLTemplateElement>("template.ptt");
    const t = tp[Number(i.dataset.pt)];
    if (!t) return;
    tip.innerHTML = t.innerHTML; tip.hidden = false;
    const b = i.getBoundingClientRect(), w = tip.offsetWidth;
    const x = Math.max(4, Math.min(b.left + b.width / 2 - w / 2, document.documentElement.clientWidth - w - 4));
    tip.style.left = (x + window.scrollX) + "px"; tip.style.top = (b.bottom + window.scrollY + 6) + "px";
  }
  function hide(): void { if (cur) cur.classList.remove("sel"); cur = null; tip.hidden = true; }
  function seg(e: Event): HTMLElement | null {
    const i = e.target as Element | null;
    return i && i.matches && i.matches(".bar.ptb i[data-pt]") ? i as HTMLElement : null;
  }

  document.addEventListener("mouseover", (e) => {
    const i = seg(e);
    if (i) show(i);
    else if (cur && document.activeElement !== cur && !((e.target as Element).closest && (e.target as Element).closest(".bar.ptb"))) hide();
  });
  document.addEventListener("focusin", (e) => { const i = seg(e); if (i) show(i); });
  document.addEventListener("focusout", (e) => { if (seg(e) === cur) hide(); });
  document.addEventListener("click", (e) => { const i = seg(e); if (i) show(i); else if (cur) hide(); });
  document.addEventListener("keydown", (e) => { if (e.key === "Escape" && cur) { cur.blur(); hide(); } });
  window.addEventListener("scroll", () => { if (cur && document.activeElement !== cur) hide(); }, { passive: true });
})();
