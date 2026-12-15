// WP4: Nintendo Account sign-in for Parental Controls ("moon") + Switch 2 spike.
//   node tools/auth-nintendo.ts start            makes NO network request; saves PKCE state, prints the authorize URL
//   node tools/auth-nintendo.ts finish < link    link = the "Select this account" button's npf54789befb391a838://auth#... URL
//       exchanges the code, stores the session token in the Mac Keychain (tools/keychain.swift) and pushes it to the SHIELD
//       FIRST, then runs the spike.
//   swift tools/keychain.swift get nintendo.session | node tools/auth-nintendo.ts spike    (re-run the spike, no sign-in)
// Override the Parental Controls app version / base URL sent to the moon API with NX_ZNMA_VERSION / NX_ZNMA_BUILD / NX_MOON_BASE (not secret).
// The redirect link comes from stdin only. Prints no tokens, codes, account/device ids or URLs with codes.
// Writes data/nintendo/{pending,devices,daily-<n>}.json (0600, dir 0700; data/ is gitignored). Read-only endpoints only.
// Flow follows nxapi (samuelthomas2774/nxapi: src/api/na.ts, moon.ts), read, not depended on.
import { mkdirSync, writeFileSync, readFileSync, chmodSync, rmSync, existsSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { randomBytes, createHash } from "node:crypto";
import { spawnSync } from "node:child_process";

const CLIENT_ID = "54789befb391a838";
const REDIRECT_URI = `npf${CLIENT_ID}://auth`;
// Scopes nxapi requests for Parental Controls. Only the read ones are used here; nothing is ever updated.
const SCOPE = [
  "openid", "user", "user.mii", "moonUser:administration", "moonDevice:create", "moonOwnedDevice:administration",
  "moonParentalControlSetting", "moonParentalControlSetting:update", "moonParentalControlSettingState",
  "moonPairingState", "moonSmartDevice:administration", "moonDailySummary", "moonMonthlySummary",
].join(" ");
const NA = "https://accounts.nintendo.com/connect/1.0.0";
const NA_API = "https://api.accounts.nintendo.com/2.0.0";
// Base URL, endpoints and app version follow pynintendoparental (github.com/pantherale0/pynintendoparental, const.py/api.py).
// When Nintendo answers 400 "update_required", bump the version/build (NX_ZNMA_VERSION / NX_ZNMA_BUILD) to what that library has.
const MOON = (process.env.NX_MOON_BASE || "https://app.lp1.znma.srv.nintendo.net").replace(/\/$/, "");
const ZNMA_VERSION = process.env.NX_ZNMA_VERSION || "2.7.0";
const ZNMA_BUILD = process.env.NX_ZNMA_BUILD || "740";
const MOON_HEADERS: Record<string, string> = {
  Accept: "application/json",
  "User-Agent": `moon_ANDROID/${ZNMA_VERSION} (com.nintendo.znma; build:${ZNMA_BUILD}; ANDROID 34)`,
  "X-Moon-App-Id": "com.nintendo.znma",
  "X-Moon-Os": "ANDROID",
  "X-Moon-Os-Version": "34",
  "X-Moon-Model": "Pixel 4 XL",
  "X-Moon-TimeZone": "Europe/London",
  "X-Moon-Os-Language": "en-GB",
  "X-Moon-App-Language": "en-GB",
  "X-Moon-App-Display-Version": ZNMA_VERSION,
  "X-Moon-App-Internal-Version": ZNMA_BUILD,
};
const MIN_GAP_MS = 1100;
const MAX_REQUESTS = 40;
// Top-level response fields that identify the account or device; never stored.
const DROP_RE = /account|user ?id|nickname|^id$|serial|^deviceId$|^naId$|miiUri|imageUri|unlockCode|pairingCode|notificationToken|playerId/i;
// Removes sensitive keys at any depth (the console's PIN, pairing code, push token, serial, ids, names, image links).
function scrub(v: any): any {
  if (Array.isArray(v)) return v.map(scrub);
  if (v && typeof v === "object") return Object.fromEntries(Object.entries(v).filter(([k]) => !DROP_RE.test(k)).map(([k, x]) => [k, scrub(x)]));
  return v;
}

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dir = join(root, "data", "nintendo");
const pendingFile = join(dir, "pending.json");

function fail(msg: string): never {
  process.stderr.write(msg + "\n");
  process.exit(1);
}
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));
const b64url = (b: Buffer) => b.toString("base64url");

function ensureDir() {
  mkdirSync(join(root, "data"), { recursive: true, mode: 0o700 });
  chmodSync(join(root, "data"), 0o700);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  chmodSync(dir, 0o700);
}
function writeSecure(name: string, value: unknown) {
  const f = join(dir, name);
  writeFileSync(f, JSON.stringify(value, null, 2) + "\n", { mode: 0o600 });
  chmodSync(f, 0o600);
}

function start() {
  const verifier = b64url(randomBytes(32));
  const state = b64url(randomBytes(32));
  const challenge = b64url(createHash("sha256").update(verifier).digest());
  const q = new URLSearchParams({
    state,
    redirect_uri: REDIRECT_URI,
    client_id: CLIENT_ID,
    scope: SCOPE,
    response_type: "session_token_code",
    session_token_code_challenge: challenge,
    session_token_code_challenge_method: "S256",
    theme: "login_form",
  });
  ensureDir();
  writeSecure("pending.json", { verifier, state, created: Date.now() });
  console.log(`${NA}/authorize?${q}`);
  console.log(
    `Open this link, sign in, and on the "Select this account" page copy the red button's link (starts with ${REDIRECT_URI}#...), then run: node tools/auth-nintendo.ts finish  (paste it on stdin).`,
  );
}

let lastRequest = 0;
let requests = 0;
async function nintendo(step: string, url: string, init: RequestInit): Promise<Response> {
  for (let attempt = 0; attempt < 2; attempt++) {
    if (++requests > MAX_REQUESTS) fail(`${step}: request cap reached`);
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
    await errorBody(step, res);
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
const ERR_KEYS = new Set(["type", "title", "status", "detail", "errorCode", "code", "message", "error", "error_description"]);
const SECRETISH_RE = /[A-Za-z0-9+/_-]{24,}={0,2}|[0-9a-f]{16,}/i;
function sanitise(v: unknown, depth = 0): unknown {
  if (typeof v === "string") return SECRETISH_RE.test(v) ? "(omitted: looks like an id or token)" : v.slice(0, 200);
  if (typeof v === "number" || typeof v === "boolean" || v === null) return v;
  if (depth < 2 && v && typeof v === "object" && !Array.isArray(v)) {
    const o: Record<string, unknown> = {};
    for (const [k, x] of Object.entries(v)) if (ERR_KEYS.has(k)) o[k] = sanitise(x, depth + 1);
    return o;
  }
  if (depth < 2 && Array.isArray(v)) return v.slice(0, 5).map((x) => sanitise(x, depth + 1));
  return undefined;
}
async function errorBody(step: string, res: Response) {
  if (res.ok) return;
  let text = "";
  try {
    text = await res.clone().text();
  } catch {
    // ignore
  }
  let shown: unknown;
  try {
    shown = sanitise(JSON.parse(text));
  } catch {
    shown = text ? "(non-JSON body, not shown)" : "(empty body)";
  }
  console.log(`${step}: error body: ${JSON.stringify(shown)}`);
}
async function json(res: Response): Promise<any> {
  try {
    return await res.json();
  } catch {
    return null;
  }
}
function jwtLifetime(t: unknown): string {
  try {
    const p = JSON.parse(Buffer.from(String(t).split(".")[1], "base64url").toString());
    if (typeof p.exp === "number" && typeof p.iat === "number") return `${p.exp - p.iat} s`;
  } catch {
    // not a JWT
  }
  return "unknown";
}
const asList2 = (b: any, key: string): any[] => (Array.isArray(b) ? b : Array.isArray(b?.[key]) ? b[key] : Array.isArray(b?.items) ? b.items : []);

async function readStdin(): Promise<string> {
  let s = "";
  for await (const chunk of process.stdin) s += chunk;
  return s.trim();
}

async function finish() {
  if (!existsSync(pendingFile)) fail("no pending sign-in: run `start` first");
  let pending: any;
  try {
    pending = JSON.parse(readFileSync(pendingFile, "utf8"));
  } catch {
    fail("pending.json unreadable: run `start` again");
  }
  const link = await readStdin();
  if (!link) fail("no redirect link on stdin (pipe or paste it; it is never read from argv or env)");
  let params: URLSearchParams;
  try {
    const u = new URL(link);
    params = new URLSearchParams(u.hash.slice(1) || u.search.slice(1));
  } catch {
    fail("stdin is not a valid link");
  }
  if (params.get("state") !== pending.state) fail("state mismatch: run `start` again and use the new link");
  const code = params.get("session_token_code");
  if (!code) fail("link has no session_token_code (copy the link of the account button, not the page URL)");

  // 1. session_token_code -> session_token
  let res = await nintendo("session_token", `${NA}/api/session_token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Accept: "application/json", "User-Agent": "NASDKAPI; Android" },
    body: new URLSearchParams({ client_id: CLIENT_ID, session_token_code: code, session_token_code_verifier: pending.verifier }).toString(),
  });
  let body = await json(res);
  if (!res.ok || typeof body?.session_token !== "string") fail("session_token: exchange failed (code expired or already used? run `start` again)");
  const sessionToken: string = body.session_token;
  body = null;
  console.log(`session token lifetime (JWT exp-iat): ${jwtLifetime(sessionToken)}`);
  // Keep the token before anything else can fail.
  const kc = spawnSync("swift", [join(root, "tools", "keychain.swift"), "set", "nintendo.session"], { input: sessionToken, stdio: ["pipe", "ignore", "ignore"] });
  console.log(`keychain store: ${kc.status === 0 ? "succeeded" : "FAILED"}`);
  const push = spawnSync(join(root, "tools", "push-secret"), ["nintendo.session"], { input: sessionToken, stdio: ["pipe", "ignore", "ignore"] });
  console.log(`push to SHIELD: ${push.status === 0 ? "succeeded" : "FAILED (is ANDROID_SERIAL set and the SHIELD reachable?)"}`);
  rmSync(pendingFile, { force: true });
  if (kc.status !== 0 && push.status !== 0) fail("session token could not be stored anywhere; sign in again");
  await spike(sessionToken);
  if (push.status !== 0) process.exit(1);
}

async function spikeCmd() {
  const token = await readStdin();
  if (!token) fail("no session token on stdin (swift tools/keychain.swift get nintendo.session | node tools/auth-nintendo.ts spike)");
  await spike(token);
}

async function spike(sessionToken: string) {
  let res: Response;
  let body: any;

  // 2. session_token -> access/id token
  res = await nintendo("token", `${NA}/api/token`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json", "User-Agent": "Dalvik/2.1.0 (Linux; U; Android 8.0.0)" },
    body: JSON.stringify({ client_id: CLIENT_ID, session_token: sessionToken, grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer-session-token" }),
  });
  body = await json(res);
  if (!res.ok || typeof body?.access_token !== "string") fail("token: exchange failed (no access token in response)");
  const access: string = body.access_token;
  const idTok: string = typeof body.id_token === "string" ? body.id_token : access;
  console.log(`access token lifetime (expires_in): ${body.expires_in} s; id token lifetime: ${jwtLifetime(body.id_token)}`);
  body = null;

  // The moon API takes "Bearer <id token>" (pynintendoauth: access_token property returns the id token).
  const idToken: string = idTok;
  const moon = (step: string, path: string) =>
    nintendo(step, `${MOON}${path}`, { headers: { ...MOON_HEADERS, Authorization: `Bearer ${idToken}` } });

  // 4. devices
  res = await moon("devices", "/v3/actions/user/fetchOwnedDevices");
  body = await json(res);
  if (!res.ok || !body) fail("devices: request failed (400 update_required means the version/build constants are too old)");
  const devices = asList2(body, "ownedDevices");
  ensureDir();
  writeSecure("devices.json", scrub(body));
  console.log(`devices: ${devices.length}; top-level keys: ${Object.keys(body).sort().join(", ")}`);
  const ids: string[] = [];
  devices.forEach((o, i) => {
    const d = o?.device ?? o;
    console.log(`  device ${i + 1}: platformGeneration=${d?.platformGeneration} (P01 = Switch 2, P00 = Switch), firmware=${d?.firmwareVersion?.displayedVersion}, region=${d?.region}`);
    console.log(`  device ${i + 1} fields: ${Object.keys(d ?? {}).sort().join(", ")}; wrapper fields: ${o?.device ? Object.keys(o).sort().join(", ") : "(none)"}`);
    const id = d?.id ?? o?.deviceId;
    if (typeof id === "string") ids.push(id);
  });

  // 5. daily summaries per device
  const sets: Record<string, Set<string>> = { day: new Set(), player: new Set(), game: new Set(), meta: new Set() };
  for (let i = 0; i < ids.length; i++) {
    res = await moon(`daily_summaries (device ${i + 1})`, `/v2/actions/playSummary/fetchDailySummaries?deviceId=${encodeURIComponent(ids[i])}`);
    const b = await json(res);
    if (!res.ok || !b) {
      console.log(`  device ${i + 1}: daily summaries unavailable`);
      continue;
    }
    const days = asList2(b, "dailySummaries");
    writeSecure(`daily-${i + 1}.json`, scrub(b));
    const dates = days.map((d) => String(d?.date ?? "")).filter(Boolean).sort();
    console.log(`  device ${i + 1}: top-level keys: ${Object.keys(b).sort().join(", ")}; ${days.length} days${dates.length ? `, ${dates[0]} .. ${dates[dates.length - 1]}` : ""}`);
    for (const d of days) {
      Object.keys(d ?? {}).forEach((k) => sets.day.add(k));
      const players = Array.isArray(d?.players) ? d.players : Array.isArray(d?.devicePlayers) ? d.devicePlayers : [];
      for (const p of players) {
        Object.keys(p ?? {}).forEach((k) => sets.player.add(k));
        const games = Array.isArray(p?.playedGames) ? p.playedGames : Array.isArray(p?.playedApps) ? p.playedApps : [];
        for (const g of games) {
          Object.keys(g ?? {}).forEach((k) => sets.game.add(k));
          Object.keys(g?.meta ?? {}).forEach((k) => sets.meta.add(k));
        }
      }
    }
    // Today's entry shape without ids: values of numeric fields only.
    const first = days[0];
    if (first) console.log(`  newest day: ${first.date}, numeric fields: ${JSON.stringify(Object.fromEntries(Object.entries(first).filter(([, v]) => typeof v === "number")))}, players: ${Array.isArray(first.players) ? first.players.length : "-"}, games per player: ${(first.players ?? []).map((p: any) => (p.playedGames ?? []).length).join(",")}, player numeric fields: ${JSON.stringify((first.players ?? []).map((p: any) => Object.fromEntries(Object.entries(p).filter(([, v]) => typeof v === "number"))))}`);
  }
  const list = (s: Set<string>) => [...s].sort().join(", ") || "(none)";
  console.log(`daily summary fields: ${list(sets.day)}`);
  console.log(`player fields: ${list(sets.player)}`);
  console.log(`played game fields: ${list(sets.game)}; meta fields: ${list(sets.meta)}`);
  console.log("wrote data/nintendo/devices.json and daily-<n>.json (mode 0600, sensitive and id fields removed)");
  if (devices.length === 0) console.log("RESULT: no devices returned");
}

const cmd = process.argv[2];
if (cmd === "start") start();
else if (cmd === "spike") spikeCmd().catch(() => fail("unexpected error"));
else if (cmd === "finish") finish().catch(() => fail("unexpected error"));
else fail("usage: node tools/auth-nintendo.ts start | finish | spike  (finish reads the redirect link from stdin)");
