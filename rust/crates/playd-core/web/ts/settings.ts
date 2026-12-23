// Settings, "Accounts and keys" (core/setup/Setup.kt). Each card's form saves only the fields that were changed, one POST /v1/setup each; the answer
// carries the value as the page may show it (a secret only as its last four characters), which becomes the field's placeholder or value. The Nintendo
// card asks the SHIELD to start a sign-in (POST /v1/setup/nintendo), shows Nintendo's address as a link (opened by the user, so no pop-up blocker), then
// sends the pasted Select this account link to finish it.

function setupMsg(el: Element | null, text: string, bad: boolean): void {
  if (!el) return;
  el.textContent = text;
  el.classList.toggle("bad", bad);
}

for (const form of document.querySelectorAll<HTMLFormElement>("form[data-setup]")) {
  const inputs = [...form.querySelectorAll<HTMLInputElement>("input[name]")];
  const saved = new Map(inputs.map((i) => [i, i.value]));
  form.addEventListener("submit", async (e) => {
    e.preventDefault();
    const msg = form.querySelector(".setup-msg");
    const button = form.querySelector<HTMLButtonElement>("button[type=submit]")!;
    const changed = inputs.filter((i) => i.value.trim() !== "" && i.value.trim() !== saved.get(i));
    if (changed.length === 0) { setupMsg(msg, "Nothing changed", false); return; }
    button.disabled = true;
    setupMsg(msg, "Saving…", false);
    try {
      for (const input of changed) {
        const r = await post({ key: input.name, value: input.value.trim() }, "/v1/setup");
        if (!r.ok) { setupMsg(msg, r.j.error || "Not saved", true); input.focus(); return; }
        const shown = r.j.shown || "";
        if (input.dataset.secret === "true") { input.value = ""; input.placeholder = "Saved " + shown + " (type to replace)"; }
        else { input.value = shown; saved.set(input, shown); }
      }
      setupMsg(msg, "Saved. The next hourly run uses it.", false);
    } finally {
      button.disabled = false;
    }
  });
}

const nintendoStart = document.querySelector<HTMLButtonElement>("[data-nintendo-start]");
const nintendoFinish = document.querySelector<HTMLFormElement>("form[data-nintendo-finish]");
if (nintendoStart && nintendoFinish) {
  const top = document.querySelector("[data-nintendo-msg]");
  nintendoStart.addEventListener("click", async () => {
    nintendoStart.disabled = true;
    setupMsg(top, "Starting…", false);
    try {
      const r = await post({ action: "start" }, "/v1/setup/nintendo");
      if (!r.ok || !r.j.url || !r.j.url.startsWith("https://accounts.nintendo.com/")) { setupMsg(top, r.j.error || "Could not start", true); return; }
      nintendoFinish.querySelector<HTMLAnchorElement>("[data-nintendo-open]")!.href = r.j.url;
      nintendoFinish.hidden = false;
      setupMsg(top, "Open Nintendo's sign-in, sign in, then long-press (or right-click) the Select this account button, copy its link and paste it below.", false);
    } finally {
      nintendoStart.disabled = false;
    }
  });
  nintendoFinish.addEventListener("submit", async (e) => {
    e.preventDefault();
    const input = nintendoFinish.querySelector<HTMLInputElement>("input[name=link]")!;
    const msg = nintendoFinish.querySelector(".setup-msg");
    if (input.value.trim() === "") { setupMsg(msg, "Paste the link first", true); return; }
    setupMsg(msg, "Signing in…", false);
    const r = await post({ action: "finish", link: input.value.trim() }, "/v1/setup/nintendo");
    input.value = "";
    if (!r.ok) { setupMsg(msg, r.j.error || "Not signed in", true); return; }
    nintendoFinish.hidden = true;
    setupMsg(top, "Signed in to Nintendo (" + (r.j.shown || "saved") + "). The next hourly run uses it.", false);
  });
}

// The home server's "This server" card (core/report/ServerPanel.kt): a sign-in code for another browser, or the phone app's pairing code, each shown
// as a QR code for two minutes; or the 3DS uploader's pairing code (WP17), shown as text while it works. The address the browser used goes along, for when PLAYD_URL is not set (POST /v1/server).
const serverButtons = [...document.querySelectorAll<HTMLButtonElement>("[data-server-action]")];
if (serverButtons.length > 0) {
  const box = document.querySelector<HTMLElement>("[data-server-qr]")!;
  const qr = box.querySelector<HTMLElement>("[data-qr]")!;
  const note = box.querySelector<HTMLElement>("[data-server-note]")!;
  const msg = document.querySelector("[data-server-msg]");
  let hideTimer = 0;
  const hide = () => { box.hidden = true; qr.replaceChildren(); note.textContent = ""; };
  for (const b of serverButtons) {
    b.addEventListener("click", async () => {
      window.clearTimeout(hideTimer);
      hide();
      serverButtons.forEach((x) => { x.disabled = true; });
      setupMsg(msg, "", false);
      try {
        const action = b.dataset.serverAction;
        const r = await post({ action, origin: location.origin }, "/v1/server");
        if (!r.ok) { setupMsg(msg, r.j.error || "Not available", true); return; }
        // The SVG is made by Playd from the QR's modules alone (ServerPanel.svg), never from text a user typed.
        if (typeof r.j.svg === "string" && r.j.svg.startsWith("<svg")) qr.innerHTML = r.j.svg;
        qr.hidden = action === "pair-3ds";
        note.textContent = action === "pair"
          ? "On the phone, install Playd and open it once, then scan this with the camera and open the link in Playd. It pairs with " + r.j.address + "."
          : action === "pair-3ds"
            ? "In Playd on the 3DS, enter the address " + r.j.address + " and the code " + r.j.code + ". It works once, for " + r.j.minutes + " minutes."
            : "Scan with the other device's camera, or open " + r.j.link + " there. Or enter the code " + r.j.code + " on its sign-in page. It works once, for " + r.j.minutes + " minutes.";
        box.hidden = false;
        // The 3DS's code is typed, which takes longer than scanning: keep it up while it works.
        hideTimer = window.setTimeout(hide, action === "pair-3ds" ? (r.j.minutes ?? 10) * 60000 : 120000);
      } finally {
        serverButtons.forEach((x) => { x.disabled = false; });
      }
    });
  }
}

// The home server's time zone (POST /v1/server, "time-zone"): saving rebuilds the play days, so the page reloads to show them.
const zoneForm = document.querySelector<HTMLFormElement>("form[data-server-zone]");
if (zoneForm) {
  zoneForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    const msg = zoneForm.querySelector(".setup-msg");
    const button = zoneForm.querySelector<HTMLButtonElement>("button[type=submit]")!;
    const zone = zoneForm.querySelector<HTMLInputElement>("input[name=zone]")!.value.trim();
    button.disabled = true;
    setupMsg(msg, "Saving and rebuilding…", false);
    try {
      const r = await post({ action: "time-zone", zone }, "/v1/server");
      if (!r.ok) { setupMsg(msg, r.j.error || "Not saved", true); return; }
      setupMsg(msg, "Saved " + r.j.zone + ". Reloading…", false);
      location.reload();
    } finally {
      button.disabled = false;
    }
  });
}
