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
- Data: the `ptm:play` service (play history event log: title launches and exits with timestamps, probably a fixed
  length) and the Activity Log app's own system save (likely holds the per-day and lifetime totals).
- Not logged: `.3dsx` apps started from the Homebrew Launcher. CIAs, forwarders and cartridges are logged.
- **Plan:** a small homebrew `.3dsx` app (C, devkitARM + libctru). Under Luma the Homebrew Launcher has access to all
  services. It reads `ptm:play` and copies the Activity Log save, and writes JSON/CSV to the SD card. A Mac tool
  (`tools/import-3ds`) imports it as `import:3ds`.
- Don't post straight from the 3DS to the receiver: it would put the bearer token on the SD card. Only reconsider if
  the receiver gains device pairing with a limited token.
- **First spike:** GodMode9 NAND backup → tiny app copies the raw `ptm:play` history and the Activity Log save to the SD
  card → compare with the Activity Log screen to find where the full history lives.
- Ongoing: rerun the app now and then; dedupe on (title, date). A background Luma module is possible but not needed.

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

- Already in play-tracker: rough "played N hours or more" totals for 12 Switch 1 games (WP11 screenshot import, no
  dates). Parental Controls (WP4) is linked to the Switch 2 only.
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
