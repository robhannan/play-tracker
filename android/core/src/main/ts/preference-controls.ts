// Shared by game details and the toolbar prompt. Each caller owns its save and rollback.
type PrefName = "rating" | "favourite" | "bookmark";

function preferenceControls(buttons: NodeListOf<HTMLButtonElement>) {
  function sparkle(container: HTMLElement, delay: number): void {
    for (let j = 0; j < 7; j++) {
      const spark = document.createElement("i");
      spark.className = "pref-spark";
      container.append(spark);
      const turn = "rotate(" + j * 360 / 7 + "deg) ";
      spark.animate({
        transform: [turn + "translateY(-8px) scale(.2)", turn + "translateY(-17px)", turn + "translateY(-24px) scale(0)"],
        opacity: [0, 1, 0],
      }, { duration: 410, delay, fill: "both", easing: "ease-out" }).onfinish = () => spark.remove();
    }
  }

  function display(pref: PrefName, n: number, from?: number): void {
    buttons.forEach((b) => {
      if (b.dataset.pref !== pref) return;
      const value = Number(b.value);
      const pressed = value <= n;
      b.setAttribute("aria-pressed", String(pressed));
      if (pref === "bookmark") return;
      const icon = b.querySelector("svg")!;
      icon.getAnimations?.().forEach((a) => a.cancel());
      b.querySelectorAll(".pref-spark").forEach((spark) => spark.remove());
      if (from === undefined || pressed === (value <= from) || !icon.animate ||
          matchMedia("(prefers-reduced-motion: reduce)").matches) return;

      if (pref === "favourite") {
        if (pressed) {
          icon.animate({ transform: ["scale(.55)", "scale(1.35)", "scale(.95)", "none"] }, { duration: 340, easing: "ease-out" });
          sparkle(icon.parentElement!, 45);
        }
        return;
      }
      // Follow the rating in either direction, starting with the first star that changes.
      const delay = 55 * (pressed ? value - from - 1 : from - value);
      const frames = pressed
        ? { transform: ["rotate(-108deg) scale(.45)", "rotate(13deg) scale(1.25)", "rotate(-5deg)", "none"] }
        : { transform: ["rotate(144deg) scale(1)", "rotate(-13deg) scale(.75)", "rotate(5deg)", "none"],
            fill: ["#ffce68", "transparent"], stroke: ["#ffce68", "#fff"] };
      icon.animate(frames, { duration: 480, delay, fill: "backwards", easing: "ease-out" });
      if (pressed && value === n) sparkle(icon.parentElement!, delay + 150);
    });
  }

  function current(pref: PrefName): number {
    let n = 0;
    buttons.forEach((b) => {
      if (b.dataset.pref === pref && b.getAttribute("aria-pressed") === "true") n = Math.max(n, Number(b.value));
    });
    return n;
  }

  return { current, display };
}
