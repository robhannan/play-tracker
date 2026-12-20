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
  const options = Array.from(form.querySelectorAll<HTMLInputElement>("input"));
  options.sort((a, b) => a.parentElement!.textContent!.localeCompare(b.parentElement!.textContent!));
  for (const input of options) {
    input.checked = selected.includes(input.value);
    const group = input.checked || releases.includes(input.value) ? suggested : others;
    group.appendChild(input.parentElement!);
  }
  details.open = !suggested.childElementCount;
  details.hidden = !others.childElementCount;
  details.querySelector("summary")!.textContent = details.open ? "All platforms" : "Other platforms";
  const choices = () => options.filter(input => input.checked).map(input => Number(input.value));
  function update(): void {
    const count = choices().length;
    submit.textContent = count ? (editing ? "Save changes" : "Mark as played") : "Save as unknown";
  }
  form.onchange = update;
  update();
  form.querySelector<HTMLButtonElement>("[type=button]")!.onclick = () => dialog.close();
  form.onsubmit = event => {
    event.preventDefault();
    dialog.close();
    save(choices());
  };
  dialog.showModal();
  dialog.querySelector(".played-scroll")!.scrollTop = 0;
}
