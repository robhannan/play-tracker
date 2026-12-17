// WP14 part B: fetch Google Play Games (games, last played, achievements) for the user's OWN account, on the Mac.
//
// The account's master token is the sensitive secret (it ≈ full Google-account access). It lives ONLY in the Mac Keychain
// (service "play-tracker", account "gpg.master"), never on the SHIELD, never in argv/env, never printed or logged.
//
//   node tools/gpg.ts auth                 reads an oauth_token on stdin (from accounts.google.com/EmbeddedSetup), exchanges it
//                                          for the master token, stores it in the Keychain. Prints only the account email + the
//                                          creation time (so the user can find and revoke the device in their Google account).
//   node tools/gpg.ts fetch [--raw DIR]    reads the master token from the Keychain, mints a short-lived games.firstparty token,
//                                          fetches the profile, played games and unlocked achievements, writes a normalised JSON
//                                          payload to stdout (no token). --raw also saves raw API responses under DIR (gitignored).
//   node tools/gpg.ts push [--dry-run]     fetch, then POST the payload to the SHIELD receiver's /v1/gpg with the receiver token
//                                          (Keychain account receiver.token, as tools/restore). Run daily by launchd
//                                          (tools/gpg.plist). Receiver: http://192.168.1.40:8473 or PLAY_TRACKER_RECEIVER.
//   node tools/gpg.ts revoke               reads the master token, asks Google to invalidate it, deletes it from the Keychain.
//
// No npm dependencies. Read-only: it never calls a Play Games write (applications/played POST of the public API, achievement
// unlock/reveal/increment, scores, events, snapshots). The ONE POST it makes is the achievements *list* query (that endpoint is
// a read that takes its filters in the body), exactly as the Play Games app does.

import { spawnSync } from "node:child_process";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { mkdirSync, writeFileSync } from "node:fs";

const root = dirname(dirname(fileURLToPath(import.meta.url)));
const KEYCHAIN = join(root, "tools", "keychain.swift");
const ACCOUNT = "gpg.master";

const AUTH_URL = "https://android.googleapis.com/auth";
const GAMES = "https://www.googleapis.com/games/v1whitelisted";
const PKG = "com.google.android.play.games";
const SIG = "38918a453d07199354f8b19af05ec6562ced5788";
const SCOPE = "https://www.googleapis.com/auth/games.firstparty";
// The Play Games app's own User-Agent. Using it (rather than a browser UA) is what makes the registered session show up as a
// games/Android device in the user's Google account "Your devices" list, alongside the creation time, for easy revocation.
const UA = `${PKG}/323710070 (Linux; U; Android 11; en_GB; Playd; Build/RD2A.211001.002; Cronet/97.0.4692.70)`;

function fail(msg: string): never { process.stderr.write(msg + "\n"); process.exit(1); }

function keychainGet(): string {
  const r = spawnSync("swift", [KEYCHAIN, "get", ACCOUNT], { encoding: "utf8" });
  if (r.status !== 0 || !r.stdout) fail(`no ${ACCOUNT} in the Keychain — run: node tools/gpg.ts auth`);
  return r.stdout.trim();
}
function keychainSet(value: string): boolean {
  const r = spawnSync("swift", [KEYCHAIN, "set", ACCOUNT], { input: value, stdio: ["pipe", "ignore", "ignore"] });
  return r.status === 0;
}
function keychainDelete(): void { spawnSync("swift", [KEYCHAIN, "delete", ACCOUNT], { stdio: "ignore" }); }

/** Google's auth endpoint answers in `key=value` lines (one per line). */
function parseKV(text: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const line of text.split("\n")) { const i = line.indexOf("="); if (i > 0) out[line.slice(0, i)] = line.slice(i + 1); }
  return out;
}

async function authPost(body: Record<string, string>): Promise<Record<string, string>> {
  const res = await fetch(AUTH_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", "User-Agent": UA, "device": "0000000000000000" },
    body: new URLSearchParams(body).toString(),
  });
  return parseKV(await res.text());
}

/** oauth_token -> master token (+ account email). */
async function masterAuth(oauthToken: string): Promise<{ master: string; email: string }> {
  const r = await authPost({
    Token: oauthToken, service: "ac2dm", get_accountid: "1", ACCESS_TOKEN: "1", add_account: "1",
    callerSig: SIG, droidguard_results: "dummy123",
  });
  if (!r.Token) fail("master auth failed — the oauth_token may be expired or already used. Grab a fresh one and retry.");
  return { master: r.Token, email: r.Email ?? "?" };
}

/** master token -> short-lived games.firstparty bearer. */
async function appToken(master: string): Promise<string> {
  const r = await authPost({ app: PKG, service: `oauth2:${SCOPE}`, client_sig: SIG, Token: master });
  if (!r.Auth) fail("app-token mint failed — the master token may have been revoked. Re-run: node tools/gpg.ts auth");
  return r.Auth;
}

async function gamesGet(path: string, bearer: string, method: "GET" | "POST" = "GET", params: Record<string, string> = {}) {
  const url = `${GAMES}${path}?${new URLSearchParams(params).toString()}`;
  const res = await fetch(url, { method, headers: { Authorization: `OAuth ${bearer}`, "User-Agent": UA } });
  const text = await res.text();
  if (res.status !== 200) fail(`Play Games API ${method} ${path} -> HTTP ${res.status}. ${res.status === 401 || res.status === 403 ? "Token rejected (revoked?)." : ""}`);
  return { text, json: JSON.parse(text) };
}

async function pagedGet(path: string, bearer: string, method: "GET" | "POST", baseParams: Record<string, string>, key: string, rawDir?: string, rawName?: string) {
  const items: any[] = []; let pageToken = ""; let page = 0;
  do {
    const params = pageToken ? { ...baseParams, pageToken } : baseParams;
    const { text, json } = await gamesGet(path, bearer, method, params);
    if (rawDir) writeFileSync(join(rawDir, `${rawName}-${page}.json`), text);
    for (const it of json[key] ?? []) items.push(it);
    pageToken = json.nextPageToken ?? "";
    page++;
    if (pageToken) await new Promise((r) => setTimeout(r, 1100)); // <= 1 req/s
  } while (pageToken && page < 100);
  return items;
}

async function readStdin(): Promise<string> { let s = ""; for await (const c of process.stdin) s += c; return s.trim(); }

async function cmdAuth() {
  const oauth = (await readStdin()).replace(/^"|"$/g, "");
  if (!oauth.startsWith("oauth2_4/")) fail("expected an oauth_token starting 'oauth2_4/' on stdin (never argv/env)");
  const { master, email } = await masterAuth(oauth);
  if (!keychainSet(master)) fail("failed to store the master token in the Keychain");
  const now = new Date();
  process.stdout.write(
    `stored the master token for ${email} in the Mac Keychain (play-tracker / ${ACCOUNT}).\n` +
    `A new signed-in session was created at ${now.toISOString()} (${now.toLocaleTimeString()}).\n` +
    `To revoke it: Google Account -> Security -> Your devices, find the session from just now, Sign out;\n` +
    `or run: node tools/gpg.ts revoke\n`,
  );
}

async function buildPayload(rawDir?: string) {
  if (rawDir) mkdirSync(rawDir, { recursive: true });
  const bearer = await appToken(keychainGet());
  const prof = (await gamesGet("/players/me", bearer)).json;
  if (rawDir) writeFileSync(join(rawDir, "profile.json"), JSON.stringify(prof, null, 1));
  const dp = prof.displayPlayer ?? {};
  const played = await pagedGet("/players/me/applications/played", bearer, "GET", {}, "items", rawDir, "played");
  // The achievements call returns unlocked `items` plus a parallel `definitions` list (name/icon/rarity), joined by id.
  const achItems: any[] = []; const defs = new Map<string, any>();
  {
    let pageToken = ""; let page = 0;
    do {
      const params: Record<string, string> = { state: "UNLOCKED", returnDefinitions: "true", sortOrder: "RECENT_FIRST" };
      if (pageToken) params.pageToken = pageToken;
      const { text, json } = await gamesGet("/players/me/achievements", bearer, "POST", params);
      if (rawDir) writeFileSync(join(rawDir, `achievements-${page}.json`), text);
      for (const it of json.items ?? []) achItems.push(it);
      for (const d of json.definitions ?? []) defs.set(d.id, d);
      pageToken = json.nextPageToken ?? ""; page++;
      if (pageToken) await new Promise((r) => setTimeout(r, 1100));
    } while (pageToken && page < 100);
  }
  // app_id (Google game id) -> Android package, from the games list, so achievements key onto the phone-session game.
  const pkgOf = new Map<string, string>();
  for (const g of played) { const id = g.gamesData?.id; const pkg = g.marketData?.instances?.[0]?.id; if (id && pkg) pkgOf.set(String(id), String(pkg)); }
  const toIso = (ms: any) => (ms ? new Date(Number(ms)).toISOString() : null);
  const payload = {
    player_id: dp.playerId ?? null,
    gamer_tag: dp.gamerTag ?? dp.displayName ?? null,
    fetched_at: new Date().toISOString(),
    games: played.map((g: any) => {
      const inst = g.marketData?.instances?.[0] ?? {};
      return {
        app_id: g.gamesData?.id ?? null,
        package: inst.id ?? null, // the Android package name (marketData.instances[].id)
        name: g.gamesData?.name ?? inst.title ?? null,
        last_played: toIso(g.lastPlayedTimeMillis),
        unlocked: g.unlockedAchievementCount ?? null,
        total: g.gamesData?.achievement_count ?? null,
        icon: (inst.images ?? []).find((im: any) => /icon/i.test(im.imageType ?? ""))?.url ?? inst.images?.[0]?.url ?? null,
      };
    }),
    achievements: achItems.map((a: any) => {
      const app = String(a.application_id ?? "");
      const d = defs.get(a.id) ?? {};
      return {
        app_id: a.application_id ?? null,
        package: pkgOf.get(app) ?? null,
        id: a.id ?? null,
        unlocked_at: toIso(a.lastUpdatedTimestamp),
        xp: a.experiencePoints ?? null,
        name: d.name ?? null,
        description: d.description ?? null,
        icon: d.unlockedIconUrl ?? d.revealedIconUrl ?? null,
        rarity: d.rarityPercent ?? null,
      };
    }),
  };
  process.stderr.write(`fetched ${payload.games.length} games, ${payload.achievements.length} unlocked achievements\n`);
  return payload;
}

async function cmdFetch(rawDir?: string) {
  const payload = await buildPayload(rawDir);
  process.stdout.write(JSON.stringify(payload, null, 1) + "\n");
}

// The SHIELD receiver (POST /v1/gpg, bearer receiver token only). Same address and Keychain item as tools/restore.
const RECEIVER = (process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473").replace(/\/+$/, "");

async function cmdPush(dryRun: boolean) {
  const payload = await buildPayload();
  const body = JSON.stringify(payload);
  if (dryRun) { process.stdout.write(`would POST ${Buffer.byteLength(body)} bytes to ${RECEIVER}/v1/gpg\n`); return; }
  const r = spawnSync("swift", [join(root, "tools", "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] });
  const token = (r.stdout ?? "").trim();
  if (r.status !== 0 || !/^[0-9a-f]+$/.test(token)) fail("no usable receiver.token in the Keychain");
  let res: Response;
  try {
    res = await fetch(`${RECEIVER}/v1/gpg`, {
      method: "POST", body, signal: AbortSignal.timeout(60_000),
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    });
  } catch (e) { fail(`receiver unreachable (${(e as Error).name})`); }
  const text = await res.text();
  if (!res.ok) fail(`receiver answered ${res.status}: ${text.slice(0, 200)}`);
  process.stdout.write(`${new Date().toISOString()} pushed: ${text.trim()}\n`);
}

async function cmdRevoke() {
  const master = keychainGet();
  // Ask Google to invalidate the token, then drop it locally regardless.
  try { await authPost({ Token: master, service: "ac2dm", revoke: "1" }); } catch {}
  keychainDelete();
  process.stdout.write("deleted the master token from the Keychain. Also confirm the device is gone from Google Account -> Security -> Your devices.\n");
}

const cmd = process.argv[2];
const rawFlag = process.argv.indexOf("--raw");
const rawDir = rawFlag > 0 ? process.argv[rawFlag + 1] : undefined;
if (cmd === "auth") await cmdAuth();
else if (cmd === "fetch") await cmdFetch(rawDir);
else if (cmd === "push") await cmdPush(process.argv.includes("--dry-run"));
else if (cmd === "revoke") await cmdRevoke();
else fail("usage: node tools/gpg.ts auth | fetch [--raw DIR] | push [--dry-run] | revoke");
