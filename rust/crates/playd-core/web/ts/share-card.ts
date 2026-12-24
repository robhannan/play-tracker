// Share on the game page (share_card.rs): opens the game's card in a dialog and paints a copy of it on a canvas (background, rings,
// backdrop, the marks, text line by line, the poster), adapted from the Replay card's download (replay-download.ts). The PNG is made
// only when Share image or Save image is tapped (then kept for the next tap), so opening the card costs nothing. It is shared as a file
// where the browser can, and saved otherwise; in the phone app, whose WebView can do neither, both go through its `PlaydApp` bridge
// (ReportActivity.kt). Art from other hosts goes through the receiver's `<page>/card-art/<kind>`, because a canvas holding an image
// without CORS headers can't be exported.

(function () {
  const dialog = document.querySelector<HTMLDialogElement>("dialog.sharecard");
  const opener = document.getElementById("share");
  if (!dialog || !opener) return;
  const card = dialog.querySelector<HTMLElement>(".gcard")!;
  const status = dialog.querySelector<HTMLElement>(".sc-status")!;
  const wait = dialog.querySelector<HTMLElement>(".sc-wait")!;
  const shareButton = dialog.querySelector<HTMLButtonElement>(".sc-share")!;
  const saveButton = dialog.querySelector<HTMLButtonElement>(".sc-save")!;
  const name = card.querySelector(".gc-n")!.textContent || "Game";
  const fileName = "Playd-" + (name.replace(/[^\p{L}\p{N}]+/gu, "-").replace(/^-|-$/g, "") || "game") + ".png";
  let made: Promise<Blob> | null = null;

  function art(img: HTMLImageElement | null): Promise<HTMLImageElement | null> {
    if (!img || !img.isConnected || !img.getAttribute("src")) return Promise.resolve(null);
    return new Promise((resolve) => {
      const pic = new Image(), timer = setTimeout(() => resolve(null), 12000);
      pic.onload = pic.onerror = () => { clearTimeout(timer); resolve(pic.naturalWidth ? pic : null); };
      const own = img.src.startsWith("data:") || img.src.startsWith(location.origin + "/");
      pic.src = own ? img.src : location.pathname + "/card-art/" + img.dataset.art;
    });
  }

  function paint(card: HTMLElement, backdrop: HTMLImageElement | null, poster: HTMLImageElement | null): HTMLCanvasElement {
    const box = card.getBoundingClientRect(), w = box.width, h = box.height;
    const canvas = document.createElement("canvas"), scale = Math.min(1200 / w, 4096 / h);
    canvas.width = Math.round(w * scale); canvas.height = Math.round(h * scale);
    const c = canvas.getContext("2d")!;
    c.scale(scale, scale);
    const rounded = (x: number, y: number, width: number, height: number, r: number) => { c.beginPath(); c.roundRect(x, y, width, height, r); };
    /** Draws [img] over the box (x, y, bw, bh) like object-fit: cover, or contain. */
    function fit(img: HTMLImageElement, x: number, y: number, bw: number, bh: number, contain = false): void {
      const ratio = (contain ? Math.min : Math.max)(bw / img.naturalWidth, bh / img.naturalHeight);
      const iw = img.naturalWidth * ratio, ih = img.naturalHeight * ratio;
      c.drawImage(img, x + (bw - iw) / 2, y + (bh - ih) / 2, iw, ih);
    }

    rounded(0, 0, w, h, 28); c.clip();
    const g = c.createLinearGradient(0, 0, w, h);
    g.addColorStop(0, "#5123cc"); g.addColorStop(.72, "#96144e"); g.addColorStop(1, "#c34318");
    c.fillStyle = g; c.fillRect(0, 0, w, h);
    const bd = card.querySelector<HTMLElement>(".gc-bd");
    if (backdrop && bd) { c.globalAlpha = Number(getComputedStyle(bd).opacity); fit(backdrop, 0, 0, w, h); c.globalAlpha = 1; }
    c.strokeStyle = "#ffffff12"; c.lineWidth = 2;
    for (let r = 19; r < 2 * (w + h); r += 20) {
      c.beginPath(); c.arc(w * 1.13, h * .05, r, 0, Math.PI * 2); c.stroke();
    }
    const shade = c.createLinearGradient(0, 0, 0, h);
    shade.addColorStop(.35, "#0b0a1000"); shade.addColorStop(1, "#0b0a1066");
    c.fillStyle = shade; c.fillRect(0, 0, w, h);
    card.querySelectorAll(".gc-s,.gc-pl").forEach((rule) => {
      if (!rule.children.length) return;
      const s = rule.getBoundingClientRect();
      c.setLineDash([4, 3]); c.strokeStyle = "#ffffff88"; c.lineWidth = 1;
      c.beginPath(); c.moveTo(s.left - box.left, s.top - box.top); c.lineTo(s.right - box.left, s.top - box.top); c.stroke(); c.setLineDash([]);
    });

    // The completion medallions' discs, with their shadow and inner ring; their marks are drawn with the wordmark below.
    card.querySelectorAll<HTMLElement>(".gc-bm").forEach((el) => {
      const b = el.getBoundingClientRect(), r = b.width / 2, x = b.left - box.left + r, y = b.top - box.top + r;
      c.save(); c.beginPath(); c.arc(x, y, r, 0, Math.PI * 2);
      c.fillStyle = getComputedStyle(el).backgroundColor; c.shadowColor = "#0005"; c.shadowBlur = 14 * scale; c.shadowOffsetY = 4 * scale; c.fill();
      c.restore();
      c.beginPath(); c.arc(x, y, r - 1, 0, Math.PI * 2); c.strokeStyle = "#fff6"; c.lineWidth = 2; c.stroke();
    });

    // The wordmark and the medallions' marks are paths and circles with inherited colours; platform marks are symbols from the
    // page's sprite.
    card.querySelectorAll<SVGGraphicsElement>(".gc-logo path,.gc-logo circle,.gc-bm path,.gc-bm circle").forEach((el) => {
      const m = el.getScreenCTM()!, style = getComputedStyle(el);
      c.save(); c.transform(m.a, m.b, m.c, m.d, m.e - box.left, m.f - box.top);
      const path = new Path2D(el.getAttribute("d") || "");
      if (el instanceof SVGCircleElement) path.arc(el.cx.baseVal.value, el.cy.baseVal.value, el.r.baseVal.value, 0, Math.PI * 2);
      if (style.fill !== "none") { c.fillStyle = style.fill; c.fill(path, style.fillRule as CanvasFillRule); }
      if (style.stroke !== "none") {
        c.strokeStyle = style.stroke; c.lineWidth = parseFloat(style.strokeWidth);
        c.lineJoin = style.strokeLinejoin as CanvasLineJoin; c.lineCap = style.strokeLinecap as CanvasLineCap; c.stroke(path);
      }
      c.restore();
    });
    card.querySelectorAll(".ci").forEach((icon) => {
      const symbol = document.querySelector<SVGSymbolElement>(icon.querySelector("use")!.getAttribute("href")!);
      if (!symbol) return;
      const v = symbol.viewBox.baseVal, b = icon.getBoundingClientRect(), k = Math.min(b.width / v.width, b.height / v.height);
      c.save(); c.translate(b.left - box.left + b.width / 2, b.top - box.top + b.height / 2); c.scale(k, k);
      c.translate(-v.x - v.width / 2, -v.y - v.height / 2); c.fillStyle = getComputedStyle(icon).color;
      c.fill(new Path2D(symbol.querySelector("path")!.getAttribute("d") || ""), "evenodd"); c.restore();
    });

    // The poster: tilted, with its shadow, the art or the monogram.
    const tile = card.querySelector<HTMLElement>(".gc-po")!;
    {
      const b = tile.getBoundingClientRect(), style = getComputedStyle(tile), tw = tile.offsetWidth, th = tile.offsetHeight;
      c.save(); c.translate(b.left - box.left + b.width / 2, b.top - box.top + b.height / 2);
      if (style.transform !== "none") { const m = new DOMMatrix(style.transform); c.transform(m.a, m.b, m.c, m.d, 0, 0); }
      rounded(-tw / 2, -th / 2, tw, th, parseFloat(style.borderRadius));
      const inner = tile.querySelector("img"), contain = !!poster && !!inner && getComputedStyle(inner).objectFit === "contain";
      c.fillStyle = contain ? "white" : poster ? "#1b1922" : style.backgroundColor;
      c.shadowColor = "#0006"; c.shadowBlur = 12 * scale; c.shadowOffsetY = 5 * scale; c.fill();
      c.shadowColor = "transparent"; c.clip();
      if (poster) fit(poster, -tw / 2, -th / 2, tw, th, contain);
      else {
        font(getComputedStyle(tile.querySelector("b")!)); c.textAlign = "center";
        c.fillText(tile.textContent || "", 0, 0, tw);
      }
      c.restore();
    }

    // Filled shapes: the platform bar and the legend's dots.
    card.querySelectorAll<HTMLElement>(".gc-bar i,.gc-pl li>i").forEach((el) => {
      const b = el.getBoundingClientRect(), style = getComputedStyle(el);
      rounded(b.left - box.left, b.top - box.top, b.width, b.height, Math.min(parseFloat(style.borderRadius), b.height / 2));
      c.fillStyle = style.backgroundColor; c.fill();
    });

    function font(style: CSSStyleDeclaration): void {
      c.font = style.fontWeight + " " + style.fontSize + " " + style.fontFamily;
      if ("letterSpacing" in c) c.letterSpacing = style.letterSpacing === "normal" ? "0px" : style.letterSpacing;
      c.fillStyle = style.color; c.textBaseline = "middle"; c.textAlign = "left";
    }
    card.querySelectorAll<HTMLElement>(".gc-h b,.gc-n,.gc-m,.gc-r span,.gc-bl b,.gc-bl small,dt,dd,.gc-pl span").forEach((el) => {
      const style = getComputedStyle(el), node = el.lastChild;
      if (!node || node.nodeType !== Node.TEXT_NODE) return;
      const range = document.createRange();
      font(style);
      let alpha = 1;
      for (let e: Element | null = el; e && e !== card; e = e.parentElement) alpha *= Number(getComputedStyle(e).opacity);
      c.globalAlpha = alpha;
      // One draw per visual line, preserving kerning and Unicode.
      let line = "", rect: DOMRect | null = null, index = 0;
      const flush = () => {
        if (rect) c.fillText(style.textTransform === "uppercase" ? line.toUpperCase() : line, rect.left - box.left, rect.top - box.top + rect.height / 2);
      };
      for (const ch of node.textContent || "") {
        range.setStart(node, index); index += ch.length; range.setEnd(node, index);
        const next = range.getBoundingClientRect();
        if (!rect || Math.abs(next.top - rect.top) > 1) { flush(); line = ""; rect = next; }
        line += ch;
      }
      flush(); c.globalAlpha = 1;
    });
    return canvas;
  }

  /** Lays out a copy at the export width (as the Replay card does), loads its art and paints it. */
  async function make(): Promise<Blob> {
    const [backdrop, poster] = await Promise.all([art(card.querySelector(".gc-bd")), art(card.querySelector(".gc-po img"))]);
    const copy = card.cloneNode(true) as HTMLElement;
    if (!poster) copy.querySelector(".gc-po img")?.remove();
    copy.style.cssText = "position:fixed;left:0;top:0;width:400px;visibility:hidden;pointer-events:none";
    document.body.appendChild(copy);
    try {
      const canvas = paint(copy, backdrop, poster);
      const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, "image/png"));
      if (!blob) throw Error();
      return blob;
    } finally {
      copy.remove();
    }
  }

  function ready(): Promise<Blob> {
    if (!made) {
      made = make();
      made.catch(() => { made = null; });
    }
    return made;
  }

  function busy(on: boolean): void {
    shareButton.disabled = saveButton.disabled = on;
    wait.hidden = !on;
    status.textContent = on ? "Preparing image…" : "";
  }

  /** The image as base64, for the phone app's bridge. */
  function base64(blob: Blob): Promise<string> {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result).split(",")[1] || "");
      reader.onerror = () => reject(reader.error);
      reader.readAsDataURL(blob);
    });
  }

  /** Makes the image (once) and hands it to [use], with the loader over the card until [use] is done; says what went wrong
   *  otherwise. */
  async function withImage(use: (blob: Blob) => Promise<void> | void, failed: string): Promise<void> {
    busy(true);
    try {
      await use(await ready());
    } catch (e) {
      if ((e as Error)?.name !== "AbortError") status.textContent = failed;
    } finally {
      shareButton.disabled = saveButton.disabled = false;
      wait.hidden = true;
      if (status.textContent === "Preparing image…") status.textContent = "";
    }
  }

  // Share shows where the browser can share a PNG file, and always in the phone app.
  const probe = new File([new Uint8Array(0)], fileName, { type: "image/png" });
  const canShare = !!window.PlaydApp || (!!navigator.canShare && navigator.canShare({ files: [probe] }));
  shareButton.hidden = !canShare;
  dialog.classList.toggle("can-share", canShare);

  opener.onclick = () => { status.textContent = ""; dialog.showModal(); };

  shareButton.onclick = () => withImage(async (blob) => {
    const app = window.PlaydApp;
    if (app) return app.share(await base64(blob), fileName, name);
    // Browsers allow navigator.share for a few seconds after the tap, which covers making the image.
    wait.hidden = true; status.textContent = "";
    await navigator.share({ files: [new File([blob], fileName, { type: "image/png" })], title: name });
  }, "Could not share. Try Save image.");

  saveButton.onclick = () => withImage(async (blob) => {
    const app = window.PlaydApp;
    if (app) return app.save(await base64(blob), fileName);
    const link = document.createElement("a");
    link.download = fileName; link.href = URL.createObjectURL(blob);
    document.body.appendChild(link); link.click(); link.remove();
    setTimeout(() => URL.revokeObjectURL(link.href), 60000);
  }, "Could not save the card. Please try again.");

  dialog.querySelector<HTMLButtonElement>(".sc-close")!.onclick = () => dialog.close();
  dialog.addEventListener("click", (e) => {
    if (e.target !== dialog) return;
    const r = dialog.getBoundingClientRect();
    if (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom) dialog.close();
  });
})();
