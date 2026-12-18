// The report's calls to the receiver (Html.JS puts this first, so the report, games filter and game header share it).
// Every write is same-origin, with the page's CSRF value in a header (4.4).

/** "source|source_game_id" (data attributes) to a key. */
function key(s: string): KeyRef {
  const i = s.indexOf("|");
  return { source: s.slice(0, i), source_game_id: s.slice(i + 1) };
}

/** POSTs [body] as JSON to [url]; resolves with ok and the parsed body (empty when it is not JSON). */
function post(body: unknown, url = "/v1/resolve"): Promise<PostResult> {
  const csrf = document.querySelector<HTMLMetaElement>("meta[name=csrf]")!.content;
  return fetch(url, {
    method: "POST", credentials: "same-origin",
    headers: { "Content-Type": "application/json", "X-CSRF": csrf },
    body: JSON.stringify(body),
  }).then((r) => r.json().catch(() => ({})).then((j) => ({ ok: r.ok, j })));
}
