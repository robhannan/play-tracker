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
