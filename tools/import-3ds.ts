// Import a Nintendo 3DS's play history (the PTM system save) as dated daily play. See docs/LEGACY-CONSOLES.md, "3DS".
//   tools/import-3ds FILE --console F000000B_DIR [--skip-unnamed] [--date YYYY-MM-DD] [--dry-run]
//
// FILE is either the PTM system save container as GodMode9 copies it (`1:/data/<id0>/sysdata/00010022/00000000`, a DISA
// image; NAND saves carry no encryption of their own once GodMode9 has decrypted the NAND) or the `PlayHistory.dat` inside it.
// The container is read with no packages: DISA header → active partition table → DIFI/IVFC/DPFS descriptors → DPFS level 3
// (the active copy of each block) → IVFC level 4 → the SAVE filesystem (FAT-chained blocks) → `/PlayHistory.dat`.
//
// PlayHistory.dat: u32 0, u32 used-entry count, then 12-byte entries: u32 title id high, u32 title id low, u32 info, with
// `info >> 4` minutes since 2000-01-01 (console local time) and `info & 0xF` the event type. Event types, worked out against
// the Activity Log's own hourly totals (pld.dat; 97.5 % of hours agree within a minute, totals within 1 %):
//   0 app launched, 1 app closed, 4 app resumed, 5 app suspended (HOME Menu shown over it),
//   2/3 applet started/stopped (HOME Menu itself, camera, browser, ...), 6/7 HOME Menu shown/hidden,
//   8 sleep (lid closed), 9 wake, 10 power off or reboot, 11/12 the clock about to change / changed (old time, new time).
// A DS game is launched (0) and the console reboots into DS mode (10); the DS session then shows as system events 0 … 1.
// Play time is the time an app is in front and the console awake. Nothing counts across a clock change, a power off, a
// clock that went backwards, or a HOME Menu start that follows no applet (a boot after the battery ran out).
//
// Only games are imported: title id high 00040000 (applications), 00040002 (demos), 00048000 (DS cartridges, game code in
// the low word) and 00048004 (DSiWare). System apps, applets and the HOME Menu are counted and reported but not sent.
// Days before the 3DS launch (2011-02-26) or after the history's last day are a wrong clock (a reset clock reads
// 2011-01-01): reported, not sent. The history's last day is incomplete and is not sent either, so a later run adds it.
//
// Each (title, day) becomes one `daily` observation, source `import:3ds`, source_game_id `3ds:<16 hex digits>`, platform
// `nintendo3ds` (the id is a CSS class, which can't start with a digit), payload {"date","minutes","sessions"} (sessions =
// launches that day), dedupe_key `import:3ds:<title id>:<date>`: a rerun stores nothing.
//
// The history holds no names. --console takes the HOME Menu's play-log cache, which names every title the console has run
// (cartridges, DS games and deleted titles too): the NAND shared extdata folder `1:/data/<id0>/extdata/00048000/f000000b`
// as GodMode9 copies it. Its DIFF files (same DIFI/IVFC/DPFS partition as the save) hold a VSXE directory (file 00000001)
// that gives `/user/idb.dat` and `/user/idbt.dat` their file numbers (table index + 1). The names are sent as the console
// has them: tidying, merging and hiding (homebrew installed as a CIA is logged like a game) happen in Playd. Every title
// sent needs a name; --dry-run lists every title with its hours and name, and --skip-unnamed leaves the unnamed ones out.
//
// The receiver token comes from the Mac Keychain (`swift tools/keychain.swift get receiver.token`) and goes to curl through a
// 0600 config file in a 0700 temp dir (never argv, never printed). --dry-run sends nothing and reads no Keychain.
// Receiver: http://192.168.1.40:8473, or PLAY_TRACKER_RECEIVER (a base URL, or the full /v1/observations URL).
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

export const SOURCE = "import:3ds";
export const CHUNK = 500;
export const LAUNCH = "2011-02-26";
export const HOME_MENU = "0004003000009802";
const SYSTEM = "ffffffffffffffff";
const GAME_HIGH = new Set(["00040000", "00040002", "00048000", "00048004"]);
const DS_HIGH = new Set(["00048000", "00048004", "00048005"]);

export class ImportError extends Error {}
function bad(msg: string): never { throw new ImportError(msg); }

// ---- the save container ----

const u32 = (b: Buffer, o: number) => b.readUInt32LE(o);
const u64 = (b: Buffer, o: number) => Number(b.readBigUInt64LE(o));

/** The data (IVFC level 4) of each partition of a DISA image: one or two buffers. */
export function disaPartitions(file: Buffer): Buffer[] {
  if (file.length < 0x200 || file.toString("latin1", 0x100, 0x108) !== "DISA\0\0\x04\0") bad("not a DISA save image");
  const h = file.subarray(0x100, 0x200);
  const count = u32(h, 0x08);
  const table = h[0x68] === 0 ? u64(h, 0x18) : u64(h, 0x10);
  const tableSize = u64(h, 0x20);
  const parttable = file.subarray(table, table + tableSize);
  if (!createHash("sha256").update(parttable).digest().equals(h.subarray(0x6c, 0x8c))) bad("the save's partition table is corrupt");
  const out = [partition(file, parttable.subarray(u64(h, 0x28), u64(h, 0x28) + u64(h, 0x30)), u64(h, 0x48), u64(h, 0x50))];
  if (count === 2) out.push(partition(file, parttable.subarray(u64(h, 0x38), u64(h, 0x38) + u64(h, 0x40)), u64(h, 0x58), u64(h, 0x60)));
  return out;
}

function level(d: Buffer, o: number) { return { offset: u64(d, o), size: u64(d, o + 8), blockSize: 2 ** u32(d, o + 16) }; }

function partition(file: Buffer, desc: Buffer, offset: number, size: number): Buffer {
  const part = file.subarray(offset, offset + size);
  if (desc.toString("latin1", 0, 8) !== "DIFI\0\0\x01\0") bad("the container has no DIFI descriptor");
  const ivfc = desc.subarray(u64(desc, 0x08), u64(desc, 0x08) + u64(desc, 0x10));
  const dpfs = desc.subarray(u64(desc, 0x18), u64(desc, 0x18) + u64(desc, 0x20));
  if (ivfc.toString("latin1", 0, 8) !== "IVFC\0\0\x02\0" || dpfs.toString("latin1", 0, 8) !== "DPFS\0\0\x01\0") bad("the container's descriptors are not IVFC/DPFS");
  const externalLv4 = desc[0x38] !== 0, lv1Selector = desc[0x39], externalOffset = u64(desc, 0x3c);
  const [lv1, lv2, lv3] = [0x08, 0x20, 0x38].map((o) => level(dpfs, o));
  const lv4 = level(ivfc, 0x10 + 3 * 0x18);
  // DPFS: every level is stored twice; a bit in the level above says which copy of each block is current (most significant bit first).
  const bitsOf = (words: Buffer) => (i: number) => (words.readUInt32LE((i >> 5) * 4) >>> (31 - (i & 31))) & 1;
  const lv1Bits = bitsOf(part.subarray(lv1.offset + (lv1Selector ? lv1.size : 0), lv1.offset + (lv1Selector ? 2 : 1) * lv1.size));
  const lv2Data = Buffer.alloc(lv2.size);
  for (let b = 0; b * lv2.blockSize < lv2.size; b++) {
    const src = lv2.offset + (lv1Bits(b) ? lv2.size : 0) + b * lv2.blockSize;
    part.copy(lv2Data, b * lv2.blockSize, src, src + Math.min(lv2.blockSize, lv2.size - b * lv2.blockSize));
  }
  const lv2Bits = bitsOf(lv2Data);
  const lv3Data = Buffer.alloc(lv3.size);
  for (let b = 0; b * lv3.blockSize < lv3.size; b++) {
    const src = lv3.offset + (lv2Bits(b) ? lv3.size : 0) + b * lv3.blockSize;
    part.copy(lv3Data, b * lv3.blockSize, src, src + Math.min(lv3.blockSize, lv3.size - b * lv3.blockSize));
  }
  return externalLv4 ? Buffer.from(part.subarray(externalOffset, externalOffset + lv4.size)) : lv3Data.subarray(lv4.offset, lv4.offset + lv4.size);
}

interface FsEntry { path: string; index: number; first: number; size: number }

/** The file table of a SAVE or VSXE filesystem (each file's path, table index, first block and size), and its block reader. */
function fsEntries(a: Buffer, b: Buffer | undefined, magic: string): { entries: FsEntry[]; chain: (first: number, size?: number) => Buffer } {
  if (a.toString("latin1", 0, 4) !== magic) bad(`the container has no ${magic} filesystem`);
  const f = a.subarray(u64(a, 8), u64(a, 8) + 0x68);
  const bs = u32(f, 0x04);
  const fatOffset = u64(f, 0x28), fatCount = u32(f, 0x30);
  const fat = (i: number): [number, number] => [u32(a, fatOffset + i * 8), u32(a, fatOffset + i * 8 + 4)];
  const data = b ?? a.subarray(u64(f, 0x38), u64(f, 0x38) + u32(f, 0x40) * bs);
  const chain = (first: number, size?: number): Buffer => {
    const parts: Buffer[] = [];
    let block = first, guard = 0;
    for (;;) {
      if (block < 0 || block >= fatCount || ++guard > fatCount) bad("the container's block chain is broken");
      const [, v] = fat(block + 1);
      const end = v & 0x80000000 ? (fat(block + 2)[1] & 0x7fffffff) - 1 : block;
      parts.push(data.subarray(block * bs, (end + 1) * bs));
      const next = v & 0x7fffffff;
      if (next === 0) break;
      block = next - 1;
    }
    const all = Buffer.concat(parts);
    return size === undefined ? all : all.subarray(0, size);
  };
  const table = (o: number) => (b ? a.subarray(u64(f, o)) : chain(u32(f, o)));
  const dirs = table(0x48), files = table(0x58), maxFiles = u32(f, 0x60);
  const dirName = (i: number, depth = 0): string => {
    if (i <= 1 || depth > 64) return "";
    const e = dirs.subarray(i * 0x28, i * 0x28 + 0x28);
    return `${dirName(u32(e, 0), depth + 1)}/${e.toString("latin1", 4, 20).replace(/\0.*$/s, "")}`;
  };
  const entries: FsEntry[] = [];
  for (let i = 1; i <= maxFiles + 1 && (i + 1) * 0x30 <= files.length; i++) {
    const e = files.subarray(i * 0x30, i * 0x30 + 0x30);
    const name = e.toString("latin1", 4, 20).replace(/\0.*$/s, "");
    if (name) entries.push({ path: `${dirName(u32(e, 0))}/${name}`, index: i, first: u32(e, 0x1c), size: u64(e, 0x20) });
  }
  return { entries, chain };
}

/** The files of a SAVE filesystem, by path. `b` is the second partition, which holds the data region when there is one. */
export function saveFiles(a: Buffer, b?: Buffer): Map<string, Buffer> {
  const { entries, chain } = fsEntries(a, b, "SAVE");
  return new Map(entries.map((e) => [e.path, e.size === 0 || e.first === 0x80000000 ? Buffer.alloc(0) : chain(e.first, e.size)]));
}

/** The files of an extdata VSXE filesystem (the data of its DIFF file 00000001), by path: the DIFF file number holding each. */
export function extdataFiles(vsxe: Buffer): Map<string, number> {
  return new Map(fsEntries(vsxe, undefined, "VSXE").entries.map((e) => [e.path, e.index + 1]));
}

/** The data inside an extdata DIFF file. NAND extdata carries no encryption of its own once GodMode9 has decrypted the NAND. */
export function diffData(file: Buffer): Buffer {
  if (file.length < 0x200 || file.toString("latin1", 0x100, 0x108) !== "DIFF\0\0\x03\0") bad("not a DIFF extdata file");
  const h = file.subarray(0x100, 0x200);
  const size = u64(h, 0x18), hash = h.subarray(0x34, 0x54);
  const table = [u64(h, 0x10), u64(h, 0x08)].map((o) => file.subarray(o, o + size)).find((t) => createHash("sha256").update(t).digest().equals(hash));
  if (!table) bad("the extdata file's partition table is corrupt");
  return partition(file, table, u64(h, 0x20), u64(h, 0x28));
}

/** PlayHistory.dat from FILE: the PTM save container, or the file itself. */
export function playHistoryFile(file: Buffer): Buffer {
  if (file.length >= 0x108 && file.toString("latin1", 0x100, 0x104) === "DISA") {
    const [a, b] = disaPartitions(file);
    const ph = saveFiles(a, b).get("/PlayHistory.dat");
    if (!ph) bad("the save has no PlayHistory.dat (is it sysdata/00010022?)");
    return ph;
  }
  return file;
}

// ---- the history ----

export interface Event { tid: string; minute: number; type: number }

export function events(ph: Buffer): Event[] {
  if (ph.length < 8 || u32(ph, 0) !== 0) bad("not a PlayHistory.dat");
  const n = u32(ph, 4);
  if (8 + n * 12 > ph.length) bad("PlayHistory.dat is shorter than its entry count");
  const out: Event[] = [];
  for (let i = 0; i < n; i++) {
    const o = 8 + i * 12, info = u32(ph, o + 8);
    out.push({ tid: u32(ph, o).toString(16).padStart(8, "0") + u32(ph, o + 4).toString(16).padStart(8, "0"), minute: info >>> 4, type: info & 0xf });
  }
  return out;
}

const EPOCH = Date.UTC(2000, 0, 1);
/** The console's local date of a minute count. */
export const dateOf = (minute: number) => new Date(EPOCH + minute * 60000).toISOString().slice(0, 10);

/** Seconds in front per (title, date), and launches per (title, date). Applets count under their region-free id (low byte 00). */
export function credit(evs: Event[]): { seconds: Map<string, number>; launches: Map<string, number> } {
  const seconds = new Map<string, number>(), launches = new Map<string, number>();
  const add = (m: Map<string, number>, k: string, v: number) => m.set(k, (m.get(k) ?? 0) + v);
  const give = (tid: string, from: number, to: number) => {
    for (let a = from; a < to;) {
      const end = Math.min(to, (Math.floor(a / 1440) + 1) * 1440);
      add(seconds, `${tid} ${dateOf(a)}`, (end - a) * 60);
      a = end;
    }
  };
  let app: string | null = null, applet: string | null = null, ds: string | null = null, asleep = false, last: number | null = null;
  for (const e of evs) {
    const sys = e.tid === SYSTEM, high = e.tid.slice(0, 8);
    const boot = e.tid === HOME_MENU && e.type === 2 && applet === null;
    const front = asleep ? null : (applet ?? app);
    if (front && last !== null && e.minute > last && !boot) give(front, last, e.minute);
    if (e.type === 11) { last = null; continue; }
    if (e.type === 12) { last = e.minute; continue; }
    last = e.minute;
    if (boot) { app = null; asleep = false; continue; }
    if (sys) {
      if (e.type === 0) { app = ds; if (ds) add(launches, `${ds} ${dateOf(e.minute)}`, 1); }
      else if (e.type === 1) app = null;
      else if (e.type === 8) asleep = true;
      else if (e.type === 9) asleep = false;
      else if (e.type === 10) { app = applet = null; asleep = false; }
      continue;
    }
    if (e.tid === HOME_MENU) continue;
    if (e.type === 0 && DS_HIGH.has(high)) { ds = e.tid; app = null; continue; }
    if (e.type === 0) { app = e.tid; add(launches, `${e.tid} ${dateOf(e.minute)}`, 1); }
    else if (e.type === 1 || e.type === 5) { if (app === e.tid) app = null; }
    else if (e.type === 4) app = e.tid;
    else if (e.type === 2) applet = e.tid.slice(0, 14) + "00";
    else if (e.type === 3 && applet === e.tid.slice(0, 14) + "00") applet = null;
  }
  return { seconds, launches };
}

export interface Day { tid: string; date: string; seconds: number; sessions: number }
export interface Plan { days: Day[]; lastDate: string; notGame: number; wrongClock: number; lastDay: number }

/** Game days to send, and the seconds left out: not a game, a wrong clock, the history's last (incomplete) day. */
export function plan(evs: Event[]): Plan {
  const { seconds, launches } = credit(evs);
  const lastDate = evs.reduce((m, e) => (e.tid === SYSTEM && (e.type === 11 || e.type === 12) ? m : Math.max(m, e.minute)), 0);
  const lastDay = evs.length ? dateOf(evs.filter((e) => e.minute <= lastDate).at(-1)!.minute) : "";
  const days: Day[] = [];
  const out = { notGame: 0, wrongClock: 0, lastDay: 0 };
  for (const [k, s] of seconds) {
    const [tid, date] = k.split(" ");
    if (!GAME_HIGH.has(tid.slice(0, 8))) out.notGame += s;
    else if (date < LAUNCH || date > lastDay) out.wrongClock += s;
    else if (date === lastDay) out.lastDay += s;
    else if (Math.round(s / 60) > 0) days.push({ tid, date, seconds: s, sessions: launches.get(k) ?? 0 });
  }
  days.sort((a, b) => a.date.localeCompare(b.date) || a.tid.localeCompare(b.tid));
  return { days, lastDate: lastDay, ...out };
}

export const IDB_ENTRY = 0x36a0;
const LANGUAGES = [1, 0, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11]; // English first; the SMDH language order

/**
 * The names the console keeps for every title it has run: the HOME Menu's play-log cache, `idbt.dat` (u32 count, u32 0,
 * then 16-byte entries: u64 title id, u32 time, u32 0) and `idb.dat` (one 0x36a0-byte entry per idbt slot: 0x20 bytes, then
 * the title's SMDH titles, 0x200 bytes a language: short name 0x80, long name 0x100, publisher 0x80, UTF-16; then its icons).
 * The name is the long name with its lines joined; a DS title's long name ends with a publisher line, which is dropped.
 */
export function consoleNames(idbt: Buffer, idb: Buffer): Map<string, string> {
  if (idbt.length < 8) bad("idbt.dat is too short");
  const n = u32(idbt, 0);
  if (8 + n * 16 > idbt.length || n * IDB_ENTRY > idb.length) bad("idbt.dat counts more titles than idbt.dat/idb.dat hold");
  const text = (o: number, len: number) => idb.toString("utf16le", o, o + len).replace(/\0.*$/s, "");
  const m = new Map<string, string>();
  for (let i = 0; i < n; i++) {
    const tid = u32(idbt, 12 + i * 16).toString(16).padStart(8, "0") + u32(idbt, 8 + i * 16).toString(16).padStart(8, "0");
    for (const lang of LANGUAGES) {
      const o = i * IDB_ENTRY + 0x20 + lang * 0x200;
      let lines = (text(o + 0x80, 0x100) || text(o, 0x80)).split("\n").map((l) => l.trim()).filter(Boolean);
      if (DS_HIGH.has(tid.slice(0, 8)) && lines.length > 1) lines = lines.slice(0, -1);
      if (lines.length) { m.set(tid, lines.join(" ")); break; }
    }
  }
  return m;
}

/** consoleNames from the extdata folder GodMode9 copies (`1:/data/<id0>/extdata/00048000/f000000b`), or its `00000000`. */
export function consoleNamesDir(dir: string): Map<string, string> {
  const inner = existsSync(join(dir, "00000000", "00000001")) ? join(dir, "00000000") : dir;
  const read = (id: number) => {
    const f = join(inner, id.toString(16).padStart(8, "0"));
    if (!existsSync(f)) bad(`${f} is missing (is ${dir} the extdata folder f000000b?)`);
    return diffData(readFileSync(f));
  };
  const files = extdataFiles(read(1));
  const idb = files.get("/user/idb.dat"), idbt = files.get("/user/idbt.dat");
  if (!idb || !idbt) bad(`${dir} has no /user/idb.dat and /user/idbt.dat (is it the extdata folder f000000b?)`);
  return consoleNames(read(idbt), read(idb));
}

export function build(days: Day[], names: Map<string, string>, importDate: string): object[] {
  return days.map((d) => ({
    source: SOURCE,
    kind: "daily",
    observed_at: `${importDate}T12:00:00Z`,
    source_game_id: `3ds:${d.tid}`,
    title: names.get(d.tid) ?? null,
    platform: "nintendo3ds",
    payload: { date: d.date, minutes: Math.round(d.seconds / 60), sessions: d.sessions },
    dedupe_key: `${SOURCE}:${d.tid}:${d.date}`,
  }));
}

/** Hours per title, most first. */
export function perTitle(days: Day[]): { tid: string; hours: number; days: number; first: string; last: string }[] {
  const m = new Map<string, { tid: string; hours: number; days: number; first: string; last: string }>();
  for (const d of days) {
    const t = m.get(d.tid) ?? { tid: d.tid, hours: 0, days: 0, first: d.date, last: d.date };
    t.hours += d.seconds / 3600; t.days++;
    if (d.date < t.first) t.first = d.date;
    if (d.date > t.last) t.last = d.date;
    m.set(d.tid, t);
  }
  return [...m.values()].sort((a, b) => b.hours - a.hours || a.tid.localeCompare(b.tid));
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

  let p: Plan, names: Map<string, string>, count: number;
  try {
    const evs = events(playHistoryFile(readFileSync(file)));
    count = evs.length;
    p = plan(evs);
    names = consoleNamesDir(consoleDir);
  } catch (e) {
    if (e instanceof ImportError) { console.error(`import-3ds: ${e.message}`); process.exit(1); }
    throw e;
  }
  const titles = perTitle(p.days);
  const h = (s: number) => (s / 3600).toFixed(1);
  const dates = p.days.map((d) => d.date);
  console.log(`import-3ds: ${count} events; ${titles.length} games, ${p.days.length} days, ${h(p.days.reduce((a, d) => a + d.seconds, 0))} h, ${dates[0] ?? "-"} to ${dates.at(-1) ?? "-"}`);
  console.log(`  left out: system apps and applets ${h(p.notGame)} h; wrong clock ${h(p.wrongClock)} h; the history's last day (${p.lastDate}, incomplete) ${h(p.lastDay)} h`);
  const unnamed = titles.filter((t) => !names.has(t.tid));
  if (dry) {
    for (const t of titles) console.log(`  ${t.tid}  ${t.hours.toFixed(1).padStart(6)} h  ${String(t.days).padStart(4)} days  ${t.first} .. ${t.last}  ${names.get(t.tid) ?? "(unnamed)"}`);
    console.log(`import-3ds: dry run, ${p.days.filter((d) => names.has(d.tid)).length} observations, ${unnamed.length} titles unnamed, nothing sent`);
    return;
  }
  if (unnamed.length && !skipUnnamed) { console.error(`import-3ds: ${unnamed.length} titles have no name; run with --dry-run to list them, or pass --skip-unnamed to leave them out`); process.exit(1); }
  if (unnamed.length) console.log(`  skipped ${unnamed.length} unnamed titles, ${unnamed.reduce((a, t) => a + t.hours, 0).toFixed(1)} h`);
  const obs = build(p.days.filter((d) => names.has(d.tid)), names, date);

  const here = dirname(fileURLToPath(import.meta.url));
  const token = execFileSync("swift", [join(here, "keychain.swift"), "get", "receiver.token"], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] }).trim();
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
