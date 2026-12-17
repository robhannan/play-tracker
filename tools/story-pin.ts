// Story completion: store the person's decisions about games' story endings (until the report has a screen for it).
//   tools/story-pin FILE.json [--dry-run]
//
// FILE is a JSON array of decisions, in the payload shape of core/ach/StoryOverride.kt:
//   [{"game": {"source": "psn", "source_game_id": "…"}, "action": "story_ach", "ach": {"source": "psn", "source_game_id": "…", "ach_id": "…"},
//     "also"?: [{"source": …, "source_game_id": …, "ach_id": …}, …], "need"?: "all"},
//     (also: the other endings, earning any of them finishes the game, at most 8; with "need": "all" every one must be earned, e.g. a collection)
//    With need=all, campaigns may name each required ending in order: [{name, proof_only?:true, alternate?:{source,source_game_id,ach_id}}, …].
//    {"game": {…}, "action": "no_story" | "finished" | "not_finished" | "reset", "date"?: "YYYY-MM-DD" (finished only)}
//    {"game": {…}, "action": "dlc", "dlc": "Campaign name", "mode": "track" (ach, also?, need?) | "finished" (date?) | "not_finished" | "remove" | "reset"}]
// The game is named by any key of the merged game. Each decision becomes one observation (source manual, kind story, dedupe key story:<uuid>), all
// stamped now (one second apart, in file order, so a later line wins over an earlier one for the same game), and is sent in one POST to the receiver's
// /v1/restore (the route that takes any stored source and kind). The app keeps them like the art choices: in the backup, back after a restore.
// Keep FILE out of the repo (it names your games): the scratchpad or /tmp.
//
// The receiver token comes from the Mac Keychain, as in tools/restore (one Keychain prompt a run). --dry-run checks the file, prints the count and
// sends nothing. Receiver: http://192.168.1.40:8473, or the base URL in PLAY_TRACKER_RECEIVER.
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const ACTIONS = new Set(["story_ach", "no_story", "finished", "not_finished", "reset", "dlc"]);
const DLC_MODES = new Set(["track", "finished", "not_finished", "remove", "reset"]);
const MAX_PART = 256;
const MAX_ALSO = 8;

function fail(msg: string, code = 1): never {
  console.error(`story-pin: ${msg}`);
  process.exit(code);
}

type Obj = Record<string, unknown>;
const str = (o: unknown, k: string): string | null => {
  const v = (o as Obj | null)?.[k];
  return typeof v === "string" && v.length > 0 && v.length <= MAX_PART ? v : null;
};

/** Checks one decision as StoryOverrides.parse would (so the app never drops one silently) and returns the payload to store. Throws with the index. */
export function decision(d: unknown, i: number): Obj {
  if (typeof d !== "object" || d === null || Array.isArray(d)) throw new Error(`decision ${i}: not an object`);
  const o = d as Obj;
  const action = str(o, "action");
  if (!action || !ACTIONS.has(action)) throw new Error(`decision ${i}: action must be one of ${[...ACTIONS].join(", ")}`);
  const s = str(o.game, "source"), g = str(o.game, "source_game_id");
  if (!s || !g) throw new Error(`decision ${i}: game needs source and source_game_id`);
  const out: Obj = { game: { source: s, source_game_id: g }, action };
  const mode = action === "dlc" ? str(o, "mode") : null;
  if (action === "dlc") {
    const name = typeof o.dlc === "string" ? o.dlc.trim() : "";
    if (name.length < 1 || name.length > 120 || !/[\p{L}\p{N}]/u.test(name)) throw new Error(`decision ${i}: dlc needs a campaign name`);
    if (!mode || !DLC_MODES.has(mode)) throw new Error(`decision ${i}: mode must be one of ${[...DLC_MODES].join(", ")}`);
    if (o.campaigns !== undefined) throw new Error(`decision ${i}: campaigns do not go with dlc`);
    out.dlc = name;
    out.mode = mode;
  }
  if (action === "story_ach" || mode === "track") {
    const as = str(o.ach, "source"), ag = str(o.ach, "source_game_id"), ai = str(o.ach, "ach_id");
    if (!as || !ag || !ai) throw new Error(`decision ${i}: story_ach needs ach with source, source_game_id and ach_id`);
    out.ach = { source: as, source_game_id: ag, ach_id: ai };
    if (o.also !== undefined) {
      if (!Array.isArray(o.also) || o.also.length === 0 || o.also.length > MAX_ALSO) throw new Error(`decision ${i}: also must be a list of 1 to ${MAX_ALSO} achievements`);
      out.also = o.also.map((x, k) => {
        const xs = str(x, "source"), xg = str(x, "source_game_id"), xi = str(x, "ach_id");
        if (!xs || !xg || !xi) throw new Error(`decision ${i}: also ${k} needs source, source_game_id and ach_id`);
        return { source: xs, source_game_id: xg, ach_id: xi };
      });
    }
    if (o.need !== undefined) {
      if (o.need !== "all" || o.also === undefined) throw new Error(`decision ${i}: need may only be "all", with also`);
      out.need = "all";
    }
  } else if (o.ach !== undefined || o.also !== undefined || o.need !== undefined) throw new Error(`decision ${i}: ach, also and need only go with story_ach or dlc track`);
  if (o.campaigns !== undefined) {
    const refs = [out.ach, ...((out.also as Obj[]) ?? [])] as Obj[];
    const used = new Set(refs.map(r => JSON.stringify(r)));
    if (out.need !== "all" || !Array.isArray(o.campaigns) || o.campaigns.length !== refs.length || used.size !== refs.length)
      throw new Error(`decision ${i}: campaigns need one distinct ending each and need=all`);
    const names = new Set<string>();
    out.campaigns = o.campaigns.map((c, index) => {
      const name = str(c, "name")?.trim();
      if (!name || name.length > 120 || names.has(name.toLowerCase())) throw new Error(`decision ${i}: campaign ${index} needs a unique name`);
      names.add(name.toLowerCase());
      const entry: Obj = {name};
      if (c.proof_only === true) entry.proof_only = true;
      if (c.alternate !== undefined) {
        const source = str(c.alternate, "source"), source_game_id = str(c.alternate, "source_game_id"), ach_id = str(c.alternate, "ach_id");
        const alternate = {source, source_game_id, ach_id};
        if (!source || !source_game_id || !ach_id || used.has(JSON.stringify(alternate))) throw new Error(`decision ${i}: invalid or repeated alternate`);
        used.add(JSON.stringify(alternate));
        entry.alternate = alternate;
      }
      return entry;
    });
  }
  if (o.date !== undefined && o.date !== null) {
    if (action !== "finished" && mode !== "finished") throw new Error(`decision ${i}: date only goes with finished`);
    if (typeof o.date !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(o.date)) throw new Error(`decision ${i}: date must be YYYY-MM-DD`);
    out.date = o.date;
  }
  return out;
}

/** The observations for [payloads], stamped from [now] one second apart. */
export function observations(payloads: Obj[], now: Date, newId: () => string = randomUUID): Obj[] {
  return payloads.map((p, k) => ({
    source: "manual",
    kind: "story",
    observed_at: new Date(Math.floor(now.getTime() / 1000) * 1000 + k * 1000).toISOString().replace(/\.000Z$/, "Z"),
    payload: p,
    dedupe_key: `story:${newId()}`,
  }));
}

async function main() {
  const args = process.argv.slice(2);
  const dry = args.includes("--dry-run");
  const files = args.filter((a) => a !== "--dry-run");
  if (files.length !== 1 || files[0].startsWith("--")) fail("usage: story-pin FILE.json [--dry-run]", 2);
  let list: unknown;
  try { list = JSON.parse(readFileSync(files[0], "utf8")); } catch { fail(`cannot read ${files[0]} as JSON`); }
  if (!Array.isArray(list) || list.length === 0) fail("the file must hold a non-empty JSON array");
  let payloads: Obj[];
  try { payloads = list.map(decision); } catch (e) { fail((e as Error).message); }
  const tally = new Map<string, number>();
  for (const p of payloads) tally.set(p.action as string, (tally.get(p.action as string) ?? 0) + 1);
  const summary = [...tally].map(([k, n]) => `${k} ${n}`).join(", ");
  const base = (process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473").replace(/\/+$/, "");
  if (dry) { console.log(`story-pin: dry run, ${payloads.length} decision(s) (${summary}) for ${base}/v1/restore; nothing sent, Keychain not read`); return; }

  const here = dirname(fileURLToPath(import.meta.url));
  const token = process.env.PLAY_TRACKER_TEST_TOKEN ?? execFileSync("swift", [join(here, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
  if (!/^[0-9a-f]+$/.test(token)) fail("unexpected receiver token format in the Keychain");
  let res: Response;
  try {
    res = await fetch(`${base}/v1/restore`, {
      method: "POST",
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
      body: JSON.stringify(observations(payloads, new Date())),
      signal: AbortSignal.timeout(30_000),
    });
  } catch { fail(`the receiver at ${base} is not reachable (is the app running?)`); }
  const text = (await res.text()).slice(0, 200);
  if (res.status !== 200) fail(`the receiver answered HTTP ${res.status}: ${text}`);
  const a = JSON.parse(text) as { stored: number; duplicates: number };
  console.log(`story-pin: ${payloads.length} decision(s) sent (${summary}); stored ${a.stored}.`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) await main();
