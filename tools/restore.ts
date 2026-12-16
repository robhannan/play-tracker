// WP10: put the Mac's backup of the SHIELD's observations back after a reinstall (or into an empty database).
//   tools/restore [FILE...] [--dry-run]
//
// FILE defaults to ~/Library/Application Support/play-tracker/backup/observations.jsonl. If the agent rotated an older file out
// (observations-<date>.jsonl, after it saw a reinstall), restore the older files first, in date order, then the current one:
//   tools/restore ~/Library/"Application Support"/play-tracker/backup/observations-*.jsonl ~/Library/"Application Support"/play-tracker/backup/observations.jsonl
//
// Reads the JSON Lines the agent wrote (one stored observation a line, as GET /v1/export gives it) and POSTs them, in chunks of at most 5000 rows
// and 1 MB, to the receiver's POST /v1/restore (bearer token only). The route stores every row as it was (any stored source and kind; the
// ordinary /v1/observations refuses most of them), with the same field checks, INSERT OR IGNORE on dedupe_key: running it twice, or into a
// database that already has some of the rows, stores each once. Rows get new ids in file order. The receiver rebuilds the derived tables
// by itself within a minute of the last chunk (derive reads the observations; nothing else needs restoring).
// Not restored: artwork and achievements (refetched by the hourly job). The report's "use platform art" and SteamGridDB pin choices are observations (kind art) and are applied by the app after the restore.
//
// The receiver token comes from the Mac Keychain (service play-tracker, account receiver.token) and is sent in an Authorization header
// from this process: never on a command line, never printed. --dry-run reads and checks the file, prints what would go where, sends nothing and
// does not read the Keychain. Receiver: http://192.168.1.40:8473, or the base URL in PLAY_TRACKER_RECEIVER.
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

export const MAX_ROWS = 5000;
export const MAX_BYTES = 900_000; // the receiver refuses bodies over 1 MiB; leave room

function fail(msg: string, code = 1): never {
  console.error(`restore: ${msg}`);
  process.exit(code);
}

export type Row = Record<string, unknown>;

/** Parses JSON Lines; throws with the line number (never the line's content) on a bad one. The `id` is dropped: the receiver assigns new ones. */
export function parseLines(text: string, name = "file"): Row[] {
  const rows: Row[] = [];
  const lines = text.split("\n");
  for (let i = 0; i < lines.length; i++) {
    if (lines[i] === "") continue;
    let o: unknown;
    try { o = JSON.parse(lines[i]); } catch { throw new Error(`${name} line ${i + 1}: not JSON`); }
    if (typeof o !== "object" || o === null || Array.isArray(o)) throw new Error(`${name} line ${i + 1}: not an object`);
    const r = o as Row;
    for (const k of ["source", "kind", "observed_at", "payload"]) if (r[k] === undefined || r[k] === null) throw new Error(`${name} line ${i + 1}: ${k} is missing`);
    const { id: _id, ...rest } = r;
    rows.push(rest);
  }
  return rows;
}

/** Groups rows in order into chunks of at most [maxRows] rows and [maxBytes] bytes of JSON (a lone bigger row still goes alone). */
export function chunk(rows: Row[], maxRows = MAX_ROWS, maxBytes = MAX_BYTES): Row[][] {
  const out: Row[][] = [];
  let cur: Row[] = [];
  let bytes = 2;
  for (const r of rows) {
    const n = Buffer.byteLength(JSON.stringify(r)) + 1;
    if (cur.length > 0 && (cur.length >= maxRows || bytes + n > maxBytes)) { out.push(cur); cur = []; bytes = 2; }
    cur.push(r);
    bytes += n;
  }
  if (cur.length > 0) out.push(cur);
  return out;
}

async function main() {
  const args = process.argv.slice(2);
  const files: string[] = [];
  let dry = false;
  for (const a of args) {
    if (a === "--dry-run") dry = true;
    else if (a.startsWith("--")) fail("usage: restore [FILE...] [--dry-run]", 2);
    else files.push(a);
  }
  if (files.length === 0) files.push(join(homedir(), "Library/Application Support/play-tracker/backup/observations.jsonl"));

  let rows: Row[] = [];
  for (const f of files) {
    let text: string;
    try { text = readFileSync(f, "utf8"); } catch { fail(`cannot read ${f}`); }
    try { rows = rows.concat(parseLines(text, f)); } catch (e) { fail((e as Error).message); }
  }
  const chunks = chunk(rows);
  const tally = new Map<string, number>();
  for (const r of rows) tally.set(`${r.source} ${r.kind}`, (tally.get(`${r.source} ${r.kind}`) ?? 0) + 1);
  const base = (process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473").replace(/\/v1\/observations\/?$/, "").replace(/\/+$/, "");

  if (dry) {
    console.log(`restore: dry run, ${rows.length} observations from ${files.length} file(s), ${chunks.length} chunk(s), to ${base}/v1/restore`);
    for (const [k, n] of [...tally].sort()) console.log(`  ${k}: ${n}`);
    console.error("restore: nothing sent, Keychain not read");
    return;
  }
  if (rows.length === 0) fail("no observations in the file(s)");

  const here = dirname(fileURLToPath(import.meta.url));
  // PLAY_TRACKER_TEST_TOKEN (as in the Mac agent's test mode) lets a run against a local stub skip the Keychain.
  const token = process.env.PLAY_TRACKER_TEST_TOKEN ?? execFileSync("swift", [join(here, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
  if (!/^[0-9a-f]+$/.test(token)) fail("unexpected receiver token format in the Keychain");

  try {
    const h = await fetch(`${base}/v1/health`, { signal: AbortSignal.timeout(8000) });
    if (!h.ok) fail(`the receiver answered HTTP ${h.status} to the health check`);
  } catch (e) {
    if ((e as Error).name === "AbortError" || (e as Error).name === "TimeoutError" || e instanceof TypeError) fail(`the receiver at ${base} is not reachable (is the app running?)`);
    throw e;
  }

  let stored = 0, duplicates = 0;
  for (let i = 0; i < chunks.length; i++) {
    const res = await fetch(`${base}/v1/restore`, {
      method: "POST",
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
      body: JSON.stringify(chunks[i]),
      signal: AbortSignal.timeout(60_000),
    });
    const text = (await res.text()).slice(0, 200);
    if (res.status !== 200) fail(`chunk ${i + 1}/${chunks.length}: the receiver answered HTTP ${res.status}: ${text} (rows before it were stored; running again is safe)`);
    const a = JSON.parse(text) as { stored: number; duplicates: number };
    stored += a.stored; duplicates += a.duplicates;
    console.error(`restore: chunk ${i + 1}/${chunks.length}: ${chunks[i].length} rows, stored ${a.stored}, already there ${a.duplicates}`);
  }
  console.log(`restore: ${rows.length} observations sent; stored ${stored}, already there ${duplicates}. The receiver rebuilds the report within a minute.`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) await main();
