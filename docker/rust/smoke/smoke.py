#!/usr/bin/env python3
"""Smoke test and budget measurements for the Rust image (WP16 R6; .github/workflows/rust-image.yml).

  smoke.py --image playd:smoke [--arm64-image playd:smoke-arm64]   the image, as docker compose runs it (with --init)
  smoke.py --native rust/target/release/playd                     the same steps on a native binary, without Docker

Steps: start with fresh volumes and TZ=Europe/London; wait for /v1/health; the unprovisioned sign-in page (401); `playd
setup-code` (docker exec) and a sign-in with that code, which gives the report cookie and the receiver token; the time
zone from TZ and one chosen as Settings does (POST /v1/server); a made-up history of realistic size (seed.py); the first
collect run (no keys, so every source says "not set") and its derive; idle memory after it; `docker stop`, then a start
timed to the first served report; five rounds of the report, Replay (this year and last) and a game page,
then the memory high-water mark. Docker mode also times a stop without --init, for the record.

Fails on: no health within 30 s, a wrong status or page, setup-code or sign-in not working, a zone not applied, or a
`docker stop` that takes 9 s or more (Docker's 10 s timeout, then SIGKILL). Prints a Markdown table (and appends it to
$GITHUB_STEP_SUMMARY when set). No real data, token or key: the data is invented, the token is the fresh server's own and
is never printed.
"""
import argparse
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
PORT = 8473
STOP_LIMIT = 9.0


def fail(msg):
    print(f"FAIL: {msg}", file=sys.stderr)
    sys.exit(1)


def sh(*args, check=True, capture=True, stdin=None):
    r = subprocess.run(args, check=False, text=True, input=stdin,
                       stdout=subprocess.PIPE if capture else None, stderr=subprocess.PIPE if capture else None)
    if check and r.returncode != 0:
        fail(f"{' '.join(args[:3])} … exited {r.returncode}: {r.stderr.strip()[-400:]}")
    return r


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


def http(base, path, method="GET", body=None, headers=None, timeout=30):
    """(status, headers, body bytes); HTTP errors are answers, not exceptions."""
    data = None if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode())
    req = urllib.request.Request(base + path, data=data, method=method, headers=headers or {})
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with OPENER.open(req, timeout=timeout) as r:
            return r.status, r.headers, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read()


def mib(n):
    return f"{n / 1024 / 1024:.1f} MiB" if n is not None else "n/a"


class Docker:
    """The amd64 image as compose.yaml runs it: --init, named volumes, port 8473, mem_limit 128m (R6's proposal)."""

    def __init__(self, image):
        self.image, self.name = image, "playd-smoke"
        self.vols = ("playd-smoke-data", "playd-smoke-keys")

    def clean(self):
        sh("docker", "rm", "-f", "-v", self.name, check=False)
        sh("docker", "volume", "rm", "-f", *self.vols, check=False)

    def create(self):
        self.clean()
        sh("docker", "create", "--init", "--name", self.name, "-p", f"127.0.0.1:{PORT}:{PORT}",
           "-v", f"{self.vols[0]}:/data", "-v", f"{self.vols[1]}:/keys", "-e", "TZ=Europe/London",
           "--memory", "128m", self.image)

    def start(self):
        sh("docker", "start", self.name)

    def stop(self):
        t = time.monotonic()
        sh("docker", "stop", self.name)
        return time.monotonic() - t

    def cli(self, *args, stdin=None):
        return sh("docker", "exec", *(["-i"] if stdin else []), self.name, "playd", *args, stdin=stdin).stdout

    def logs(self):
        r = sh("docker", "logs", self.name, check=False)
        return r.stdout + r.stderr

    def pid(self):
        init = sh("docker", "inspect", "-f", "{{.State.Pid}}", self.name).stdout.strip()
        kids = sh("pgrep", "-P", init, check=False).stdout.split()
        return int(kids[0]) if kids else int(init)

    def memory(self):
        """(docker stats usage, process RSS, process high-water RSS, container peak) in bytes, where known."""
        usage = sh("docker", "stats", "--no-stream", "--format", "{{.MemUsage}}", self.name).stdout.split("/")[0].strip()
        m = re.match(r"([\d.]+)\s*([KMG]i?B|B)", usage)
        scale = {"B": 1, "KiB": 1024, "kB": 1000, "MiB": 1024 ** 2, "MB": 1e6, "GiB": 1024 ** 3, "GB": 1e9}
        stats = int(float(m.group(1)) * scale.get(m.group(2), 1)) if m else None
        rss, hwm = proc_status(self.pid())
        cid = sh("docker", "inspect", "-f", "{{.Id}}", self.name).stdout.strip()
        peak = None
        for p in (f"/sys/fs/cgroup/system.slice/docker-{cid}.scope/memory.peak", f"/sys/fs/cgroup/docker/{cid}/memory.peak"):
            try:
                peak = int(pathlib.Path(p).read_text())
                break
            except OSError:
                pass
        return stats, rss, hwm, peak

    def user(self):
        return sh("docker", "inspect", "-f", "{{.Config.User}}", self.name).stdout.strip()

    def stop_without_init(self):
        """The same image as PID 1 with no init: it has no SIGTERM handler, so Docker waits out its timeout."""
        n = "playd-smoke-noinit"
        sh("docker", "rm", "-f", "-v", n, check=False)
        sh("docker", "run", "-d", "--name", n, self.image)
        both = lambda r: r.stdout + r.stderr
        wait_log(lambda: both(sh("docker", "logs", n, check=False)), "receiver listening", timeout=30)
        t = time.monotonic()
        sh("docker", "stop", n)
        took = time.monotonic() - t
        sh("docker", "rm", "-f", "-v", n, check=False)
        return took


class Native:
    """The binary on this machine, with a fresh data directory and a made-up key file (the image makes /keys/playd.key)."""

    def __init__(self, binary):
        self.binary = str(pathlib.Path(binary).resolve())
        self.dir = pathlib.Path(tempfile.mkdtemp(prefix="playd-smoke-"))
        self.proc = None
        self.env = None

    def clean(self):
        if self.proc and self.proc.poll() is None:
            self.proc.kill()
        shutil.rmtree(self.dir, ignore_errors=True)

    def create(self):
        (self.dir / "data").mkdir()
        keys = self.dir / "keys"
        keys.mkdir(mode=0o700)
        (keys / "playd.key").write_bytes(os.urandom(32))
        self.env = dict(os.environ, PLAYD_DATA=str(self.dir / "data"), PLAYD_KEY_FILE=str(keys / "playd.key"),
                        PLAYD_PORT=str(PORT), TZ="Europe/London")
        self.log = open(self.dir / "log", "a")

    def start(self):
        self.proc = subprocess.Popen([self.binary, "serve"], env=self.env, stdout=self.log, stderr=subprocess.STDOUT)

    def stop(self):
        t = time.monotonic()
        self.proc.terminate()
        self.proc.wait(timeout=15)
        return time.monotonic() - t

    def cli(self, *args, stdin=None):
        return subprocess.run([self.binary, *args], env=self.env, input=stdin, text=True, capture_output=True,
                              check=True).stdout

    def logs(self):
        return (self.dir / "log").read_text()

    def memory(self):
        if pathlib.Path(f"/proc/{self.proc.pid}/status").exists():
            rss, hwm = proc_status(self.proc.pid)
        else:  # macOS: ps gives the current RSS only
            rss, hwm = int(sh("ps", "-o", "rss=", "-p", str(self.proc.pid)).stdout) * 1024, None
        return None, rss, hwm, None

    def user(self):
        return str(os.getuid())


def proc_status(pid):
    try:
        text = pathlib.Path(f"/proc/{pid}/status").read_text()
    except OSError:
        return None, None
    get = lambda k: next((int(l.split()[1]) * 1024 for l in text.splitlines() if l.startswith(k + ":")), None)
    return get("VmRSS"), get("VmHWM")


def wait_log(read, pattern, timeout=150):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        found = re.findall(pattern, read())
        if found:
            return found[-1]
        time.sleep(0.5)
    fail(f"no '{pattern}' in the log after {timeout} s")


def wait_up(base, since, timeout=30):
    while time.monotonic() - since < timeout:
        try:
            status, _, body = http(base, "/v1/health", timeout=2)
            if status == 200:
                if json.loads(body) != {"ok": True}:
                    fail(f"/v1/health said {body[:80]!r}")
                return time.monotonic() - since
        except (urllib.error.URLError, ConnectionError, OSError):
            pass
        time.sleep(0.02)
    fail(f"no /v1/health within {timeout} s")


def main():
    p = argparse.ArgumentParser()
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--image")
    g.add_argument("--native")
    p.add_argument("--arm64-image")
    a = p.parse_args()
    run = Docker(a.image) if a.image else Native(a.native)
    base = f"http://127.0.0.1:{PORT}"
    rows = []
    try:
        run.create()
        t0 = time.monotonic()
        run.start()
        health = wait_up(base, t0)
        status, _, body = http(base, "/")
        first_page = time.monotonic() - t0
        if status != 401 or b"/v1/sign-in" not in body and b"sign-in" not in body:
            fail(f"unprovisioned / answered {status}, not the sign-in page")
        rows += [("Start to /v1/health", f"{health:.2f} s"), ("Start to first served page (sign-in, 401)", f"{first_page:.2f} s")]
        print(f"up: health {health:.2f} s, sign-in page {first_page:.2f} s, user {run.user()}")

        out = run.cli("setup-code")
        code = re.search(r"\b[A-Z0-9]{4}-[A-Z0-9]{4}\b", out)
        if not code:
            fail("setup-code printed no code")
        status, headers, body = http(base, "/v1/sign-in", "POST", {"code": code.group(0)},
                                     {"Origin": base, "Host": f"127.0.0.1:{PORT}"})
        if status != 200:
            fail(f"sign-in with the setup code answered {status}")
        answer = json.loads(body)
        token = answer.get("token")
        cookie = next((c.split(";")[0] for c in headers.get_all("Set-Cookie") or [] if c.startswith("pt_session=")), None)
        if not answer.get("first") or not token or not cookie:
            fail("the first sign-in gave no token or cookie")
        bearer = {"Authorization": "Bearer " + token}
        print("setup-code and sign-in: ok")

        zones = []
        for given in ("", "Asia/Tokyo", ""):
            status, _, body = http(base, "/v1/server", "POST", {"action": "time-zone", "zone": given}, bearer)
            if status != 200:
                fail(f"time-zone {given or '(TZ)'} answered {status}: {body[:200]!r}")
            zones.append(json.loads(body)["zone"])
        if zones != ["Europe/London", "Asia/Tokyo", "Europe/London"]:
            fail(f"time zones: {zones}")
        print("time zone: TZ=Europe/London and Settings' Asia/Tokyo applied")

        seeded = sh(sys.executable, str(HERE / "seed.py"), base, stdin=token + "\n").stdout.strip()
        print(seeded)
        # The first run, a minute after start, derives the seeded data; story follows it.
        derive = wait_log(run.logs, r"derive: [1-9]\d* games, \d+ play days[^\n]*", timeout=150)
        wait_log(run.logs, r"story: [1-9]", timeout=30)
        time.sleep(5)
        stats, rss, _, _ = run.memory()
        rows += [("Data", seeded.replace("seeded ", "")), ("First run's derive", derive.replace("derive: ", "")),
                 ("Idle after the first run: docker stats", mib(stats)), ("Idle after the first run: process RSS", mib(rss))]

        took = run.stop()
        rows.append(("Stop (docker stop, with --init)" if a.image else "Stop (SIGTERM)", f"{took:.2f} s"))
        if took >= STOP_LIMIT:
            fail(f"stopping took {took:.1f} s")
        t0 = time.monotonic()
        run.start()
        wait_up(base, t0)
        while True:
            status, _, body = http(base, "/", headers={"Cookie": cookie})
            if status == 200 or time.monotonic() - t0 > 30:
                break
        report_at = time.monotonic() - t0
        if status != 200 or b"Smoke game" not in body:
            fail(f"report after restart: {status}")
        rows.append(("Start to served report (restart, data present)", f"{report_at:.2f} s"))

        year = time.gmtime().tm_year
        pages = [("/", "report"), ("/replay", "Replay"), (f"/replay?y={year - 1}", "Replay last year"),
                 ("/game/steam%7Csmoke2", "game page")]
        sizes = {}
        for _ in range(5):
            for path, label in pages:
                status, _, body = http(base, path, headers={"Cookie": cookie})
                if status != 200:
                    fail(f"{label} ({path}) answered {status}")
                sizes[label] = len(body)
        stats, rss, hwm, peak = run.memory()
        rows += [("Pages (bytes)", ", ".join(f"{k} {v:,}" for k, v in sizes.items())),
                 ("After 5 rounds: docker stats", mib(stats)), ("After 5 rounds: process RSS", mib(rss)),
                 ("Peak since restart: process high-water RSS (VmHWM)", mib(hwm)),
                 ("Peak since restart: container cgroup memory.peak", mib(peak))]

        if a.image:
            size = int(sh("docker", "image", "inspect", "-f", "{{.Size}}", a.image).stdout)
            rows.append(("Image size, amd64 (compressed content, as pulled)", mib(size)))
            if a.arm64_image:
                size = int(sh("docker", "image", "inspect", "-f", "{{.Size}}", a.arm64_image).stdout)
                rows.append(("Image size, arm64 (compressed content, as pulled)", mib(size)))
            took = run.stop()
            rows.append(("Stop again (docker stop, with --init)", f"{took:.2f} s"))
            if took >= STOP_LIMIT:
                fail(f"stopping took {took:.1f} s")
            rows.append(("Stop without --init (for the record: PID 1 ignores SIGTERM)", f"{run.stop_without_init():.2f} s"))
    finally:
        log = ""
        try:
            log = run.logs()
        except Exception:
            pass
        run.clean()
        if log:
            print("--- server log ---\n" + log.strip())

    table = "| Measure | Value |\n|---|---|\n" + "\n".join(f"| {k} | {v} |" for k, v in rows)
    print(table)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
            f.write("### Rust image smoke test\n\n" + table + "\n")


if __name__ == "__main__":
    main()
