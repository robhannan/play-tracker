// node --test tools/story-pin.test.ts   (made-up keys only)
import assert from "node:assert/strict";
import { test } from "node:test";
import { decision, observations } from "./story-pin.ts";

const game = { source: "psn", source_game_id: "NPWR00000_00" };

test("a story achievement pick keeps its achievement", () => {
  const p = decision({ game, action: "story_ach", ach: { source: "psn", source_game_id: "NPWR00000_00", ach_id: "12" } }, 0);
  assert.deepEqual(p, { game, action: "story_ach", ach: { source: "psn", source_game_id: "NPWR00000_00", ach_id: "12" } });
});

test("bad decisions are refused with their index", () => {
  assert.throws(() => decision({ game, action: "story_ach" }, 3), /decision 3: story_ach needs ach/);
  assert.throws(() => decision({ game, action: "pick" }, 0), /action must be/);
  assert.throws(() => decision({ action: "no_story" }, 0), /game needs/);
  assert.throws(() => decision({ game, action: "no_story", date: "2024-01-01" }, 0), /date only goes with finished/);
  assert.throws(() => decision({ game, action: "finished", date: "1 Jan" }, 0), /YYYY-MM-DD/);
  assert.throws(() => decision({ game, action: "no_story", ach: { source: "psn", source_game_id: "x", ach_id: "1" } }, 0), /ach, also and need only go with story_ach/);
  assert.deepEqual(decision({ game, action: "finished", date: "2024-01-02" }, 0), { game, action: "finished", date: "2024-01-02" });
  const ach = { source: "psn", source_game_id: "NPWR00000_00", ach_id: "1" };
  assert.throws(() => decision({ game, action: "story_ach", ach, also: [] }, 0), /also must be a list/);
  assert.throws(() => decision({ game, action: "story_ach", ach, also: [{ source: "psn" }] }, 0), /also 0 needs/);
  assert.deepEqual(decision({ game, action: "story_ach", ach, also: [{ ...ach, ach_id: "2" }] }, 0).also, [{ ...ach, ach_id: "2" }]);
  assert.equal(decision({ game, action: "story_ach", ach, also: [{ ...ach, ach_id: "2" }], need: "all" }, 0).need, "all");
  assert.throws(() => decision({ game, action: "story_ach", ach, need: "all" }, 0), /need may only be "all", with also/);
});

test("observations are manual story rows, one second apart, unique dedupe keys", () => {
  let n = 0;
  const obs = observations([{ game, action: "no_story" }, { game, action: "reset" }], new Date("2026-01-01T10:00:00.400Z"), () => `id${n++}`);
  assert.deepEqual(obs.map((o) => [o.source, o.kind, o.observed_at, o.dedupe_key]), [
    ["manual", "story", "2026-01-01T10:00:00Z", "story:id0"],
    ["manual", "story", "2026-01-01T10:00:01Z", "story:id1"],
  ]);
});

test("collections keep alternate evidence and undated proof through backup", () => {
  const ach = { ...game, ach_id: "1" };
  const campaigns = [{ name: "One", alternate: { ...game, ach_id: "3" } }, { name: "Two", proof_only: true }];
  const pick = { game, action: "story_ach", need: "all", ach, also: [{ ...game, ach_id: "2" }], campaigns };
  assert.deepEqual(decision(pick, 0), pick);
  assert.throws(() => decision({ ...pick, campaigns: campaigns.slice(1) }, 0));
  assert.throws(() => decision({ ...pick, campaigns: [{ name: "One", alternate: ach }, campaigns[1]] }, 0));
});

test("dlc decisions carry a name and mode, separate from the story", () => {
  const ach = { ...game, ach_id: "9" };
  const track = { game, action: "dlc", dlc: "The Taken King", mode: "track", ach };
  assert.deepEqual(decision(track, 0), track);
  assert.deepEqual(decision({ game, action: "dlc", dlc: " Rise of Iron ", mode: "finished", date: "2016-09-25" }, 0),
    { game, action: "dlc", dlc: "Rise of Iron", mode: "finished", date: "2016-09-25" });
  assert.throws(() => decision({ game, action: "dlc", mode: "finished" }, 0), /campaign name/);
  assert.throws(() => decision({ game, action: "dlc", dlc: "X", mode: "track" }, 0), /needs ach/);
  assert.throws(() => decision({ game, action: "dlc", dlc: "X", mode: "remove", ach }, 0), /only go with/);
  assert.throws(() => decision({ game, action: "dlc", dlc: "X", mode: "not_finished", date: "2016-09-25" }, 0), /date only/);
});
