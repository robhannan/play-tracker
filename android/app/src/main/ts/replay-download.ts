// "Save as PNG" on the Replay summary card (ReplayDownload.kt): paints a copy of the card on a canvas (background, rings, the marks,
// text line by line, the posters) and downloads it. Posters from other hosts go through the receiver's cover proxy (data-cover).

(function () {
  const button = document.querySelector<HTMLButtonElement>(".card .save");
  if (!button) return;
  const status = document.getElementById("save-status")!;

  function cover(tile: HTMLElement): Promise<HTMLImageElement | null> {
    const img = tile.querySelector("img");
    if (!img) return Promise.resolve(null);
    return new Promise((resolve) => {
      const pic = new Image(), timer = setTimeout(() => resolve(null), 12000);
      pic.onload = pic.onerror = () => { clearTimeout(timer); resolve(pic.naturalWidth ? pic : null); };
      pic.src = img.src.startsWith("data:") || img.src.startsWith(location.origin + "/") ? img.src : tile.dataset.cover || "";
    });
  }

  function paint(card: HTMLElement, images: (HTMLImageElement | null)[]): HTMLCanvasElement {
    const box = card.getBoundingClientRect(), w = box.width, h = box.height;
    const canvas = document.createElement("canvas"), scale = Math.min(1200 / w, 4096 / h);
    canvas.width = Math.round(w * scale); canvas.height = Math.round(h * scale);
    const c = canvas.getContext("2d")!;
    c.scale(scale, scale);
    function rounded(x: number, y: number, width: number, height: number, r: number): void {
      c.beginPath(); c.roundRect(x, y, width, height, r);
    }
    rounded(0, 0, w, h, 28); c.clip();
    const g = c.createLinearGradient(0, 0, w, h);
    g.addColorStop(0, "#5123cc"); g.addColorStop(.72, "#96144e"); g.addColorStop(1, "#c34318");
    c.fillStyle = g; c.fillRect(0, 0, w, h);
    c.strokeStyle = "#ffffff12"; c.lineWidth = 2;
    for (let r = 19; r < 2 * (w + h); r += 20) {
      c.beginPath(); c.arc(w * 1.13, h * .05, r, 0, Math.PI * 2); c.stroke();
    }
    const stats = card.querySelector(".cs")!.getBoundingClientRect();
    c.setLineDash([4, 3]); c.strokeStyle = "#ffffff88"; c.lineWidth = 1;
    c.beginPath(); c.moveTo(stats.left - box.left, stats.top - box.top); c.lineTo(stats.right - box.left, stats.top - box.top); c.stroke(); c.setLineDash([]);

    // The wordmark and Replay mark are paths and circles with inherited colours.
    function shape(el: SVGGraphicsElement, m: DOMMatrix, style: CSSStyleDeclaration): void {
      c.save(); c.transform(m.a, m.b, m.c, m.d, m.e - box.left, m.f - box.top);
      const path = new Path2D(el.getAttribute("d") || "");
      if (el instanceof SVGCircleElement) path.arc(el.cx.baseVal.value, el.cy.baseVal.value, el.r.baseVal.value, 0, Math.PI * 2);
      if (style.fill !== "none") { c.fillStyle = style.fill; c.fill(path, style.fillRule as CanvasFillRule); }
      if (style.stroke !== "none") {
        c.strokeStyle = style.stroke; c.lineWidth = parseFloat(style.strokeWidth);
        c.lineJoin = style.strokeLinejoin as CanvasLineJoin; c.lineCap = style.strokeLinecap as CanvasLineCap; c.stroke(path);
      }
      c.restore();
    }
    card.querySelectorAll<SVGGraphicsElement>(".ch path,.ch circle").forEach((el) => shape(el, el.getScreenCTM()!, getComputedStyle(el)));
    const icon = card.querySelector(".ci");
    if (icon) {
      const symbol = document.querySelector<SVGSymbolElement>(icon.querySelector("use")!.getAttribute("href")!)!;
      const v = symbol.viewBox.baseVal, b = icon.getBoundingClientRect(), k = Math.min(b.width / v.width, b.height / v.height);
      c.save(); c.translate(b.left - box.left + b.width / 2, b.top - box.top + b.height / 2); c.scale(k, k);
      c.translate(-v.x - v.width / 2, -v.y - v.height / 2); c.fillStyle = "white";
      c.fill(new Path2D(symbol.querySelector("path")!.getAttribute("d") || ""), "evenodd"); c.restore();
    }

    function font(style: CSSStyleDeclaration): void {
      c.font = style.fontWeight + " " + style.fontSize + " " + style.fontFamily;
      if ("letterSpacing" in c) c.letterSpacing = style.letterSpacing === "normal" ? "0px" : style.letterSpacing;
      c.fillStyle = style.color; c.textBaseline = "middle";
    }
    card.querySelectorAll<HTMLElement>(".ch b,.cl,li,dt,dd").forEach((el) => {
      const style = getComputedStyle(el), node = el.lastChild!, range = document.createRange();
      font(style); c.globalAlpha = Number(style.opacity);
      // One draw per visual line, preserving kerning, Unicode and the inline platform icon.
      let line = "", rect: DOMRect | null = null, index = 0;
      function flush(): void {
        if (!rect) return;
        const x = rect.left - box.left, y = rect.top - box.top + rect.height / 2;
        if (el.localName === "li" && rect.top < el.getBoundingClientRect().top + rect.height) {
          c.textAlign = "right"; c.fillText((Array.from(el.parentNode!.children).indexOf(el) + 1) + ". ", x, y); c.textAlign = "left";
        }
        c.fillText(style.textTransform === "uppercase" ? line.toUpperCase() : line, x, y);
      }
      for (const ch of node.textContent || "") {
        range.setStart(node, index); index += ch.length; range.setEnd(node, index);
        const next = range.getBoundingClientRect();
        if (!rect || Math.abs(next.top - rect.top) > 1) { flush(); line = ""; rect = next; }
        line += ch;
      }
      flush(); c.globalAlpha = 1;
    });
    card.querySelectorAll<HTMLElement>(".po").forEach((tile, i) => {
      const b = tile.getBoundingClientRect(), style = getComputedStyle(tile), tw = tile.offsetWidth, th = tile.offsetHeight;
      c.save(); c.translate(b.left - box.left + b.width / 2, b.top - box.top + b.height / 2);
      if (style.transform !== "none") { const m = new DOMMatrix(style.transform); c.transform(m.a, m.b, m.c, m.d, 0, 0); }
      rounded(-tw / 2, -th / 2, tw, th, parseFloat(style.borderRadius));
      const img = images[i], inner = tile.querySelector("img"), contain = !!inner && getComputedStyle(inner).objectFit === "contain";
      c.fillStyle = contain ? "white" : style.backgroundColor; c.shadowColor = "#0006"; c.shadowBlur = 12 * scale; c.shadowOffsetY = 5 * scale; c.fill();
      c.shadowColor = "transparent"; c.clip();
      if (img) {
        const ratio = (contain ? Math.min : Math.max)(tw / img.naturalWidth, th / img.naturalHeight);
        const iw = img.naturalWidth * ratio, ih = img.naturalHeight * ratio;
        c.drawImage(img, -iw / 2, -ih / 2, iw, ih);
      } else {
        font(getComputedStyle(tile.querySelector("b")!)); c.textAlign = "center"; c.fillText(tile.textContent || "", 0, 0, tw);
      }
      c.restore();
    });
    return canvas;
  }

  button.addEventListener("click", async () => {
    button.disabled = true; status.textContent = "Preparing PNG…";
    let copy: HTMLElement | undefined;
    try {
      const card = button.closest<HTMLElement>(".card")!;
      const images = await Promise.all(Array.from(card.querySelectorAll<HTMLElement>(".po"), cover));
      copy = card.cloneNode(true) as HTMLElement;
      copy.querySelector("button")!.remove(); copy.classList.remove("rv");
      copy.style.cssText = "position:fixed;left:0;top:0;width:400px;padding:22px;visibility:hidden;pointer-events:none";
      document.body.appendChild(copy);
      const canvas = paint(copy, images);
      const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, "image/png"));
      if (!blob) throw Error();
      const link = document.createElement("a");
      link.download = "Playd-Replay-" + button.dataset.year + ".png"; link.href = URL.createObjectURL(blob);
      document.body.appendChild(link); link.click(); link.remove();
      setTimeout(() => URL.revokeObjectURL(link.href), 60000);
      status.textContent = "";
    } catch (e) {
      status.textContent = "Could not save the card. Please try again.";
    } finally {
      if (copy) copy.remove();
      button.disabled = false;
    }
  });
})();
