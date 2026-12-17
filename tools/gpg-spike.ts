// WP14 part B spike: Google Play Games profile data (games, last played, achievements) for the signed-in account.
// Read-only. At most one request a second. Raw answers go to data/gpg-spike/run-<time>/ (0600, dir 0700; data/ is gitignored).
// Credentials come only from the Mac Keychain (tools/keychain.swift, service "play-tracker") or from stdin without echo;
// never from argv or env, and they are never printed, logged or written to data/.
//
//   node tools/gpg-spike.ts store cookies     hidden prompt (or stdin pipe) -> Keychain account gpg.cookies
//                                             value: the Cookie header of a signed-in play.google.com request
//   node tools/gpg-spike.ts store master      hidden prompt -> Keychain account gpg.master   (an "aas_et/..." master token)
//   node tools/gpg-spike.ts master            ONLY if the user chose option (b): hidden prompt for the one-time "oauth2_4/..."
//                                             oauth_token cookie (tools/gpg-capture.md), exchanged once for a master token, which
//                                             goes straight to the Keychain (gpg.master). Prints neither, nor the account's name/email.
//   node tools/gpg-spike.ts har <file.har>    OFFLINE: lists the HAR's Play/Games requests (no secrets) and writes
//                                             data/gpg-spike/requests.json (rpc ids, f.req payloads, paths; no headers, no cookies, no `at`)
//   node tools/gpg-spike.ts web [--rpc id1,id2] [--page /games/profile]
//                                             cookies route: GET the profile page (saved; its AF_dataServiceRequests listed), then
//                                             replay ONLY the batchexecute rpc ids named with --rpc, with the payloads from the page
//                                             or requests.json. Name only ids you have seen fetch data (see tools/gpg-capture.md).
//   node tools/gpg-spike.ts api [--achievements]
//                                             master-token route (as GHunt does): token -> OAuth token for the Play Games app ->
//                                             GET games/v1whitelisted/players/me and .../applications/played (all pages).
//                                             --achievements adds the per-player achievements list, which GHunt sends as a POST
//                                             (a list read, not one of the forbidden writes; off by default so it is a conscious step).
//
// Never called, by design: anything that writes (applications/played POST of the official API, achievement reveal / unlock /
// increment / setSteps, scores, events, snapshots), friends, social or presence.
// Endpoints follow mxrch/GHunt (ghunt/apis/playgames.py, ghunt/helpers/auth.py), read, not depended on.
import { mkdirSync, writeFileSync, readFileSync, chmodSync, existsSync } from "node:fs";
import { dirname, join, resolve, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const outBase = join(root, "data", "gpg-spike");
const MIN_GAP_MS = 1100;
const MAX_REQUESTS = 40;
const MAX_PAGES = 20;
const UA_WEB = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36";
const PLAY = "https://play.google.com";
const GAPI = "https://www.googleapis.com";
// The Play Games app (package and signing-certificate SHA-1, public; from GHunt ghunt/knowledge/sig.py).
const GAMES_PKG = "com.google.android.play.games";
const GAMES_SIG = "38918a453d07199354f8b19af05ec6562ced5788";
const GAMES_SCOPES = "oauth2:https://www.googleapis.com/auth/games.firstparty https://www.googleapis.com/auth/googleplay";

function fail(msg: string): never {
  process.stderr.write(msg + "\n");
  process.exit(1);
}
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

// ---------- secrets ----------

const KEYCHAIN = join(root, "tools", "keychain.swift");
const ACCOUNTS: Record<string, string> = { cookies: "gpg.cookies", master: "gpg.master" };

function keychainGet(account: string): string {
  const r = spawnSync("swift", [KEYCHAIN, "get", account], { stdio: ["ignore", "pipe", "ignore"], maxBuffer: 1 << 20 });
  if (r.status !== 0) fail(`no ${account} in the Keychain: run  node tools/gpg-spike.ts store ${account.replace("gpg.", "")}`);
  const v = r.stdout.toString("utf8").trim();
  if (!v) fail(`${account} in the Keychain is empty`);
  return v;
}

// Reads one secret: from a terminal without echo, else the whole of stdin.
async function readSecret(prompt: string): Promise<string> {
  const stdin = process.stdin;
  if (!stdin.isTTY) {
    let s = "";
    for await (const chunk of stdin) s += chunk;
    return s.trim();
  }
  process.stderr.write(prompt);
  stdin.setRawMode(true);
  stdin.resume();
  stdin.setEncoding("utf8");
  return await new Promise<string>((done) => {
    let s = "";
    const onData = (chunk: string) => {
      for (const ch of chunk) {
        if (ch === "\r" || ch === "\n" || ch === "\u0004") {
          stdin.setRawMode(false);
          stdin.pause();
          stdin.off("data", onData);
          process.stderr.write("\n");
          done(s.trim());
          return;
        }
        if (ch === "\u0003") {
          stdin.setRawMode(false);
          process.stderr.write("\n");
          process.exit(130);
        }
        if (ch === "\u007f" || ch === "\b") s = s.slice(0, -1);
        else s += ch;
      }
    };
    stdin.on("data", onData);
  });
}

async function store(kind: string | undefined) {
  const account = kind ? ACCOUNTS[kind] : undefined;
  if (!account) fail("usage: node tools/gpg-spike.ts store cookies|master   (value from a hidden prompt or stdin, never argv)");
  let v = await readSecret(`${account} (hidden, Enter to finish): `);
  if (kind === "cookies") v = v.replace(/^cookie:\s*/i, "");
  if (!v) fail("empty value; nothing stored");
  if (kind === "cookies" && !/(^|;\s*)SAPISID=/.test(v)) fail("that does not look like a signed-in Google Cookie header (no SAPISID); nothing stored");
  if (kind === "master" && !v.startsWith("aas_et/")) fail("a master token starts with aas_et/; nothing stored");
  const r = spawnSync("swift", [KEYCHAIN, "set", account], { input: v, stdio: ["pipe", "ignore", "ignore"] });
  v = "";
  console.log(`keychain store ${account}: ${r.status === 0 ? "succeeded" : "FAILED"}`);
  if (r.status !== 0) process.exit(1);
}

// ---------- output ----------

let runDir = "";
function save(name: string, body: string) {
  if (!runDir) {
    runDir = join(outBase, "run-" + new Date().toISOString().replace(/[:.]/g, "-"));
    mkdirSync(runDir, { recursive: true, mode: 0o700 });
    chmodSync(outBase, 0o700);
  }
  const f = join(runDir, name.replace(/[^A-Za-z0-9._-]/g, "_"));
  writeFileSync(f, body, { mode: 0o600 });
  return relative(root, f);
}

// ---------- paced fetch ----------

let lastRequest = 0;
let requests = 0;
async function call(step: string, url: string, init: RequestInit): Promise<{ status: number; text: string }> {
  if (++requests > MAX_REQUESTS) fail(`request cap (${MAX_REQUESTS}) reached; stopping`);
  const wait = lastRequest + MIN_GAP_MS - Date.now();
  if (wait > 0) await sleep(wait);
  lastRequest = Date.now();
  let res: Response;
  try {
    res = await fetch(url, { ...init, redirect: "manual" });
  } catch {
    fail(`${step}: network error`);
  }
  const text = await res.text();
  const loc = res.headers.get("location") || "";
  // Status, size and (for a redirect) only the redirect's host and path: no query strings, no tokens.
  let where = "";
  if (loc) {
    try {
      const u = new URL(loc, url);
      where = ` -> ${u.host}${u.pathname}`;
    } catch {
      where = " -> (unparsable redirect)";
    }
  }
  console.log(`${step}: HTTP ${res.status}, ${text.length} chars${where}`);
  if (res.status === 429) fail(`${step}: rate limited; stopping (try again later)`);
  if (res.status === 401 || res.status === 403) fail(`${step}: rejected (${res.status}); the credential is expired or not accepted here. Stopping, no retry.`);
  return { status: res.status, text };
}

function argValue(flag: string): string | undefined {
  const i = process.argv.indexOf(flag);
  return i > 0 ? process.argv[i + 1] : undefined;
}

// ---------- HAR (offline) ----------

type Req = { kind: "rpc"; rpcid: string; freq: string; sourcePath: string; responseChars: number }
  | { kind: "http"; method: string; host: string; path: string; query: string[]; status: number; responseChars: number };

function har(file: string | undefined) {
  if (!file) fail("usage: node tools/gpg-spike.ts har <file.har>   (keep the HAR in data/; it holds your cookies)");
  const abs = resolve(file);
  if (!abs.startsWith(join(root, "data") + "/")) console.warn("warning: the HAR is outside data/. It contains secrets: move it into data/ and delete other copies.");
  let h: any;
  try {
    h = JSON.parse(readFileSync(abs, "utf8"));
  } catch {
    fail("not a readable HAR (JSON) file");
  }
  const out: Req[] = [];
  for (const e of h?.log?.entries ?? []) {
    const r = e.request ?? {};
    let u: URL;
    try {
      u = new URL(r.url);
    } catch {
      continue;
    }
    if (!/(^|\.)play\.google\.com$|googleapis\.com$/.test(u.hostname)) continue;
    const responseChars = (e.response?.content?.text ?? "").length;
    if (u.pathname.endsWith("/data/batchexecute")) {
      const form = new URLSearchParams(r.postData?.text ?? "");
      let freq: any[] = [];
      try {
        freq = JSON.parse(form.get("f.req") ?? "[]")[0] ?? [];
      } catch {
        // malformed body; skip
      }
      for (const one of freq) {
        if (Array.isArray(one) && typeof one[0] === "string") {
          out.push({ kind: "rpc", rpcid: one[0], freq: String(one[1] ?? "[]"), sourcePath: u.searchParams.get("source-path") ?? "", responseChars });
        }
      }
    } else if (/googleapis\.com$/.test(u.hostname) || u.pathname.startsWith("/_/")) {
      // Query parameter names only (values can carry keys or tokens).
      out.push({ kind: "http", method: r.method, host: u.hostname, path: u.pathname, query: [...u.searchParams.keys()], status: e.response?.status ?? 0, responseChars });
    }
  }
  mkdirSync(outBase, { recursive: true, mode: 0o700 });
  writeFileSync(join(outBase, "requests.json"), JSON.stringify(out, null, 1), { mode: 0o600 });
  const rows = new Map<string, { n: number; chars: number }>();
  for (const q of out) {
    const k = q.kind === "rpc" ? `rpc ${q.rpcid}  (${q.sourcePath})` : `${q.method} ${q.host}${q.path}`;
    const v = rows.get(k) ?? { n: 0, chars: 0 };
    v.n++;
    v.chars = Math.max(v.chars, q.responseChars);
    rows.set(k, v);
  }
  for (const [k, v] of [...rows].sort((a, b) => b[1].chars - a[1].chars)) console.log(`${String(v.n).padStart(3)}x  ${String(v.chars).padStart(8)} chars max  ${k}`);
  console.log(`wrote ${relative(root, join(outBase, "requests.json"))} (${out.length} requests; no headers, cookies or tokens)`);
}

// ---------- web route (cookies) ----------

async function web() {
  const page = argValue("--page") ?? "/games/profile";
  if (!page.startsWith("/")) fail("--page takes a path on play.google.com, e.g. /games/profile");
  const wanted = (argValue("--rpc") ?? "").split(",").map((s) => s.trim()).filter(Boolean);
  const cookies = keychainGet(ACCOUNTS.cookies);
  const headers = { Cookie: cookies, "User-Agent": UA_WEB, "Accept-Language": "en-GB,en;q=0.8" };

  const pg = await call(`GET ${page}`, `${PLAY}${page}?hl=en-GB`, { headers });
  if (pg.status !== 200) fail(`the page did not load signed in (HTTP ${pg.status}); capture fresh cookies (tools/gpg-capture.md)`);
  const html = pg.text;
  const pick = (k: string) => html.match(new RegExp(`"${k}":"([^"]*)"`))?.[1];
  const at = pick("SNlM0e"); // XSRF token for batchexecute, present only when signed in
  const bl = pick("cfb2h");
  const fsid = pick("FdrFJe");
  const app = pick("qwAQke") ?? "PlayStoreUi";
  // The page is saved with the XSRF token removed.
  console.log(`saved ${save("page.html", at ? html.split(at).join("<at>") : html)}  (signed in: ${at ? "yes" : "NO"}, app ${app}, build ${bl ?? "?"})`);
  if (!at) fail("no XSRF token on the page: the cookies are not signed in for play.google.com");

  // Data the page asked for on load: rpc id and payload per ds:N.
  const ds = new Map<string, string>();
  const block = html.match(/AF_dataServiceRequests\s*=\s*\{([\s\S]*?)\};/)?.[1] ?? "";
  for (const m of block.matchAll(/'ds:(\d+)'\s*:\s*\{id:'([A-Za-z0-9]+)',(?:ext:[^,]*,)?request:([\s\S]*?)\}(?=,'ds:|$)/g)) ds.set(m[2], m[3]);
  console.log(`page data requests: ${[...ds.keys()].join(", ") || "(none found)"}`);
  const inline = [...html.matchAll(/AF_initDataCallback\(\{key: '(ds:\d+)'[\s\S]*?data:([\s\S]*?), sideChannel/g)];
  inline.forEach((m, i) => save(`inline-${m[1].replace(":", "")}.json`, m[2]));
  console.log(`inline data blocks saved: ${inline.length} (inline-ds<N>.json)`);

  if (!wanted.length) {
    console.log("no --rpc given: nothing replayed. Pick the ids that carry games / achievements (tools/gpg-capture.md) and re-run with --rpc.");
    return;
  }
  let fromHar: Req[] = [];
  const reqFile = join(outBase, "requests.json");
  if (existsSync(reqFile)) fromHar = JSON.parse(readFileSync(reqFile, "utf8"));
  for (const id of wanted) {
    if (!/^[A-Za-z0-9]{4,8}$/.test(id)) fail(`not an rpc id: ${id}`);
    const seen = fromHar.filter((q): q is Extract<Req, { kind: "rpc" }> => q.kind === "rpc" && q.rpcid === id);
    const payloads = seen.length ? [...new Set(seen.map((q) => q.freq))] : ds.has(id) ? [ds.get(id)!] : [];
    if (!payloads.length) {
      console.log(`rpc ${id}: no payload known (not on the page, not in requests.json); skipped`);
      continue;
    }
    const sourcePath = seen[0]?.sourcePath || page;
    for (const [i, p] of payloads.slice(0, MAX_PAGES).entries()) {
      const q = new URLSearchParams({ rpcids: id, "source-path": sourcePath, hl: "en-GB", "soc-app": "121", "soc-platform": "1", "soc-device": "1", rt: "c" });
      if (bl) q.set("bl", bl);
      if (fsid) q.set("f.sid", fsid);
      const body = new URLSearchParams({ "f.req": JSON.stringify([[[id, p, null, "generic"]]]), at }).toString();
      const r = await call(`rpc ${id} #${i}`, `${PLAY}/_/${app}/data/batchexecute?${q}`, {
        method: "POST",
        headers: { ...headers, "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8", Origin: PLAY, Referer: `${PLAY}${page}`, "X-Same-Domain": "1" },
        body,
      });
      console.log(`  saved ${save(`rpc-${id}-${i}.txt`, r.text)}`);
    }
  }
  // GET calls to *.googleapis.com seen in the HAR are replayed with the page's cookie auth (reads only).
  const apiGets = fromHar.filter((q): q is Extract<Req, { kind: "http" }> => q.kind === "http" && q.method === "GET" && /googleapis\.com$/.test(q.host) && /games|play/i.test(q.host + q.path));
  if (apiGets.length) console.log(`googleapis GETs in the HAR (not replayed automatically; query values are not kept): ${[...new Set(apiGets.map((q) => q.host + q.path))].join(", ")}`);
}

// ---------- api route (master token -> Play Games app OAuth) ----------

function parseKv(text: string): Record<string, string> {
  const o: Record<string, string> = {};
  for (const line of text.split("\n")) {
    const i = line.indexOf("=");
    if (i > 0) o[line.slice(0, i)] = line.slice(i + 1);
  }
  return o;
}

async function api() {
  const withAch = process.argv.includes("--achievements");
  const master = keychainGet(ACCOUNTS.master);
  const tok = await call("android auth (Play Games app token)", "https://android.googleapis.com/auth", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", "User-Agent": "GoogleAuth/1.4" },
    body: new URLSearchParams({ app: GAMES_PKG, service: GAMES_SCOPES, client_sig: GAMES_SIG, Token: master }).toString(),
  });
  const kv = parseKv(tok.text);
  if (!kv.Auth) fail(`no access token in the answer (keys: ${Object.keys(kv).join(", ") || "none"}; Error=${kv.Error ?? "-"}). The master token may be revoked.`);
  console.log(`access token granted; scopes: ${kv.grantedScopes ?? "?"}; expires in ${kv.Expiry ? Math.round((Number(kv.Expiry) - Date.now() / 1000) / 60) + " min" : "?"}`);
  const auth = { Authorization: `OAuth ${kv.Auth}`, "User-Agent": "com.google.android.play.games", Accept: "application/json" };

  const me = await call("GET players/me", `${GAPI}/games/v1whitelisted/players/me`, { headers: auth });
  console.log(`  saved ${save("players-me.json", me.text)}`);

  let token = "";
  for (let p = 0; p < MAX_PAGES; p++) {
    const q = token ? `?pageToken=${encodeURIComponent(token)}` : "";
    const r = await call(`GET applications/played #${p}`, `${GAPI}/games/v1whitelisted/players/me/applications/played${q}`, { headers: auth });
    console.log(`  saved ${save(`played-${p}.json`, r.text)}`);
    try {
      const b = JSON.parse(r.text);
      console.log(`  ${b.items?.length ?? 0} games on this page`);
      token = b.nextPageToken ?? "";
    } catch {
      token = "";
    }
    if (!token) break;
  }

  if (!withAch) {
    console.log("achievements not asked (add --achievements; see the header comment)");
    return;
  }
  token = "";
  for (let p = 0; p < MAX_PAGES; p++) {
    const q = new URLSearchParams({ state: "UNLOCKED", returnDefinitions: "true", sortOrder: "RECENT_FIRST" });
    if (token) q.set("pageToken", token);
    const r = await call(`list achievements #${p}`, `${GAPI}/games/v1whitelisted/players/me/achievements?${q}`, {
      method: "POST",
      headers: { ...auth, "Content-Type": "application/json" },
      body: "{}",
    });
    console.log(`  saved ${save(`achievements-${p}.json`, r.text)}`);
    try {
      const b = JSON.parse(r.text);
      console.log(`  ${b.items?.length ?? 0} unlocked, ${b.definitions?.length ?? 0} definitions on this page`);
      token = b.nextPageToken ?? "";
    } catch {
      token = "";
    }
    if (!token) break;
  }
}

async function masterFromOauth() {
  let oauth = await readSecret("oauth_token (oauth2_4/..., hidden, Enter to finish): ");
  if (!oauth.startsWith("oauth2_4/")) fail("an oauth_token cookie value starts with oauth2_4/; nothing sent");
  const r = await call("android auth (master token)", "https://android.googleapis.com/auth", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", "User-Agent": "GoogleAuth/1.4" },
    // Same fields as GHunt's android_master_auth (and gpsoauth's exchange_token).
    body: new URLSearchParams({ Token: oauth, service: "ac2dm", get_accountid: "1", ACCESS_TOKEN: "1", add_account: "1", callerSig: GAMES_SIG, droidguard_results: "dummy123" }).toString(),
  });
  oauth = "";
  const kv = parseKv(r.text);
  if (!kv.Token?.startsWith("aas_et/")) fail(`no master token in the answer (Error=${kv.Error ?? "-"}); the oauth_token is single-use and short-lived: capture a new one`);
  const k = spawnSync("swift", [KEYCHAIN, "set", ACCOUNTS.master], { input: kv.Token, stdio: ["pipe", "ignore", "ignore"] });
  console.log(`keychain store ${ACCOUNTS.master}: ${k.status === 0 ? "succeeded" : "FAILED"}`);
  if (k.status !== 0) process.exit(1);
}

// ---------- main ----------

const cmd = process.argv[2];
if (cmd === "store") await store(process.argv[3]);
else if (cmd === "har") har(process.argv[3]);
else if (cmd === "web") await web();
else if (cmd === "api") await api();
else if (cmd === "master") await masterFromOauth();
else fail("usage: node tools/gpg-spike.ts store cookies|master | master | har <file.har> | web [--rpc a,b] [--page /path] | api [--achievements]");
