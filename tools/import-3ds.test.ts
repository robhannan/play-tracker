// node --test tools/import-3ds.test.ts   (made-up inputs: rust/golden/3ds/, which the playd-3ds crate's tests build and check)
// The reading and the rules are tested in Rust (`cargo test -p playd-3ds`); this checks what the tool adds: running the
// binary, what it prints, and that what it would send is the golden observations byte for byte.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ImportError, planOf, report } from "./import-3ds.ts";

const HERE = dirname(fileURLToPath(import.meta.url));
const G = join(HERE, "..", "rust", "golden", "3ds");
const SAVE = join(G, "input", "ptm-00010022.disa"), CONSOLE = join(G, "input", "f000000b");

test("what the tool sends is the golden observations, byte for byte", () => {
  const p = planOf(SAVE, CONSOLE, "2026-12-23");
  assert.equal(JSON.stringify(p.observations) + "\n", readFileSync(join(G, "expected", "observations.json"), "utf8"));
});

test("the dry run lists every title with its hours and name", () => {
  const tool = spawnSync(join(HERE, "import-3ds"), [SAVE, "--console", CONSOLE, "--dry-run", "--date", "2026-12-23"], { encoding: "utf8" });
  assert.equal(tool.status, 0, tool.stderr);
  assert.equal(tool.stdout, [
    "import-3ds: 37 events; 5 games, 10 days, 25.3 h, 2012-06-01 to 2014-12-31",
    "  left out: system apps and applets 0.5 h; wrong clock 0.5 h; the history's last day (2015-01-01, incomplete) 0.8 h",
    "  0004000000012300    14.1 h     2 days  2012-06-01 .. 2012-06-02  Exemple « Spécial » \"3D\" \\ Edition",
    "  0004000000078900     4.5 h     3 days  2013-02-10 .. 2014-12-31  Cart",
    "  0004000000045600     3.9 h     3 days  2013-02-10 .. 2014-12-31  例のゲーム",
    "  0004800041424344     2.2 h     1 days  2012-06-02 .. 2012-06-02  Example DS",
    "  00040000000f8000     0.8 h     1 days  2012-06-03 .. 2012-06-03  (unnamed)",
    "import-3ds: dry run, 9 observations, 1 titles unnamed, nothing sent",
    "",
  ].join("\n"));
  assert.deepEqual(report(planOf(SAVE, CONSOLE, "2026-12-23"), false), tool.stdout.split("\n").slice(0, 2));
});

test("unnamed titles stop a real run before the Keychain is read; errors keep their messages", () => {
  const tool = spawnSync(join(HERE, "import-3ds"), [SAVE, "--console", CONSOLE, "--date", "2026-12-23"], { encoding: "utf8" });
  assert.equal(tool.status, 1);
  assert.equal(tool.stderr, "import-3ds: 1 titles have no name; run with --dry-run to list them, or pass --skip-unnamed to leave them out\n");
  assert.throws(() => planOf(join(G, "expected", "plan.json"), CONSOLE, "2026-12-23"), (e) => e instanceof ImportError && e.message === "not a PlayHistory.dat");
  assert.throws(() => planOf(SAVE, join(G, "input"), "2026-12-23"), /00000001 is missing \(is .*input the extdata folder f000000b\?\)/);
  const bad = spawnSync(join(HERE, "import-3ds"), [SAVE, "--console", CONSOLE, "--date", "2026-1-1"], { encoding: "utf8" });
  assert.equal(bad.status, 2);
  assert.equal(bad.stderr, "import-3ds: --date must be YYYY-MM-DD\n");
});
