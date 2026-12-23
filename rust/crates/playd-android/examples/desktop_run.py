#!/usr/bin/env python3
"""Memory and CPU of the SHIELD library on this machine (WP16 R8): desktop_run.rs under the same workload as the SHIELD's.

Starts the library (receiver, inbox, start-up derive) on an empty database, seeds R6's made-up history through /v1/restore
(docker/rust/smoke/seed.py), lets the debounced derive run, runs a collect run (no keys: every source stops at "not set",
then derive and story), and renders the report, Replay and a game page five times. Prints RSS and CPU time after each
step. No real data or credentials; the token is the run's own, read from a file and never printed.

  rust/crates/playd-android/examples/desktop_run.py [path to the desktop_run binary]
"""
import json, os, subprocess, sys, tempfile, time, urllib.request

here = os.path.dirname(os.path.abspath(__file__))
rust = os.path.normpath(os.path.join(here, "../../.."))
binary = sys.argv[1] if len(sys.argv) > 1 else os.path.join(rust, "target/release/examples/desktop_run")
port = 18480


def ps(pid):
    """RSS in MiB and the CPU time used so far (ps's user + system, as [[dd-]hh:]mm:ss.cc)."""
    out = subprocess.run(["ps", "-o", "rss=,time=", "-p", str(pid)], capture_output=True, text=True).stdout.split()
    return int(out[0]) / 1024, out[1]


def get(path, cookie=None):
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", headers={"Cookie": cookie} if cookie else {})
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a): return None
    opener = urllib.request.build_opener(NoRedirect)
    try:
        r = opener.open(req, timeout=30)
        return r.status, r.headers, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read()


with tempfile.TemporaryDirectory() as d:
    os.makedirs(os.path.join(d, "files"))
    p = subprocess.Popen([binary, d, str(port)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    assert p.stdout.readline().strip() == "ready"
    rows = []
    rows.append(("started (empty database, receiver idle)",) + ps(p.pid))
    token = open(os.path.join(d, "token")).read()
    seed = subprocess.run([sys.executable, os.path.join(rust, "../docker/rust/smoke/seed.py"), f"http://127.0.0.1:{port}"],
                          input=token, capture_output=True, text=True)
    assert seed.returncode == 0, seed.stderr
    time.sleep(65)  # the debounced derive after the restore (one minute after the previous derive)
    rows.append(("seeded and derived (" + seed.stdout.strip().splitlines()[-1][:60] + ")",) + ps(p.pid))
    p.stdin.write("collect\n"); p.stdin.flush(); assert p.stdout.readline().strip() == "done"
    rows.append(("after a collect run (no keys)",) + ps(p.pid))
    status, headers, _ = get("/?t=" + token)
    cookie = headers["Set-Cookie"].split(";")[0]
    sizes = {}
    for _ in range(5):
        for path in ["/", "/replay", "/game/psn%7Csmoke0"]:
            s, _, body = get(path, cookie)
            sizes[path] = (s, len(body))
    rows.append(("after 5 rounds of report, Replay, game page",) + ps(p.pid))
    time.sleep(5)
    rows.append(("idle 5 s later",) + ps(p.pid))
    p.stdin.write("quit\n"); p.stdin.flush(); p.wait(10)
    for r in rows:
        print(f"{r[0]:60} rss {r[1]:6.1f} MiB  cpu {r[2]}")
    print("pages:", json.dumps(sizes))
