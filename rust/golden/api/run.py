"""WP16 HTTP differential tests. No external server, credentials or database arguments."""
import hashlib
import json
import os
import select
import socket
import sqlite3
import subprocess
import tempfile
from contextlib import contextmanager, closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUST = ROOT / "rust"
PAGES = RUST / "golden/pages"
CTX = json.loads((PAGES / "context.json").read_bytes())
TOKEN = CTX["receiver_token"]
SESSION = hashlib.sha256(("play-tracker session\n" + TOKEN).encode()).hexdigest()
COOKIE = {"Cookie": f"other=1; pt_session={SESSION}; a=b"}
FULL = {"Authorization": "bEaReR   " + TOKEN}
PHONE = {"Authorization": "Bearer golden-phone-placeholder"}
ORIGIN = {"Host": "playd.test:8473", "Origin": "http://PLAYD.test:8473"}
CSRF = {"X-CSRF": CTX["csrf"]}
BROWSER = COOKIE | ORIGIN | CSRF


@contextmanager
def server(command, directory):
    with subprocess.Popen([*command, directory], cwd=ROOT, stdout=subprocess.PIPE) as proc:
        try:
            if not select.select([proc.stdout], [], [], 30)[0]:
                raise TimeoutError(command[0])
            yield int(proc.stdout.readline())
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


def exchange(port, wire, status):
    with socket.create_connection(("127.0.0.1", port), timeout=15) as conn:
        conn.sendall(wire)
        conn.shutdown(socket.SHUT_WR)
        with conn.makefile("rb") as response:
            data = response.read()
    if status is None:
        assert not data
        return None
    head, body = data.split(b"\r\n\r\n", 1)
    line, *fields = head.decode("ascii").split("\r\n")
    assert line.startswith(f"HTTP/1.1 {status} "), (line, body[:100])
    headers = dict(field.split(": ", 1) for field in fields)
    assert len(headers) == len(fields) and headers["Connection"] == "close"
    if "Content-Length" in headers:
        assert int(headers["Content-Length"]) == len(body)
    else:
        assert headers["Content-Type"] == "image/jpeg"
    if headers["Content-Type"] in ("application/json", "application/manifest+json"):
        # JSON lengths can differ with escaping or whitespace. Check each against its own bytes.
        del headers["Content-Length"]
        body = json.loads(body)
    return line, headers, body


def suite(ports, mode):
    count = 0

    def check(wire, status):
        nonlocal count
        count += 1
        try:
            a, b = [exchange(port, wire, status) for port in ports]
            if status is None:
                return
            assert a[:2] == b[:2], (a[:2], b[:2])
            assert a[2] == b[2], (str(a[2])[:150], str(b[2])[:150])
            return a[1:]
        except Exception as exc:
            raise AssertionError(f"case {count}, {wire.splitlines()[:1]}") from exc

    def request(path, status=200, headers=None, body=None, method="GET"):
        fields = dict(headers or {})
        if body is not None:
            fields.setdefault("Content-Length", len(body))
        head = f"{method} {path} HTTP/1.1\r\n"
        head += "".join(f"{k}: {v}\r\n" for k, v in fields.items())
        return check((head + "\r\n").encode() + (body or b""), status)

    def post(path, status, headers, body=None):
        return request(path, status, headers, body, "POST")

    if mode == "unprovisioned":
        request("/?t=" + TOKEN, 401, COOKIE)
        request("/game/steam%7C480", 401, COOKIE)
        post("/v1/report-session", 401, PHONE)
        post("/v1/search", 401, FULL)
        post("/v1/search", 401, BROWSER)
        return count

    if mode == "saved":
        request("/game/start%7C42", 200, COOKIE)
        request("/game/played%7C43", 200, COOKIE)
        request("/game/start%7C43", 404, COOKIE)
        request("/game/played%7C42", 404, COOKIE)
        request("/game/played%7C43/achievements", 404, COOKIE)
        return count

    check(b"", None)
    check(b"GET /v1/health HTTP/1.0\n\n", 200)
    for bad in (b"GET / HTTP/1.1\r\n", b"GET /\n\n", b"GET / HTTP/2\n\n",
                b"GET / HTTP/1.1\ninvalid\n\n", b"GET / HTTP/1.1\n:x\n\n"):
        check(bad, 400)
    for n, code in [(64, 200), (65, 400)]:
        check(b"GET /v1/health HTTP/1.1\n" + b"X: a\n" * n + b"\n", code)
    prefix = b"GET /v1/health HTTP/1.1\nX: "
    for n, code in [(16384, 200), (16385, 400)]:
        check(prefix.ljust(n - 2, b"a") + b"\n\n", code)
    assert request("/v1/health")[1] == {"ok": True}
    request("/ea-signin")
    request("/unknown", 404)
    for path in ["/", "/game/no", "/game/steam%7C480/achievements", "/replay", "/replay/cover/7"]:
        for headers in [{}, FULL, PHONE, {"Cookie": "pt_session=wrong"}]:
            h, page = request(path, 401, headers)
            assert "Set-Cookie" not in h and TOKEN.encode() not in page
        if path != "/":
            request(path + "?t=" + TOKEN, 401)
    for value in ["wrong", "%zz", "", "wrong&t=" + TOKEN]:
        request("/?t=" + value, 401)
    h, body = request("/?x=1&t=%67" + TOKEN[1:], 303)
    assert not body and h["Location"] == "/" and h["Cache-Control"] == "no-store"
    assert h["Set-Cookie"] == f"pt_session={SESSION}; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000"
    for file, page in CTX["pages"].items():
        if file == ("report.html" if mode == "home" else "report-server.html"):
            continue
        h, body = request(page["route"], 200, COOKIE)
        assert h["Referrer-Policy"] == "no-referrer" and h["X-Frame-Options"] == "DENY"
        assert h["X-Content-Type-Options"] == "nosniff" and "frame-ancestors 'none'" in h["Content-Security-Policy"]
        # Fixed token, so even the CSRF meta tag must match.
        assert body == (PAGES / file).read_bytes(), file
    request("/?t=stale", 200, COOKIE)
    request("/game/steam%7C480/achievements", 200, COOKIE)
    for path in ["/game/", "/game/%zz", "/game/steam%7C0", "/game/no/achievements",
                 "/game/start%7C42", "/game/played%7C42"]:
        request(path, 404, COOKIE)
    for y in ["2025", "1990", "2027", "2028", "1989", "oops", "2025&y=2026"]:
        request("/replay?y=" + y, 200, COOKIE)
    for suffix in ["", "0", "x", "999"]:
        request("/replay/cover/" + suffix, 404, COOKIE)
    assert request("/replay/cover/7", 200, COOKIE)[1] == bytes([0, 255, 42])
    resources = ROOT / "android/core/src/main/resources/io/github/robhannan/playtracker/core/report"
    assets = ["/favicon.svg", "/manifest.webmanifest"]
    assets += ["/" + p.relative_to(resources).as_posix() for pattern in ("app-icon-*.png", "platforms/*")
               for p in sorted(resources.glob(pattern)) if p.suffix in (".png", ".svg")]
    for asset in assets:
        h, _ = request(asset)
        assert "Set-Cookie" not in h and h["Cache-Control"].startswith("public, max-age=")
        request(asset + "/", 404)
        post(asset, 404, COOKIE)
    for headers in [{}, COOKIE, FULL]:
        post("/v1/report-session", 401, headers)
    assert post("/v1/report-session", 200, PHONE)[1] == {
        "cookie": "pt_session", "session": SESSION, "max_age": 2592000}
    search = "/v1/search"
    term = b'{"title":" Game "}'
    for headers in [{}, PHONE, {"Authorization": "Bearer bad"}]:
        post(search, 401, headers)
    for headers in [COOKIE, COOKIE | ORIGIN, COOKIE | CSRF, BROWSER | {"X-CSRF": "bad"},
                    BROWSER | {"Origin": "null"}, BROWSER | {"Host": "playd.test"},
                    BROWSER | {"Origin": "http://evil.test", "Referer": "http://playd.test:8473/"}]:
        post(search, 403, headers)
    for headers in [FULL, BROWSER, COOKIE | CSRF | {"Host": "playd.test", "Referer": "https://playd.test/game/1"}]:
        assert post(search, 200, headers, term)[1] == {"html": "fixture result for Game"}
    post(search, 400, FULL, b"{}")
    obs = "/v1/observations"
    for path, limit, content in [(search, 65536, term), (obs, 1048576, b"[]")]:
        for extra in [{}, {"Content-Length": "-1"}, {"Content-Length": "bad"},
                      {"Transfer-Encoding": "chunked", "Content-Length": "0"}]:
            post(path, 411, FULL | extra)
        post(path, 413, FULL | {"Content-Length": limit + 1})
        post(path, 400, FULL | {"Content-Length": 10}, b"[]")
        post(path, 200, FULL, content.ljust(limit))
    post(obs, 401, COOKIE)
    post(obs, 400, FULL, b"[{}]")
    row = {"source": "android", "kind": "session", "observed_at": CTX["now"], "payload": {}, "dedupe_key": "fixture"}
    post(obs, 200, PHONE, json.dumps([row]).encode())
    post(obs, 500, FULL, json.dumps([row | {"dedupe_key": "fixture-failure"}]).encode())
    post(obs, 403, PHONE, json.dumps([row, row | {"source": "mac"}]).encode())
    post(obs, 403, PHONE, json.dumps([row | {"kind": "total"}]).encode())
    for n, code in [(5000, 200), (5001, 400)]:
        post(obs, code, FULL, json.dumps([row] * n).encode())
    return count


def snapshot(file):
    with closing(sqlite3.connect(file.as_uri() + "?mode=ro", uri=True)) as db:
        tables = db.execute("SELECT name FROM sqlite_master WHERE type='table'")
        return {name: sorted(db.execute(f'SELECT * FROM "{name}"'), key=repr) for name, in tables}


def main():
    if not __debug__:
        raise SystemExit("Assertions required")
    cp = subprocess.check_output(["./gradlew", "-q", "-Pplayd.serverOnly=true", ":server:apiClasspath"],
                                 cwd=ROOT / "android", text=True).splitlines()[-1]
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"
    kotlin = [java, "-cp", cp, "io.github.robhannan.playtracker.server.GoldenApiKt"]
    build = subprocess.check_output(["cargo", "build", "--locked", "--example", "golden_api", "--message-format=json"],
                                    cwd=RUST, text=True)
    rust = [next(m["executable"] for m in map(json.loads, build.splitlines()) if m.get("executable"))]
    for mode in ("home", "shield", "saved", "unprovisioned"):
        with tempfile.TemporaryDirectory(prefix="playd-api-") as tmp:
            directory = Path(tmp)
            with server(kotlin + [mode], directory) as jvm, server(rust + [mode], directory) as native:
                count = suite((jvm, native), mode)
                seed = snapshot(directory / "handmade.db")
                assert seed == snapshot(directory / "kotlin.db") == snapshot(directory / "rust.db")
                print(f"{mode} matched {count} API cases, both databases unchanged")


if __name__ == "__main__":
    main()
