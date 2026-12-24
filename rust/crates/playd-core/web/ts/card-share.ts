// Share image and Save image under a card (share_card.rs `actions`), for the game page's share card (share-card.ts) and the Replay
// summary card (replay-download.ts). The PNG is made only when a button is tapped (then kept for the next tap), with the Playd loader
// over the card meanwhile. It is shared as a file where the browser can, and saved otherwise; in the phone app, whose WebView can do
// neither, both go through its `PlaydApp` bridge (ReportActivity.kt).

/** Wires the buttons in [root] (`.sc-share`, `.sc-save`, `.sc-status` and the card's `.sc-wait`) to share or save what [make]
 *  paints, as [fileName] titled [title]. */
function cardActions(root: HTMLElement, fileName: string, title: string, make: () => Promise<Blob>): void {
  const status = root.querySelector<HTMLElement>(".sc-status")!;
  const wait = root.querySelector<HTMLElement>(".sc-wait")!;
  const shareButton = root.querySelector<HTMLButtonElement>(".sc-share")!;
  const saveButton = root.querySelector<HTMLButtonElement>(".sc-save")!;
  let made: Promise<Blob> | null = null;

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
  root.classList.toggle("can-share", canShare);

  shareButton.onclick = () => withImage(async (blob) => {
    const app = window.PlaydApp;
    if (app) return app.share(await base64(blob), fileName, title);
    // Browsers allow navigator.share for a few seconds after the tap, which covers making the image.
    wait.hidden = true; status.textContent = "";
    await navigator.share({ files: [new File([blob], fileName, { type: "image/png" })], title });
  }, "Could not share. Try Save image.");

  saveButton.onclick = () => withImage(async (blob) => {
    const app = window.PlaydApp;
    if (app) return app.save(await base64(blob), fileName);
    const link = document.createElement("a");
    link.download = fileName; link.href = URL.createObjectURL(blob);
    document.body.appendChild(link); link.click(); link.remove();
    setTimeout(() => URL.revokeObjectURL(link.href), 60000);
  }, "Could not save the card. Please try again.");
}
