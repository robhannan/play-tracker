// WP11: import Sony's GDPR data report ("DataReport" .xlsx), sheet "Gameplay Online", as dated daily play.
//   tools/import-psn-gdpr FILE.xlsx [--date YYYY-MM-DD] [--dry-run]
//
// The sheet: a note, a title row, then a header row `Name | Date Of Play | Session Duration | Total Session` and one row per game per day
// (Session Duration in seconds, Total Session = sessions that day). It has no title ids and no platform, and only covers online play.
// The workbook is read with no packages: a small zip reader (node:zlib for deflate), workbook.xml + its rels for the sheet names,
// sharedStrings.xml and the sheet XML for the cells (shared, inline and numeric cells).
//
// Each (title, date) becomes one `daily` observation, source `import:psn-gdpr`, source_game_id `title:<slug>`, platform `ps` (unknown PlayStation:
// derive picks the game's PS4/PS5 platform, see core/derive/ImportDays.kt), payload {"date","minutes","sessions"}, dedupe_key
// `import:psn-gdpr:<slug>:<date>`, so a second run adds nothing. Title case variants and ™ share a slug and add up on one day. The original title is kept
// (derive merges games by normalised name, so "DESTINY 2" and "Destiny 2" join the PSN game). observed_at is <--date, default today>T12:00:00Z.
// The receiver accepts import:<name> `daily` rows on POST /v1/observations. Derive treats them as approximate, dated slices of the time before
// tracking and never lets them exceed the game's PlayStation lifetime.
//
// The receiver token comes from the Mac Keychain (`swift tools/keychain.swift get receiver.token`) and goes to curl through a 0600 config file in a
// 0700 temp dir (never argv, never printed). --dry-run reads and checks the file and prints totals only (no titles), sends nothing and reads no Keychain.
// Receiver: http://192.168.1.40:8473, or PLAY_TRACKER_RECEIVER (a base URL, or the full /v1/observations URL).
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { inflateRawSync } from "node:zlib";
import { slug as baseSlug } from "./import-play-activity.ts";

export const SOURCE = "import:psn-gdpr";
export const CHUNK = 500;

/** As the Switch import's slug, but the trade-mark signs go first (NFKD would turn a ™ into "tm"), as derive's name normaliser does. */
export const slug = (title: string) => baseSlug(title.replace(/[\u2122\u00AE\u00A9\u2120]/g, ""));

export class ImportError extends Error {}
function bad(msg: string): never { throw new ImportError(msg); }

// ---- zip ----

/** The files of a zip archive (stored or deflated entries), by name. */
export function unzip(buf: Buffer): Map<string, Buffer> {
  let eocd = -1;
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 22 - 65535); i--) if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  if (eocd < 0) bad("not a zip file (an .xlsx is one)");
  const count = buf.readUInt16LE(eocd + 10);
  let p = buf.readUInt32LE(eocd + 16);
  const out = new Map<string, Buffer>();
  for (let n = 0; n < count; n++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) bad("damaged zip directory");
    const method = buf.readUInt16LE(p + 10);
    const csize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28), extraLen = buf.readUInt16LE(p + 30), commentLen = buf.readUInt16LE(p + 32);
    const local = buf.readUInt32LE(p + 42);
    const name = buf.toString("utf8", p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    if (name.endsWith("/")) continue;
    if (buf.readUInt32LE(local) !== 0x04034b50) bad("damaged zip entry");
    const start = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28);
    const data = buf.subarray(start, start + csize);
    if (method === 0) out.set(name, Buffer.from(data));
    else if (method === 8) out.set(name, inflateRawSync(data));
    else bad(`zip entry uses unsupported compression ${method}`);
  }
  return out;
}

// ---- xlsx ----

export function xmlText(s: string): string {
  return s.replace(/&(#x[0-9a-fA-F]+|#\d+|amp|lt|gt|quot|apos);/g, (_, e: string) => {
    if (e[0] === "#") return String.fromCodePoint(e[1] === "x" ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10));
    return ({ amp: "&", lt: "<", gt: ">", quot: '"', apos: "'" } as Record<string, string>)[e];
  });
}

/** All `<t>` text of a fragment (rich text runs are joined; phonetic runs ignored). */
function tText(frag: string): string {
  const clean = frag.replace(/<rPh[\s>][\s\S]*?<\/rPh>/g, "");
  let s = "";
  for (const m of clean.matchAll(/<t(?:\s[^>]*)?>([\s\S]*?)<\/t>|<t\s*\/>/g)) s += m[1] ?? "";
  return xmlText(s);
}

function colIndex(ref: string): number {
  let n = 0;
  for (const ch of ref.match(/^[A-Z]+/)?.[0] ?? "") n = n * 26 + ch.charCodeAt(0) - 64;
  return n - 1;
}

/** Sheet name -> rows of cell text (a gap is ""; empty rows are []). */
export function parseXlsx(buf: Buffer): Map<string, string[][]> {
  const files = unzip(buf);
  const text = (n: string) => files.get(n)?.toString("utf8");
  const wb = text("xl/workbook.xml") ?? bad("not a spreadsheet (no xl/workbook.xml)");
  const rels = text("xl/_rels/workbook.xml.rels") ?? bad("no workbook relationships");
  const shared: string[] = [];
  const ss = text("xl/sharedStrings.xml");
  if (ss) for (const m of ss.matchAll(/<si(?:\s[^>]*)?>([\s\S]*?)<\/si>|<si\s*\/>/g)) shared.push(tText(m[1] ?? ""));
  const target = new Map<string, string>();
  for (const m of rels.matchAll(/<Relationship\b([^>]*)\/?>/g)) {
    const id = m[1].match(/\bId="([^"]*)"/)?.[1], t = m[1].match(/\bTarget="([^"]*)"/)?.[1];
    if (id && t) target.set(id, t);
  }
  const out = new Map<string, string[][]>();
  for (const m of wb.matchAll(/<sheet\b([^>]*)\/?>/g)) {
    const name = m[1].match(/\bname="([^"]*)"/)?.[1], rid = m[1].match(/\br:id="([^"]*)"/)?.[1];
    const t = rid ? target.get(rid) : undefined;
    if (name === undefined || !t) continue;
    const xml = text(t.startsWith("/") ? t.slice(1) : t.startsWith("xl/") ? t : `xl/${t}`);
    if (xml === undefined) continue;
    const rows: string[][] = [];
    for (const rm of xml.matchAll(/<row\b([^>]*?)(?:\/>|>([\s\S]*?)<\/row>)/g)) {
      const r = Number(rm[1].match(/\br="(\d+)"/)?.[1] ?? rows.length + 1);
      const cells: string[] = [];
      for (const cm of (rm[2] ?? "").matchAll(/<c\b([^>]*?)(?:\/>|>([\s\S]*?)<\/c>)/g)) {
        const ref = cm[1].match(/\br="([A-Z]+\d+)"/)?.[1];
        const type = cm[1].match(/\bt="([^"]*)"/)?.[1];
        const body = cm[2] ?? "";
        const v = body.match(/<v>([\s\S]*?)<\/v>/)?.[1];
        let val = "";
        if (type === "s") val = shared[Number(v)] ?? "";
        else if (type === "inlineStr") val = tText(body.match(/<is>([\s\S]*?)<\/is>/)?.[1] ?? "");
        else if (v !== undefined) val = xmlText(v);
        const i = ref ? colIndex(ref) : cells.length;
        while (cells.length <= i) cells.push("");
        cells[i] = val;
      }
      while (rows.length < r - 1) rows.push([]);
      rows[r - 1] = cells;
    }
    out.set(xmlText(name), rows);
  }
  return out;
}

// ---- the Gameplay Online sheet ----

export interface Play { name: string; date: string; seconds: number; sessions: number }

/** An ISO date (or date-time), or an Excel serial day number, as YYYY-MM-DD. */
export function parseDate(v: string): string | null {
  const t = v.trim();
  const iso = t.match(/^(\d{4})-(\d{2})-(\d{2})(?:[T ].*)?$/);
  let d: Date;
  if (iso) d = new Date(Date.UTC(+iso[1], +iso[2] - 1, +iso[3]));
  else if (/^\d{5}(\.\d+)?$/.test(t)) d = new Date(Date.UTC(1899, 11, 30) + Math.floor(Number(t)) * 86400000);
  else return null;
  if (Number.isNaN(d.getTime())) return null;
  const s = d.toISOString().slice(0, 10);
  return iso && s !== `${iso[1]}-${iso[2]}-${iso[3]}` ? null : s;   // 2026-02-30 is not a date
}

/** The data rows of the sheet whose name contains "Gameplay Online". Errors name the row and column, never a value. */
export function gameplayOnline(book: Map<string, string[][]>): Play[] {
  const names = [...book.keys()].filter((n) => n.includes("Gameplay Online"));
  if (names.length === 0) bad("no sheet with a name containing \"Gameplay Online\"");
  if (names.length > 1) bad("more than one sheet has \"Gameplay Online\" in its name");
  const rows = book.get(names[0])!;
  const h = rows.findIndex((r) => r[0]?.trim() === "Name" && r[1]?.trim() === "Date Of Play");
  if (h < 0) bad("header row (Name, Date Of Play, Session Duration, Total Session) not found");
  const head = rows[h].map((c) => c.trim());
  const col = (n: string) => { const i = head.indexOf(n); if (i < 0) bad(`header has no "${n}" column`); return i; };
  const [cn, cd, cs, ct] = [col("Name"), col("Date Of Play"), col("Session Duration"), col("Total Session")];
  const out: Play[] = [];
  for (let i = h + 1; i < rows.length; i++) {
    const r = rows[i];
    if (r.every((c) => c.trim() === "")) continue;
    const line = i + 1;
    const name = (r[cn] ?? "").trim();
    if (!name) bad(`row ${line}: empty name`);
    const date = parseDate(r[cd] ?? "");
    if (!date) bad(`row ${line}: Date Of Play is not a date`);
    const secs = (r[cs] ?? "").trim(), sess = (r[ct] ?? "").trim();
    if (!/^\d+(\.\d+)?$/.test(secs)) bad(`row ${line}: Session Duration is not a number of seconds`);
    if (sess !== "" && !/^\d+(\.\d+)?$/.test(sess)) bad(`row ${line}: Total Session is not a number`);
    out.push({ name, date, seconds: Math.round(Number(secs)), sessions: sess === "" ? 0 : Math.round(Number(sess)) });
  }
  return out;
}

export interface Day { slug: string; title: string; date: string; seconds: number; sessions: number }

/** One entry per (slug, date): title case variants, ™ and double spaces share a slug, so their rows on one date add up. Zero-second rows are dropped. */
export function merge(plays: Play[]): { days: Day[]; merged: number; dropped: number } {
  const m = new Map<string, Day>();
  let merged = 0, dropped = 0;
  for (const p of plays) {
    const s = slug(p.name);
    if (!s) bad("a title has no letters or digits");
    if (Math.round(p.seconds / 60) <= 0) { dropped++; continue; }
    const k = `${s}\u0000${p.date}`;
    const d = m.get(k);
    if (d) { d.seconds += p.seconds; d.sessions += p.sessions; merged++; }
    else m.set(k, { slug: s, title: p.name.replace(/\s+/g, " "), date: p.date, seconds: p.seconds, sessions: p.sessions });
  }
  return { days: [...m.values()].sort((a, b) => a.date.localeCompare(b.date) || a.slug.localeCompare(b.slug)), merged, dropped };
}

export function build(days: Day[], importDate: string): object[] {
  return days.map((d) => ({
    source: SOURCE,
    kind: "daily",
    observed_at: `${importDate}T12:00:00Z`,
    source_game_id: `title:${d.slug}`,
    title: d.title,
    platform: "ps",
    payload: { date: d.date, minutes: Math.round(d.seconds / 60), sessions: d.sessions },
    dedupe_key: `${SOURCE}:${d.slug}:${d.date}`,
  }));
}

export function summary(days: Day[], rows: number, merged: number, dropped: number) {
  const dates = days.map((d) => d.date).sort();
  return {
    sheetRows: rows, games: new Set(days.map((d) => d.slug)).size, days: days.length, merged, dropped,
    hours: days.reduce((a, d) => a + d.seconds, 0) / 3600,
    longestDayHours: Math.max(0, ...days.map((d) => d.seconds)) / 3600,
    daysOver24h: days.filter((d) => d.seconds > 86400).length,
    first: dates[0] ?? "", last: dates[dates.length - 1] ?? "",
  };
}

// ---- main ----

function usage(): never {
  console.error("usage: import-psn-gdpr FILE.xlsx [--date YYYY-MM-DD] [--dry-run]");
  process.exit(2);
}

function post(url: string, token: string, body: string): { status: string; text: string } {
  const dir = mkdtempSync(join(tmpdir(), "import-psn-gdpr."), { mode: 0o700 });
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
  let file = "", date = "", dry = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--dry-run") dry = true;
    else if (a === "--date") date = args[++i] ?? "";
    else if (a.startsWith("--") || file) usage();
    else file = a;
  }
  if (!file) usage();
  if (!date) date = new Date().toISOString().slice(0, 10);
  if (parseDate(date) !== date) { console.error("import-psn-gdpr: --date must be YYYY-MM-DD"); process.exit(2); }

  let plays: Play[], days: Day[], merged: number, dropped: number;
  try {
    plays = gameplayOnline(parseXlsx(readFileSync(file)));
    ({ days, merged, dropped } = merge(plays));
  } catch (e) {
    if (e instanceof ImportError) { console.error(`import-psn-gdpr: ${e.message}`); process.exit(1); }
    throw e;
  }
  const s = summary(days, plays.length, merged, dropped);
  const obs = build(days, date);
  console.log(`import-psn-gdpr: ${s.games} games, ${s.days} days, ${s.hours.toFixed(1)} h, ${s.first} to ${s.last}`);
  console.log(`  sheet rows ${s.sheetRows}; rows added into an existing (title, day) ${s.merged}; rows under a minute dropped ${s.dropped}; longest day ${s.longestDayHours.toFixed(1)} h; days over 24 h ${s.daysOver24h}`);
  if (dry) { console.log(`import-psn-gdpr: dry run, ${obs.length} observations, nothing sent`); return; }

  const here = dirname(fileURLToPath(import.meta.url));
  const token = execFileSync("swift", [join(here, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
  if (!/^[0-9a-f]+$/.test(token)) { console.error("import-psn-gdpr: unexpected receiver token format in the Keychain"); process.exit(1); }
  const base = (process.env.PLAY_TRACKER_RECEIVER ?? "http://192.168.1.40:8473").replace(/\/v1\/observations\/?$/, "").replace(/\/+$/, "");
  let stored = 0, duplicates = 0;
  for (let i = 0; i < obs.length; i += CHUNK) {
    const r = post(`${base}/v1/observations`, token, JSON.stringify(obs.slice(i, i + CHUNK)));
    if (r.status !== "200") { console.error(`import-psn-gdpr: receiver answered HTTP ${r.status}: ${r.text.slice(0, 200)} (after ${stored} stored; a re-run is safe)`); process.exit(1); }
    const j = JSON.parse(r.text) as { stored?: number; duplicates?: number };
    stored += j.stored ?? 0; duplicates += j.duplicates ?? 0;
  }
  console.log(`import-psn-gdpr: ${obs.length} sent; stored ${stored}, duplicates ${duplicates}`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) main();
