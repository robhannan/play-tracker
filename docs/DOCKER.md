# Run Playd in Docker

Playd runs in Docker on any machine that stays on: a NAS, a Raspberry Pi 4 or newer (64-bit OS), a small Linux server,
or a Windows PC with Docker Desktop. The image (`ghcr.io/robhannan/playd`, for `amd64` and `arm64`) is the same Rust
collector, report and receiver as the SHIELD app: one static program of about 12 MB that uses under 20 MB of memory
when idle. The Mac agent and the API keys work the same way as on the [SHIELD](SHIELD.md).

## Start it

Copy [compose.yaml](../compose.yaml) (and the [docker](../docker) folder if you want HTTPS) to the machine, then:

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

## Sign in

Browsers need a sign-in before they see the report. Make a one-time code and type it on the sign-in page:

    docker exec playd playd setup-code

The code is good for 15 minutes and one sign-in, and only its hash is stored. After the first sign-in, add other
browsers from **Settings → This server → Sign in another device**: it shows a new code and a QR code that opens the
sign-in page with the code filled in. `docker exec playd playd token` prints the token the Mac agent and the tools use.

**Settings → This server** also shows the address, the last and next collect run, the database's size and the recent
log, which is what the SHIELD shows on the TV.

## Keys

Set them in the report's **Settings → Accounts and keys**, as on the SHIELD (the [secrets table](SHIELD.md#6-secrets) says where
each one comes from), or from the server's shell, with the value on stdin so it never appears on a command line:

    docker exec -it playd playd secret set steam.apikey           # asks for the value without echoing it
    docker exec -i playd playd secret set psn.npsso < npsso.txt   # or from a file or a pipe
    docker exec playd playd secret list                           # names only, never values

Keys: `steam.id`, `steam.apikey`, `psn.npsso`, `xbox.openxbl`, `igdb.clientid`, `igdb.secret`, `steamgriddb.apikey`.
Nintendo and EA sign in from Settings. `playd help` lists every command.

To supply the encryption key yourself (for example from a password manager), save it as `playd_key` next to `compose.yaml`
(`openssl rand -base64 32 > playd_key`, readable by user 10001) and uncomment the two `secrets` blocks in `compose.yaml`; Playd then uses `/run/secrets/playd_key` instead
of making `/keys/playd.key`. Never put a key in an environment variable: `docker inspect` shows those.

## Mac agent

Install the agent as in [step 9 of the SHIELD guide](SHIELD.md#9-mac-agent-exact-sessions-for-mac-games-and-the-backup), point `receiver_url` in
`~/Library/Application Support/play-tracker/config.json` at `http://<server-ip>:8473`, and give it the token over a pipe:

    ssh <server> docker exec playd playd token \
      | "$HOME/Library/Application Support/play-tracker/bin/play-tracker-agent" --store-token

The tools in `tools/` take the server's address from `PLAY_TRACKER_RECEIVER`.

## Phone app

Install the Playd phone app and open it once, then choose **Settings → This server → Pair a phone** in the report
and scan the QR code with the phone's camera. The phone app talks plain HTTP to a home network address, so the
code uses the first `http://<private address>:<port>` in `PLAYD_URL` (or the address the browser used) and, when
the Tailscale name is set in Settings, that name too. It holds the phone's own token, not the receiver token.

## HTTPS (to install the report as an app)

Browsers install the report as an app only over HTTPS. Two ways, neither of which changes Playd:

- **Tailscale** (simplest): with Tailscale on the server, `tailscale serve --bg 8473` serves the report at
  `https://<machine>.<tailnet>.ts.net` with a real certificate, reachable from your own devices anywhere.
- **Caddy**: `PLAYD_HOST=playd.example.com docker compose --profile https up -d` adds a Caddy proxy on port 443 using
  [docker/Caddyfile](../docker/Caddyfile). With a name only your home network knows, Caddy makes its own certificate
  authority; copy its root certificate out and trust it on each device:

      docker compose cp caddy:/data/caddy/pki/authorities/local/root.crt playd-root.crt

  With a real domain pointing at the server, delete the `tls internal` line and Caddy gets a public certificate.

## Windows (Docker Desktop)

Install Docker Desktop with the WSL 2 backend, then run `docker compose up -d` in the folder with `compose.yaml`. In
Docker Desktop's settings turn on **Start Docker Desktop when you sign in**, and allow the firewall prompt for private
networks so phones can reach port 8473. Set Windows not to sleep while plugged in, or the hourly run stops.

## NAS and bind mounts

If your NAS prefers folders to named volumes, replace `data:/data` and `keys:/keys` with two folders and give them to
the container's user first: `chown -R 10001:10001 /path/to/playd-data /path/to/playd-keys`.

## Update and back up

    docker compose pull && docker compose up -d

The database lives in the `data` volume. Back it up with the Mac agent (as on the SHIELD), or copy the volume:

    docker run --rm -v playd_data:/data -v "$PWD":/backup alpine tar czf /backup/playd-data.tgz -C /data .

Losing `keys` loses only the stored secrets (set them again); losing `data` loses the database (restore it with
`tools/restore`; see [Backup and restore](SHIELD.md#backup-and-restore)).

## Image tags and building it yourself

`latest` follows `main`; a release tag `v1.2.3` is also published as `1.2.3`, and every published commit as
`sha-<short commit>` (and `rust-<short commit>`). To stay on one version, put its tag in place of `:latest` in
`compose.yaml`. `docker compose build` builds the image from this checkout instead (`docker/rust/Dockerfile`; it
cross-compiles with zig, so it takes a few minutes the first time).

The image replaced an earlier Kotlin one with the same user, volumes, port and
commands, and opens the database and secrets that one left in the volumes: `docker compose pull && docker compose up -d`
is the whole move. Back up the `data` volume first (above).

