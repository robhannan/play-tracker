<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="brand/playd-on-dark.svg">
    <img src="brand/playd.svg" alt="Playd" height="72">
  </picture>
</h1>

A personal diary of video game play across PS5 and PS4, Switch and Switch 2, Xbox Series S, Steam (Steam Deck and PC) and
the Mac, built from each platform's own records, plus exact session times where a device can tell. It runs on an NVIDIA
SHIELD (a small Kotlin app over Playd's Rust core, with no third-party Android libraries) and serves a report web page on
your home network; a Swift agent on the Mac records Mac sessions and keeps a backup. Everything is read-only against your
accounts and stays on your own devices. It also runs in Docker on any always-on home machine; see
[Run it on a home server](#run-it-on-a-home-server-docker).

The design, contracts and a log of what was built and verified are in [docs/PLAN.md](docs/PLAN.md).

## What it does

- **Collects hourly** from Steam (Web API), PlayStation (played games and trophies), Xbox (via OpenXBL), the EA app
  (lifetime PC playtime), Nintendo (Parental Controls daily play) and the Mac agent (exact sessions). Totals become dated play days; the same game on
  several platforms is merged (name matches are tagged "merged by name" and can be split).
- **Report page** on port 8473, opened from a phone or the Mac: this week, a heatmap of play days, hero banner,
  per-platform charts, and a Games list with filter and sort (platform, genre, achievements, story, release date and so on).
- **Discover** (the compass between Home and Games) shows new releases, upcoming games, popular games and hidden gems
  for your platforms. Rate games or mark favourites for personalised picks. Open a game to add it to Start Playing
  or choose **Not interested**. Restore dismissed titles from the **Not interested** button at the bottom of Discover. The SHIELD refreshes the catalogue
  daily using IGDB. Weekly and monthly chart changes appear once enough daily visit rankings have been collected.
- **Start Playing** lets you use **+ Add** to search IGDB by title and choose a game by cover and release year, even before
  you’ve played it. Search sends the title
  through the SHIELD to IGDB only when you submit it.
  Drag a poster with a mouse or use the dotted handle on a touchscreen to reorder games. With the handle focused,
  use the left and right arrow keys. The SHIELD saves your order across devices. New games appear first.
  Tap a poster to open game details. For games outside your library, the SHIELD fetches missing details from IGDB
  and, when SteamGridDB is configured, a poster, logo and backdrop on the same visit.
  It caches them without adding play history.
  Saved games stay on the list until you choose **Drop**. Add them again at any time.
- **Continue Playing** shows played games, most recently played first. Swipe the cards or use the arrows
  to see more games. Dropped games are hidden. Games with unknown dates appear last.
  Each card shows a heart for favourites and a star with your rating when set on the SHIELD.
  Choose **Drop** in the card’s three-dot menu. Dropping a game
  from either list leaves the other list, play history and stats intact.
- **Game pages** with an "About" section from IGDB, playtime per platform, and achievement lists per platform
  with a "🏆 100%" chip when everything is earned. For covers Playd prefers SteamGridDB, then platform images.
  Android games can also use IGDB covers. If artwork is still missing, the paired phone supplies its installed
  game icon. The SHIELD caches these icons locally and serves them only to signed-in report viewers.
- **Hide game** near the bottom of a game page excludes all its linked source IDs from the report, including future
  syncs. Open **Hidden games** below the Games list and choose **Restore** to bring back the full history.
- **Story completion**: from the achievements and IGDB data the app guesses whether a game's story ending was reached
  ("✓ Completed" chip, a Story section with the ending achievements and their icons, grouped by platform). You can pin or
  override it under **Advanced** on the game page.
- **Achievement progress** uses unlock counts including DLC, with Gamerscore as a fallback when Xbox omits the
  total count. PlayStation and Xbox can show a separate **✓ Base game** badge while add-ons remain.
  The story picker hides identified add-ons by default.
- **Collections** show campaign progress in the Games list and a checklist with individual dates on the game page.
  Under **Edit story completion**, select one ending per campaign, choose **All are required (collections)** and
  name each campaign. Enable extra trophy groups if an included game has its own group. The collection counts as
  completed when every campaign is finished. Its 100% trophy still depends on achievement progress or a manual mark.
- **DLC campaigns** are tracked separately from the story and 100%: the Games list shows `1/2 DLC` and the game page a
  checklist with dates. Endings such as "Complete the Arrival campaign" are found automatically (IGDB add-on names only
  help spell and suggest them). Under **DLC campaigns** on the game page you can track one from the Story picker, mark it
  finished or not by hand, or remove a false match.
- **Manual 100%** — Open a game’s menu, choose **Edit 100% completion**, then **Mark as 100%**. This adds a trophy
  even on Switch. Removing the manual mark leaves story dates and platform achievements intact.
- **Backup and restore**: observations are the source of truth; the Mac agent copies them to the Mac daily and
  `tools/restore` puts them back after a reinstall.
- **Gentle on the SHIELD**: one short hourly job, no polling, a 40 MB memory budget when idle, and it waits (up to 8 times,
  15 minutes each) while an app is playing audio.

Not built: the TV console-on watcher (WP6) and the console sessions that depend on it (WP8); see
[docs/PLAN.md](docs/PLAN.md) section 6.

## Run it on a home server (Docker)

Instead of a SHIELD, Playd can run in Docker on any machine that stays on: a NAS, a Raspberry Pi 4 or newer (64-bit OS),
a small Linux server, or a Windows PC with Docker Desktop. The image (`ghcr.io/robhannan/playd`, for `amd64` and `arm64`)
is the same Rust collector, report and receiver as the SHIELD app: one static program of about 12 MB that uses under
20 MB of memory when idle.
The [installation guide](#installation-guide) below is for the SHIELD; the Mac agent and the API keys work the same way
for both.

### Start it

Copy [compose.yaml](compose.yaml) (and the [docker](docker) folder if you want HTTPS) to the machine, then:

    docker compose up -d

The report is on port 8473 (`http://<server-ip>:8473`). Two named volumes hold the state: `data` (the database, icons
and the encrypted secrets) and `keys` (the key that encrypts the secrets, kept apart so a copy of `data` alone gives
away no secrets). The container runs as user 10001 and is limited to 128 MB of memory. Days and weeks are
counted in the time zone set in **Settings → This server → Time zone**, or, until you set one there, the container's
`TZ` (UTC unless you uncomment the `environment` and `TZ` lines in `compose.yaml`). Changing it rebuilds every play day
from the stored observations, which takes a moment. Set `PLAYD_URL` in `environment` too, to the address
people open the report at (like `http://192.168.1.20:8473`; several, separated by spaces, if you also use an HTTPS one):
inside a container Playd can't see the machine's own address, so without it the codes in Settings use the address
your browser opened Settings at.

### Sign in

Browsers need a sign-in before they see the report. Make a one-time code and type it on the sign-in page:

    docker exec playd playd setup-code

The code is good for 15 minutes and one sign-in, and only its hash is stored. After the first sign-in, add other
browsers from **Settings → This server → Sign in another device**: it shows a new code and a QR code that opens the
sign-in page with the code filled in. `docker exec playd playd token` prints the token the Mac agent and the tools use.

**Settings → This server** also shows the address, the last and next collect run, the database's size and the recent
log, which is what the SHIELD shows on the TV.

### Keys

Set them in the report's **Settings → Accounts and keys**, as on the SHIELD (the [secrets table](#6-secrets) says where
each one comes from), or from the server's shell, with the value on stdin so it never appears on a command line:

    docker exec -it playd playd secret set steam.apikey           # asks for the value without echoing it
    docker exec -i playd playd secret set psn.npsso < npsso.txt   # or from a file or a pipe
    docker exec playd playd secret list                           # names only, never values

Keys: `steam.id`, `steam.apikey`, `psn.npsso`, `xbox.openxbl`, `igdb.clientid`, `igdb.secret`, `steamgriddb.apikey`.
Nintendo and EA sign in from Settings. `playd help` lists every command.

To supply the encryption key yourself (for example from a password manager), save it as `playd_key` next to `compose.yaml`
(`openssl rand -base64 32 > playd_key`, readable by user 10001) and uncomment the two `secrets` blocks in `compose.yaml`; Playd then uses `/run/secrets/playd_key` instead
of making `/keys/playd.key`. Never put a key in an environment variable: `docker inspect` shows those.

### Mac agent

Install the agent as in [step 9](#9-mac-agent-exact-sessions-for-mac-games-and-the-backup), point `receiver_url` in
`~/Library/Application Support/play-tracker/config.json` at `http://<server-ip>:8473`, and give it the token over a pipe:

    ssh <server> docker exec playd playd token \
      | "$HOME/Library/Application Support/play-tracker/bin/play-tracker-agent" --store-token

The tools in `tools/` take the server's address from `PLAY_TRACKER_RECEIVER`.

### Phone app

Install the Playd phone app and open it once, then choose **Settings → This server → Pair a phone** in the report
and scan the QR code with the phone's camera. The phone app talks plain HTTP to a home network address, so the
code uses the first `http://<private address>:<port>` in `PLAYD_URL` (or the address the browser used) and, when
the Tailscale name is set in Settings, that name too. It holds the phone's own token, not the receiver token.

### HTTPS (to install the report as an app)

Browsers install the report as an app only over HTTPS. Two ways, neither of which changes Playd:

- **Tailscale** (simplest): with Tailscale on the server, `tailscale serve --bg 8473` serves the report at
  `https://<machine>.<tailnet>.ts.net` with a real certificate, reachable from your own devices anywhere.
- **Caddy**: `PLAYD_HOST=playd.example.com docker compose --profile https up -d` adds a Caddy proxy on port 443 using
  [docker/Caddyfile](docker/Caddyfile). With a name only your home network knows, Caddy makes its own certificate
  authority; copy its root certificate out and trust it on each device:

      docker compose cp caddy:/data/caddy/pki/authorities/local/root.crt playd-root.crt

  With a real domain pointing at the server, delete the `tls internal` line and Caddy gets a public certificate.

### Windows (Docker Desktop)

Install Docker Desktop with the WSL 2 backend, then run `docker compose up -d` in the folder with `compose.yaml`. In
Docker Desktop's settings turn on **Start Docker Desktop when you sign in**, and allow the firewall prompt for private
networks so phones can reach port 8473. Set Windows not to sleep while plugged in, or the hourly run stops.

### NAS and bind mounts

If your NAS prefers folders to named volumes, replace `data:/data` and `keys:/keys` with two folders and give them to
the container's user first: `chown -R 10001:10001 /path/to/playd-data /path/to/playd-keys`.

### Update and back up

    docker compose pull && docker compose up -d

The database lives in the `data` volume. Back it up with the Mac agent (as on the SHIELD), or copy the volume:

    docker run --rm -v playd_data:/data -v "$PWD":/backup alpine tar czf /backup/playd-data.tgz -C /data .

Losing `keys` loses only the stored secrets (set them again); losing `data` loses the database (restore it with
`tools/restore`).

### Image tags and building it yourself

`latest` follows `main`; a release tag `v1.2.3` is also published as `1.2.3`, and every published commit as
`sha-<short commit>` (and `rust-<short commit>`). To stay on one version, put its tag in place of `:latest` in
`compose.yaml`. `docker compose build` builds the image from this checkout instead (`docker/rust/Dockerfile`; it
cross-compiles with zig, so it takes a few minutes the first time).

The image replaced an earlier Kotlin one (WP16 in [docs/PLAN.md](docs/PLAN.md)) with the same user, volumes, port and
commands, and opens the database and secrets that one left in the volumes: `docker compose pull && docker compose up -d`
is the whole move. Back up the `data` volume first (above).

## Installation guide

You need a Mac, an NVIDIA SHIELD on the same network, and the accounts you want to track. Allow an evening; most of it is
fetching API keys. Placeholders used below: `<shield-ip>` (the SHIELD's address on your network),
`<your-steam-id-64>`, `shield.example.ts.net` (the SHIELD's Tailscale name).

### 1. Prerequisites

| Needed | Why | Notes |
|---|---|---|
| JDK 17 or newer | Gradle and the Android build | The code targets Java 17. |
| Android SDK with **platform 36** | `compileSdk`/`targetSdk` are 36, `minSdk` 28 | Point to it with `ANDROID_HOME` or `sdk.dir=` in `android/local.properties`. Android Studio's command-line tools are enough. |
| `adb` on your PATH | Install, secrets, token, log | The SHIELD runs Android TV 11. |
| Gradle | none to install | The wrapper (Gradle 9.9.1, Android Gradle Plugin 9.5.1, Kotlin 2.4.21) downloads itself. |
| Rust (rustup) with the `aarch64-linux-android` target, and the Android **NDK 30.0.16248370** | The SHIELD app's logic, receiver and database are the Rust library `rust/crates/playd-android` (`libplayd_android.so` in the APK) | `rustup` installs the pinned toolchain from `rust/rust-toolchain.toml` by itself; then `rustup target add aarch64-linux-android` (in `rust/`). The NDK: `sdkmanager "ndk;30.0.16248370"` (or let Gradle install it). Node and npm compile the report's scripts (`rust/crates/playd-core/web`) into the library. |
| Node 26 | `tools/*.ts` run directly with `node file.ts` (type stripping, no npm packages, no build step) | `tools/story-coverage` also uses `node:sqlite`. |
| Xcode Command Line Tools (Swift 6, macOS 14 or newer) | Builds the Mac agent; `tools/keychain.swift` | `xcode-select --install` |
| `sqlite3`, `curl` | Only for `tools/perf-check` and your own checks | Both ship with macOS. |
| Tailscale (optional) | Open the report away from home | See "Open the report over Tailscale". |

On the SHIELD: turn on Developer options, then **Network debugging** (adb over the network, port 5555), and give the
SHIELD a fixed address (a DHCP reservation on your router). Then from the Mac:

    adb connect <shield-ip>:5555
    export ANDROID_SERIAL=<shield-ip>:5555     # so adb and the tools pick the right device

The tools below (`get-receiver-token`, `open-report`, `perf-check`) all use `ANDROID_SERIAL`; `open-report` also reads the
host from it. The SHIELD asks you to accept the Mac's key the first time.

### 2. Get the code

    git clone <this repo> play-tracker && cd play-tracker

### 3. Build properties (do not skip)

Only one Gradle property is needed, and without it the build succeeds but **Steam collection is silently off**:

| Property | Holds | Where |
|---|---|---|
| `playtracker.steamId` | Your 64-bit Steam ID, 17 digits (`<your-steam-id-64>`). Not a secret, but personal, so it is never in the repo | `android/local.properties` (gitignored) or `~/.gradle/gradle.properties` |

    echo 'playtracker.steamId=<your-steam-id-64>' >> android/local.properties

Your Steam profile's **Game details** must be set to Public, or the API returns no games. The report colours and the brand
SVGs are read from `android/app/src/main/res/values*/colors.xml` and `brand/` at build time (by `rust/crates/playd-core/build.rs`): nothing to configure.

### 4. Build and install

    cd android
    ./gradlew assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Playd is a debug build on purpose: `tools/get-receiver-token` and `tools/open-report` rely on a debug-only export of the
receiver token. The build runs cargo for the Rust library first (`:app:cargoAndroid`; about a second when nothing changed). Run the
unit tests (on the Mac, no device) with `./gradlew --console=plain -q testDebugUnitTest` and, in `rust/`, `cargo test` and the
recorded suites `python3 golden/api/run.py` and `python3 golden/host/run.py` (see [rust/golden/README.md](rust/golden/README.md), also
for changing what they expect). The SHIELD library's own tests are `cargo test -p playd-android`; `crates/playd-android/jvm-check/run.sh`
checks its JNI layer on a JVM.

Open **Playd** once from the SHIELD's launcher (or `adb shell am start -n io.github.robhannan.playtracker/.android.MainActivity`).
That starts the receiver (a foreground service) and schedules the hourly job. After a reboot or an update both start on
their own.

### 5. Doze allowlist (once per install)

The SHIELD goes into deep doze when idle, which holds the hourly job back for hours. Put the app on the user allowlist:

    adb shell dumpsys deviceidle whitelist +io.github.robhannan.playtracker

It survives reboots and `adb install -r`, but not an uninstall. Check it with
`adb shell dumpsys deviceidle whitelist | grep playtracker`.

### 6. Secrets

The easiest way to set them is the report's **Settings → Accounts and keys**: one card per integration with its status, the plain values
(Steam ID, IGDB client ID, Tailscale name) filled in, and each secret shown only by its last four characters. Type a new value and press Save;
Nintendo and EA have their sign-in buttons there too. Alternatively, secrets are pushed from the Mac with `tools/push-secret <key>`. It asks for the value without echoing it, sends it over
adb's stdin (never on a command line) into the app's inbox, and the app encrypts it into its Keystore-backed store the next
time it starts or runs (opening the app does it at once). Push only what you want; each source works alone.

| Key | Needed for | Where to get it |
|---|---|---|
| `steam.apikey` | Steam | steamcommunity.com/dev/apikey (any domain name) |
| `steamgriddb.apikey` | Primary artwork source | steamgriddb.com, Profile, Preferences, API |
| `igdb.clientid`, `igdb.secret` | Discover, the "About" section, genre filter and fallback Android covers | A Twitch application at dev.twitch.tv/console (client credentials); push the client id and the secret as two keys |
| `psn.npsso` | PlayStation | Sign in at playstation.com, then open `https://ca.account.sony.com/api/v1/ssocookie` and copy the `npsso` value |
| `xbox.openxbl` | Xbox | Sign in at xbl.io with your Xbox account and create an API key |
| `ea.session` | EA app | Not pushed by hand: in the Playd phone app open the report's Settings and choose **Sign in to EA** under Accounts (the phone sends the sign-in to the SHIELD). On the Mac, `swift tools/auth-ea.swift` does the same and also keeps a copy in the Keychain. The EA source runs only once this is on the SHIELD |
| `nintendo.session` | Nintendo | Not pushed by hand: run `node tools/auth-nintendo.ts start`, sign in at the printed address, then pipe the "Select this account" link into `node tools/auth-nintendo.ts finish` (it keeps the session token in the Keychain and pushes it for you) |
| `tailscale.host` | The "Show Tailscale link" button | Your SHIELD's full Tailscale name, for example `shield.example.ts.net` (four labels, ending `.ts.net`) |

    tools/push-secret steam.apikey
    tools/push-secret xbox.openxbl        # and so on for each key you have

Made by the app, never pushed: `receiver.token` (a random token made on first start; see below), `psn.refresh` (PSN's
rotating refresh token) and `igdb.token`, `igdb.token.expires` (the IGDB access token, renewed about every 60 days). A
recap with the details is in [docs/PLAN.md](docs/PLAN.md) section 4.5, and the flows for PSN, Xbox and Nintendo are in
section 8 under WP2, WP3 and WP4. Game details come from [IGDB.com](https://www.igdb.com), used under its free
non-commercial terms for this personal tracker; the pages credit IGDB.

### 7. First run and health

    curl http://<shield-ip>:8473/v1/health        # {"ok":true}

The first hourly run fetches every source (there is no history: Steam, PSN and Xbox give lifetime totals, so earlier play
appears as "before tracking" and dated play starts from now; Nintendo gives daily history from the day the console was
linked). To see it sooner, wait for the job or force one (forced runs can shift the hourly schedule, so do not repeat
them):

    adb shell cmd jobscheduler run -f io.github.robhannan.playtracker 1

The TV status screen (the Playd app) lists each source's last run, the next job time and recent log lines.

### 8. Open the report

- **Phone:** in Playd on the TV choose **Show phone link** and scan the QR code (60 seconds, the screen is marked secure so it
  cannot be captured). The link carries the receiver token, answers with a cookie and redirects to a clean address, so
  bookmark that. Keep the QR code private.
- **Mac:** `tools/open-report` (debug build and `ANDROID_SERIAL` set). It reads the token once, opens the browser signed in,
  and deletes the temporary files; the token is never on a command line.
- **Away from home (Tailscale):** see the next section.

#### Open the report over Tailscale

Connect the SHIELD and phone to the same tailnet with [MagicDNS](https://tailscale.com/docs/features/magicdns)
enabled. With the debug app installed and adb connected to the SHIELD, run this once from the Mac.

    tools/push-secret tailscale.host

At the hidden prompt, enter the SHIELD's full machine name (for example, `shield.example.ts.net`).
Copy it from Tailscale and omit the scheme, port and path. Repeat if the machine name changes.

Open Playd on the SHIELD, choose **Show Tailscale link** and check the displayed hostname before scanning.
Bookmark the clean address after sign-in. The browser keeps separate sessions for the Tailscale name and
the local IP used by **Show phone link**. Keep both QR codes private because they contain the receiver token.

#### Install the report as an app

The report has a web app manifest, but the receiver serves plain HTTP. Chrome-based browsers install web apps only
from HTTPS, so on the phone they offer only a shortcut. To install it on one phone, open `chrome://flags` (`vivaldi://flags`
in Vivaldi), turn on **Insecure origins treated as secure**, add the exact origin you use (for example
`http://shield.example.ts.net:8473`) and relaunch the browser. Then choose **Install** from the browser menu. The installed app
shares the browser's sign-in. Browsers other than Chrome install a shortcut, which Android marks with a small badge
of the browser.

If the phone app is installed (`android/phone`), its **Playd** icon opens the report full screen with no flag and no browser
badge (long-press it for **Phone tracking**: status, game lists and pairing). It signs in with the phone app's pairing (**Pair Android phone** on the TV), so
there is nothing to scan or paste; pair with the Tailscale name included and it works away from home too.

### 9. Mac agent (exact sessions for Mac games, and the backup)

The agent is a launchd LaunchAgent that listens to macOS app events (no polling, no Screen Recording or Accessibility
permission). It sends sessions to the SHIELD and pulls the daily backup.

    cd mac-agent && make install          # builds, signs ad hoc, installs and starts the LaunchAgent
    cd .. && tools/set-mac-agent-token    # first time: reads the token from the SHIELD (debug build running; touches the SHIELD)

The agent's default receiver address is a fixed LAN address that will not be yours, so tell it where the SHIELD is. Create
`~/Library/Application Support/play-tracker/config.json` (every field is optional):

    { "receiver_url": "http://<shield-ip>:8473",
      "allow": ["Some Game Name", "com.example.SomeGame", "/Applications/Games/"],
      "deny":  ["com.example.NotAGame"] }

`allow` and `deny` match an app by bundle id, display name or (starting with `/`) path prefix. Apps in the Games category
and games inside a Steam library are detected without any entry. Restart it with
`launchctl kickstart -k gui/$(id -u)/io.github.robhannan.play-tracker`. macOS asks once to let it reach the local network:
allow it.

The token is a Keychain item (service `play-tracker`, account `receiver.token`) that the agent creates itself
(`play-tracker-agent --store-token`, token on stdin), so only the agent can read it without a macOS prompt; it reads it once
per start and again only after a 401. An ad-hoc signature is tied to the exact binary, so **every rebuild needs the item
re-owned**: `make install` does that for you (`tools/set-mac-agent-token --from-keychain`, before the agent starts) and macOS
may ask to allow the old item to be read and deleted, once. To re-own it with no SHIELD:

    tools/set-mac-agent-token --from-keychain

`make uninstall` stops the agent and removes the binary and LaunchAgent (spool, config and backups stay); `make purge` also
deletes those and the Keychain token. The agent's log is `~/Library/Logs/play-tracker-agent.log`. Mac tests: `make test`.

### 10. Backfill from data exports (optional)

Platform APIs only report totals from the day tracking starts, so older play can be imported once. Both importers send to
the SHIELD with the token from the Keychain (`tools/keychain.swift`); set `PLAY_TRACKER_RECEIVER` to
`http://<shield-ip>:8473` first (the default is a fixed address that will not be yours). Each has `--dry-run` and is safe
to run twice.

- `tools/import-psn-gdpr FILE.xlsx` reads the "Gameplay Online" sheet of Sony's GDPR data report as dated daily play.
- `node tools/import-play-activity.ts FILE.csv` imports the Switch's "Play Activity" screen as lower-bound lifetime totals.
  The CSV (`title,hours_at_least,platform`) is made by hand, so see the header of the script for its format.

## Backup and restore

The SHIELD's observations (every play figure and every merge/split decision; they are the source of truth, the report is
rebuilt from them) are copied to the Mac. The Mac agent does it when the Mac wakes and when the agent starts, at most once a
day, by reading the app's `GET /v1/export` and appending to:

    ~/Library/Application Support/play-tracker/backup/observations.jsonl      (folder 0700, files 0600; state.json beside it)

One observation a line; it only grows. If the agent finds the SHIELD has been reinstalled (it no longer has the rows the
backup ends with) it renames the old file `observations-<date>.jsonl` and starts a new one; keep those files. The log is
`~/Library/Logs/play-tracker-agent.log` ("backup: N new observation(s)"). Copy the `backup/` folder somewhere safe now and
then (Time Machine covers it).

**Restore after a reinstall or a new SHIELD:** install, push the secrets, open the app, then re-own the receiver token in
the Mac Keychain (`tools/set-mac-agent-token`, because a new install has a new token), set `PLAY_TRACKER_RECEIVER` to
`http://<shield-ip>:8473`, and run:

    tools/restore --dry-run          # reads the backup, says what would be sent, sends nothing
    tools/restore                    # sends it to the app; run it twice if you like, it stores each row once
    # with rotated files, oldest first, then the current one:
    tools/restore ~/Library/"Application Support"/play-tracker/backup/observations-*.jsonl ~/Library/"Application Support"/play-tracker/backup/observations.jsonl

The app rebuilds the report within a minute. Artwork, IGDB details and achievements are fetched again by the hourly job (the
first fill spreads over a few runs). The report's "use platform art" and SteamGridDB pin choices, IGDB pins and story
decisions are in the backup too and are applied again after a restore. `tools/restore` reads the token with
`keychain.swift`, which is not on the item's access list: it prompts once per run.

## Updating

Rebuild and install over the top; the database, secrets and allowlist survive `install -r`:

    cd android && ./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk

The receiver and job restart by themselves and the database migrates at start. The first install of a build with the Rust
library (WP16 R8) opens the Kotlin app's `databases/play.db` in place: same file, schema and secrets, nothing to move. Do not reinstall in the middle of a
source run if you can avoid it (the status screen shows the last run). `adb uninstall` deletes the database, secrets and
the allowlist entry: restore from backup afterwards. After rebuilding the Mac agent, `make install` re-owns the token.

## Secrets on the SHIELD

Pushed with `tools/push-secret <key>` (value on stdin, never on a command line); the app stores them encrypted in its
Keystore-backed store.

| Key | Holds |
|---|---|
| `steam.apikey` | Steam Web API key |
| `steamgriddb.apikey` | SteamGridDB API key (artwork) |
| `igdb.clientid`, `igdb.secret` | Twitch application client id and secret (dev.twitch.tv/console) for IGDB game details; without them the game pages simply have no "About" section |
| `psn.npsso` | PlayStation NPSSO value |
| `xbox.openxbl` | OpenXBL API key |
| `nintendo.session` | Nintendo Account session token for Parental Controls, pushed by `tools/auth-nintendo.ts finish` |
| `tailscale.host` | The SHIELD's Tailscale machine name, for the Tailscale QR link |
| `igdb.token`, `igdb.token.expires` | made and renewed by the app itself (about 60 days), never pushed |
| `psn.refresh` | PSN refresh token, made and rotated by the app, never pushed |
| `receiver.token` | made by the app on first start; read once with `tools/get-receiver-token` (debug build) into the Mac Keychain |

## Troubleshooting

- **The log:** `adb exec-out run-as io.github.robhannan.playtracker tail -n 80 files/log.txt` (256 KB, then rotated to
  `log.old.txt`). It never holds secrets. The same lines show at the bottom of the TV status screen.
- **A source needs attention:** the report's Sources section and the status screen show each source's last error with the
  fix, such as "PSN needs a new NPSSO" (push a fresh `psn.npsso`), "Nintendo needs a new sign-in" (run
  `tools/auth-nintendo.ts` again), "OpenXBL key rejected" (new `xbox.openxbl`), or "`xxx.yyy` not set" (push that key).
- **No Steam games at all:** the build has an empty Steam ID. Set `playtracker.steamId` (step 3), rebuild and reinstall.
  The error reads "steam id not set". Also check the profile's Game details are Public.
- **The report does not load or `/v1/health` fails:** open Playd on the TV once (it restarts the receiver) and check the
  SHIELD's address has not changed. Nothing is listening until the app has been opened after an install.
- **Runs are late or missing:** check the doze allowlist (step 5), and the log: "audio playing: deferred 15 min (n/8)" means
  an app was actually playing audio. After 8 deferrals the run goes ahead anyway. An app that only holds the audio output
  open (Kodi's "keep audio device alive") does not count: the log says "audio output open but no app playing … not deferring".
- **401 from the Mac agent or tools:** the Keychain token is out of date after a reinstall; run
  `tools/set-mac-agent-token`.
- **Debug flags (debug builds only):** an empty file in the app's `files/` folder changes one thing, for example
  `adb shell "run-as io.github.robhannan.playtracker touch files/debug-ignore-audio"` lets a forced run go ahead during
  playback. The others are `debug-force-psn` (fetch PSN now, once), `debug-force-derive` (rebuild the derived tables once) and
  `debug-fake-source` (a dummy source). Remove one with `rm`.
- **Performance check:** `tools/perf-check [--cpu-secs N]` prints memory, job timing, wake locks, network and database size
  for the app (numbers only).

## Tools

All run from the repo root, on the Mac. Those marked (device) use adb or the receiver and so touch the SHIELD.

| Tool | What it does |
|---|---|
| `tools/push-secret <key>` (device) | Pushes one secret from stdin into the app's inbox |
| `tools/get-receiver-token --out FILE` or `--stdout` (device) | One-shot read of the receiver token from a debug build; used by the next two |
| `tools/set-mac-agent-token [--from-keychain]` (device unless `--from-keychain`) | Stores the receiver token in the Keychain as an item owned by the Mac agent |
| `tools/open-report` (device) | Opens the report in the Mac's browser, signed in; needs `ANDROID_SERIAL` or `PLAY_TRACKER_HOST` |
| `tools/restore [FILE...] [--dry-run]` (device) | Sends the Mac's backup to the app after a reinstall |
| `tools/story-pin FILE.json [--dry-run]` (device) | Stores story-ending decisions (pick the ending achievement, no story, finished by hand) from a JSON file; the format is in the script header. Keep the file out of the repo |
| `tools/story-coverage <play.db>` | Offline: measures the story classifier on a database pulled from the SHIELD; runs Gradle; prints to the terminal only |
| `tools/import-psn-gdpr FILE.xlsx [--dry-run] [--date YYYY-MM-DD]` (device) | Imports Sony's GDPR data report |
| `node tools/import-play-activity.ts FILE.csv [--name N] [--date D] [--dry-run]` (device) | Imports the Switch's Play Activity as lifetime totals |
| `node tools/auth-nintendo.ts start` / `finish` | Nintendo Account sign-in; pushes `nintendo.session` |
| `tools/perf-check [--cpu-secs N]` (device) | Reads the SHIELD's performance figures |
| `swift tools/keychain.swift set\|get\|delete <account>` | Mac Keychain helper (service `play-tracker`) used by the others |
| `node tools/psn-spike.ts` | The original PSN sign-in experiment, kept for reference |

The tools that talk to the receiver use `PLAY_TRACKER_RECEIVER` (a base URL such as `http://<shield-ip>:8473`) and read the
token from the Keychain; they never print it. Tests: `node --test tools/import-psn-gdpr.test.ts tools/story-pin.test.ts`.

## Rules the project keeps

Sources are read-only; unofficial APIs (PSN, Nintendo) get at most one request a second; secrets live only in the app's
Keystore-encrypted store and the Mac Keychain; the report makes no external requests except images from an allow-listed
set of hosts.
