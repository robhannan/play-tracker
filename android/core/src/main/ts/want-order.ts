// Keep normal touch scrolling everywhere except the grip.
(function () {
  const shelf = document.querySelector<HTMLElement>("#want .posters");
  if (!shelf || shelf.children.length < 2) return;
  const status = document.getElementById("want-status")!;
  // Locked by default so posters scroll and open normally; the switch reveals the grips.
  const lock = document.getElementById("want-reorder")!;
  lock.hidden = false;
  lock.onclick = () => {
    const on = lock.getAttribute("aria-checked") !== "true";
    lock.setAttribute("aria-checked", String(on));
    shelf!.classList.toggle("reordering", on);
  };
  const grip = (card: Element) => card.querySelector<HTMLButtonElement>(".want-grip")!;
  let saving = false;

  async function save(card: HTMLElement, originalNext: Element | null) {
    if (card.nextElementSibling === originalNext) return;
    saving = true;
    status.textContent = "";
    const next = card.nextElementSibling;
    try {
      const result = await post({ move: grip(card).dataset.id, before: next && grip(next).dataset.id }, "/v1/want/move");
      if (!result.ok) throw new Error(result.j.error || "Try again.");
    } catch (error) {
      const focused = document.activeElement === grip(card);
      shelf!.insertBefore(card, originalNext);
      if (focused) grip(card).focus();
      status.textContent = "Couldn’t save order. " + (error instanceof Error ? error.message : "Try again.");
    } finally {
      saving = false;
    }
  }

  let dragging = false;
  shelf.addEventListener("keydown", (e) => {
    if (!(e.target as Element).matches(".want-grip") || !["ArrowLeft", "ArrowRight"].includes(e.key)) return;
    e.preventDefault();
    if (saving || dragging) return;
    const card = (e.target as HTMLElement).closest<HTMLElement>(".gc")!;
    const next = card.nextElementSibling;
    const other = e.key === "ArrowLeft" ? card.previousElementSibling : next;
    if (!other) return;
    shelf.insertBefore(card, other === next ? other.nextElementSibling : other);
    grip(card).focus();
    card.scrollIntoView({ block: "nearest", inline: "nearest" });
    void save(card, next);
  });

  shelf.ondragstart = (e) => e.preventDefault();
  shelf.addEventListener("pointerdown", (e) => {
    const target = e.target as Element;
    const card = target.closest<HTMLElement>(".gc");
    if (!card || !shelf.classList.contains("reordering") || saving || dragging || !e.isPrimary || e.button !== 0 || target.closest("details")) return;
    if (e.pointerType !== "mouse" && !target.closest(".want-grip")) return;
    const next = card.nextElementSibling;
    let current = Array.from(shelf.children).indexOf(card);
    const start = card.getBoundingClientRect();
    const offset = e.clientX - start.left;
    const step = start.width + parseFloat(getComputedStyle(shelf).columnGap);
    let x = e.clientX, frame = 0;
    const listeners = new AbortController();
    const options = { signal: listeners.signal };

    const position = () => {
      const bounds = shelf.getBoundingClientRect();
      const speed = Math.min(14, Math.max(0, 36 - Math.min(x - bounds.left, bounds.right - x)) / 2);
      if (speed) shelf.scrollLeft += x < bounds.left + 36 ? -speed : speed;
      const left = Math.max(bounds.left, Math.min(x - offset, bounds.right - start.width));
      const first = bounds.left - shelf.scrollLeft;
      const index = Math.max(0, Math.min(shelf.children.length - 1, Math.round((left - first) / step)));
      if (index !== current) {
        const slot = shelf.children[index];
        shelf.insertBefore(card, index > current ? slot.nextElementSibling : slot);
        current = index;
      }
      card.style.transform = "translateX(" + (left - first - index * step) + "px)";
    };
    function tick() {
      position();
      frame = requestAnimationFrame(tick);
    }
    window.addEventListener("pointermove", (event) => {
      if (event.pointerId !== e.pointerId) return;
      x = event.clientX;
      if (dragging || Math.abs(x - e.clientX) < 5) return;
      dragging = true;
      shelf.setPointerCapture(e.pointerId);
      shelf.classList.add("sorting");
      card.classList.add("moving");
      tick();
    }, options);

    const finish = (cancel: boolean) => {
      listeners.abort();
      if (!dragging) return;
      cancelAnimationFrame(frame);
      dragging = false;
      shelf.classList.remove("sorting");
      card.classList.remove("moving");
      card.style.removeProperty("transform");
      if (cancel) shelf.insertBefore(card, next);
      else void save(card, next);
    };
    window.addEventListener("pointerup", (event) => {
      if (event.pointerId !== e.pointerId) return;
      if (dragging) { x = event.clientX; position(); }
      finish(false);
    }, options);
    window.addEventListener("pointercancel", (event) => {
      if (event.pointerId === e.pointerId) finish(true);
    }, options);
    shelf.addEventListener("lostpointercapture", (event) => {
      if (event.target === shelf && event.pointerId === e.pointerId) finish(true);
    }, options);
    window.addEventListener("blur", () => finish(true), options);
    window.addEventListener("keydown", (event) => { if (event.key === "Escape") finish(true); }, options);
  });
})();
