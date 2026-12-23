# Legacy consoles: notes to revisit

Ideas for getting play history (mainly backfill, ongoing tracking as a bonus) from older consoles and handhelds, from a
discussion on 2026-12-23. **Nothing here is built or verified yet**: file names, formats and retention are from memory
and need checking (3dbrew, WiiUBrew, PS2 homebrew docs) before any work starts. When something is picked up, turn it
into a WP in `PLAN.md` (it fits under WP11 Backfill) and record findings there.

Shared rules that apply to all of it:

- Sources are read-only: dump, never write to the console, card or save.
- No secrets on the consoles. Each console exports to a file (SD card, USB, or the Mac over the network); a Mac-side
  `tools/import-*` script posts `import:<name>` rows to `/v1/restore` or `/v1/observations` with stable `dedupe_key`s,
  so re-imports add nothing.
- Back up first (NAND / OTP / SEEPROM / card images) before running any homebrew.
- Dumps are personal data: keep them outside the repo (e.g. `~/play-tracker-data/<console>/`), never in fixtures.

## Summary

| Console | What exists | History depth | Play time? | Effort | Priority |
|---|---|---|---|---|---|
| 3DS (Luma3DS installed) | Activity Log | Since system setup (survives System Transfer) | Yes, per title per day | Low | High |
| Wii U (no CFW yet; easy to add) | Daily Log (pdm save) | Since each user started | Yes, per title per day, per user | Medium | High |
| Switch 1 | Nintendo data request; pdm log on console | GDPR: unknown; pdm: capped event log | Yes | Low (GDPR) / high (CFW) | Medium |
| PS2 slim (modded) | Memory card save timestamps; some games store play time in saves | As old as the saves | Only per game, from save data | Medium | Medium |
| PS1 cards | Save titles and product codes only | n/a | Only per game, from save data | Medium | Low |
| Analogue Pocket | Library / played-games history, Memories, core saves on SD | Unknown | Unknown | Low | Check first |
| Xbox 360 | Profile GPDs: last played, achievement unlock times | As old as the profile | No | Medium | Low |
| Wii (CFW installed) | Message Board play history | Only a recent window (around a month) | Yes, per title per day | Low | Low (no-go) |

## 3DS: Activity Log

- Records per title: total time, days played, average per day; a daily calendar; step counts. History since system
  setup.
- Data: the PTM system save holds the full event log (`PlayHistory.dat`); the Activity Log app's save holds hourly
  and per-title totals derived from it (`pld.dat`). Both verified below.
- Not logged: `.3dsx` apps started from the Homebrew Launcher. CIAs, forwarders and cartridges are logged.
- **Backfill (in progress, 2026-12-23):** GodMode9 copies the PTM save (`1:/data/<id0>/sysdata/00010022/00000000`) to the
  SD card; `tools/import-3ds` reads it on the Mac (no homebrew app needed) and posts `import:3ds` daily observations.
  The server has a `nintendo3ds` platform (label "3DS", gold, the 3DS wordmark) and keeps an import day's own platform
  (only `ps` days are reconciled with PSN). Names: the history has none, but the console keeps a name for every title it
  has run (below, "HOME Menu play-log cache"): GodMode9 copies `1:/data/<id0>/extdata/00048000/f000000b` too and
  `--console` reads it. The names are sent as the console has them; tidying and merging happen in Playd, as for every
  source. Homebrew installed as CIAs (FBI, Checkpoint, PKSM, the Homebrew Launcher loader, Luma Updater, a DSP dumper)
  is logged like a game: hidden in Playd, or left out by `--skip-unnamed` when the cache has no name. The first approach, SMDH names from the SD card's installed titles plus public title lists
  (hax0kartik/3dsdb, GameTDB) matched locally, named 82 of 93 and could not name deleted titles; the console's cache
  replaced it (2026-12-23).
- **Ongoing uploads (later): a homebrew app posts straight to the receiver.** Under Luma it reads `PlayHistory.dat`
  directly (PTM save archive, no GodMode9), turns it into the same `import:3ds` daily observations (the logic of
  `tools/import-3ds`, now the shared Rust crate `rust/crates/playd-3ds`), sends only days after its last upload (it keeps
  the last day it sent, not an event index: section 8 of PLAN.md, "WP17 · S2") and leaves out the current, incomplete
  day; `dedupe_key`s make a resend harmless. Plain `http://` on the LAN, as the phone pairs (the 3DS's TLS is too old to
  matter). Opened by hand; a background Luma module is possible but not worth it.
  - **Not the receiver token.** It would sit on the SD card with full access. Add a 3DS token like the phone's: made by
    the receiver, accepted only for `POST /v1/observations` with source `import:3ds` (anything else 403). Built in
    WP17 S1 (PLAN.md 4.4, "3DS token"): the user asks for a short code (Settings "This server" or the SHIELD's status
    screen), types it and the address on the 3DS, and the app exchanges it at `POST /v1/pair-3ds` for the token.
    Installed as a CIA the app has its own save data, encrypted to the console: keep the token there, not in a plain
    SD file.
  - Refuse to upload while the clock looks wrong (before 2011-02-26, or behind the last upload) and say to set it.
  - Built in WP17 S3 (`apps/3ds/`, PLAN.md section 8, "WP17 · S3b"): reads the history through the `ptm:play` service
    (the PTM save as a fallback), sends titles the name cache doesn't name with no title, in requests of 200, and never
    counts its own title (`000400000FA7D200`) as play.
  - WPA2 only: a WPA3-only network won't do.

### Verified from a NAND backup (2026-12-23)

Decrypting needs the NAND backup plus `boot9.bin` (GodMode9 `M:`); the OTP comes from the essential backup embedded in
the NAND. pyctr decrypts CTRNAND; the save container (DISA → SAVE filesystem) needed a small hand-written reader.
All integers little-endian; times count from 2000-01-01 in console local time (no time zone).

- **PTM system save `sysdata/00010022`** → `PlayHistory.dat` (the full event log, up to the present) and
  `Pedometer.dat`.
  - Header: u32 0, u32 used-entry count. Then 12-byte entries: u32 title id high, u32 title id low, u32 info.
    `info >> 4` = minutes, `info & 0xF` = event type. Capacity 73,000 entries; bytes past the count are garbage.
  - Not wrapped after 13 years of use (19,842 entries), so it covers everything since system setup.
  - Title id `ffffffffffffffff` marks system events. Event types: 0 app launched, 1 app closed, 4 resumed, 5 suspended
    (HOME Menu over it), 2/3 applet started/stopped (the HOME Menu itself, camera, browser), 6/7 HOME Menu shown/hidden,
    8 sleep, 9 wake, 10 power off or reboot, 11/12 a clock change (old time, then new time). A DS game is launched (0),
    the console reboots into DS mode (10), and the DS session is system events 0 … 1.
  - Time in front, awake, per title and day (`history::credit` in `rust/crates/playd-3ds`, until WP17 `credit` in `tools/import-3ds.ts`) agrees with the Activity Log's own
    hourly totals: 96 % of title-days within 2 minutes, total 1,550 h against 1,566 h.
- **Activity Log app save `sysdata/00020222`** (EUR app `0004001000022200`) → `pld.dat`. Derived from
  `PlayHistory.dat` and updated only when the Activity Log app is opened.
  - Header (16 bytes): u32 0, u32 index into `PlayHistory.dat` processed so far, u32 2, u32 0.
  - 50,000 hourly slots of 16 bytes: u64 title id, u32 seconds (start of the hour), u32 seconds played in that hour
    (≤ 3600). Unused slots are `0xFF`.
  - At `0xC3510`: per-title totals, 24 bytes each: u64 title id, u32 total seconds, u16 launches, u16 flags,
    u16 first-played day, u16 last-played day (days since 2000-01-01), u32 0. The totals match the hourly slots.
- DS cartridges appear as `00048000` + the 4-character game code (e.g. `ABCD`). Injected GB/GBC/GBA forwarders
  are logged as normal titles; plain `.3dsx` apps are not.
- **HOME Menu play-log cache, NAND shared extdata `00048000/f000000b`** (files `00000000/0000000N`, DIFF containers:
  the same DIFI/IVFC/DPFS partition as a save, no encryption of their own). File `00000001` is a VSXE filesystem (the
  SAVE filesystem's tables, no data) listing `/user/idb.dat`, `/user/idbt.dat`, `gamecoin.dat`, `ubll.lst`, `CFL_DB.dat`
  and others; a file's DIFF number is its file-table index + 1 (`idb.dat` 3, `idbt.dat` 4).
  - `idbt.dat`: u32 count, u32 0, then 512 slots of 16 bytes: u64 title id, u32 time, u32 0. One slot per title run,
    in first-run order (system apps repeat).
  - `idb.dat`: 512 entries of 0x36A0 bytes, one per `idbt.dat` slot: 0x20 bytes, the title's 16 SMDH title blocks
    (0x200 each: short name 0x80, long name 0x100, publisher 0x80, UTF-16; English is the second), then its icons.
    No `SMDH` magic and no title id inside: the slot number links them.
  - Here 194 slots: every played game is in it, cartridges, DS games (long name ends with a publisher line) and titles
    since deleted included. Only three homebrew tools (Checkpoint, PKSM, Luma Updater) are missing.
- Wrong-clock periods show up as entries dated 2011-01-01 (the reset date) or in the future. The importer reports
  them and doesn't send them (0.1 h here); a clock that went backwards credits nothing.

## Wii U: Daily Log

- Records per user and per title: total time, days played, first played date, day-by-day history.
- Data: the pdm system save, one folder per user. From memory about three files: per-title totals, a daily diary, and
  a session event log (probably capped). File names and layouts to confirm.
- Wii mode (vWii) is logged as one "Wii mode" entry, not per game. Its per-game detail is on the vWii Message Board
  with the same short window as the Wii.
- Nintendo Network closed April 2024: nothing online.
- **Plan (history):** run Aroma temporarily (browser or similar exploit, nothing permanent) → FTP plugin → copy the pdm
  folder to the Mac → parser and importer (`import:wiiu`). Decide whether to import other user profiles.
- **Plan (ongoing, optional):** Aroma started on every boot through the Health & Safety method (avoid full coldboot:
  brick risk) plus a small Aroma plugin that appends sessions (title ID, start, end) to the SD card on title launch and
  exit. Or just re-copy the pdm folder now and then, since it keeps building up.
- Back up OTP, SEEPROM and NAND first (the guide's first step).

## Switch 1

- Already in play-tracker: rough "played N hours or more" totals for 16 Switch 1 games (WP11 screenshot and video imports, no
  dates). Parental Controls (WP4) is linked to the Switch 2 only.
- **Play Activity screen (user page):** Switch 1 and Switch 2 seem to share the account's play data (the Switch 1 lists
  Mario Kart World), with each console showing its own copy, which may be older. Only about 20 games are shown, the most
  recently played. To get the "N hours or more" figure for an older game, just launch it so it comes back to the list
  (PLAN WP11, follow-up of 2026-12-23).
- **1. Nintendo data request:** reportedly includes Switch play records. PLAN already plans to import it under WP11
  ("when it arrives", not imported yet). Check it first: it may cover Switch 1 history with no hacking.
- **2. Ongoing:** if the Switch 1 is still played, link it to the same Parental Controls app. Check `NintendoParse`
  handles a second device.
- **3. Console (only if 1 has gaps):** the system pdm play log (launches and exits per user, with timestamps, probably
  capped; older data may survive only as totals). The existing homebrew app **NX Activity Log** reads it (check whether
  it exports to a file). Needs an unpatched early original Switch (RCM; check the serial) or a modchip. Avoid a ban: copy
  sysMMC to an offline emuMMC and run it there with no network.

## PS2 slim (modded) and PS1 memory cards

- No system playtime log on either console.
- **PS2 cards:** product code and title (`icon.sys`) per save; **created and last-modified timestamps per save folder**
  → rough first played / last saved per game. Timestamps come from the console clock (believed kept in Japan time
  internally, so adjust); may reset when saves are copied between cards.
- **PS1 cards:** product code and save title only; **no timestamps**.
- Play time only from the games' own save data (many RPGs store a counter; a few have well-known formats). Parse a
  chosen handful only. Some PS1 save titles show progress or time as text.
- **Getting in:** check which mod it is: an FMCB menu at boot with a given card in slot 1 (label that card), a modchip
  (burned discs boot directly), or a Swap Magic / patched disc. Check the model number underneath: very late SCPH-9000x
  can't run FMCB.
- **Dumping:** raw card images, not folder copies (to keep timestamps): Memory Card Annihilator from uLaunchELF to a
  small FAT32/MBR USB stick (16 GB or less), or `.psu` export from uLaunchELF as a fallback. Never run
  Install/Uninstall/Format; image the FMCB card too.
- **Network (slim has Ethernet built in):** ps2link on the PS2 + ps2client on the Mac. A small card-dump program built
  with the open PS2 SDK (Docker on the Mac) could write raw images straight to the Mac, driven from here once ps2link
  is running and its IP is known (fixed IP in `IPCONFIG.DAT` or DHCP). Some uLaunchELF builds have an FTP server
  (copies files, not raw images).
- **Importer:** `tools/import-ps2-cards` reading raw images, no packages, `--dry-run` with counts only, tested on a
  made-up image. Output: game list, platform `ps1`/`ps2`, first and last saved dates (a `total`-style import with
  `minutes: null`, like the Switch screenshot import); exact totals for games whose saves are parsed.
- **Ongoing (optional):** Open PS2 Loader over SMB: the file server sees which disc image is being read and when →
  real sessions with nothing on the PS2. OPL uses SMB1, which macOS can't serve → a small Samba container with SMB1.
  The server must be on while playing (the Mac; not the SHIELD). Real discs and internal HDD play leave no trace.

## Analogue Pocket

- Likely on the SD card: Analogue OS Library and played-games history for cartridges (play time unknown: maybe only
  dates and counts), Memories (save states and screenshots with timestamps and game), openFPGA core saves under
  `Saves/<platform>/` (the Pocket has an RTC, so file dates are meaningful if the clock was set). Cartridge saves stay on
  the cartridge.
- No network: copy and import, like the 3DS and Wii U.
- **First step:** mount the SD card on the Mac read-only (or set the lock switch), list and read the system and saves
  folders, and see what's there and what can be imported.

## Xbox 360

- play-tracker already gets 360 titles from Xbox Live (WP3): `lastTimePlayed` and achievement first/last unlock dates
  (`ach_dates`); no `MinutesPlayed`. Offline unlocks come back with no time (`earned_at` NULL).
- The console's profile (an STFS package with XDBF/GPD files) has per title last played, achievements and gamerscore,
  and **per achievement the unlock time the console recorded, believed to include offline unlocks**. No play time.
- Getting it: the dashboard's storage menu copies the profile to USB (no mod; signing in re-downloads it from Live if
  needed). The USB stick is in the 360's own format (FATX), so a small no-packages reader for FATX + STFS + GPD would be
  needed.
- Worth it only if much play was offline (fills `earned_at` gaps, maybe adds titles missing from Live's history).

## Wii (CFW installed): no-go

- System Menu posts daily Message Board entries per title with time played. Data in `cdb.vff` (current session in
  `play_rec.dat`). Only a recent window is kept; old entries are purged.
- USB loader / Homebrew Channel launches skip it unless the loader's "write playlog" option is on (USB Loader GX,
  WiiFlow).
- The only route to older history: old BootMii NAND backups (`nand.bin`) each hold the board as it was then.

## Suggested order

1. Switch 1: check the Nintendo data request (no hacking).
2. 3DS: spike, then app + importer.
3. Analogue Pocket: look at the SD card.
4. Wii U: temporary Aroma + FTP, then parser + importer.
5. PS2: get into uLaunchELF, image the cards, importer.
6. Xbox 360 and Wii: only if wanted.
