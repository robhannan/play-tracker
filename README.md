<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="brand/playd-on-dark.svg">
    <img src="brand/playd.svg" alt="Playd" height="72">
  </picture>
</h1>

**A self-hosted diary of your video game play** across PlayStation, Xbox, Nintendo Switch, Steam, the EA app and the
Mac. Playd reads each platform's own records every hour, turns them into dated play days, merges the same game across
platforms, and serves a report you open from your phone or computer. It only ever reads from your accounts, and
everything it collects stays on your own hardware.

[![rust](https://github.com/robhannan/play-tracker/actions/workflows/rust.yml/badge.svg)](https://github.com/robhannan/play-tracker/actions/workflows/rust.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<p align="center">
  <img src="docs/screenshots/readme/home.webp" alt="The Playd report's home page: the last game played, this week's playtime, totals and Continue Playing" width="800">
</p>

<p align="center">
  <img src="docs/screenshots/readme/game.webp" alt="A game page: artwork, playtime, trophies, rating and story completion" width="560">
  <img src="docs/screenshots/readme/library.webp" alt="The Library on a phone, with filters and completion badges" width="220">
</p>

## What it does

- **One history across platforms.** The same game played on Steam Deck, PC and Mac (or PS5 and Switch 2) counts once,
  with a playtime breakdown by platform. Merges made only by name are marked and can be split.
- **Home page**: this week's playtime against last week's, a heatmap of play days, per-platform charts, and **Continue
  Playing** and **Start Playing** shelves (your backlog, which you can reorder and add to from an IGDB search).
- **Library**: filter and sort by platform, genre, achievements, story status, release date and more.
- **Game pages**: playtime per platform, achievements per platform, an "About" section and artwork from IGDB and
  SteamGridDB, and your own rating and favourites.
- **Completion tracking**: Playd works out whether you reached a game's story ending from its achievements, and tracks
  100%, DLC campaigns and multi-campaign collections separately. You can correct any guess by hand.
- **Discover**: new releases, upcoming games, popular games and hidden gems for the platforms you own, with picks
  based on your ratings.
- **Year in review**: a yearly Replay of what you played.
- **Light on resources**: one short collect run an hour. On a SHIELD it stays within a 40 MB memory budget when idle,
  and it waits while something is playing audio.

## Supported platforms

| Platform | How Playd reads it | What you get |
|---|---|---|
| Steam (PC, Steam Deck) | Steam Web API key | Playtime and achievements, dated from the day tracking starts |
| PlayStation 5 and 4 | PSN sign-in (NPSSO) | Playtime and trophies; older play can be imported from Sony's GDPR data report |
| Xbox and Xbox PC | [OpenXBL](https://xbl.io) API key | Playtime and achievements |
| Nintendo Switch and Switch 2 | Nintendo Parental Controls sign-in | Daily play from the day the console was linked |
| EA app (PC) | EA sign-in | Lifetime PC playtime |
| Mac | The Playd Mac agent | Exact sessions, from macOS app events (no polling, no screen recording) |
| Android phone | The Playd phone app | Sessions on your phone |
| Nintendo 3DS | A homebrew uploader ([apps/3ds](apps/3ds)) | Daily play history from the console |

Steam, PlayStation and Xbox only give lifetime totals, so play from before you start shows as "before tracking" and
dated play begins on day one. Each source is optional and works on its own.

## Quick start (Docker)

Playd runs on any machine that stays on: a NAS, a Raspberry Pi 4 or newer, a small Linux server, or a Windows PC with
Docker Desktop. The image is about 12 MB and uses under 20 MB of memory when idle.

1. Copy [compose.yaml](compose.yaml) to the machine and start it:

       docker compose up -d

2. Make a one-time sign-in code, then open `http://<server-ip>:8473` and enter it:

       docker exec playd playd setup-code

3. Add your keys under **Settings → Accounts and keys**. Each card says what it needs, and Nintendo and EA have
   sign-in buttons there.

Further setup, including HTTPS, other devices, the Mac agent, backups and NAS folders, is in
[docs/DOCKER.md](docs/DOCKER.md).

## Other ways to run it

- **NVIDIA SHIELD**: Playd can also run as a small app on an NVIDIA SHIELD (Android TV) instead of in Docker, with a
  status screen on the TV. This means building it from source with the Android SDK and NDK; see
  [docs/SHIELD.md](docs/SHIELD.md).
- **Mac agent** ([mac-agent](mac-agent)): records exact Mac game sessions and keeps a daily backup of everything Playd
  has collected.
- **Phone app** ([android/phone](android/phone)): opens the report full screen and records Android play.
- **TV watcher** ([tv](tv)): for a rooted LG webOS TV. It asks Playd for an early collect run as soon as a console on
  one of the TV's inputs stops being used.

## Privacy and your accounts

- **Read-only.** Playd never writes to, posts to or changes any of your accounts.
- **Polite.** Unofficial APIs (PlayStation, Nintendo) get at most one request a second, and everything else is fetched
  at most once an hour.
- **Your data stays home.** Secrets are stored encrypted (Android Keystore on the SHIELD, a separate key volume in
  Docker, the Keychain on the Mac). They are never logged or put on a command line. The report needs a sign-in and
  makes no outside requests except for images from a short list of artwork hosts.
- **Backups you control.** Every raw observation is kept, the report is rebuilt from them, and the Mac agent copies
  them off the server daily.

## How it's built

All of the logic (collectors, database, the report web server and its pages) is Rust, in [rust/](rust). It is tested
on a Mac with `cargo test` and recorded golden suites ([rust/golden](rust/golden/README.md)). On top of it sit thin
shells: a Kotlin app with no third-party libraries for the SHIELD, a static binary for Docker, a Swift agent for the
Mac, and a Rust homebrew app for the 3DS. The design, contracts and a log of decisions are in
[docs/PLAN.md](docs/PLAN.md).

Not built yet: exact session times for consoles, worked out from when the TV shows each console's input.

## Contributing

This is a personal project, but issues and pull requests are welcome. Before sending a change, run what CI runs; the
list is in [CLAUDE.md](CLAUDE.md#before-every-commit-run-what-ci-runs).

## Licence and credits

Playd is released under the [MIT licence](LICENSE).

Game details come from [IGDB.com](https://www.igdb.com), used under its free non-commercial terms. Artwork comes from
[SteamGridDB](https://www.steamgriddb.com) and from each platform. Xbox data is read through
[OpenXBL](https://xbl.io).

Playd is not affiliated with or endorsed by Sony, Nintendo, Microsoft, Valve, Electronic Arts, NVIDIA or Apple. The
PlayStation and Nintendo integrations use unofficial APIs that may stop working at any time.
