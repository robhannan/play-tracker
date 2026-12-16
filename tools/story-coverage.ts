// Story completion, stage 1: `tools/story-coverage <play.db>` (see the wrapper). Personal output: terminal only, never a file in the repo.
import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { DatabaseSync } from "node:sqlite";

const db = process.argv[2];
if (!db || !existsSync(db)) {
  console.error("usage: tools/story-coverage <play.db>");
  process.exit(2);
}
const d = new DatabaseSync(resolve(db), { readOnly: true });
const hasTable = (n: string) => d.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").get(n) !== undefined;
if (!hasTable("ach_items")) {
  console.error("this database has no ach_items table (schema v13 needed: run the app's job once, then pull play.db again)");
  process.exit(1);
}

// games with their keys; the IGDB details of a game live under one of its keys (igdb_game -> igdb_meta)
const games = new Map<number, { id: number; name: string; keys: string[][]; igdb: string | null }>();
for (const g of d.prepare("SELECT id, name FROM games").all() as any[]) games.set(g.id, { id: g.id, name: g.name, keys: [], igdb: null });
for (const a of d.prepare("SELECT game_id, source, source_game_id FROM game_aliases").all() as any[]) games.get(a.game_id)?.keys.push([a.source, a.source_game_id]);
if (hasTable("igdb_game") && hasTable("igdb_meta")) {
  const meta = new Map<number, string>();
  for (const m of d.prepare("SELECT id, json FROM igdb_meta").all() as any[]) meta.set(m.id, m.json);
  const match = new Map<string, number>();
  for (const m of d.prepare("SELECT source, source_game_id, igdb_id FROM igdb_game WHERE status = 'ok' AND igdb_id IS NOT NULL").all() as any[]) match.set(`${m.source}\u0000${m.source_game_id}`, m.igdb_id);
  for (const g of games.values()) {
    for (const [s, k] of g.keys) {
      const id = match.get(`${s}\u0000${k}`);
      if (id !== undefined && meta.has(id)) { g.igdb = meta.get(id)!; break; }
    }
  }
}
const items = d.prepare("SELECT source, source_game_id, ach_id, name, description, earned, earned_at, rarity, hidden, grp FROM ach_items").all();
const overrides = (d.prepare("SELECT id, observed_at, payload FROM observations WHERE kind = 'story' ORDER BY id").all() as any[])
  .map((o) => { try { return { id: o.id, observed_at: o.observed_at, payload: JSON.parse(o.payload) }; } catch { return null; } })
  .filter((o) => o !== null);
d.close();

const here = dirname(fileURLToPath(import.meta.url));
const tmp = mkdtempSync(join(tmpdir(), "story-coverage-"));
try {
  const inp = join(tmp, "in.json");
  const out = join(tmp, "out.txt");
  writeFileSync(inp, JSON.stringify({ games: [...games.values()], items, overrides }), { mode: 0o600 });
  try {
    execFileSync("./gradlew", ["--console=plain", "-q", "testDebugUnitTest", "--rerun", "--tests", "*StoryCoverageRunTest*"], {
      cwd: join(here, "..", "android"),
      env: { ...process.env, STORY_COVERAGE_IN: inp, STORY_COVERAGE_OUT: out },
      stdio: ["ignore", "ignore", "inherit"],
    });
  } catch {
    console.error("the classifier run failed (see above)");
    process.exit(1);
  }
  process.stdout.write(readFileSync(out, "utf8"));
} finally {
  rmSync(tmp, { recursive: true, force: true });
}
