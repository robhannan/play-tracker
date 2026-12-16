# Playd

A personal diary of video game play across PS5, Switch 2, Xbox Series S, Mac and Steam Deck, built from each platform's
own records, plus exact session times where a device can tell. It runs on the NVIDIA SHIELD, with small helpers on the
Mac and the LG TV.

Not built yet: see [docs/PLAN.md](docs/PLAN.md) for the design and the work packages.

## Mac agent: install and the receiver token

    cd mac-agent && make install          # builds, signs ad hoc, installs the LaunchAgent
    tools/set-mac-agent-token             # first time: token from the SHIELD (debug build running; touches the SHIELD)
    tools/set-mac-agent-token --from-keychain   # no SHIELD: re-own the token already in the Keychain

The token is a Keychain item (service `play-tracker`, account `receiver.token`) that the agent creates itself
(`play-tracker-agent --store-token`, token on stdin), so only the agent can read it without a macOS prompt; it reads it once per start
and again only after a 401. An ad-hoc signature is tied to the exact binary, so **every rebuild needs the item re-owned**: `make install`
does that for you (`--from-keychain`, before the agent starts) and macOS may ask to allow the old item to be read and deleted, once.
`tools/restore` reads the token with `keychain.swift`, which is not on the item's list: it prompts once per run.

## Open the report over Tailscale

Connect the SHIELD and phone to the same tailnet with [MagicDNS](https://tailscale.com/docs/features/magicdns)
enabled. With the debug app installed and adb connected to the SHIELD, run this once from the Mac.

    tools/push-secret tailscale.host

At the hidden prompt, enter the SHIELD’s full machine name (for example, `shield.example.ts.net`).
Copy it from Tailscale and omit the scheme, port and path. Repeat if the machine name changes.

Open Playd on the SHIELD, choose **Show Tailscale link** and check the displayed hostname before scanning.
Bookmark the clean address after sign-in. The browser keeps separate sessions for the Tailscale name and
the local IP used by **Show phone link**. Keep both QR codes private because they contain the receiver token.

## Backup and restore

The SHIELD's observations (every play figure and every merge/split decision; they are the source of truth, the report is rebuilt from them)
are copied to the Mac. The Mac agent does it when the Mac wakes and when the agent starts, at most once a day, by reading the app's
`GET /v1/export` and appending to:

    ~/Library/Application Support/play-tracker/backup/observations.jsonl      (folder 0700, files 0600; state.json beside it)

One observation a line; it only grows. If the agent finds the SHIELD has been reinstalled (it no longer has the rows the backup ends with) it
renames the old file `observations-<date>.jsonl` and starts a new one; keep those files. The log is `~/Library/Logs/play-tracker-agent.log`
("backup: N new observation(s)"). Copy the `backup/` folder somewhere safe now and then (Time Machine covers it).

**Restore after a reinstall** (the new app must be running, with its debug token pushed to the Keychain as for the Mac agent, `tools/set-mac-agent-token`):

    tools/restore --dry-run          # reads the backup, says what would be sent, sends nothing
    tools/restore                    # sends it to the app; run it twice if you like, it stores each row once
    # with rotated files, oldest first, then the current one:
    tools/restore ~/Library/"Application Support"/play-tracker/backup/observations-*.jsonl ~/Library/"Application Support"/play-tracker/backup/observations.jsonl

The app rebuilds the report within a minute. Artwork and achievements are fetched again by the hourly job. The report's "use platform
art" and SteamGridDB pin choices are in the backup too (as observations) and are applied again by the app after a restore.

## Secrets on the SHIELD

Pushed with `tools/push-secret <key>` (value on stdin, never on a command line); the app stores them encrypted in its Keystore-backed store.

| Key | Holds |
|---|---|
| `steam.apikey` | Steam Web API key |
| `steamgriddb.apikey` | SteamGridDB API key (artwork) |
| `igdb.clientid`, `igdb.secret` | Twitch application client id and secret (dev.twitch.tv/console) for IGDB game details; without them the game pages simply have no "About" section |
| `igdb.token`, `igdb.token.expires` | made and renewed by the app itself (about 60 days), never pushed |
| `psn.npsso`, `xbox.openxbl`, `nintendo.session` | see docs/PLAN.md section 4.5 |

Game details come from [IGDB.com](https://www.igdb.com), used under its free non-commercial terms for this personal tracker; the pages credit IGDB.

