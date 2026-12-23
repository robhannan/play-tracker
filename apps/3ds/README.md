# Playd for the 3DS

A homebrew app for a 3DS running Luma3DS. It reads the console's play history and the HOME Menu's name cache, and
posts `import:3ds` `daily` observations to Playd's receiver over plain HTTP on the LAN (WP17; formats in
`docs/LEGACY-CONSOLES.md`, "3DS"). Written in Rust with [ctru-rs](https://github.com/rust3ds/ctru-rs).

Status (S3a): the app skeleton and all system access. The upload logic (history → days, names, observation JSON, "what's
new since the last upload") comes from the shared crate `rust/crates/playd-3ds` in S3b; until then A says so.

## Build

```sh
apps/3ds/build.sh        # out/Playd.3dsx and out/Playd.cia
apps/3ds/build.sh test   # the portable tests on the Mac (cargo test)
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

## System access

| What | How | Needs (RSF) |
|---|---|---|
| Play history | Service `ptm:play`: GetPlayHistoryStart (header `0x08080000` → start), GetPlayHistoryLength (`0x08090000` → length), GetPlayHistory (`0x08070082`: start index, count, write buffer `count*12` bytes → end index), read in chunks of 2,048 events from the ring of 73,000. The same 12-byte events as `PlayHistory.dat`. | `ptm:play` |
| … fallback | `PlayHistory.dat` in PTM's system save `00010022` (`ARCHIVE_SYSTEM_SAVEDATA2` 0x1234567C, then 0x8; binary path `{NAND, 0x00010022}`); header u32 start, u32 count, then the ring. | `SystemSaveDataId1: 0x00010022`, `CategorySystemApplication` |
| Name cache | Shared extdata `0x00048000F000000B` on NAND: `ARCHIVE_SHARED_EXTDATA` (7), binary path `{NAND, 0xF000000B, 0x00048000}`, files `/user/idbt.dat` and `/user/idb.dat` (then `/idbt.dat`, `/idb.dat`). FS decrypts and unwraps the DIFF containers and the VSXE directory. | `CategorySystemApplication`, `CategoryHomeMenu`, `CategoryFileSystemTool`, `CtrNandRo` |
| App state | Own save (`ARCHIVE_SAVEDATA`), file `/playd.state` (text: address, token, position, last upload), committed with `ARCHIVE_ACTION_COMMIT_SAVE_DATA`; formatted on first use when FS says "not formatted" (0xC8A04554), never on other errors. | `SaveDataSize: 256K` |
| HTTP | `http:C` (httpc): POST, `Content-Type: application/json`, `Authorization: Bearer …`, keep-alive off, 15 s to the status line and per read, answers up to 64 KiB. | `http:C` |
| Wi-Fi | `ac:u` ACU_GetStatus: 0 off, 1 not connected, 2/3 connected. | `ac:u` |
| Clock | `osGetTime()` (ms since 1900, console local time). Uploads refused before 2011-02-26 or behind the last upload. | – |
| Console address | `soc:U` `gethostid`, only to suggest Playd's address when pairing. | `soc:U` |

**Why not libctru's `PTMPLAYS_*`:** libctru 2.7.1 added them (2025-11), but its `ptmPlaysInit` asks the service manager
for `"ptm:plays"`, nine characters; service names are at most eight, and the service is `ptm:play` (Azahar, Panda3DS,
3dmoo and others name it so; makerom refuses `ptm:plays` in an RSF). The app opens `ptm:play` itself and sends the same
three commands, whose headers match libctru's (checked by disassembling `libctru.a`). Azahar knows the service but
doesn't implement these commands, so an emulator can't check them.

## On-device checklist

Nothing here has run on a console yet; everything above is verified only by building (and the exheader read back with
ctrtool 1.3.0). Install the CIA with FBI, start Playd, and note what each step shows (photo of the screen is fine):

1. **Start:** the top screen shows "Not paired", "Pending days: ? (N events in the history)". N should be close to
   the backfill's count (19,842 on 2026-12-23, plus what's been played since). "? (history: …)" means both routes failed:
   note the error.
2. **Y, check system access** (bottom screen):
   - `Clock: … ok`.
   - `Wi-Fi: Connected` (with Wi-Fi on), `Off` with the switch off.
   - `History: N events via ptm:play (start 0), 2011-07-02 … to <today>`. Report if it says `via the PTM save after
     ptm:play failed: …` (the service route is refused: an RSF or Luma matter) or shows `end … after …` notes (the end
     index means something else than assumed; harmless).
   - `Names: idbt.dat 8200 B (194 titles), idb.dat 7159808 B` or similar sizes (idbt 8 + 512×16 bytes; idb 512×0x36A0).
     A failure here gives the FS result code: try whether `/user/` is the right folder (the app already falls back to
     the archive root).
   - `Save data: ok, no state yet` on the first run.
3. **X, pair:** with Playd showing a 3DS pairing code (S1), type the address and the code. Expect "Paired with
   http://…:8473". A wrong code: "Wrong or expired code". Then exit with START, start Playd again: still paired (the save
   data kept it; `Save data: ok, state N B` under Y).
4. **A, upload:** before S3b it says the upload logic arrives with the shared crate. After S3b: "Done: N days, N new, 0
   already there"; a second A sends nothing new or only duplicates.
5. **Wi-Fi off, then A or X:** "Wi-Fi is off…". **Clock set to 2011-01-01, then A:** "Set the date and time…".
6. **.3dsx (optional):** the same from the Homebrew Launcher, with "Test run (.3dsx): nothing is kept after exit."
   on top.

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
  src/state.rs           the state file format
  src/pairing.rs         address and code rules, pairing request and answer
  src/clock.rs           console clock and the 2011-02-26 rule
  src/sys.rs             the real System: ptm:play, FS archives, httpc, ac:u (3DS only)
  src/ui.rs              the text UI (3DS only)
```

For S3b: implement `flow::Planner` with the shared crate (`pending_days` for the status line; `plan` returns the
observation batches as JSON arrays and the new position, an opaque string kept in the state) and pass it instead of
`NotYet` in `ui.rs`. `History.entries` is the ring in order, oldest first: an index into it shifts once the ring wraps
(73,000 events; 19,842 used after 13 years), so a position that names the last event sent (time, title, type) survives a
wrap where a plain index would not. Large first uploads should be split into batches (httpc's limit for a POST body is
unknown; a few hundred observations per request is safe).
