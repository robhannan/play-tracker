// The home server's sign-in page (Html.signIn): sends the code from `playd setup-code` to POST /v1/sign-in, which sets the report cookie. The first
// sign-in ever answers with the receiver token, shown here once for the Mac agent; any later one just reloads the page the browser asked for.

(function () {
  const form = document.querySelector<HTMLFormElement>("form[data-sign-in]");
  if (!form) return;
  const input = form.querySelector<HTMLInputElement>("input[name=code]")!;
  const button = form.querySelector<HTMLButtonElement>("button[type=submit]")!;
  const msg = form.querySelector<HTMLElement>(".setup-msg")!;

  function say(text: string, bad: boolean): void {
    msg.textContent = text;
    msg.classList.toggle("bad", bad);
  }

  // A link from Settings' "Sign in another device" carries the code: fill it in, take it out of the address (and the history), and sign in.
  const fromLink = new URLSearchParams(location.search).get("code");
  if (fromLink) {
    history.replaceState(null, "", location.pathname);
    input.value = fromLink;
    queueMicrotask(() => form.requestSubmit());
  }

  form.addEventListener("submit", async (e) => {
    e.preventDefault();
    const code = input.value.trim();
    if (code === "") { say("Enter the code", true); return; }
    button.disabled = true;
    say("Checking…", false);
    try {
      const r = await fetch("/v1/sign-in", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ code }) });
      const j = (await r.json().catch(() => ({}))) as { first?: boolean; token?: string; error?: string };
      if (!r.ok) { say(j.error || "Not signed in", true); input.select(); return; }
      if (j.first && j.token) {
        form.hidden = true;
        const panel = document.querySelector<HTMLElement>("[data-first-token]")!;
        panel.querySelector<HTMLElement>("[data-token]")!.textContent = j.token;
        panel.hidden = false;
        return;
      }
      location.reload();
    } catch {
      say("Playd did not answer. Try again.", true);
    } finally {
      button.disabled = false;
    }
  });
})();
