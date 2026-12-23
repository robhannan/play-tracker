// Import a Nintendo 3DS's play history (the PTM system save) as dated daily play. See docs/LEGACY-CONSOLES.md, "3DS".
//   tools/import-3ds FILE --console F000000B_DIR [--skip-unnamed] [--date YYYY-MM-DD] [--dry-run]
//
// FILE is either the PTM system save container as GodMode9 copies it (`1:/data/<id0>/sysdata/00010022/00000000`, a DISA
// image) or the `PlayHistory.dat` inside it. --console takes the HOME Menu's play-log cache, which names every title the
// console has run: the NAND shared extdata folder `1:/data/<id0>/extdata/00048000/f000000b` as GodMode9 copies it.
//
// Reading the files, the play-time rules and the observations are the Rust crate `rust/crates/playd-3ds` (WP17), shared
// with the 3DS uploader so the rules exist once; this tool runs its `playd-3ds plan` binary through cargo and only prints,
// reads the Keychain and posts. The crate's docs give the formats and rules: games only (applications, demos, DS
// cartridges, DSiWare), days on a wrong clock and the history's last, incomplete day left out, one `daily` observation per
// (title, day), source `import:3ds`, platform `nintendo3ds`, dedupe key `import:3ds:<title id>:<date>`: a rerun stores
// nothing. Every title sent needs a name; --dry-run lists every title with its hours and name, and --skip-unnamed leaves
// the unnamed ones out.
//
// The receiver token comes from the Mac Keychain (`swift tools/keychain.swift get receiver.token`) and goes to curl through a
// 0600 config file in a 0700 temp dir (never argv, never printed). --dry-run sends nothing and reads no Keychain.
// Receiver: http://192.168.1.40:8473, or PLAY_TRACKER_RECEIVER (a base URL, or the full /v1/observations URL).
import { execFileSync, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const CHUNK = 500;
const HERE = dirname(fileURLToPath(import.meta.url));

export class ImportError extends Error {}

export interface Title { tid: string; seconds: number; hours: number; days: number; first: string; last: string; name: string | null }
/** `playd-3ds plan`: the counts, each title's totals and name, and the observations of the named titles. */
export interface Plan {
  events: number; last_date: string | null; not_game: number; wrong_clock: number; last_day: number;
  days: number; seconds: number; first: string | null; last: string | null; titles: Title[]; observations: object[];
}

/** Runs `playd-3ds plan` (built by cargo in rust/ when needed). Its errors become an ImportError with its message. */
export function planOf(file: string, consoleDir: string, date: string): Plan {
  const r = spawnSync("cargo", ["run", "-q", "--release", "--locked", "-p", "playd-3ds", "--", "plan", resolve(file), "--console", resolve(consoleDir), "--date", date], {
    cwd: join(HERE, "..", "rust"), encoding: "utf8", maxBuffer: 1 << 30,
  });
  if (r.error) throw r.error;
  if (r.status !== 0) {
    const m = /^playd-3ds: (.*)$/m.exec(r.stderr);
    if (m) throw new ImportError(m[1]);
    throw new Error(`playd-3ds failed (status ${r.status}):\n${r.stderr}`);
  }
  return JSON.parse(r.stdout) as Plan;
}

/** What the tool prints before it sends (all of it for --dry-run). */
export function report(p: Plan, dry: boolean): string[] {
  const h = (s: number) => (s / 3600).toFixed(1);
  const out = [
    `import-3ds: ${p.events} events; ${p.titles.length} games, ${p.days} days, ${h(p.seconds)} h, ${p.first ?? "-"} to ${p.last ?? "-"}`,
    `  left out: system apps and applets ${h(p.not_game)} h; wrong clock ${h(p.wrong_clock)} h; the history's last day (${p.last_date ?? ""}, incomplete) ${h(p.last_day)} h`,
  ];
  if (dry) {
    for (const t of p.titles) out.push(`  ${t.tid}  ${t.hours.toFixed(1).padStart(6)} h  ${String(t.days).padStart(4)} days  ${t.first} .. ${t.last}  ${t.name ?? "(unnamed)"}`);
    out.push(`import-3ds: dry run, ${p.observations.length} observations, ${p.titles.filter((t) => t.name === null).length} titles unnamed, nothing sent`);
  }
  return out;
}

// ---- main ----

function usage(): never {
  console.error("usage: import-3ds FILE --console F000000B_DIR [--skip-unnamed] [--date YYYY-MM-DD] [--dry-run]");
  process.exit(2);
}

function post(url: string, token: string, body: string): { status: string; text: string } {
  const dir = mkdtempSync(join(tmpdir(), "import-3ds."), { mode: 0o700 });
  try {
    writeFileSync(join(dir, "body.json"), body, { mode: 0o600 });
    writeFileSync(join(dir, "curl.cfg"), [
      `url = "${url}"`, `request = "POST"`,
      `header = "Authorization: Bearer ${token}"`, `header = "Content-Type: application/json"`,
      `data-binary = "@${join(dir, "body.json")}"`, `silent`, `show-error`, `max-time = 30`, `write-out = "\\n%{http_code}"`,
    ].join("\n") + "\n", { mode: 0o600 });
    const out = execFileSync("curl", ["-K", join(dir, "curl.cfg")], { encoding: "utf8" });
    const nl = out.lastIndexOf("\n");
    return { status: out.slice(nl + 1).trim(), text: out.slice(0, nl).trim() };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function main() {
  const args = process.argv.slice(2);
  let file = "", consoleDir = "", date = "", dry = false, skipUnnamed = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--dry-run") dry = true;
    else if (a === "--date") date = args[++i] ?? "";
    else if (a === "--console") consoleDir = args[++i] ?? "";
    else if (a === "--skip-unnamed") skipUnnamed = true;
    else if (a.startsWith("--") || file) usage();
    else file = a;
  }
  if (!file || !consoleDir) usage();
  if (!date) date = new Date().toISOString().slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) { console.error("import-3ds: --date must be YYYY-MM-DD"); process.exit(2); }

  let p: Plan;
  try {
    p = planOf(file, consoleDir, date);
  } catch (e) {
    if (e instanceof ImportError) { console.error(`import-3ds: ${e.message}`); process.exit(1); }
    throw e;
  }
  for (const line of report(p, dry)) console.log(line);
  if (dry) return;
  const unnamed = p.titles.filter((t) => t.name === null);
  if (unnamed.length && !skipUnnamed) { console.error(`import-3ds: ${unnamed.length} titles have no name; run with --dry-run to list them, or pass --skip-unnamed to leave them out`); process.exit(1); }
  if (unnamed.length) console.log(`  skipped ${unnamed.length} unnamed titles, ${unnamed.reduce((a, t) => a + t.hours, 0).toFixed(1)} h`);
  const obs = p.observations;

  const token = execFileSync("swift", [join(HERE, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
  if (!/^[0-9a-f]+$/.test(token)) { console.error("import-3ds: unexpected receiver token format in the Keychain"); process.exit(1); }
  const base = (process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473").replace(/\/v1\/observations\/?$/, "").replace(/\/+$/, "");
  let stored = 0, duplicates = 0;
  for (let i = 0; i < obs.length; i += CHUNK) {
    const r = post(`${base}/v1/observations`, token, JSON.stringify(obs.slice(i, i + CHUNK)));
    if (r.status !== "200") { console.error(`import-3ds: receiver answered HTTP ${r.status}: ${r.text.slice(0, 200)} (after ${stored} stored; a re-run is safe)`); process.exit(1); }
    const j = JSON.parse(r.text) as { stored?: number; duplicates?: number };
    stored += j.stored ?? 0; duplicates += j.duplicates ?? 0;
  }
  console.log(`import-3ds: ${obs.length} sent; stored ${stored}, duplicates ${duplicates}`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) main();
