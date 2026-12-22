// Images fade in as they load (Motion.kt). Motion.CSS hides its listed images until they carry "in", and only once this script has put
// "imgfade" on the root, so without the script every image shows as before. Reduced motion skips all of it.

(function () {
  if (matchMedia("(prefers-reduced-motion: reduce)").matches) return;
  // Load and error don't bubble, but they pass the document while capturing. That catches images added later too (shelves, tooltips).
  const done = (e: Event) => { if (e.target instanceof HTMLImageElement) e.target.classList.add("in"); };
  document.addEventListener("load", done, true);
  document.addEventListener("error", done, true);
  const banners: HTMLImageElement[] = [];
  document.querySelectorAll("img").forEach((img) => {
    if (!img.complete) return;
    if (img.classList.contains("hbimg")) banners.push(img);
    else img.classList.add("in");
  });
  document.documentElement.classList.add("imgfade");
  // A cached banner has loaded already. It still settles in, starting from the first frame.
  if (banners.length) requestAnimationFrame(() => requestAnimationFrame(() => banners.forEach((img) => img.classList.add("in"))));
})();
