(function () {
  for (const prompt of document.querySelectorAll<HTMLElement>(".rating-prompt")) {
    const { milestone, game } = prompt.dataset;
    const storageKey = "playd:prompt:" + game + ":" + milestone;
    try { if (localStorage.getItem(storageKey)) continue; } catch { /* storage blocked */ }

    const dismiss = prompt.querySelector<HTMLButtonElement>(".prompt-title button")!;
    const message = prompt.querySelector("small")!;
    const actions = prompt.querySelectorAll<HTMLButtonElement>(".prompt-actions button");
    const { current, display } = preferenceControls(actions);
    const pref = milestone === "100h" ? "favourite" : "rating";
    function remember() {
      try { localStorage.setItem(storageKey, "1"); } catch { /* storage blocked */ }
    }
    prompt.hidden = false;
    dismiss.onclick = () => {
      remember();
      prompt.hidden = true;
    };
    actions.forEach(button => {
      button.onclick = async () => {
        const value = Number(button.value);
        const before = current(pref);
        actions.forEach(b => b.disabled = true);
        display(pref, value, before);
        try {
          const result = await post({ game: key(prompt.dataset.key!), pref, value }, "/v1/prefs");
          if (!result.ok) throw new Error();
        } catch {
          display(pref, before);
          message.textContent = "Couldn’t save. Try again.";
          actions.forEach(b => b.disabled = false);
          return;
        }
        remember();
        if (pref === "rating") {
          message.textContent = "Rated " + value + " out of 5";
        } else {
          message.textContent = "Added to favourites";
        }
        window.dispatchEvent(new CustomEvent("playd-preference", { detail: { game, pref, value } }));
        setTimeout(() => { prompt.hidden = true; }, 1000);
      };
    });
    break;
  }
})();
