// WP11: import the Switch's "Play Activity" screen (console user page) as lifetime totals, until Nintendo's GDPR export arrives.
//   node tools/import-play-activity.ts data/nintendo/play-activity-2026-12-15.csv [--name switch-play-activity] [--date 2026-12-15] [--dry-run]
//
// CSV (gitignored, personal): title,hours_at_least,platform. "Played for N hours or more" -> hours_at_least=N (a lower bound);
// "Played for a little while" -> empty (played, minutes unknown). platform is switch or switch2.
// Builds one `total` observation per row, source `import:<name>`, and POSTs the array to the receiver on the SHIELD
// (http://192.168.1.40:8473/v1/observations; override with PLAY_TRACKER_RECEIVER). The receiver token comes from the Mac Keychain
// (`swift tools/keychain.swift get receiver.token`) and goes to curl through a -K config file (0600, in a 0700 temp dir, deleted
// afterwards): never on argv, never printed. --dry-run prints the JSON and sends nothing (no Keychain read either).
//
// Payload: {"minutes": N*60 | null, "last_played": null, "first_played": null, "at_least": true}. Imports never create dated play:
// derive turns each into a lifetime ("before tracking") figure and nothing else (see core/derive/Totals.kt).
// dedupe_key import:<name>:<slug>:<platform>:<minutes|na>:<date>, so a re-run is a no-op and a corrected import (other minutes) is a new snapshot.
// observed_at is <date>T12:00:00Z; a later correction should be run with a later --date so it sorts after the first.
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

function fail(msg: string, code = 1): never {
  console.error(`import-play-activity: ${msg}`);
  process.exit(code);
}

/** Minimal CSV: commas, double-quoted fields with "" escapes, LF or CRLF. */
export function parseCsv(text: string): string[][] {
  const rows: string[][] = [];
  let row: string[] = [];
  let field = "";
  let quoted = false;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (quoted) {
      if (c === '"' && text[i + 1] === '"') { field += '"'; i++; }
      else if (c === '"') quoted = false;
      else field += c;
    } else if (c === '"') quoted = true;
    else if (c === ",") { row.push(field); field = ""; }
    else if (c === "\n" || c === "\r") {
      if (c === "\r" && text[i + 1] === "\n") i++;
      row.push(field); field = "";
      if (row.some((f) => f !== "")) rows.push(row);
      row = [];
    } else field += c;
  }
  row.push(field);
  if (row.some((f) => f !== "")) rows.push(row);
  return rows;
}

/** A stable slug of a title: accents folded, lower case, "&" -> and, apostrophes dropped, everything else non-alphanumeric -> "-". */
export function slug(title: string): string {
  return title.normalize("NFKD").replace(/\p{M}+/gu, "").replace(/[™®©]/g, "").toLowerCase()
    .replaceAll("&", " and ").replace(/['‘’ʼ`]/g, "").replace(/[^\p{L}\p{N}]+/gu, "-").replace(/^-+|-+$/g, "");
}

export function build(csv: string, name: string, date: string): object[] {
  const rows = parseCsv(csv);
  const header = rows.shift()?.map((h) => h.trim());
  if (!header || header.join(",") !== "title,hours_at_least,platform") fail("CSV header must be title,hours_at_least,platform");
  const seen = new Set<string>();
  return rows.map((r, i) => {
    const line = i + 2;
    if (r.length !== 3) fail(`line ${line}: expected 3 columns`);
    const title = r[0].trim();
    const hoursText = r[1].trim();
    const platform = r[2].trim();
    if (!title) fail(`line ${line}: empty title`);
    if (platform !== "switch" && platform !== "switch2") fail(`line ${line}: platform must be switch or switch2`);
    if (hoursText !== "" && !/^\d{1,5}$/.test(hoursText)) fail(`line ${line}: hours_at_least must be a whole number or empty`);
    const s = slug(title);
    if (!s) fail(`line ${line}: title has no letters or digits`);
    const id = `${s}:${platform}`;
    if (seen.has(id)) fail(`line ${line}: duplicate title and platform`);
    seen.add(id);
    const minutes = hoursText === "" ? null : Number(hoursText) * 60;
    return {
      source: `import:${name}`,
      kind: "total",
      observed_at: `${date}T12:00:00Z`,
      source_game_id: `title:${s}`,
      title,
      platform,
      payload: { minutes, last_played: null, first_played: null, at_least: true },
      dedupe_key: `import:${name}:${s}:${platform}:${minutes ?? "na"}:${date}`,
    };
  });
}

function main() {
  const args = process.argv.slice(2);
  let file = "";
  let name = "switch-play-activity";
  let date = "";
  let dry = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--dry-run") dry = true;
    else if (a === "--name") name = args[++i] ?? "";
    else if (a === "--date") date = args[++i] ?? "";
    else if (a.startsWith("--") || file) fail("usage: import-play-activity.ts FILE.csv [--name N] [--date YYYY-MM-DD] [--dry-run]", 2);
    else file = a;
  }
  if (!file) fail("usage: import-play-activity.ts FILE.csv [--name N] [--date YYYY-MM-DD] [--dry-run]", 2);
  if (!/^[a-z0-9-]{1,32}$/.test(name)) fail("--name must match [a-z0-9-]{1,32}", 2);
  if (!date) date = basename(file).match(/(\d{4}-\d{2}-\d{2})/)?.[1] ?? "";
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || Number.isNaN(Date.parse(date))) fail("give --date YYYY-MM-DD (not found in the file name)", 2);

  const obs = build(readFileSync(file, "utf8"), name, date);
  const body = JSON.stringify(obs, null, 1);
  if (dry) {
    console.log(body);
    console.error(`import-play-activity: dry run, ${obs.length} observations, nothing sent`);
    return;
  }

  const here = dirname(fileURLToPath(import.meta.url));
  const token = execFileSync("swift", [join(here, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
  if (!/^[0-9a-f]+$/.test(token)) fail("unexpected receiver token format in the Keychain");
  const url = process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473/v1/observations";
  const dir = mkdtempSync(join(tmpdir(), "import-play-activity."), { mode: 0o700 });
  try {
    writeFileSync(join(dir, "body.json"), body, { mode: 0o600 });
    writeFileSync(join(dir, "curl.cfg"), [
      `url = "${url}"`,
      `request = "POST"`,
      `header = "Authorization: Bearer ${token}"`,
      `header = "Content-Type: application/json"`,
      `data-binary = "@${join(dir, "body.json")}"`,
      `silent`, `show-error`, `max-time = 30`,
      `write-out = "\\n%{http_code}"`,
    ].join("\n") + "\n", { mode: 0o600 });
    const out = execFileSync("curl", ["-K", join(dir, "curl.cfg")], { encoding: "utf8" });
    const nl = out.lastIndexOf("\n");
    const status = out.slice(nl + 1).trim();
    const text = out.slice(0, nl).trim();
    if (status !== "200") fail(`receiver answered HTTP ${status}: ${text.slice(0, 200)}`);
    console.log(`import-play-activity: ${obs.length} sent; receiver: ${text}`);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) main();
