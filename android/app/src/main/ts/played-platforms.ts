// One picker per page. Prioritise the game's releases and any previously saved choices.
function choosePlayedPlatforms(button: HTMLButtonElement, name: string, save: (ids: number[]) => void): void {
  const dialog = document.getElementById("played-picker") as HTMLDialogElement;
  const form = dialog.querySelector("form")!;
  const showAll = form.querySelector<HTMLButtonElement>(".show-platforms")!;
  const groups = form.querySelectorAll<HTMLFieldSetElement>(".played-brand");
  const submit = dialog.querySelector<HTMLButtonElement>("[type=submit]")!;
  const releases = (button.dataset.releases || "").split(" ");
  const selected = (button.dataset.selected || "").split(" ");
  const editing = button.id === "edit-played";
  dialog.querySelector("p")!.textContent = name;
  const options = Array.from(form.querySelectorAll<HTMLButtonElement>(".played-options button"));
  const suggested = options.filter(pill => selected.includes(pill.value) || releases.includes(pill.value));
  function showPlatforms(all: boolean): void {
    for (const pill of options) pill.hidden = !all && !suggested.includes(pill);
    for (const group of groups) group.hidden = !group.querySelector("button:not([hidden])");
    showAll.hidden = all;
  }
  showPlatforms(!suggested.length || suggested.length === options.length);
  showAll.onclick = () => {
    showPlatforms(true);
    options[0].focus();
  };
  for (const pill of options) {
    const checked = selected.includes(pill.value);
    pill.setAttribute("aria-pressed", String(checked));
    pill.onclick = () => {
      pill.setAttribute("aria-pressed", String(pill.getAttribute("aria-pressed") !== "true"));
      update();
    };
  }
  const choices = () => options.filter(pill => pill.getAttribute("aria-pressed") === "true").map(pill => Number(pill.value));
  function update(): void {
    const count = choices().length;
    submit.textContent = count ? (editing ? "Save changes" : "Mark as played") : "Save as unknown";
  }
  update();
  form.querySelector<HTMLButtonElement>(".played-footer [type=button]")!.onclick = () => dialog.close();
  form.onsubmit = event => {
    event.preventDefault();
    dialog.close();
    save(choices());
  };
  dialog.showModal();
  dialog.querySelector(".played-scroll")!.scrollTop = 0;
}
