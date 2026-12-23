// node --test tools/import-3ds.test.ts   (made-up events only; the save image is built here)
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import {
  build, consoleNames, consoleNamesDir, credit, dateOf, diffData, events, type Event, extdataFiles, HOME_MENU, IDB_ENTRY, perTitle,
  plan, playHistoryFile, saveFiles, disaPartitions,
} from "./import-3ds.ts";

const SYS = "ffffffffffffffff";
const GAME = "0004000000012300", GAME2 = "0004000000045600", SETTINGS = "0004001000022000", DS = "0004800041424344", CAMERA = "0004003000009d02";
/** Minutes since 2000-01-01 for a local date and time. */
const at = (d: string, hm = "00:00") => (Date.parse(`${d}T${hm}:00Z`) - Date.UTC(2000, 0, 1)) / 60000;
const ev = (tid: string, d: string, hm: string, type: number): Event => ({ tid, minute: at(d, hm), type });

function playHistory(evs: Event[], capacity = 16): Buffer {
  const b = Buffer.alloc(8 + capacity * 12, 0xee); // garbage past the used entries, as on the console
  b.writeUInt32LE(0, 0); b.writeUInt32LE(evs.length, 4);
  evs.forEach((e, i) => {
    b.writeUInt32LE(parseInt(e.tid.slice(0, 8), 16), 8 + i * 12);
    b.writeUInt32LE(parseInt(e.tid.slice(8), 16), 12 + i * 12);
    b.writeUInt32LE(((e.minute << 4) | e.type) >>> 0, 16 + i * 12);
  });
  return b;
}

// ---- a DISA image with a SAVE filesystem, built the way the console lays it out ----

const BS = 0x200;
function saveImage(files: Record<string, Buffer>, magic = "SAVE", dir?: string): Buffer {
  // data region blocks: 0 directory table, 1 file table, then each file; the first file is split into two chain nodes with a gap.
  const names = Object.keys(files);
  const blocks: Buffer[] = [Buffer.alloc(BS), Buffer.alloc(BS)];
  const fat: [number, number][] = [[0, 0]];
  const setFat = (i: number, u: number, v: number) => { while (fat.length <= i + 1) fat.push([0, 0]); fat[i + 1] = [u >>> 0, v >>> 0]; };
  setFat(0, 0x80000000, 0); setFat(1, 0x80000000, 0);
  const fileTable = blocks[1];
  names.forEach((name, n) => {
    const data = files[name], count = Math.max(1, Math.ceil(data.length / BS));
    const first = blocks.length;
    const split = n === 0 && count >= 3 ? 2 : count; // node 1: blocks [first, first+split); a free block; node 2: the rest
    for (let i = 0; i < count; i++) {
      if (i === split) blocks.push(Buffer.alloc(BS, 0xaa));
      const blk = Buffer.alloc(BS); data.copy(blk, 0, i * BS, Math.min(data.length, (i + 1) * BS)); blocks.push(blk);
    }
    const node1End = first + split - 1;
    if (split < count) {
      const node2 = node1End + 2, node2End = node2 + (count - split) - 1;
      setFat(first, 0x80000000, (split > 1 ? 0x80000000 : 0) | (node2 + 1));
      if (split > 1) setFat(first + 1, first + 1, node1End + 1);
      setFat(node2, first + 1, node2End > node2 ? 0x80000000 : 0);
      if (node2End > node2) setFat(node2 + 1, node2 + 1, node2End + 1);
    } else {
      setFat(first, 0x80000000, count > 1 ? 0x80000000 : 0);
      if (count > 1) setFat(first + 1, first + 1, node1End + 1);
    }
    const e = fileTable.subarray((n + 1) * 0x30, (n + 2) * 0x30);
    e.writeUInt32LE(dir ? 2 : 1, 0); e.write(name, 4, "latin1"); e.writeUInt32LE(first, 0x1c); e.writeBigUInt64LE(BigInt(data.length), 0x20);
  });
  const dirTable = blocks[0];
  dirTable.writeUInt32LE(0, 0x28); // root
  if (dir) { dirTable.writeUInt32LE(1, 0x50); dirTable.write(dir, 0x54, "latin1"); } // directory 2, in the root
  const fatBytes = Buffer.alloc(Math.ceil(((blocks.length + 1) * 8) / BS) * BS);
  for (let i = 0; i <= blocks.length; i++) { const [u, v] = fat[i] ?? [0, 0]; fatBytes.writeUInt32LE(u, i * 8); fatBytes.writeUInt32LE(v, i * 8 + 4); }
  const header = Buffer.alloc(BS);
  header.write(magic, 0, "latin1"); header.writeUInt32LE(0x40000, 4); header.writeBigUInt64LE(0x20n, 8);
  const fatOffset = BS, dataOffset = BS + fatBytes.length;
  const f = header.subarray(0x20, 0x88);
  f.writeUInt32LE(BS, 0x04);
  f.writeBigUInt64LE(BigInt(fatOffset), 0x28); f.writeUInt32LE(blocks.length, 0x30);
  f.writeBigUInt64LE(BigInt(dataOffset), 0x38); f.writeUInt32LE(blocks.length, 0x40);
  f.writeUInt32LE(0, 0x48); f.writeUInt32LE(1, 0x4c); f.writeUInt32LE(4, 0x50);
  f.writeUInt32LE(1, 0x58); f.writeUInt32LE(1, 0x5c); f.writeUInt32LE(names.length + 2, 0x60);
  return Buffer.concat([header, fatBytes, ...blocks]);
}

/** A partition (DPFS-mirrored levels with IVFC level 4 inside) and the DIFI/IVFC/DPFS descriptor that describes it. */
function partition(lv4: Buffer): { parttable: Buffer; part: Buffer } {
  const L3BS = 0x200, lv4Offset = 0x400;
  const lv3Size = Math.ceil((lv4Offset + lv4.length) / L3BS) * L3BS;
  const lv3 = Buffer.alloc(lv3Size, 0x55); lv4.copy(lv3, lv4Offset);
  const lv3Blocks = lv3Size / L3BS;
  const lv2Size = Math.ceil(lv3Blocks / 32) * 4, lv2BlockSize = 4;
  // level 1 selects the second copy; its bits pick, per level 2 block, which copy of level 2 holds the current bits.
  const lv2Bits = Buffer.alloc(lv2Size); // odd level 3 blocks live in the second copy
  for (let b = 1; b < lv3Blocks; b += 2) lv2Bits.writeUInt32LE(lv2Bits.readUInt32LE((b >> 5) * 4) | (1 << (31 - (b & 31))) >>> 0, (b >> 5) * 4);
  const lv1Active = Buffer.alloc(4); lv1Active.writeUInt32LE(0x80000000, 0); // level 2 block 0 is in the second copy
  const lv1Offset = 0, lv2Offset = 8, lv3Offset = 0x200;
  const part = Buffer.alloc(lv3Offset + 2 * lv3Size, 0x33);
  Buffer.alloc(4).copy(part, lv1Offset); lv1Active.copy(part, lv1Offset + 4); // selector 1: the second copy of level 1
  Buffer.alloc(lv2Size, 0xff).copy(part, lv2Offset); // the stale copy of level 2: all wrong bits
  // level 2's second copy holds block 0 (selected by level 1); later blocks would be in the first copy
  for (let b = 0; b * lv2BlockSize < lv2Size; b++) {
    const dst = lv2Offset + (b === 0 ? lv2Size : 0) + b * lv2BlockSize;
    lv2Bits.copy(part, dst, b * lv2BlockSize, (b + 1) * lv2BlockSize);
  }
  for (let b = 0; b < lv3Blocks; b++) lv3.copy(part, lv3Offset + (b % 2 ? lv3Size : 0) + b * L3BS, b * L3BS, (b + 1) * L3BS);
  const difi = Buffer.alloc(0x44), ivfc = Buffer.alloc(0x78), dpfs = Buffer.alloc(0x50);
  difi.write("DIFI\0\0\x01\0", 0, "latin1");
  difi.writeBigUInt64LE(0x44n, 0x08); difi.writeBigUInt64LE(0x78n, 0x10);
  difi.writeBigUInt64LE(0xbcn, 0x18); difi.writeBigUInt64LE(0x50n, 0x20);
  difi.writeBigUInt64LE(0x10cn, 0x28); difi.writeBigUInt64LE(0x20n, 0x30);
  difi[0x39] = 1;
  ivfc.write("IVFC\0\0\x02\0", 0, "latin1");
  const lvl = (b: Buffer, o: number, offset: number, size: number, log2: number) => { b.writeBigUInt64LE(BigInt(offset), o); b.writeBigUInt64LE(BigInt(size), o + 8); b.writeUInt32LE(log2, o + 16); };
  lvl(ivfc, 0x10 + 3 * 0x18, lv4Offset, lv4.length, 9);
  dpfs.write("DPFS\0\0\x01\0", 0, "latin1");
  lvl(dpfs, 0x08, lv1Offset, 4, 0); lvl(dpfs, 0x20, lv2Offset, lv2Size, 2); lvl(dpfs, 0x38, lv3Offset, lv3Size, 9);
  return { parttable: Buffer.concat([difi, ivfc, dpfs, Buffer.alloc(0x20)]), part };
}

function disa(lv4: Buffer): Buffer {
  const { parttable, part } = partition(lv4);
  const tableOffset = 0x200, partOffset = 0x400;
  const file = Buffer.alloc(partOffset + part.length);
  const h = file.subarray(0x100, 0x200);
  h.write("DISA\0\0\x04\0", 0, "latin1"); h.writeUInt32LE(1, 0x08);
  h.writeBigUInt64LE(0xdeadn, 0x10); h.writeBigUInt64LE(BigInt(tableOffset), 0x18); h.writeBigUInt64LE(BigInt(parttable.length), 0x20);
  h.writeBigUInt64LE(0n, 0x28); h.writeBigUInt64LE(BigInt(parttable.length), 0x30);
  h.writeBigUInt64LE(BigInt(partOffset), 0x48); h.writeBigUInt64LE(BigInt(part.length), 0x50);
  h[0x68] = 0;
  createHash("sha256").update(parttable).digest().copy(h, 0x6c);
  parttable.copy(file, tableOffset); part.copy(file, partOffset);
  return file;
}

/** An extdata DIFF file: two partition table slots (the stale one first), the hash naming the current one. */
function diff(data: Buffer): Buffer {
  const { parttable, part } = partition(data);
  const stale = 0x200, current = 0x400, partOffset = 0x600;
  const file = Buffer.alloc(partOffset + part.length);
  const h = file.subarray(0x100, 0x200);
  h.write("DIFF\0\0\x03\0", 0, "latin1");
  h.writeBigUInt64LE(BigInt(stale), 0x08); h.writeBigUInt64LE(BigInt(current), 0x10); h.writeBigUInt64LE(BigInt(parttable.length), 0x18);
  h.writeBigUInt64LE(BigInt(partOffset), 0x20); h.writeBigUInt64LE(BigInt(part.length), 0x28);
  createHash("sha256").update(parttable).digest().copy(h, 0x34);
  Buffer.alloc(parttable.length, 0x77).copy(file, stale); parttable.copy(file, current); part.copy(file, partOffset);
  return file;
}

/** idbt.dat and idb.dat for titles given as [title id, { language: [short name, long name] }]. */
function nameCache(titles: [string, Record<number, [string, string]>][]): { idbt: Buffer; idb: Buffer } {
  const idbt = Buffer.alloc(8 + 8 * 16), idb = Buffer.alloc(8 * IDB_ENTRY, 0);
  idbt.writeUInt32LE(titles.length, 0);
  titles.forEach(([tid, langs], i) => {
    idbt.writeUInt32LE(parseInt(tid.slice(8), 16), 8 + i * 16); idbt.writeUInt32LE(parseInt(tid.slice(0, 8), 16), 12 + i * 16);
    for (const [lang, [short, long]] of Object.entries(langs)) {
      const o = i * IDB_ENTRY + 0x20 + Number(lang) * 0x200;
      idb.write(short, o, "utf16le"); idb.write(long, o + 0x80, "utf16le"); idb.write("Publisher", o + 0x180, "utf16le");
    }
  });
  return { idbt, idb };
}

const SAMPLE = [
  ev(HOME_MENU, "2013-10-14", "18:00", 2), ev(HOME_MENU, "2013-10-14", "18:00", 7),
  ev(GAME, "2013-10-14", "18:00", 0), ev(GAME, "2013-10-14", "19:30", 5), ev(HOME_MENU, "2013-10-14", "19:30", 6),
  ev(HOME_MENU, "2013-10-14", "19:40", 7), ev(GAME, "2013-10-14", "19:40", 4), ev(GAME, "2013-10-14", "20:00", 1),
  ev(SYS, "2013-10-15", "09:00", 10),
];

test("reads PlayHistory.dat out of the PTM save container, through DPFS copies and a split block chain", () => {
  const ph = playHistory(SAMPLE, 200); // 2408 bytes: five blocks, in two chain nodes
  const image = disa(saveImage({ "Pedometer.dat": Buffer.from("steps"), "PlayHistory.dat": ph }).subarray(0));
  const [a] = disaPartitions(image);
  assert.deepEqual([...saveFiles(a).keys()].sort(), ["/Pedometer.dat", "/PlayHistory.dat"]);
  assert.deepEqual(playHistoryFile(image), ph);
  assert.deepEqual(events(playHistoryFile(image)), SAMPLE);
  assert.deepEqual(playHistoryFile(ph), ph, "a bare PlayHistory.dat is used as it is");
});

test("refuses a corrupt partition table and a file that is not a history", () => {
  const image = disa(saveImage({ "PlayHistory.dat": playHistory(SAMPLE) }));
  image[0x200] ^= 1;
  assert.throws(() => playHistoryFile(image), /partition table is corrupt/);
  assert.throws(() => events(Buffer.from("not a history")), /not a PlayHistory.dat/);
  const short = playHistory(SAMPLE, SAMPLE.length); short.writeUInt32LE(SAMPLE.length + 1, 4);
  assert.throws(() => events(short), /shorter than its entry count/);
});

test("time in front counts, time suspended under the HOME Menu does not; launches are sessions", () => {
  const { seconds, launches } = credit(SAMPLE);
  assert.equal(seconds.get(`${GAME} 2013-10-14`), (90 + 20) * 60);
  assert.equal(launches.get(`${GAME} 2013-10-14`), 1);
  assert.equal(seconds.size, 1);
});

test("sleep is not play, and play past midnight splits across the days", () => {
  const { seconds } = credit([
    ev(GAME, "2014-03-01", "23:00", 0), ev(SYS, "2014-03-01", "23:10", 8), ev(SYS, "2014-03-01", "23:40", 9),
    ev(GAME, "2014-03-02", "00:30", 1),
  ]);
  assert.equal(seconds.get(`${GAME} 2014-03-01`), (10 + 20) * 60);
  assert.equal(seconds.get(`${GAME} 2014-03-02`), 30 * 60);
});

test("a clock change, a clock that went back and a boot after the battery ran out add nothing", () => {
  const { seconds } = credit([
    ev(GAME, "2011-01-01", "00:00", 0), ev(SYS, "2011-01-01", "00:05", 11), ev(SYS, "2016-05-01", "10:00", 12), // set the clock while playing
    ev(GAME, "2016-05-01", "10:15", 1),
    ev(GAME2, "2016-05-02", "20:00", 0), // battery runs out with GAME2 open: no close, no power off
    ev(HOME_MENU, "2016-05-04", "08:00", 2), ev(HOME_MENU, "2016-05-04", "08:00", 7),
    ev(GAME, "2016-05-04", "08:01", 0), ev(GAME, "2016-05-04", "07:00", 5), // clock went back: nothing
  ]);
  assert.equal(seconds.get(`${GAME} 2011-01-01`), 5 * 60);
  assert.equal(seconds.get(`${GAME} 2016-05-01`), 15 * 60);
  assert.equal(seconds.get(`${GAME2} 2016-05-02`), undefined);
  assert.equal(seconds.get(`${GAME} 2016-05-04`), undefined);
});

test("a DS game is the DS-mode session after the reboot, sleep excluded", () => {
  const { seconds, launches } = credit([
    ev(GAME, "2011-07-23", "10:00", 0), ev(GAME, "2011-07-23", "10:10", 1),
    ev(DS, "2011-07-23", "10:10", 0), ev(SYS, "2011-07-23", "10:10", 10), ev(SYS, "2011-07-23", "10:10", 0),
    ev(SYS, "2011-07-23", "10:20", 8), ev(SYS, "2011-07-23", "10:25", 9), ev(SYS, "2011-07-23", "10:32", 1),
    ev(HOME_MENU, "2011-07-23", "10:33", 2),
  ]);
  assert.equal(seconds.get(`${DS} 2011-07-23`), (10 + 7) * 60);
  assert.equal(launches.get(`${DS} 2011-07-23`), 1);
  assert.equal(seconds.get(`${GAME} 2011-07-23`), 10 * 60);
});

test("an applet opened over a game counts for the applet, under its region-free id", () => {
  const { seconds } = credit([
    ev(GAME, "2013-01-05", "12:00", 0), ev(CAMERA, "2013-01-05", "12:10", 2), ev(CAMERA, "2013-01-05", "12:15", 3),
    ev(GAME, "2013-01-05", "12:30", 1),
  ]);
  assert.equal(seconds.get(`${GAME} 2013-01-05`), 25 * 60);
  assert.equal(seconds.get("0004003000009d00 2013-01-05"), 5 * 60);
});

test("plan sends game days only: not system apps, not a wrong clock, not the history's incomplete last day", () => {
  const p = plan([
    ev(SETTINGS, "2011-01-01", "00:00", 0), ev(SETTINGS, "2011-01-01", "00:03", 1), // reset clock, settings: not a game either way
    ev(GAME, "2011-01-01", "00:04", 0), ev(GAME, "2011-01-01", "00:34", 1), // reset clock
    ev(GAME, "2028-12-20", "11:00", 0), ev(GAME, "2028-12-20", "11:20", 1), // clock in the future
    ev(SYS, "2028-12-20", "11:21", 11), ev(SYS, "2017-10-19", "11:21", 12),
    ev(GAME, "2017-10-19", "12:00", 0), ev(GAME, "2017-10-19", "13:00", 1),
    ev(GAME2, "2017-10-19", "13:00", 0), ev(GAME2, "2017-10-19", "13:00", 1), // under a minute
    ev(GAME2, "2017-10-20", "09:00", 0), ev(GAME2, "2017-10-20", "10:00", 1), // the last day
  ]);
  assert.deepEqual(p.days, [{ tid: GAME, date: "2017-10-19", seconds: 3600, sessions: 1 }]);
  assert.equal(p.lastDate, "2017-10-20");
  assert.equal(p.notGame, 3 * 60);
  assert.equal(p.wrongClock, (30 + 20) * 60);
  assert.equal(p.lastDay, 3600);
});

test("observations: daily, import:3ds, platform nintendo3ds, dedupe key per title and day, the same on a rerun", () => {
  const p = plan([...SAMPLE, ev(GAME, "2013-10-16", "10:00", 0)]);
  const names = new Map([[GAME, "Example Hunter"]]);
  const obs = build(p.days, names, "2026-12-23");
  assert.deepEqual(obs, [{
    source: "import:3ds", kind: "daily", observed_at: "2026-12-23T12:00:00Z", source_game_id: `3ds:${GAME}`, title: "Example Hunter",
    platform: "nintendo3ds", payload: { date: "2013-10-14", minutes: 110, sessions: 1 }, dedupe_key: `import:3ds:${GAME}:2013-10-14`,
  }]);
  assert.deepEqual(build(p.days, names, "2026-12-24").map((o) => (o as { dedupe_key: string }).dedupe_key), obs.map((o) => (o as { dedupe_key: string }).dedupe_key));
  assert.deepEqual(perTitle(p.days), [{ tid: GAME, hours: 110 / 60, days: 1, first: "2013-10-14", last: "2013-10-14" }]);
});

test("dates count from 2000-01-01 in the console's local time", () => {
  assert.equal(dateOf(0), "2000-01-01");
  assert.equal(dateOf(at("2026-12-23", "23:59")), "2026-12-23");
});

const CART = "0004000000078900", DSI = "0004800441424344";
const CACHE: [string, Record<number, [string, string]>][] = [
  [GAME, { 0: ["ゲーム", "ゲーム"], 1: ["Example", "The Example\nHunter 3D"] }], // English wins over Japanese
  [DS, { 1: ["", "Example DS\nVersion\nPublisher"] }], // a DS long name ends with its publisher
  [DSI, { 2: ["", "Exemple\nÉditeur"] }], // no English: the first language that has a name
  [CART, { 1: ["Short Only", ""] }], // no long name: the short name
  [GAME2, { 1: ["Old", "Old Name"] }],
  [GAME2, { 1: ["New", "New Name"] }], // seen again: the later slot
];

test("console names: the long name with its lines joined, a DS title's publisher line dropped", () => {
  const { idbt, idb } = nameCache(CACHE);
  assert.deepEqual(consoleNames(idbt, idb), new Map([
    [GAME, "The Example Hunter 3D"], [DS, "Example DS Version"], [DSI, "Exemple"], [CART, "Short Only"], [GAME2, "New Name"],
  ]));
  const over = Buffer.from(idbt); over.writeUInt32LE(9, 0);
  assert.throws(() => consoleNames(over, idb), /counts more titles/);
});

test("console names come out of the f000000b extdata folder: VSXE directory, then DIFF files by their table index", () => {
  const { idbt, idb } = nameCache(CACHE);
  const vsxe = saveImage({ icon: Buffer.alloc(1), "idb.dat": Buffer.alloc(0), "idbt.dat": Buffer.alloc(0) }, "VSXE", "user");
  assert.deepEqual(extdataFiles(vsxe), new Map([["/user/icon", 2], ["/user/idb.dat", 3], ["/user/idbt.dat", 4]]));
  assert.deepEqual(diffData(diff(idbt)), idbt);
  const broken = diff(idbt); broken[0x400] ^= 1;
  assert.throws(() => diffData(broken), /partition table is corrupt/);

  const dir = mkdtempSync(join(tmpdir(), "import-3ds-test."));
  try {
    mkdirSync(join(dir, "00000000"));
    writeFileSync(join(dir, "Quota.dat"), "");
    writeFileSync(join(dir, "00000000", "00000001"), diff(vsxe));
    writeFileSync(join(dir, "00000000", "00000003"), diff(idb));
    writeFileSync(join(dir, "00000000", "00000004"), diff(idbt));
    assert.equal(consoleNamesDir(dir).get(DS), "Example DS Version");
    assert.equal(consoleNamesDir(join(dir, "00000000")).get(GAME), "The Example Hunter 3D", "the inner folder works too");
    rmSync(join(dir, "00000000", "00000003"));
    assert.throws(() => consoleNamesDir(dir), /00000003 is missing/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
