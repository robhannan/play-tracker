// WP2 spike: NPSSO -> authorization code -> tokens -> played-games list for `me`.
// Run: node tools/psn-spike.ts < <file or pipe holding the NPSSO>
// Reads the NPSSO from stdin only. Prints no secrets, URLs with query strings, or account ids.
// Writes data/psn/titles.json (0600, dir 0700; data/ is gitignored). Read-only endpoints only.
// Flow follows the community-documented one in achievements-app/psn-api (read, not depended on).
import { mkdirSync, writeFileSync, chmodSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const AUTH_BASE = "https://ca.account.sony.com/api/authz/v3/oauth";
const GAMES_BASE = "https://m.np.playstation.com/api/gamelist/v2/users/me/titles";
const CLIENT_ID = "09515159-7237-4370-9b40-3806e67c0891";
const REDIRECT_URI = "com.scee.psxandroid.scecompcall://redirect";
const SCOPE = "psn:mobile.v2.core psn:clientapp";
// Public client credentials of the PlayStation Android app (client_id:secret), as in psn-api.
const BASIC = "Basic MDk1MTUxNTktNzIzNy00MzcwLTliNDAtMzgwNmU2N2MwODkxOnVjUGprYTV0bnRCMktxc1A=";
const CATEGORIES = "ps4_game,ps5_native_game";
const PAGE = 200;
const MAX_PAGES = 20;
const MIN_GAP_MS = 1100;
// Top-level response fields that identify the account; never stored.
const DROP_RE = /account|online|avatar|user ?id|^npid$/i;

function fail(msg: string): never {
  process.stderr.write(msg + "\n");
  process.exit(1);
}

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));
let lastRequest = 0;

async function sony(step: string, url: string, init: RequestInit): Promise<Response> {
  for (let attempt = 0; attempt < 2; attempt++) {
    const wait = lastRequest + MIN_GAP_MS - Date.now();
    if (wait > 0) await sleep(wait);
    lastRequest = Date.now();
    let res: Response;
    try {
      res = await fetch(url, init);
    } catch {
      fail(`${step}: network error`);
    }
    console.log(`${step}: HTTP ${res.status}`);
    if (res.status === 429 && attempt === 0) {
      const ra = Number(res.headers.get("retry-after"));
      if (!Number.isFinite(ra) || ra <= 0 || ra > 120) fail(`${step}: rate limited, Retry-After unusable; try later`);
      await res.body?.cancel();
      await sleep(ra * 1000);
      lastRequest = Date.now();
      continue;
    }
    if (res.status === 429) fail(`${step}: rate limited again; stopping`);
    return res;
  }
  fail(`${step}: unreachable`);
}

async function readStdin(): Promise<string> {
  let s = "";
  for await (const chunk of process.stdin) s += chunk;
  return s.trim();
}

async function main() {
  const npsso = await readStdin();
  if (!npsso) fail("no NPSSO on stdin (pipe it in; it is never read from argv or env)");

  // 1. authorize: NPSSO cookie -> 302 whose Location carries ?code=
  const q = new URLSearchParams({
    access_type: "offline",
    client_id: CLIENT_ID,
    redirect_uri: REDIRECT_URI,
    response_type: "code",
    scope: SCOPE,
  });
  const authRes = await sony("authorize", `${AUTH_BASE}/authorize?${q}`, {
    headers: { Cookie: `npsso=${npsso}` },
    redirect: "manual",
  });
  const loc = authRes.headers.get("location") ?? "";
  await authRes.body?.cancel();
  let code = "";
  try {
    code = new URL(loc).searchParams.get("code") ?? "";
  } catch {
    // Location may be relative or odd; fall back to a plain query-string parse.
    const i = loc.indexOf("?");
    if (i >= 0) code = new URLSearchParams(loc.slice(i + 1)).get("code") ?? "";
  }
  if (!code) fail("authorize: no code in redirect - NPSSO likely invalid or expired");

  // 2. token exchange
  const tokRes = await sony("token", `${AUTH_BASE}/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Authorization: BASIC },
    body: new URLSearchParams({
      code,
      redirect_uri: REDIRECT_URI,
      grant_type: "authorization_code",
      token_format: "jwt",
    }).toString(),
  });
  let tok: any = null;
  try {
    tok = await tokRes.json();
  } catch {
    // handled below
  }
  if (!tokRes.ok || !tok?.access_token) fail("token: exchange failed (no access token in response)");
  const accessToken: string = tok.access_token;
  console.log(`access token lifetime (expires_in): ${tok.expires_in} s`);
  console.log(`refresh token lifetime (refresh_token_expires_in): ${tok.refresh_token_expires_in} s`);
  console.log(`refresh token present: ${typeof tok.refresh_token === "string" && tok.refresh_token.length > 0}`);
  tok = null;

  // 3. played games, paginated
  const titles: any[] = [];
  const extras: Record<string, unknown> = {};
  let offset = 0;
  for (let page = 0; page < MAX_PAGES; page++) {
    const p = new URLSearchParams({ categories: CATEGORIES, limit: String(PAGE), offset: String(offset) });
    const res = await sony(`titles (offset ${offset})`, `${GAMES_BASE}?${p}`, {
      headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
    });
    let body: any = null;
    try {
      body = await res.json();
    } catch {
      // handled below
    }
    if (!res.ok || !body) fail(`titles: request failed (HTTP ${res.status})`);
    if (!Array.isArray(body.titles)) fail("titles: response has no titles array");
    titles.push(...body.titles);
    for (const [k, v] of Object.entries(body)) {
      if (k !== "titles" && k !== "nextOffset" && !DROP_RE.test(k)) extras[k] = v;
    }
    const next = body.nextOffset;
    if (typeof next === "number" && next > offset && body.titles.length > 0) offset = next;
    else if (next === undefined && body.titles.length >= PAGE) offset += body.titles.length;
    else break;
  }

  // 4. write
  const root = join(dirname(fileURLToPath(import.meta.url)), "..");
  const dir = join(root, "data", "psn");
  mkdirSync(join(root, "data"), { recursive: true, mode: 0o700 });
  chmodSync(join(root, "data"), 0o700);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  const file = join(dir, "titles.json");
  writeFileSync(file, JSON.stringify({ ...extras, titles }, null, 2) + "\n", { mode: 0o600 });
  chmodSync(file, 0o600);

  // 5. summary
  const fields = new Set<string>();
  const cats: Record<string, number> = {};
  for (const t of titles) {
    for (const k of Object.keys(t ?? {})) fields.add(k);
    const c = String(t?.category ?? "(none)");
    cats[c] = (cats[c] ?? 0) + 1;
  }
  console.log(`titles: ${titles.length}`);
  console.log(`title fields: ${[...fields].sort().join(", ")}`);
  console.log(`per category: ${JSON.stringify(Object.fromEntries(Object.entries(cats).sort()))}`);
  console.log("wrote data/psn/titles.json (mode 0600)");
}

main().catch(() => fail("unexpected error"));
