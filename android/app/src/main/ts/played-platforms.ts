// One picker per page. Prioritise the game's releases and any previously saved choices.
function choosePlayedPlatforms(button: HTMLButtonElement, name: string, save: (ids: number[]) => void): void {
  const dialog = document.getElementById("played-picker") as HTMLDialogElement;
  const form = dialog.querySelector("form")!;
  const [suggested, others] = dialog.querySelectorAll<HTMLElement>(".played-options");
  const details = dialog.querySelector("details")!;
  const submit = dialog.querySelector<HTMLButtonElement>("[type=submit]")!;
  const releases = (button.dataset.releases || "").split(" ");
  const selected = (button.dataset.selected || "").split(" ");
  const editing = button.id === "edit-played";
  dialog.querySelector("p")!.textContent = name;
  const options = Array.from(form.querySelectorAll<HTMLButtonElement>(".played-options button"));
  options.sort((a, b) => a.title.localeCompare(b.title));
  for (const pill of options) {
    const checked = selected.includes(pill.value);
    pill.setAttribute("aria-pressed", String(checked));
    const group = checked || releases.includes(pill.value) ? suggested : others;
    group.appendChild(pill);
    pill.onclick = () => {
      pill.setAttribute("aria-pressed", String(pill.getAttribute("aria-pressed") !== "true"));
      update();
    };
  }
  details.open = !suggested.childElementCount;
  details.hidden = !others.childElementCount;
  details.querySelector("summary")!.textContent = details.open ? "All platforms" : "Other platforms";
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
