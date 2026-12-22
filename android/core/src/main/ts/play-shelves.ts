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
  // Lazy images can stay pending indefinitely off screen. Only animate visible shelf tiles.
  const loader = document.querySelector("#want-loading .widget-loader")!;
  const covers = new IntersectionObserver((entries) => {
    for (const { target: tile, isIntersecting } of entries) {
      const indicator = tile.querySelector(".widget-loader");
      if (!isIntersecting || tile.querySelector("img")?.complete !== false) {
        indicator?.remove();
      } else if (!indicator) {
        tile.appendChild(loader.cloneNode(true));
      }
    }
  });
  function watchCover(tile: Element) {
    const image = tile.querySelector("img");
    if (!image || image.complete) return;
    function done() {
      covers.unobserve(tile);
      tile.querySelector(".widget-loader")?.remove();
    }
    image.addEventListener("load", done, { once: true });
    image.addEventListener("error", done, { once: true });
    covers.observe(tile);
  }
  document.querySelectorAll("#want .play-strip .tile").forEach(watchCover);
  const cards = document.querySelectorAll("#totals > article");
  document.querySelectorAll<HTMLElement>("#continue [data-plays]").forEach(function (group) {
    group.querySelector(".widget-loader")?.remove();
    const items = JSON.parse(group.dataset.plays!) as [number, string, (string[] | null)?, boolean?, number?][];
    // Update mounted badges and the data for cards that have not yet scrolled into view.
    window.addEventListener("playd-preference", event => {
      const { game, pref, value } = (event as CustomEvent).detail;
      const index = items.findIndex(item => cards[item[0]].querySelector(".gname a")?.getAttribute("href") === game);
      if (index < 0) return;
      const item = items[index];
      if (pref === "rating") item[4] = value;
      else item[3] = !!value;
      const badge = group.children[index]?.querySelector<HTMLElement>(".play-prefs");
      if (badge) showPreferences(badge, item[3], item[4]);
    });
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
        const source = card.querySelector(".tile")!;
        const tile = source.cloneNode(false) as HTMLElement;
        const time = card.querySelector(".gt");
        function useTile() {
          tile.replaceChildren(...Array.from(source.children, (child) => child.cloneNode(true)));
          const cover = tile.querySelector("img");
          if (!cover) return;
          watchCover(tile);
          // Keep portrait and square covers intact, using their colours to fill the sides.
          cover.onload = () => {
            if (!cover.naturalWidth || cover.naturalWidth > cover.naturalHeight) return;
            const background = cover.cloneNode(true) as HTMLImageElement;
            background.alt = "";
            background.className = "play-blur";
            tile.classList.add("play-cover");
            tile.prepend(background);
          };
        }
        const wide = item[2] ?? [];
        function loadWide(index: number) {
          if (index >= wide.length) return useTile();
          const image = new Image();
          image.referrerPolicy = "no-referrer";
          image.loading = "lazy";
          image.alt = "";
          image.src = wide[index];
          tile.appendChild(image);
          watchCover(tile);
          image.onerror = () => { image.remove(); loadWide(index + 1); };
        }
        loadWide(0);
        row.prepend(tile);
        if (time) {
          const badge = document.createElement("span");
          badge.className = "play-time";
          // Reuse the library's labelled platform icons, including merged games.
          for (const platform of card.querySelectorAll(".gm > summary > [role=img]")) {
            badge.appendChild(platform.cloneNode(true));
          }
          const duration = document.createElement("span");
          duration.textContent = time.textContent;
          badge.appendChild(duration);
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
