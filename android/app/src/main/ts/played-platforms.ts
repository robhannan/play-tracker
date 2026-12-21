// One picker per page. Prioritise the game's releases and any previously saved choices.
function choosePlayedPlatforms(button: HTMLButtonElement, name: string, save: (ids: number[]) => void): void {
  const dialog = document.getElementById("played-picker") as HTMLDialogElement;
  const form = dialog.querySelector("form")!;
  const showAll = form.querySelector<HTMLButtonElement>(".show-platforms")!;
  const groups = form.querySelector<HTMLElement>("#platform-groups")!;
  const submit = dialog.querySelector<HTMLButtonElement>("[type=submit]")!;
  const releases = (button.dataset.releases || "").split(" ");
  const tracked = form.querySelector<HTMLSelectElement>("#tracked-platform");
  const automatic = form.querySelector<HTMLButtonElement>(".auto-platform");
  dialog.querySelector("p")!.textContent = name;
  const options = Array.from(form.querySelectorAll<HTMLButtonElement>(".played-options button"));
  let selected: string[];
  let suggested: HTMLButtonElement[];
  function reset(): void {
    const entry = tracked?.selectedOptions[0];
    selected = (entry?.dataset.selected ?? button.dataset.selected ?? "").split(" ").filter(Boolean);
    if (automatic) automatic.textContent = "Automatic · " + entry?.dataset.auto;
    for (const pill of options) pill.setAttribute("aria-pressed", String(selected.includes(pill.value)));
    const detected = entry?.dataset.id?.split(" ") || [];
    suggested = options.filter(pill => selected.includes(pill.value) || releases.includes(pill.value) || detected.includes(pill.value));
    showPlatforms(!suggested.length || suggested.length === options.length || (!!tracked && !button.dataset.releases));
    update();
  }
  function showPlatforms(all: boolean): void {
    for (const pill of options) pill.hidden = !all && !suggested.includes(pill);
    groups.classList.toggle("compact", !all);
    showAll.hidden = all;
  }
  showAll.onclick = () => {
    showPlatforms(true);
    options[0].focus();
  };
  if (automatic) automatic.onclick = () => {
    for (const pill of options) pill.setAttribute("aria-pressed", "false");
    update();
  };
  if (tracked) tracked.onchange = reset;
  for (const pill of options) {
    pill.onclick = () => {
      pill.setAttribute("aria-pressed", String(pill.getAttribute("aria-pressed") !== "true"));
      update();
    };
  }
  const choices = () => options.filter(pill => pill.getAttribute("aria-pressed") === "true").map(pill => Number(pill.value));
  function update(): void {
    const ids = choices();
    if (tracked && automatic) {
      automatic.setAttribute("aria-pressed", String(!ids.length));
      submit.disabled = ids.length === selected.length && ids.every(id => selected.includes(String(id)));
      submit.textContent = ids.length ? "Save changes" : "Use automatic";
    } else submit.textContent = ids.length ? "Save changes" : "Save as unknown";
  }
  reset();
  form.querySelector<HTMLButtonElement>(".played-footer [type=button]")!.onclick = () => dialog.close();
  form.onsubmit = event => {
    event.preventDefault();
    dialog.close();
    save(choices());
  };
  dialog.showModal();
  dialog.querySelector(".played-scroll")!.scrollTop = 0;
}
