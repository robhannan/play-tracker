(function () {
  const template = document.querySelector<HTMLTemplateElement>("#continue-row");
  if (!template) return;
  function showPreferences(badge: HTMLElement, favourite = false, rating = 0) {
    badge.hidden = !favourite && !rating;
    if (badge.hidden) return;
    badge.querySelector<HTMLElement>(".play-heart")!.hidden = !favourite;
    badge.querySelector<HTMLElement>(".play-rating")!.hidden = !rating;
    badge.querySelector("b")!.textContent = String(rating);
    badge.setAttribute(
      "aria-label",
      [favourite ? "Favourite" : "", rating ? "Rated " + rating + " out of 5" : ""].filter(Boolean).join(", "),
    );
  }
  const cards = document.querySelectorAll("#totals > article");
  document.querySelectorAll<HTMLElement>("#continue [data-plays]").forEach(function (group) {
    const items = JSON.parse(group.dataset.plays!) as [number, string, string?, boolean?, number?][];
    let offset = 0;
    function append() {
      const end = Math.min(offset + 10, items.length);
      for (; offset < end; offset++) {
        const item = items[offset],
          card = cards[item[0]],
          row = template!.content.firstElementChild!.cloneNode(true) as HTMLElement;
        const name = card.querySelector(".gname")!.cloneNode(true) as HTMLElement,
          link = name.querySelector("a"),
          btn = row.querySelector("button")!;
        const tile = card.querySelector(".tile")!.cloneNode(true) as HTMLElement,
          time = card.querySelector(".gt");
        if (item[2]) {
          const image = new Image();
          image.referrerPolicy = "no-referrer";
          image.loading = "lazy";
          image.alt = "";
          image.onerror = () => {
            image.remove();
          };
          image.src = item[2];
          tile.appendChild(image);
        }
        row.prepend(tile);
        if (time) {
          const badge = document.createElement("span");
          badge.className = "play-time";
          badge.textContent = time.textContent;
          row.appendChild(badge);
        }
        row.querySelector(".gb")!.prepend(name);
        row.querySelector(".small")!.textContent = item[1] ? "Last played " + item[1] : "Last played date unknown";
        if (link) {
          btn.dataset.game = link.getAttribute("href")!;
          showPreferences(row.querySelector<HTMLElement>(".play-prefs")!, item[3], item[4]);
          btn.setAttribute("aria-label", btn.textContent + " " + name.textContent + " · Continue Playing");
          row.querySelector("summary")!.setAttribute("aria-label", "Actions for " + name.textContent);
        } else row.querySelector("details")!.remove();
        group.appendChild(row);
      }
    }
    append();
    group.addEventListener(
      "scroll",
      function () {
        if (offset < items.length && group.scrollWidth - group.clientWidth - group.scrollLeft < 400) append();
      },
      { passive: true },
    );
  });
  document.querySelectorAll(".play-strip").forEach(function (strip) {
    const heading = strip.closest("section")!.querySelector("h2")!;
    const controls = document.createElement("span");
    controls.className = "play-arrows";
    function arrow(direction: number, label: string) {
      const b = document.createElement("button");
      b.type = "button";
      b.textContent = direction < 0 ? "‹" : "›";
      b.setAttribute("aria-label", label);
      b.onclick = function (e) {
        e.preventDefault();
        strip.scrollBy({
          left: direction * strip.clientWidth * 0.85,
          behavior: matchMedia("(prefers-reduced-motion: reduce)").matches ? "instant" : "smooth",
        });
      };
      controls.appendChild(b);
      return b;
    }
    const prev = arrow(-1, "Previous games"),
      next = arrow(1, "Next games");
    heading.appendChild(controls);
    function update() {
      controls.hidden = strip.scrollWidth <= strip.clientWidth + 1;
      prev.disabled = strip.scrollLeft < 1;
      next.disabled = strip.scrollLeft + strip.clientWidth >= strip.scrollWidth - 1;
    }
    strip.addEventListener("scroll", update, { passive: true });
    if (window.ResizeObserver) new ResizeObserver(update).observe(strip);
    update();
  });
  function closeMenus(except?: Element | null) {
    document.querySelectorAll<HTMLDetailsElement>(".play-actions[open]").forEach(function (m) {
      if (m !== except) m.open = false;
    });
  }
  document.addEventListener("click", function (e) {
    closeMenus((e.target as Element).closest(".play-actions"));
  });
  document.addEventListener("keydown", function (e) {
    const m = document.querySelector(".play-actions[open]");
    if (m && e.key === "Escape") {
      closeMenus();
      m.querySelector("summary")!.focus();
    }
  });
})();
