# Playd for the 3DS

A homebrew app for a 3DS running Luma3DS. It reads the console's play history and the HOME Menu's name cache, and
posts `import:3ds` `daily` observations to Playd's receiver over plain HTTP on the LAN (WP17; formats in
`docs/LEGACY-CONSOLES.md`, "3DS"). Written in Rust with [ctru-rs](https://github.com/rust3ds/ctru-rs).

Status (S3b, 2026-12-23): complete on the Mac. The upload logic (history → days, names, observation JSON, what's new since
the last upload) is the shared crate `rust/crates/playd-3ds`, the same code `tools/import-3ds` runs. The whole flow has
been run end to end on the Mac against a real Playd server (`e2e.py`, below); nothing has run on a console yet.

## Build

```sh
apps/3ds/build.sh        # out/Playd.3dsx and out/Playd.cia
apps/3ds/build.sh test   # the portable tests on the Mac (cargo test)
python3 apps/3ds/e2e.py  # the app's flow against a real Playd server on this Mac (below)
```

| Tool | Version | Where |
|---|---|---|
| devkitPro devkitARM | r68-1 (gcc 16.1.0) | `/opt/devkitpro` (devkitPro pacman) |
| libctru | 2.7.1-1 | `/opt/devkitpro/libctru` |
| 3dstools (3dsxtool, smdhtool) | 1.3.1-3 | `/opt/devkitpro/tools/bin` |
| Rust | nightly-2026-12-23 (rustc 1.103.0-nightly 7e1da703d) + rust-src | `rust-toolchain.toml` |
| cargo-3ds | 0.1.5 | `cargo install` |
| ctru-rs / ctru-sys | 0.7.1 / 0.5.0, git 6c51d77 | `Cargo.lock` (bindings generated from the installed libctru by bindgen) |
| makerom | 0.19.0 (macOS arm64) | downloaded by `build.sh` into `tools/`, SHA-256 checked |
| bannertool | 1.2.2 (prints v1.2.1; x86_64 only, runs under Rosetta) | downloaded by `build.sh` into `tools/`, SHA-256 checked |

ctru-rs's CI names nightly-2025-07-25 as known good, but ctru-rs at 6c51d77 needs `allocator_ext`, which that nightly
lacks. The app is its own Cargo project, not part of `rust/`'s workspace (nightly, another target, `build-std`). On the
Mac `cargo test` builds only the portable modules (ctru-rs is a dependency for `target_os = "horizon"` only).

**On the Mac without a console (`e2e.py`).** On the Mac the `Playd` binary is a small runner (`src/host.rs`) that runs the
same flow with files in place of the console's services and a plain socket in place of httpc:
`Playd --state DIR (--history PTM_SAVE | --entries FILE) [--names F000000B_DIR] [--now "YYYY-MM-DD HH:MM"] pair ADDRESS
CODE | upload | pending | entries OUT`. `e2e.py` builds `playd` from `rust/`, starts it on a free port with a temporary
data directory and key, makes a pairing code as Settings' "Pair a 3DS" does, and runs the app through pairing, uploads,
resends, new days, a wrong clock, a missing name cache and a revoked token, checking the server's database each time
(made-up data from `rust/golden/3ds/input/`). `--real DIR` also uploads a real backup (`ptm-00010022.disa` and
`f000000b/`) read only into a second throwaway server and prints only the totals. Everything is deleted afterwards.

## Install and run

- **CIA (the real thing):** copy `out/Playd.cia` to the SD card and install it with FBI. Title id `000400000FA7D200`
  (unique id `0xFA7D2`, in the homebrew range), title "Playd". It is logged in the Activity Log like any title.
- **.3dsx (a quick test):** copy `out/Playd.3dsx` to `sdmc:/3ds/` and start it from the Homebrew Launcher. Differences:
  it runs inside another title's process (the launcher's), so `ARCHIVE_SAVEDATA` would be *that* title's save. The app
  sees it is a `.3dsx` (`envIsHomebrew()`) and keeps its state in memory only: pairing and the upload position are lost
  on exit (a resend is harmless, Playd drops duplicates). Its service and file access are the launcher's (Luma's
  loader grants homebrew wide access), not the RSF's, so a `.3dsx` that works proves the calls, not the CIA's permissions.
  `.3dsx` runs aren't in the play history.

Keys: **A** upload now, **X** pair (keyboard for Playd's address, starting from the console's own network, then the
8-character code Playd shows), **Y** check system access, **START** exit.

## How uploads work

- **What goes out:** one `import:3ds` `daily` observation per game and day (minutes in front, launches), the same rows as
  `tools/import-3ds`. Games only (system apps, applets and the HOME Menu are left out). The history's last day is never
  sent: it may not be over, and Playd keeps the first row of a day and drops any later one. So today goes out with the
  first upload after a later day has some play.
- **Where it got to:** the app keeps the last day it sent (`position=YYYY-MM-DD` in its state) and moves it only after
  every request of an upload was answered 200. A failed upload (no network, Playd down) changes nothing: the next one
  sends the same days, and Playd counts the repeats as "already there".
- **Names:** from the console's name cache. A title the cache doesn't name (homebrew, mostly) is sent with no title;
  Playd shows its title id, and you can hide it there. If the cache can't be read at all, the days are still sent
  without names and the app says so.
- **Requests:** at most 200 observations each (about 60 KB).
- **The clock:** nothing is sent while the console's date is before 2011-02-26 (a reset clock), behind the last upload,
  or while the play history ends on or before the last day already sent (the clock was set back). The message says to
  set the date and time in System Settings.
- **Answers:** 401 or 403 to an upload means Playd no longer accepts this 3DS (its token was replaced): the app forgets
  the token and asks to pair again (the position is kept). Pairing: 401 is a wrong or expired code, 429 too many tries
  (wait a minute).

## System access

| What | How | Needs (RSF) |
|---|---|---|
| Play history | Service `ptm:play`: GetPlayHistoryStart (header `0x08080000` → start), GetPlayHistoryLength (`0x08090000` → length), GetPlayHistory (`0x08070082`: start index, count, write buffer `count*12` bytes → end index), read in chunks of 2,048 events from the ring of 73,000. The same 12-byte events as `PlayHistory.dat`. | `ptm:play` |
| … fallback | `PlayHistory.dat` in PTM's system save `00010022` (`ARCHIVE_SYSTEM_SAVEDATA2` 0x1234567C, then 0x8; binary path `{NAND, 0x00010022}`); header u32 start, u32 count, then the ring. | `SystemSaveDataId1: 0x00010022`, `CategorySystemApplication` |
| Name cache | Shared extdata `0x00048000F000000B` on NAND: `ARCHIVE_SHARED_EXTDATA` (7), binary path `{NAND, 0xF000000B, 0x00048000}`, files `/user/idbt.dat` and `/user/idb.dat` (then `/idbt.dat`, `/idb.dat`). FS decrypts and unwraps the DIFF containers and the VSXE directory. | `CategorySystemApplication`, `CategoryHomeMenu`, `CategoryFileSystemTool`, `CtrNandRo` |
| App state | Own save (`ARCHIVE_SAVEDATA`), file `/playd.state` (text: address, token, position, last upload), committed with `ARCHIVE_ACTION_COMMIT_SAVE_DATA`; formatted on first use when FS says "not formatted" (0xC8A04554 in Azahar, 0xC8A04555 on a real 3DS), never on other errors. | `SaveDataSize: 256K` |
| HTTP | `http:C` (httpc): POST, `Content-Type: application/json`, `Authorization: Bearer …`, keep-alive off, 15 s to the status line and per read, answers up to 64 KiB. | `http:C` |
| Wi-Fi | `ac:u` ACU_GetStatus: 0 off, 1 not connected, 2/3 connected. | `ac:u` |
| Clock | `osGetTime()` (ms since 1900, console local time). Uploads refused before 2011-02-26 or behind the last upload, while the history ends on or before the last day sent, and when the clock is more than a day from Playd's today (`GET /v1/time`, asked before anything is sent). | – |

**Why not libctru's `PTMPLAYS_*`:** libctru 2.7.1 added them (2025-11), but its `ptmPlaysInit` asks the service manager
for `"ptm:plays"`, nine characters; service names are at most eight, and the service is `ptm:play` (Azahar, Panda3DS,
3dmoo and others name it so; makerom refuses `ptm:plays` in an RSF). The app opens `ptm:play` itself and sends the same
three commands, whose headers match libctru's (checked by disassembling `libctru.a`). Azahar knows the service but
doesn't implement these commands, so an emulator can't check them.

## On-device checklist

Nothing has run on a console yet: the system calls are verified only by building, and the upload flow on the Mac
(`e2e.py`). Please go through this once and note what each step shows (a photo of the screen is fine). You need Playd
running at home (the home server or the SHIELD) and the 3DS on the same Wi-Fi.

**Install.** Copy `Playd.cia` to the 3DS's SD card, start FBI, go to SD, select `Playd.cia`, "Install CIA". Playd
appears on the HOME Menu (a blue Playd icon). Start it.

**What it looks like.** The top screen has a magenta title bar across the whole width ("Playd for 3DS 0.1.0"). Colours:
green for things that worked ("Paired with …", "Done: …", "… ok", "Connected"), yellow for something you can fix
("Not paired: press X", the clock, Wi-Fi, a name note after an upload), red for failures ("FAILED …", errors), and the
pending-days count bright when it is above 0. Messages wrap between words (top 50 columns, bottom 40). Note it if the
colours don't show, a word is split across lines, or a blank line appears where one shouldn't (the console's own wrap
at exactly 50 or 40 characters is the thing to watch).

1. **First start.** The top screen says "Not paired: press X", "Last upload: never", "Pending days: N". N is the number
   of game days the first upload will send: on 2026-12-23 the backup gave 1,100, so expect about that plus what you've
   played since. If it says "Pending days: ? …", note the whole line.
2. **Y, check system access** (bottom screen). Expect:
   - `Clock: <today's date and time> ok`.
   - `Wi-Fi: Connected`.
   - `History: N events via ptm:play (start 0), 2011-… to <today>`. Note it if it says `via the PTM save after
     ptm:play failed: …`.
   - `Names: idbt.dat … B (… titles), idb.dat … B`. Note any `FAILED` line with its code.
   - `Save data: ok, no state yet`.
3. **Get a pairing code in Playd.** Home server: open the report, Settings, "This server", the Devices card, "Pair a
   3DS". SHIELD: the Playd app's status screen, "Pair 3DS". It shows an 8-character code like `ABCD-EFGH`, the address
   to type (like `192.168.1.20:8473`) and that it lasts 10 minutes.
4. **X, pair.** The first keyboard starts with your network's address: complete it as Playd showed (just the address
   and port; `http://` is added). Then type the code (capitals, spaces and the dash don't matter). Expect "Paired with
   http://…:8473." To check the messages too (optional): a wrong code says "Wrong or expired code: get a new one in
   Playd …", and more than 10 tries in a minute says "Too many tries: wait a minute, then try again."
5. **A, first upload.** "Uploading…", then something like "Done: 1100 game days sent, 1100 stored, 0 already there.",
   and below it "2 title(s) have no name on the console (homebrew, mostly) …". The top screen's "Last upload" now shows
   the time and counts, and "Pending days: 0". In Playd, the report shows the 3DS games and the 3DS's "Last send".
   Note how long the upload took (about 6 requests).
6. **A again.** "Nothing new: every finished day is already in Playd. (Today is sent once it's over.)" Nothing is sent.
7. **START, then start Playd again.** Still paired, "Last upload" kept (the save data works).
8. **Clock message.** In System Settings set the date back a few days (for example to last week), play any game for a
   minute, start Playd, press A. Expect, in yellow, "The clock (…) is behind the last upload … Set the date and time in
   System Settings." or "… the clock went back. Set the date and time in System Settings, then upload again. Nothing was
   sent." Set the clock right again and play any game for a minute: A then works as before. The minute played with the
   wrong date is not sent.
9. **Wi-Fi off, then A:** "Wi-Fi is off…".
10. **The next day:** after playing something, A sends the previous day(s): "Done: N game days sent, N stored, 0 already
    there."

What to report: anything that differs from the above, any `FAILED` line or result code (`0x…`), and the counts of
step 5.

## Layout

```
apps/3ds/
  build.sh               builds out/Playd.3dsx and out/Playd.cia; `build.sh test` runs the tests
  Cargo.toml  Cargo.lock rust-toolchain.toml  rustfmt.toml
  icon.png               48×48 HOME Menu icon (from brand/playd-icon.png)
  meta/playd.rsf         makerom spec: title id, services, FS access, save size
  meta/banner.png .wav   the HOME Menu banner (256×128 from brand/playd.png) and a quarter second of silence
  src/main.rs            entry point; the console modules build only for target_os = "horizon"
  src/flow.rs            the core flow: System and Planner traits, pair, upload, check (tested with a fake System)
  src/planner.rs         the Planner over rust/crates/playd-3ds: days after the position, names, batches of 200
  src/host.rs            the Mac runner: the flow over files and a socket, for e2e.py (not in the console build)
  e2e.py                 the flow end to end against a real Playd server on this Mac
  src/state.rs           the state file format
  src/pairing.rs         address and code rules, pairing request and answer
  src/clock.rs           console clock and the 2011-02-26 rule
  src/sys.rs             the real System: ptm:play, FS archives, httpc, ac:u (3DS only)
  src/text.rs            word wrap and ANSI colours for the console screens (tested on the Mac)
  src/ui.rs              the text UI (3DS only)
```
