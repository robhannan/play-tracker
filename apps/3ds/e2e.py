"""WP17 S3b: the 3DS app's flow end to end on the Mac, against a real Playd home server. No console.

The app's own flow (`apps/3ds/src/flow.rs`, the shared crate's planner) runs as the host binary (`src/host.rs`: files in
place of the console's services, `std::net` in place of httpc). The server is `playd serve` built from this checkout, on
a free local port with a temporary data directory and a key made here; every secret is the throwaway server's own.

    python3 apps/3ds/e2e.py                 the made-up history and name cache of rust/golden/3ds/input/
    python3 apps/3ds/e2e.py --real DIR      also a real backup, read only (DIR holds ptm-00010022.disa and f000000b/):
                                            prints only totals; nothing of it is kept

Steps (made-up data): a pairing code from Settings' "Pair a 3DS" (`POST /v1/server`, `pair-3ds`, with the receiver token
standing in for the report's cookie, as the server's own tests do); a wrong code (401); pairing; the first upload (every
complete day, the unnamed homebrew title as `"title":null`); a second upload (nothing new, nothing posted); a resend after
a lost answer (0 stored, all duplicates); a new day's events (only the day that became complete is stored, then only
the next); the 3DS token on a receiver-only route (401) and with a non-3DS row (403); a clock set back (nothing sent);
a clock ahead of the server's today (nothing sent).
The temporary directory (server data, key, the app's state with its token) is deleted at the end, also on failure.
"""
import json
import os
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import date, timedelta
from pathlib import Path

APP = Path(__file__).resolve().parent
ROOT = APP.parents[1]
GOLDEN = ROOT / "rust/golden/3ds/input"

CART = 0x0004000000078900
GAME2 = 0x0004000000045600


# The app's clock in each run is today on the Mac at a set time: the server's real clock answers `GET /v1/time`, and the
# app refuses to upload when its clock is more than a day from Playd's today. Only the order of the runs matters here.
TODAY = date.today()


def at(hhmm, days=0):
    return f"{(TODAY + timedelta(days=days)).isoformat()} {hhmm}"


def fail(msg):
    raise SystemExit(f"e2e: FAILED: {msg}")


def check(cond, msg):
    if not cond:
        fail(msg)
    print(f"  ok  {msg}")


def build():
    subprocess.run(["cargo", "build", "--quiet", "--locked", "-p", "playd", "--bin", "playd"], cwd=ROOT / "rust",
                   check=True)
    subprocess.run(["cargo", "build", "--quiet"], cwd=APP, check=True)
    return ROOT / "rust/target/debug/playd", APP / "target/debug/Playd"


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Server:
    def __init__(self, binary, tmp):
        self.binary, self.port = binary, free_port()
        self.base = f"http://127.0.0.1:{self.port}"
        tmp.mkdir()
        (tmp / "data").mkdir()
        keys = tmp / "keys"
        keys.mkdir(mode=0o700)
        (keys / "playd.key").write_bytes(os.urandom(32))
        self.db = tmp / "data/play.db"
        self.env = dict(os.environ, PLAYD_DATA=str(tmp / "data"), PLAYD_KEY_FILE=str(keys / "playd.key"),
                        PLAYD_PORT=str(self.port), PLAYD_URL=f"http://192.168.1.20:{self.port}", TZ="Europe/London")
        self.log = open(tmp / "server.log", "w")
        self.proc = subprocess.Popen([binary, "serve"], env=self.env, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(100):
            try:
                if self.request("GET", "/v1/health")[0] == 200:
                    break
            except OSError:
                time.sleep(0.1)
        else:
            fail("the server did not start")
        # The receiver token, kept in memory only.
        self.receiver = subprocess.run([binary, "token"], env=self.env, capture_output=True, text=True,
                                       check=True).stdout.strip()

    def request(self, method, path, body=None, token=None):
        data = None if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode())
        req = urllib.request.Request(self.base + path, data=data, method=method)
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def pairing_code(self):
        status, body = self.request("POST", "/v1/server",
                                    {"action": "pair-3ds", "origin": f"http://192.168.1.20:{self.port}"}, self.receiver)
        if status != 200:
            fail(f"pair-3ds answered {status}")
        return json.loads(body)["code"]

    def rows(self, where="1", args=()):
        with sqlite3.connect(f"file:{self.db}?mode=ro", uri=True) as c:
            return c.execute(f"SELECT source_game_id, title, payload, dedupe_key FROM observations "
                             f"WHERE source = 'import:3ds' AND {where} ORDER BY dedupe_key", args).fetchall()

    def stop(self):
        self.proc.terminate()
        self.proc.wait(timeout=15)
        self.log.close()


class App:
    def __init__(self, binary, state, history_args, names):
        self.binary, self.state, self.history_args, self.names = binary, state, history_args, names
        state.mkdir(exist_ok=True)

    def run(self, *args, now=None, names=True, ok=True):
        cmd = [str(self.binary), "--state", str(self.state), *self.history_args, "--now", now or at("10:00")]
        if names and self.names:
            cmd += ["--names", str(self.names)]
        p = subprocess.run(cmd + list(args), capture_output=True, text=True)
        out = (p.stdout + p.stderr).strip()
        if (p.returncode == 0) != ok:
            fail(f"{' '.join(args)}: exit {p.returncode}: {out}")
        return out

    def state_value(self, key):
        for line in (self.state / "playd.state").read_text().splitlines():
            if line.startswith(key + "="):
                return line.split("=", 1)[1]
        return None


def event(tid, day, hhmm, kind):
    h, m = map(int, hhmm.split(":"))
    minute = (day - date(2000, 1, 1)).days * 1440 + h * 60 + m
    return struct.pack("<III", tid >> 32, tid & 0xFFFFFFFF, minute << 4 | kind)


def made_up(server, app_bin, tmp):
    print("Made-up history and name cache (rust/golden/3ds/input):")
    app = App(app_bin, tmp / "app", ["--history", str(GOLDEN / "ptm-00010022.disa")], GOLDEN / "f000000b")
    address = f"127.0.0.1:{server.port}"

    out = app.run("pair", address, "AAAA-AAAA", ok=False)
    check("Wrong or expired code" in out, f"a wrong code is refused: {out!r}")
    code = server.pairing_code()
    out = app.run("pair", address, code.lower().replace("-", " "))
    check(out == f"Paired with http://{address}.", f"pairs with the code from Settings: {out!r}")
    token = app.state_value("token")
    check(token and len(token) == 64, "the app keeps the 3DS token")

    out = app.run("upload")
    check(out.startswith("Done: 10 game days sent, 10 stored, 0 already there."), f"first upload: {out.splitlines()[0]!r}")
    check("1 title(s) have no name" in out, "it says one title has no name")
    rows = server.rows()
    check(len(rows) == 10, f"the server stored 10 rows ({len(rows)})")
    cart = [r for r in rows if r[1] == "Cart"]
    check(len(cart) == 3 and json.loads(cart[0][2])["minutes"] == 89, "'Cart' has its three days (89 minutes on the first)")
    nulls = [r for r in rows if r[1] is None]
    check([r[3] for r in nulls] == ["import:3ds:00040000000f8000:2012-06-03"], "the homebrew day is stored with a null title")
    check(app.state_value("position") == "2014-12-31", "the position is the last complete day, 2014-12-31")

    out = app.run("upload", now=at("10:05"))
    check(out.startswith("Nothing new"), f"a second upload sends nothing: {out.splitlines()[0]!r}")
    check(len(server.rows()) == 10, "still 10 rows")

    # The answer to an upload was lost (the position wasn't saved): the resend only meets duplicates.
    lost = App(app_bin, tmp / "app-lost", app.history_args, app.names)
    (lost.state / "playd.state").write_text((app.state / "playd.state").read_text().replace("position=", "x="))
    out = lost.run("upload", now=at("10:06"))
    check(out.startswith("Done: 10 game days sent, 0 stored, 10 already there."), f"a resend stores nothing: {out.splitlines()[0]!r}")

    # New play: the history as ptm:play gives it, plus made-up events.
    entries = tmp / "entries.bin"
    app.run("entries", str(entries))
    with open(entries, "ab") as f:
        f.write(event(CART, date(2015, 1, 2), "10:00", 0) + event(CART, date(2015, 1, 2), "11:00", 1))
    app.history_args = ["--entries", str(entries)]
    out = app.run("upload", now=at("10:10"))
    check(out.startswith("Done: 1 game days sent, 1 stored, 0 already there."), f"the last day, now complete, goes out: {out.splitlines()[0]!r}")
    new = server.rows("dedupe_key LIKE '%2015-01-01'")
    check([(r[1], json.loads(r[2])["minutes"]) for r in new] == [("例のゲーム", 50)], "it is 2015-01-01's 50 minutes")
    with open(entries, "ab") as f:
        f.write(event(GAME2, date(2015, 1, 3), "09:00", 0) + event(GAME2, date(2015, 1, 3), "09:30", 1))
    out = app.run("upload", now=at("10:15"))
    check(out.startswith("Done: 1 game days sent, 1 stored, 0 already there."), f"then only the new day: {out.splitlines()[0]!r}")
    new = server.rows("dedupe_key LIKE '%2015-01-02'")
    check([(r[1], json.loads(r[2])["minutes"]) for r in new] == [("Cart", 60)], "it is 2015-01-02's 60 minutes of Cart")
    check(len(server.rows()) == 12 and app.state_value("position") == "2015-01-02", "12 rows, position 2015-01-02")

    # A clock set back behind what was sent: refused, nothing posted, the position kept.
    behind = tmp / "behind.bin"
    behind.write_bytes(entries.read_bytes() + event(CART, date(2014, 6, 1), "10:00", 0))
    app.history_args = ["--entries", str(behind)]
    out = app.run("upload", now=at("10:20"), ok=False)
    check("clock went back" in out and "Set the date and time" in out, "a clock set back is refused with a message to set it")
    check(app.state_value("position") == "2015-01-02" and len(server.rows()) == 12, "nothing sent, the position kept")
    out = app.run("upload", now=at("09:00"), ok=False)
    check("behind the last upload" in out, "a clock behind the last upload is refused")

    # The console's clock jumped ahead (as this console's did, to 2038 and 2050): Playd's today disagrees, nothing is sent.
    status, body = server.request("GET", "/v1/time")
    check(status == 200 and json.loads(body)["today"] in {(TODAY + timedelta(days=d)).isoformat() for d in (-1, 0, 1)},
          f"GET /v1/time gives the server's today ({body!r})")
    app.history_args = ["--entries", str(entries)]
    out = app.run("upload", now=at("10:22", days=40), ok=False)
    check("but Playd says today is" in out and "Nothing was sent" in out, f"a clock 40 days ahead is refused: {out!r}")
    check(app.state_value("position") == "2015-01-02" and len(server.rows()) == 12, "nothing sent, the position kept")

    # The name cache can't be read: still uploaded, without names, and said so.
    app.history_args = ["--entries", str(entries)]
    with open(entries, "ab") as f:
        f.write(event(CART, date(2015, 1, 4), "09:00", 0))
    out = app.run("upload", now=at("10:25"), names=False)
    check(out.startswith("Done: 1 game days sent, 1 stored") and "Couldn't read the name cache" in out,
          "without the name cache the day is still sent, and the message says so")
    check(server.rows("dedupe_key LIKE '%2015-01-03'")[0][1] is None, "with a null title")

    # The token's reach.
    status, _ = server.request("POST", "/v1/gpg", b"{}", token)
    check(status == 401, f"a receiver-only route refuses the 3DS token ({status})")
    status, _ = server.request("POST", "/v1/restore", b"[]", token)
    check(status == 401, f"so does /v1/restore ({status})")
    other = [{"source": "import:3ds", "kind": "daily", "observed_at": "2026-12-23T12:00:00Z",
              "source_game_id": "3ds:0004000000078900", "title": "Cart", "platform": "switch",
              "payload": {"date": "2015-01-05", "minutes": 5, "sessions": 1},
              "dedupe_key": "import:3ds:0004000000078900:2015-01-05"}]
    status, _ = server.request("POST", "/v1/observations", other, token)
    check(status == 403, f"a non-3DS row is refused (403, got {status})")

    # Settings revoked: the 3DS is told to pair again and forgets the token.
    subprocess.run([server.binary, "secret", "set", "3ds.token"], env=server.env, input="ab" * 32, text=True,
                   capture_output=True, check=True)
    with open(entries, "ab") as f:
        f.write(event(CART, date(2015, 1, 5), "09:00", 0))
    out = app.run("upload", now=at("10:30"), ok=False)
    check("press X to pair again" in out and app.state_value("token") is None,
          f"a replaced token gets 'pair again' and is forgotten: {out!r}")
    check(app.state_value("position") == "2015-01-03", "the position is kept for after pairing")
    out = app.run("pair", address, server.pairing_code())
    out = app.run("upload", now=at("10:31"))
    check(out.startswith("Done: 1 game days sent, 1 stored"), "after pairing again the waiting day goes out")


def real(server, app_bin, tmp, folder):
    print("Real backup (read only), into a second throwaway server:")
    app = App(app_bin, tmp / "app-real", ["--history", str(folder / "ptm-00010022.disa")], folder / "f000000b")
    app.run("pair", f"127.0.0.1:{server.port}", server.pairing_code())
    out = app.run("upload")
    with sqlite3.connect(f"file:{server.db}?mode=ro", uri=True) as c:
        stored, games, nulls, null_games = c.execute(
            "SELECT COUNT(*), COUNT(DISTINCT source_game_id), COALESCE(SUM(title IS NULL), 0), "
            "COUNT(DISTINCT CASE WHEN title IS NULL THEN source_game_id END) FROM observations "
            "WHERE source = 'import:3ds'").fetchone()
    print(f"  first upload: {out.splitlines()[0]}")
    print(f"  stored: {stored} observations, {games} games; {nulls} of them for {null_games} unnamed games (null title)")
    out = app.run("upload", now=at("10:05"))
    print(f"  second upload: {out.splitlines()[0]}")


def main():
    real_dir = None
    if "--real" in sys.argv:
        real_dir = Path(sys.argv[sys.argv.index("--real") + 1]).expanduser()
    playd, app_bin = build()
    tmp = Path(tempfile.mkdtemp(prefix="playd-3ds-e2e-"))
    servers = []
    try:
        servers.append(Server(playd, tmp / "made-up"))
        made_up(servers[-1], app_bin, tmp / "made-up")
        if real_dir:
            servers.append(Server(playd, tmp / "real"))
            real(servers[-1], app_bin, tmp / "real", real_dir)
        print("e2e: all checks passed")
    finally:
        for s in servers:
            s.stop()
        shutil.rmtree(tmp, ignore_errors=True)
        print(f"e2e: removed {tmp}")


if __name__ == "__main__":
    main()
