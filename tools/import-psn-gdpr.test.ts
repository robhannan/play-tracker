// node --test tools/import-psn-gdpr.test.ts   (made-up rows only; the xlsx is built here, stored uncompressed and deflated)
import assert from "node:assert/strict";
import { test } from "node:test";
import { crc32, deflateRawSync } from "node:zlib";
import { build, gameplayOnline, merge, parseDate, parseXlsx, summary, unzip } from "./import-psn-gdpr.ts";

function zip(files: Record<string, string>, deflate: boolean): Buffer {
  const parts: Buffer[] = [], central: Buffer[] = [];
  let off = 0;
  for (const [name, text] of Object.entries(files)) {
    const raw = Buffer.from(text), data = deflate ? deflateRawSync(raw) : raw, n = Buffer.from(name);
    const h = Buffer.alloc(30);
    h.writeUInt32LE(0x04034b50, 0); h.writeUInt16LE(20, 4); h.writeUInt16LE(deflate ? 8 : 0, 8);
    h.writeUInt32LE(crc32(raw), 14); h.writeUInt32LE(data.length, 18); h.writeUInt32LE(raw.length, 22); h.writeUInt16LE(n.length, 26);
    const c = Buffer.alloc(46);
    c.writeUInt32LE(0x02014b50, 0); c.writeUInt16LE(20, 4); c.writeUInt16LE(20, 6); c.writeUInt16LE(deflate ? 8 : 0, 10);
    c.writeUInt32LE(crc32(raw), 16); c.writeUInt32LE(data.length, 20); c.writeUInt32LE(raw.length, 24); c.writeUInt16LE(n.length, 28); c.writeUInt32LE(off, 42);
    parts.push(h, n, data); central.push(c, n);
    off += 30 + n.length + data.length;
  }
  const cd = Buffer.concat(central), end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(Object.keys(files).length, 8); end.writeUInt16LE(Object.keys(files).length, 10);
  end.writeUInt32LE(cd.length, 12); end.writeUInt32LE(off, 16);
  return Buffer.concat([...parts, cd, end]);
}

const inline = (ref: string, v: string) => `<c r="${ref}" t="inlineStr"><is><t>${v}</t></is></c>`;
const sheet = (rows: string[]) => `<worksheet><sheetData>${rows.join("")}</sheetData></worksheet>`;
function workbook(deflate: boolean): Buffer {
  const play = sheet([
    `<row r="1">${inline("A1", "If data is found the below table shows Gameplay Online Details.")}</row>`,
    `<row r="2"></row>`,
    `<row r="3">${inline("A3", "Gameplay Online")}</row>`,
    `<row r="4">${["Name", "Date Of Play", "Session Duration", "Total Session"].map((h, i) => inline("ABCD"[i] + 4, h)).join("")}</row>`,
    // shared strings (t="s") for names, a numeric Excel date, an entity, a missing Total Session cell
    `<row r="5"><c r="A5" t="s"><v>0</v></c>${inline("B5", "2026-12-08")}${inline("C5", "11928")}${inline("D5", "8")}</row>`,
    `<row r="6"><c r="A6" t="s"><v>1</v></c><c r="B6"><v>46000</v></c><c r="C6"><v>600</v></c></row>`,
    `<row r="7"><c r="A7" t="s"><v>2</v></c>${inline("B7", "2026-12-08")}${inline("C7", "3600")}${inline("D7", "1")}</row>`,
    `<row r="8"><c r="A8" t="s"><v>3</v></c>${inline("B8", "2026-12-08")}${inline("C8", "30")}${inline("D8", "1")}</row>`,
  ]);
  return zip({
    "[Content_Types].xml": "<Types/>",
    "xl/workbook.xml": `<workbook xmlns:r="x"><sheets><sheet name="&quot;Account Detail&quot;" r:id="rId3"/><sheet name="&quot;Gameplay Online&quot;" r:id="rId4"/></sheets></workbook>`,
    "xl/_rels/workbook.xml.rels": `<Relationships><Relationship Id="rId3" Target="worksheets/sheet1.xml"/><Relationship Id="rId4" Target="worksheets/sheet2.xml"/></Relationships>`,
    "xl/sharedStrings.xml": `<sst><si><t>Game One</t></si><si><t>GAME ONE</t></si><si><r><t>Game</t></r><r><t> Two&amp; Co</t></r></si><si><t>Tiny</t></si></sst>`,
    "xl/worksheets/sheet1.xml": sheet([`<row r="1">${inline("A1", "Name")}</row>`]),
    "xl/worksheets/sheet2.xml": play,
  }, deflate);
}

for (const deflate of [false, true]) {
  test(`parses a made-up workbook (${deflate ? "deflated" : "stored"})`, () => {
    assert.ok(unzip(workbook(deflate)).has("xl/sharedStrings.xml"));
    const plays = gameplayOnline(parseXlsx(workbook(deflate)));
    assert.deepEqual(plays.map((p) => [p.name, p.date, p.seconds, p.sessions]), [
      ["Game One", "2026-12-08", 11928, 8],
      ["GAME ONE", "2025-12-09", 600, 0],   // Excel serial 46000, no Total Session cell
      ["Game Two& Co", "2026-12-08", 3600, 1],   // rich text runs joined, entity decoded
      ["Tiny", "2026-12-08", 30, 1],
    ]);
  });
}

test("Excel serial and ISO dates; impossible dates refused", () => {
  assert.equal(parseDate("45000"), "2023-03-15");
  assert.equal(parseDate("46000"), "2025-12-09");
  assert.equal(parseDate("2026-12-08"), "2026-12-08");
  assert.equal(parseDate("2026-12-08T10:00:00"), "2026-12-08");
  assert.equal(parseDate("2026-02-30"), null);
  assert.equal(parseDate("last tuesday"), null);
});

test("errors name the row, not the value", () => {
  const book = new Map([["\"Gameplay Online\"", [["Name", "Date Of Play", "Session Duration", "Total Session"], ["Secret Title", "nope", "5", "1"]]]]);
  assert.throws(() => gameplayOnline(book), (e: Error) => /row 2/.test(e.message) && !/Secret|nope/.test(e.message));
  assert.throws(() => gameplayOnline(new Map([["Other", []]])), /Gameplay Online/);
});

test("case variants, the trade mark and double spaces share one slug and add up per day; sub-minute rows drop", () => {
  const { days, merged, dropped } = merge([
    { name: "DESTINY 2", date: "2020-05-01", seconds: 600, sessions: 1 },
    { name: "Destiny 2", date: "2020-05-01", seconds: 1200, sessions: 2 },
    { name: "Destiny 2", date: "2020-05-02", seconds: 60, sessions: 1 },
    { name: "Fall Guys: Ultimate  Knockout", date: "2020-05-02", seconds: 100, sessions: 1 },
    { name: "Crash™ Team Racing Nitro-Fueled", date: "2020-05-02", seconds: 100, sessions: 1 },
    { name: "Tiny", date: "2020-05-02", seconds: 20, sessions: 1 },
  ]);
  assert.equal(merged, 1); assert.equal(dropped, 1);
  assert.deepEqual(days.map((d) => [d.slug, d.date, d.seconds, d.sessions]), [
    ["destiny-2", "2020-05-01", 1800, 3], ["crash-team-racing-nitro-fueled", "2020-05-02", 100, 1],
    ["destiny-2", "2020-05-02", 60, 1], ["fall-guys-ultimate-knockout", "2020-05-02", 100, 1],
  ]);
});

test("observations: daily shape, stable dedupe key per (name, date), identical on a second build", () => {
  const { days } = merge([{ name: "DESTINY 2", date: "2020-05-01", seconds: 5400, sessions: 2 }, { name: "Destiny 2", date: "2020-05-01", seconds: 60, sessions: 1 }]);
  const a = build(days, "2026-12-16") as Array<Record<string, unknown>>;
  const b = build(days, "2027-01-01") as Array<Record<string, unknown>>;
  assert.equal(a.length, 1);
  assert.deepEqual(a[0], {
    source: "import:psn-gdpr", kind: "daily", observed_at: "2026-12-16T12:00:00Z", source_game_id: "title:destiny-2", title: "DESTINY 2", platform: "ps",
    payload: { date: "2020-05-01", minutes: 91, sessions: 3 }, dedupe_key: "import:psn-gdpr:destiny-2:2020-05-01",
  });
  assert.equal(a[0].dedupe_key, b[0].dedupe_key);
});

test("summary", () => {
  const { days } = merge([{ name: "A", date: "2020-01-02", seconds: 3600, sessions: 1 }, { name: "B", date: "2021-03-04", seconds: 7200, sessions: 1 }]);
  const s = summary(days, 2, 0, 0);
  assert.deepEqual([s.games, s.days, s.hours, s.first, s.last], [2, 2, 3, "2020-01-02", "2021-03-04"]);
});
