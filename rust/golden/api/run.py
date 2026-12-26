"""The receiver's black-box suite (WP16 R4): the Rust receiver against recorded answers. No external server, credentials or
database arguments.

    python3 rust/golden/api/run.py            compare with rust/golden/api/expected/<mode>.jsonl
    python3 rust/golden/api/run.py --bless    rewrite them from this run (then review `git diff rust/golden/api`)

The recordings were first written by the Kotlin receiver (GoldenApi.kt, removed after R8); see README.md.
"""
import base64
import hashlib
import json
import os
import re
import select
import shutil
import socket
import sqlite3
import subprocess
import struct
import sys
import tempfile
import zlib
from collections import Counter
from urllib.parse import parse_qs, urlparse
from contextlib import contextmanager, closing
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUST = ROOT / "rust"
PAGES = RUST / "golden/pages"
API = RUST / "golden/api"
RESOURCES = RUST / "crates/playd-core/web/assets"
HOST = "rust"  # the host's files in the temporary directory: <HOST>.db and <HOST>.fakes.json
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
    with subprocess.Popen([*command, directory], cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            if not select.select([proc.stdout], [], [], 30)[0]:
                raise TimeoutError(command[0])
            yield int(proc.stdout.readline()), proc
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
        assert headers["Content-Type"] in ("image/jpeg", "application/x-ndjson; charset=utf-8")
    if headers["Content-Type"].startswith("application/x-ndjson"):
        assert "Content-Length" not in headers and (not body or body.endswith(b"\n"))
        body = [json.loads(line) for line in body.splitlines()]
        assert len(body) == int(headers["X-Count"])
        if body:
            assert int(headers["X-Last-Id"]) == body[-1]["id"]
            assert all(x["id"] < y["id"] for x, y in zip(body, body[1:]))
    if headers["Content-Type"] in ("application/json", "application/manifest+json"):
        # JSON lengths can differ with escaping or whitespace. Check each against its own bytes.
        del headers["Content-Length"]
        body = json.loads(body)
    return line, headers, body


def suite(server, mode, directory, rec):
    port, process = server
    seed = snapshot(directory / "handmade.db")
    state = compare(directory, "initial", rec)
    assert state == seed
    count = 0

    def check(wire, status):
        nonlocal count, state
        count += 1
        rec.case = count
        try:
            result = exchange(port, wire, status)
            rec.response(wire, status, result)
            if status is None:
                return
            if wire.startswith(b"POST "):
                immediate = compare(directory, "after request", rec)
                if 400 <= status < 500:
                    assert immediate == state, "rejected write changed storage"
                pending = drain(process)
                rec.line({"drain": pending.decode()})
                state = compare(directory, "after drain", rec)
                if pending == b"idle":
                    assert immediate == state, "unrequested derive"
            return result[1:]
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
        setup_cases(request, post, directory, mode)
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
    # Not recorded (the date changes daily): `{"today": "YYYY-MM-DD"}` in Playd's zone, for the 3DS app's clock check.
    _, _, time = exchange(port, b"GET /v1/time HTTP/1.1\n\n", 200)
    assert list(time) == ["today"] and re.fullmatch(r"\d{4}-\d{2}-\d{2}", time["today"]), time
    request("/ea-signin")
    request("/unknown", 404)
    for path in ["/", "/game/no", "/game/steam%7C480/achievements", "/replay", "/replay/cover/7",
                 "/game/steam%7C480/card-art/poster"]:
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
    # The game page's share card art (share_card.rs): the page's own poster through the same proxy, nothing else.
    assert request("/game/steam%7C480/card-art/poster", 200, COOKIE)[1] == bytes([0, 255, 42])
    for path in ["/game/steam%7C480/card-art/", "/game/steam%7C480/card-art/logo", "/game/no/card-art/poster",
                 "/game/steam%7C0/card-art/poster", "/game/steam%7C480/card-art/poster/x"]:
        request(path, 404, COOKIE)
    resources = RESOURCES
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
        assert "Query " in post(search, 200, headers, term)[1]["html"]
    post(search, 400, FULL, b"{}")
    # GET /v1/plays (4.4): the play of a range of local days, for clients on the TV. Receiver token only; reads only.
    plays = "/v1/plays"
    for headers in [{}, PHONE, COOKIE, {"Authorization": "Bearer bad"}]:
        request(plays, 401, headers)
    for query in ["", "?from=2026-12-01", "?from=2026-11-20&to=2026-12-05", "?from=2025-12-18"]:
        assert "games" in request(plays + query, 200, FULL)[1]
    for query in ["?from=bad", "?to=2026-02-30", "?from=2026-12-19", "?from=2025-12-17", "?from=2026-12-1"]:
        request(plays + query, 400, FULL)
    post(plays, 404, FULL)
    assert compare(directory, "R4a reads", rec) == seed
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
    setup_cases(request, post, directory, mode)
    # R4d's expectations assume the seed's artwork matches, so they run before R4c's edits change them.
    catalogue_cases(request, post, directory)
    decision_cases(request, post)
    storage_cases(request, post, directory, row)
    return count


# A made-up 3DS play day as tools/import-3ds and the 3DS uploader send it (WP17).
THREE_DS_DAY = {"source": "import:3ds", "kind": "daily", "observed_at": "2026-12-14T00:00:00Z",
                "source_game_id": "3ds:0004000000f00d00", "title": "Fixture Title", "platform": "nintendo3ds",
                "payload": {"date": "2026-12-14", "minutes": 30, "launches": 1},
                "dedupe_key": "import:3ds:0004000000f00d00:2026-12-14"}


def setup_cases(request, post, directory, mode):
    """R4e: setup, sign-in, server buttons, the phone's EA sign-in and the TV's refresh, against fake secrets, scheduler
    and clients. A 4xx must leave the fake secrets and bookings alone unless `writes` says it counts a try."""
    home = mode != "shield"
    setup, nintendo, server, sign_in = "/v1/setup", "/v1/setup/nintendo", "/v1/server", "/v1/sign-in"
    ea, refresh = "/v1/ea-session", "/v1/refresh"

    def stored():
        return json.loads((directory / f"{HOST}.fakes.json").read_bytes())

    def send(path, value, status=200, headers=BROWSER, writes=False):
        before = fakes(directory)
        body = value if isinstance(value, bytes) else json.dumps(value, separators=(",", ":")).encode()
        result = post(path, status, headers, body)
        if 400 <= status < 500 and not writes:
            after = fakes(directory)
            assert (after["secrets"], after["booked"]) == (before["secrets"], before["booked"]), path
        return result[1]

    def limits(path, headers, limit, content=b"{}"):
        post(path, 411, headers)
        post(path, 411, headers | {"Transfer-Encoding": "chunked"}, content)
        post(path, 411, headers | {"Content-Length": "-1"})
        post(path, 413, headers | {"Content-Length": limit + 1})
        post(path, 400, headers | {"Content-Length": 10}, content)

    if mode == "unprovisioned":
        send(sign_in, {"code": "ABCD-EFGH"}, 503, ORIGIN)
        for path in [setup, nintendo, server]:
            send(path, {"action": "start"}, 401)
            send(path, {"action": "start"}, 401, FULL)
        send(ea, {"remid": "fixture-refused"}, 422, PHONE)
        assert send(refresh, {"console": "switch"}, headers={}) == {"console": "switch", "run_at": "2026-12-18T21:03:00Z"}
        return

    for path in [setup, nintendo, server, sign_in, ea, refresh]:
        request(path, 404, BROWSER)
    browser = [setup, nintendo] + ([server] if home else [])
    for path in browser:
        for headers in [{}, PHONE, {"Authorization": "Bearer bad"}]:
            send(path, {}, 401, headers)
        for headers in [COOKIE, COOKIE | ORIGIN, COOKIE | CSRF, BROWSER | {"X-CSRF": "bad"},
                        BROWSER | {"Origin": "http://evil.test"}, BROWSER | {"Origin": "null"}]:
            send(path, {}, 403, headers)
        limits(path, BROWSER, 65536)
        for bad in [b"", b"nope", b"[]", b"{}"]:
            send(path, bad, 400)
    if not home:
        for path in [server, sign_in]:
            send(path, {"action": "sign-in", "code": "ABCD-EFGH"}, 404, BROWSER)
            send(path, {"action": "sign-in", "code": "ABCD-EFGH"}, 404, ORIGIN)

    if home:
        pair = send(server, {"action": "pair", "origin": "http://192.168.1.30:8473"})
        assert pair["address"] == "192.168.1.20:8473" and pair["svg"].startswith("<svg")

    # WP17: the 3DS's pairing code (Settings on the home server), its one exchange for the 3DS token, and that token's
    # scope. Without a code a try writes nothing; with one it counts.
    pair_3ds = "/v1/pair-3ds"
    send(pair_3ds, {"code": "ABCD-EFGH"}, 401, {})
    for bad in [b"nope", b"{}", b'{"code":5}']:
        send(pair_3ds, bad, 400, {})
    if home:
        made = send(server, {"action": "pair-3ds", "origin": "http://192.168.1.30:8473"})
        assert made["address"] == "192.168.1.20:8473" and made["minutes"] == 10 and len(made["code"]) == 9
        three_ds = stored()["secrets"]["3ds.token"]
        send(pair_3ds, {"code": "ABCD-EFGH"}, 401, {}, writes=True)
        assert send(pair_3ds, {"code": made["code"].lower().replace("-", "")}, headers={}) == {"token": three_ds}
        send(pair_3ds, {"code": made["code"]}, 401, {})
        bearer = {"Authorization": "Bearer " + three_ds}
        day = THREE_DS_DAY
        send("/v1/observations", [day, day | {"platform": "switch", "dedupe_key": "x"}], 403, bearer)
        send("/v1/observations", [day | {"kind": "total", "payload": {"minutes": 30}}], 403, bearer)
        send("/v1/observations", [day | {"source": "import:other", "dedupe_key": "y"}], 403, bearer)
        send("/v1/restore", [day], 401, bearer)
        send(setup, {"key": "steam.id", "value": "76561190000000002"}, 401, bearer)
        send("/v1/report-session", b"", 401, bearer)

    # Settings' values: shapes, unknown and app-made keys, the keys a new value clears, bearer saves.
    for bad in [{"key": "steam.apikey", "value": "x"}, {"key": "receiver.token", "value": "a" * 64},
                {"key": "signin.owner", "value": "x"}, {"key": "steam.id"}, {"key": "steam.id", "value": 5},
                {"key": "steam.id", "value": "76561190000000002", "x": 1}, {"key": "tailscale.host", "value": "nope"},
                {"key": "psn.npsso", "value": "f" * 63}, {"key": "nintendo.session", "value": "f" * 32}]:
        send(setup, bad, 400)
    assert send(setup, {"key": "steam.apikey", "value": " FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF\n"}) == {
        "stored": 1, "key": "steam.apikey", "shown": "\u2022\u2022\u2022\u2022FFFF"}
    assert send(setup, {"key": "steam.id", "value": "76561190000000002"})["shown"] == "76561190000000002"
    send(setup, {"key": "psn.npsso", "value": "f" * 64})
    send(setup, {"key": "igdb.secret", "value": "f" * 20})
    send(setup, {"key": "tailscale.host", "value": "playd.tail1234.ts.net"})
    send(setup, {"key": "xbox.openxbl", "value": "fixture-openxbl"}, headers=FULL)
    send(setup, json.dumps({"key": "steamgriddb.apikey", "value": "f" * 16}).encode().ljust(65536))
    secrets = stored()["secrets"]
    assert "psn.refresh" not in secrets and "igdb.token" not in secrets and "igdb.token.expires" not in secrets
    assert [b.get("soon") for b in stored()["booked"]][-6:] == [
        "settings: steam.apikey saved", "settings: steam.id saved", "settings: psn.npsso saved",
        "settings: igdb.secret saved", "settings: xbox.openxbl saved", "settings: steamgriddb.apikey saved"]
    if home:
        assert send(server, {"action": "pair"})["svg"] != pair["svg"]

    # The Nintendo sign-in: start, then the pasted link, with each way the exchange can fail.
    send(nintendo, {"action": "finish", "link": "x"}, 400)
    send(nintendo, {"action": "other"}, 400)
    url = send(nintendo, {"action": "start"})["url"]
    state = parse_qs(urlparse(url).query)["state"][0]
    assert url.startswith("https://accounts.nintendo.com/connect/1.0.0/authorize?state=")

    def link(code, st=state):
        return f"npf54789befb391a838://auth#session_token_code={code}&state={st}&session_state=x"

    for bad in [{"action": "finish"}, {"action": "finish", "link": 5}, {"action": "finish", "link": "https://example.test/"},
                {"action": "finish", "link": link("fixture-code-ok", "other")},
                {"action": "finish", "link": "npf54789befb391a838://auth#state=" + state},
                {"action": "finish", "link": "npf54789befb391a838://auth#session_token_code=&state=" + state}]:
        send(nintendo, bad, 400)
    for code in ["fixture-code-bad", "fixture-code-down", "fixture-code-busy", "fixture-code-empty"]:
        send(nintendo, {"action": "finish", "link": link(code)}, 400)
    assert send(nintendo, {"action": "finish", "link": " " + link("fixture-code-ok") + " "}) == {
        "stored": 1, "key": "nintendo.session", "shown": "\u2022\u2022\u2022\u20220001"}
    send(nintendo, {"action": "finish", "link": link("fixture-code-ok")}, 400)
    assert stored()["http"][-1]["url"] == "https://accounts.nintendo.com/connect/1.0.0/api/session_token"

    # The phone's EA sign-in: the phone token only, checked with EA before anything is kept.
    for headers in [{}, FULL, COOKIE, BROWSER, {"Authorization": "Bearer bad"}]:
        send(ea, {"remid": "fixture-ok"}, 401, headers)
    limits(ea, PHONE, 4096)
    for bad in [b"[]", b"nope", {"remid": "x", "other": "y"}, {"remid": 5}, {"sid": "", "remid": ""}, {"_nx_mpcid": "x"}]:
        send(ea, bad, 400, PHONE)
    for value, status in [("fixture-refused", 422), ("fixture-blank", 422), ("fixture-down", 502),
                          ("fixture-busy", 502), ("fixture-error", 502)]:
        send(ea, {"remid": value}, status, PHONE)
    assert send(ea, {"sid": "fixture-sid", "remid": "fixture-ok", "_nx_mpcid": "old"}, headers=PHONE) == {"stored": 1}
    assert send(ea, b'{"remid":"fixture-ok"}'.ljust(4096), headers=PHONE) == {"stored": 1}
    assert [b.get("soon") for b in stored()["booked"]][-2:] == ["ea sign-in", "ea sign-in"]

    # The TV's nudge: no token, 1 KB, the early run booked and moved.
    limits(refresh, {}, 1024)
    for bad in [b"{}", b'{"console":"PS5"}', b'{"console":5}', b"[]", b"nope", b""]:
        send(refresh, bad, 400, {})
    for console in ["xbox", "ps5", "switch"]:
        assert send(refresh, {"console": console, "why": "input changed"}, headers=COOKIE) == {
            "console": console, "run_at": "2026-12-18T21:03:00Z"}
    send(refresh, b'{"console":"xbox"}'.ljust(1024), headers={})
    assert [b.get("force_psn") for b in stored()["booked"]][-4:] == [False, True, True, True]
    if not home:
        return

    # Settings' server buttons and the sign-in page.
    for bad in [{"action": "x"}, {"action": "time-zone", "zone": "+02:00"}, {"action": "time-zone", "zone": 5},
                {"action": "time-zone", "zone": "Mars/Base"}, {"action": "time-zone", "zone": "Z"}]:
        send(server, bad, 400)
    for value, zone, rebuilt in [("", "Europe/London", False), (" Asia/Tokyo ", "Asia/Tokyo", True),
                                 ("Asia/Tokyo", "Asia/Tokyo", False), ("Europe/London", "Europe/London", True), (None, "Europe/London", False)]:
        assert send(server, {"action": "time-zone", "zone": value}) == {"zone": zone, "rebuilt": rebuilt}
    assert "time.zone" not in stored()["secrets"]

    def issue():
        answer = send(server, {"action": "sign-in", "origin": "http://playd.test:8473"})
        assert answer["link"] == "http://192.168.1.20:8473/?code=" + answer["code"].replace("-", "")
        assert answer["minutes"] == 15 and answer["svg"].startswith("<svg")
        return answer["code"]

    code = issue()
    good = json.dumps({"code": code.lower().replace("-", " ")}).encode()
    for headers in [{"Host": "playd.test:8473"}, ORIGIN | {"Origin": "http://evil.test"},
                    {"Host": "playd.test:8473", "Referer": "http://other.test:8473/"}]:
        send(sign_in, good, 403, headers)
    limits(sign_in, ORIGIN, 1024)
    for bad in [b"[]", b"nope", {"code": 5}, {"other": code}]:
        send(sign_in, bad, 400, ORIGIN)
    send(sign_in, {"code": "WRONG-CODE"}, 403, ORIGIN, writes=True)
    assert json.loads(stored()["secrets"]["signin.code"])["tries"] == 1
    h, answer = post(sign_in, 200, ORIGIN, good)
    assert answer == {"first": True, "token": TOKEN}
    assert h["Set-Cookie"] == f"pt_session={SESSION}; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000"
    send(sign_in, good, 403, ORIGIN)
    code = issue()
    issue_again = issue()
    send(sign_in, {"code": code}, 403, ORIGIN, writes=True)
    assert send(sign_in, {"code": issue_again}, headers={"Host": "playd.test:8473", "Referer": "http://playd.test:8473/"}) == {"first": False}
    code = issue()
    for _ in range(5):
        send(sign_in, {"code": "ABCD-EFGH"}, 403, ORIGIN, writes=True)
    assert "signin.code" not in stored()["secrets"]
    send(sign_in, {"code": code}, 403, ORIGIN)
    send(sign_in, (b'{"code":"' + code.encode() + b'"}').ljust(1024), 403, ORIGIN)


def catalogue_cases(request, post, directory):
    """R4d: Continue Playing, Start Playing, Discover, Add played games, search and the artwork picker."""
    def send(path, value, status=200, headers=BROWSER):
        body = value if isinstance(value, bytes) else json.dumps(value, ensure_ascii=False).encode()
        return post(path, status, headers, body)[1]

    def reload(*paths):
        for path in ("/", *paths):
            request(path, 200, COOKIE)

    def restore(rows):
        base = {"source": "manual", "observed_at": CTX["now"], "payload": {}}
        assert send("/v1/restore", [base | r for r in rows], headers=FULL)["stored"] == len(rows)

    paths = ["/v1/continue", "/v1/want", "/v1/want/move", "/v1/want/search", "/v1/discover",
             "/v1/played/bulk", "/v1/art-options", "/v1/thumbnails"]
    for path in paths:
        for headers in [{}, PHONE]:
            post(path, 401, headers)
        post(path, 403, COOKIE | ORIGIN)
        post(path, 411, FULL)
        post(path, 413, FULL | {"Content-Length": 65537})
        post(path, 400, FULL | {"Content-Length": 9}, b"{}")
        send(path, b"not json", 400)
        send(path, b"[1]", 400)
        request(path, 404, COOKIE)
    for path in paths[:4] + paths[5:]:
        send(path, {}, 400)

    cont = "/v1/continue"
    for drop in [True, False, True]:
        assert send(cont, {"game": "/game/psn%7CPPSA90001_00", "drop": drop}) == {"stored": 1}
    send(cont, {"game": "/game/steam%7C480", "drop": True}, headers=FULL)
    for bad in [{"game": "/game/steam%7C999", "drop": True}, {"game": "/game/steam%7C480"},
                {"game": "/game/steam%7C480", "drop": "true"}, {"game": 5, "drop": True},
                {"game": "/game/", "drop": False}, {"game": "steam|480", "drop": False}]:
        send(cont, bad, 400)
    reload("/game/steam%7C480")

    want, move = "/v1/want", "/v1/want/move"
    t = {"add": True}
    for value in [t | {"title": " Outer \t  Wilds "}, t | {"title": "Harbour Lights", "igdbId": 1005, "coverId": "co1005", "year": 2023},
                  t | {"title": "Night <Owl> & \"Friends\"", "igdbId": "1002"}, t | {"title": "星 🚀", "igdbId": 1003, "year": "2027"},
                  {"title": "outer wilds", "add": False}, t | {"title": "Lunar Field", "igdbId": 1006}]:
        assert send(want, value) == {"stored": 1}
    for bad in [t | {"title": ""}, t | {"title": "   "}, t | {"title": "a" * 1001}, t | {"title": "a\u0007b"}, t | {"title": 5},
                t | {"title": "x", "igdbId": "abc"}, t | {"title": "x", "igdbId": 0}, t | {"title": "x", "year": 2020},
                t | {"title": "x", "igdbId": 7.5}, t | {"title": "x", "igdbId": 7, "coverId": "bad id"},
                t | {"title": "x", "igdbId": 7, "year": 999}, {"title": "x"}, {"title": "x", "add": "true"}]:
        send(want, bad, 400)
    for value in [{"move": "1002", "before": "1005"}, {"move": "1005", "before": None}, {"move": "1003", "before": "1002"}]:
        assert send(move, value) == {"stored": 1}
    for bad in [{"move": "9999", "before": None}, {"move": "1002", "before": "9999"}, {"move": "1002", "before": "1002"},
                {"move": "1002"}, {"move": " ", "before": None}, {"move": 1002, "before": None}]:
        send(move, bad, 400)
    reload("/game/start%7C1005", "/game/start%7C1002")

    for path in ["/v1/want/search", "/v1/search"]:
        for title in [" Lantern ", "Night <Owl>", "nothing", "a" * 200]:
            assert "html" in send(path, {"title": title})
        for title in ["busy", "offline", "garbled", "", "\u0001", "a" * 1001]:
            send(path, {"title": title}, 400)
        send(path, {"title": 7}, 400)

    disc = "/v1/discover"
    assert send(disc, {})["html"]
    for value in [{"played": 1002}, {"played": "1004", "platforms": [130, 6]}, {"played": 1002},
                  {"played": 990001}, {"unplay": 1004}, {"unplay": 5555}, {"dismiss": 1001}, {"dismiss": "1003"},
                  {"dismiss": 990001}, {"restore": "1003"}, {"restore": "nope"}, {"played": 1006, "open": True},
                  {"editPlayed": 1002, "platforms": [6, 14]}, {"editPlayed": "1002", "platforms": [14, 6]},
                  {"played": 1004, "unplay": 1004}, {"other": 1}]:
        send(disc, value)
    for bad in [{"played": 123456}, {"played": "abc"}, {"played": 1002.0}, {"played": None}, {"dismiss": 999},
                {"dismiss": None}, {"editPlayed": 1003}, {"editPlayed": 1002}, {"editPlayed": 1002, "platforms": [99999]},
                {"editPlayed": 1002, "platforms": "6"}, {"played": 1005, "platforms": [6.5]}]:
        send(disc, bad, 400)
    reload("/game/played%7C1002", "/game/played%7C990001")

    bulk = "/v1/played/bulk"
    for value in [{"browse": 6}, {"browse": "48", "offset": 40}, {"browse": 130, "filter": " Lantern  Keep "},
                  {"browse": 6, "filter": "nothing"}]:
        assert set(send(bulk, value)) == {"html", "more"}
    for bad in [{"browse": 999}, {"browse": -3}, {"browse": 6, "offset": 3}, {"browse": 6, "offset": 1000},
                {"browse": 6, "filter": "busy"}, {"browse": 6, "filter": "offline"}, {"browse": 6, "filter": "garbled"}]:
        send(bulk, bad, 400)
    lines = "\n".join(["Lantern Keep (PC, 2020)", "Quiet Gem\tSwitch", "Night Owl - PS4", "  ", "Lunar Field | 2021",
                       "Harbour Lights [Switch]", "Paper Crown", "lantern keep (pc)", "Unknown Thing"])
    for value in [{"match": lines, "platform": "6"}, {"match": lines, "start": 5}, {"match": "Moss Garden", "platform": None},
                  {"match": "nothing"}, {"match": lines, "platform": "abc", "start": "5"}]:
        assert set(send(bulk, value)) == {"html", "total", "next"}
    for bad in [{"match": ""}, {"match": "x", "start": 1}, {"match": "x", "start": -1}, {"match": "x", "platform": "999"},
                {"match": "x", "platform": "0"}, {"match": "busy"}, {"match": "\n".join(f"Game {i}" for i in range(201))}]:
        send(bulk, bad, 400)
    saves = [{"id": 1001, "platforms": [6], "completed": True}, {"id": "1004"}, {"id": 990001, "completed": True},
             {"id": 1002, "completed": True}, {"id": 1008, "platforms": [14, 6]}, {"id": 1001, "platforms": [48]}]
    assert send(bulk, {"save": saves}) == {"stored": 2}  # 1002, 1004 and 990001 are already played; 1001 once
    assert send(bulk, {"save": [{"id": 1001}]}) == {"stored": 0}
    for bad in [{"save": [{"id": 424242}]}, {"save": [{"id": 1003}, {"id": 424242}]}, {"save": []}, {"save": {}},
                {"save": [{"id": 1003, "completed": "yes"}]}, {"save": [{"id": 1003, "platforms": [1]}]},
                {"save": [{"id": "x"}]}, {"save": [{"id": 1003}] * 201}]:
        send(bulk, bad, 400)
    # A failed completion row rolls back the played rows of the same save, and no details are fetched.
    before = snapshot(directory / f"{HOST}.db")
    send(bulk, {"save": [{"id": 1007}]}, 400)
    send(bulk, {"save": [{"id": 1005}, {"id": 1009, "completed": True}]}, 500)
    assert before == snapshot(directory / f"{HOST}.db")
    reload("/game/played%7C1001", "/game/played%7C1008")

    # Library matches and tastes, through restored decisions: an IGDB pin, a SteamGridDB pin and ratings.
    steam = {"source": "steam", "source_game_id": "480"}
    restore([{"kind": "art", "dedupe_key": "r4d-igdb", "payload": {"key": steam, "use": "igdb", "igdb_id": 1001}},
             {"kind": "art", "dedupe_key": "r4d-sgdb", "payload": {"key": steam, "use": "sgdb", "sgdb_id": 4242}},
             {"kind": "pref", "dedupe_key": "r4d-rating", "payload": {"game": steam, "pref": "rating", "value": 5}},
             {"kind": "pref", "dedupe_key": "r4d-fav", "payload": {
                 "game": {"source": "played", "source_game_id": "1004"}, "pref": "favourite", "value": 1}}])
    for path in ["/v1/search", "/v1/want/search"]:
        send(path, {"title": "Lantern"})
    for value in [{}, {"unplay": 1004}, {"dismiss": 1002}, {"restore": "1001"}, {"unplay": 1001}, {"played": 1004}]:
        send(disc, value)
    send(bulk, {"browse": 6})

    opts, thumbs = "/v1/art-options", "/v1/thumbnails"
    for role in ["poster", "backdrop", "logo", "icon", "landscape"]:
        assert send(opts, {"sgdbId": "4242", "role": role})["images"] is not None
    send(opts, {"sgdbId": 4242, "role": "poster"}, headers=FULL)
    for bad in [{"sgdbId": "77", "role": "poster"}, {"sgdbId": "x", "role": "poster"}, {"sgdbId": "4242"},
                {"sgdbId": "4242", "role": "banner"}, {"role": "poster"}]:
        send(opts, bad, 400)
    assert all(isinstance(u, str) for u in send(thumbs, b"4242")["images"])
    for bad in [b"nope", b"77", b'{"sgdbId":"4242"}']:
        send(thumbs, bad, 400)
    reload("/game/steam%7C480")


def storage_cases(request, post, directory, row):
    obs = "/v1/observations"

    def send(path, value, status=200, headers=FULL):
        return post(path, status, headers, json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode())[1]

    restore, export, gpg = "/v1/restore", "/v1/export", "/v1/gpg"
    for headers in [{}, PHONE, BROWSER]:
        request(export, 401, headers)
        for path in [restore, gpg]:
            post(path, 401, headers)
    for path, content in [(restore, b"[]"), (gpg, b"{}")]:
        request(path, 404, FULL)
        post(path, 411, FULL)
        post(path, 411, FULL | {"Transfer-Encoding": "chunked"}, content)
        post(path, 413, FULL | {"Content-Length": 1048577})
        post(path, 400, FULL | {"Content-Length": 10}, content)
        post(path, 200, FULL, content.ljust(1048576))
    post(export, 404, FULL)
    for query in ["since=-1", "since=bad", "since=9223372036854775808", "limit=0", "limit=2147483648", "limit="]:
        request(export + "?" + query, 400, FULL)
    h, first = request(export + "?limit=2", 200, FULL)
    assert h["X-More"] == "1" and len(first) == 2
    assert send(restore, first) == {"stored": 0, "duplicates": 2}
    h, rest = request(export + "?since=" + h["X-Last-Id"], 200, FULL)
    assert rest[0]["id"] > first[-1]["id"] and h["X-More"] == "0"
    h, empty = request(export + "?since=9223372036854775807", 200, FULL)
    assert not empty and h["X-More"] == "0" and h["X-Last-Id"] == "9223372036854775807"

    # Failed inserts must undo the preceding successful statement too.
    earlier = row | {"dedupe_key": "rollback"}
    for path in [obs, restore]:
        before = snapshot(directory / f"{HOST}.db")
        send(path, [earlier, row | {"dedupe_key": "fixture-failure"}], 500)
        send(path, [earlier, row | {"source": "unknown"}], 400)
        assert before == snapshot(directory / f"{HOST}.db")
    send(obs, [row | {"dedupe_key": None}], 400)
    send(obs, [row | {"source": "import:old"}], 400)
    send(obs, [row | {"source": "tv", "kind": "console_on", "dedupe_key": "tv-1"}])
    send(obs, [row | {"source": "import:old", "kind": "daily", "dedupe_key": "day-1"}])
    send(restore, [row | {"source": "import:INVALID"}], 400)
    send(restore, [row | {"payload": {"s": "x" * 8185}}], 400)
    send(restore, [row | {"payload": {"s": "x" * 8184}, "dedupe_key": "max-payload"}])
    send(restore, [row | {"source": s, "dedupe_key": "restore-" + s}
                   for s in ("psn", "xbox", "steam", "ea", "nintendo", "mac", "tv", "android", "gpg", "manual")])
    play = row | {"dedupe_key": "session2", "title": "Night", "platform": "android",
                  "source_game_id": "com.example.night", "payload": {
                      "start": "2026-12-15T22:00:00Z", "end": "2026-12-15T22:30:00Z"}}
    assert send(obs, [play, play], headers=PHONE) == {"stored": 1, "duplicates": 1}
    assert send(obs, [play], headers=PHONE) == {"stored": 0, "duplicates": 1}
    send(obs, [play, play | {"source": "mac", "dedupe_key": "desktop"}])
    legacy = row | {"id": 900000, "source": "import:old", "kind": "total", "dedupe_key": None,
                    "title": "星", "payload": {"minutes": 10, "nested": [{"q": 1, "a": "</x>"}, None]}}
    for stored in [1, 0]:
        assert send(restore, [legacy]) == {"stored": stored, "duplicates": 1 - stored}
    last = request(export, 200, FULL)[1][-1]
    assert last["id"] != legacy["id"] and last["dedupe_key"].startswith("restore:") and last["payload"] == legacy["payload"]
    assert send(restore, [row | {"extra": {"other": 1}}, legacy, legacy | {"title": "Two"}]) == {
        "stored": 1, "duplicates": 2}
    for n, code in [(5000, 200), (5001, 400)]:
        send(restore, [row] * n, code)
    key = {"source": "steam", "source_game_id": "480"}
    art = row | {"kind": "art", "source": "manual", "dedupe_key": None}
    send(restore, [art | {"payload": {"key": key, "use": "sgdb", "sgdb_id": 12}},
                   art | {"payload": {"key": key, "use": "igdb", "igdb_slug": "example"}},
                   art | {"payload": {"key": key | {"source_game_id": "900001"}, "use": "platform"}}])
    send(restore, [art | {"observed_at": "2020-01-01T00:00:00Z", "payload": {"key": key, "use": "platform"}}])

    for field, cap in [("games", 2000), ("achievements", 20000)]:
        send(gpg, {field: {}}, 400)
        assert send(gpg, {field: [None] * cap})["skipped"] == cap
        send(gpg, {field: [None] * (cap + 1)}, 400)
    game = {"package": "com.example.cards", "app_id": "11", "name": "Cards", "unlocked": 1,
            "total": 2, "last_played": "2026-12-15T20:00:00Z"}
    item = {"app_id": "11", "id": "win", "name": "First win", "xp": 100, "rarity": 12.5,
            "unlocked_at": game["last_played"], "icon": "https://lh3.googleusercontent.com/a1"}
    before = snapshot(directory / f"{HOST}.db")
    send(gpg, {"games": [game], "achievements": [item, item | {"id": "fixture-failure"}]}, 500)
    after = snapshot(directory / f"{HOST}.db")
    assert len(after.pop("runs")[1]) == len(before.pop("runs")[1]) + 1 and before == after
    for stored in [1, 0]:
        assert send(gpg, {"games": [game, game], "achievements": [item, item, None]}) == {
            "games": 1, "achievements": 1, "skipped": 3, "stored": stored}
    send(gpg, {"games": [game], "achievements": [item | {"icon": None, "rarity": None}],
               "fetched_at": "2026-12-16T10:00:00Z"})
    send(gpg, {"games": [game | {"unlocked": 2}], "achievements": [item | {"id": "end", "name": "Finish the story"}]})

    icon = "/v1/android-icon/com.example.night"
    upload = PHONE | {"Content-Type": "image/png"}
    request(icon, 404, COOKIE)
    for headers in [{}, FULL, PHONE]:
        request(icon, 401, headers)
    for headers in [{}, FULL, BROWSER]:
        post(icon, 401, headers)
    for suffix in ["", "a", "a.3", "a.b/c", "a." + "b" * 254]:
        request("/v1/android-icon/" + suffix, 400)
    request(icon, 404, method="PUT")
    post(icon, 400, PHONE)
    post(icon, 411, upload)
    post(icon, 411, upload, b"")
    post(icon, 411, upload | {"Transfer-Encoding": "chunked"}, b"x")
    post(icon, 413, upload | {"Content-Length": 96 * 1024 + 1})
    post(icon, 400, upload | {"Content-Length": 20}, b"abc")
    for bad in [b"bad", png(143), png(145), png(144)[:40]]:
        post(icon, 400, upload, bad)
    post(icon + "unknown", 400, upload, png(144))
    post(icon, 200, upload, png(144).ljust(96 * 1024, b"X"))
    h, image = request(icon, 200, COOKIE)
    assert h["Cache-Control"] == "private, max-age=3600" and h["X-Content-Type-Options"] == "nosniff"
    assert image.startswith(b"\x89PNG") and len(image) < 96 * 1024
    post(icon, 200, upload, png(144, noise=True))
    assert request(icon, 200, COOKIE)[1].count(b"IDAT") == 3
    send(restore, [art | {"kind": "visibility", "title": "Night", "payload": {
        "hidden": True, "keys": [{"source": "android", "source_game_id": "com.example.night"}]}}])
    post(icon, 200, upload, png(144, 43))
    assert request(icon, 200, COOKIE)[1] != image

    # Large cases last, to keep the per-request full database comparisons cheap.
    cursor = request(export, 200, FULL)[0]["X-Last-Id"]

    def bulk(start, n, payload):
        rows = [art | {"dedupe_key": f"page-{i}", "payload": payload} for i in range(start, start + n)]
        assert send(restore, rows)["stored"] == n

    bulk(0, 5000, {})
    bulk(5000, 1, {})
    h, page = request(export + "?limit=9999&since=" + cursor, 200, FULL)
    assert len(page) == 5000 and h["X-More"] == "1"
    cursor = request(export + "?since=" + h["X-Last-Id"], 200, FULL)[0]["X-Last-Id"]
    for i in range(3):
        bulk(6000 + i * 100, 100, {"note": "é" * 4000})
    h, page = request(export + "?since=" + cursor, 200, FULL)
    assert 200 < len(page) < 300 and h["X-More"] == "1"
    h, tail = request(export + "?since=" + h["X-Last-Id"], 200, FULL)
    assert len(page) + len(tail) == 300 and h["X-More"] == "0"

    # WP17: the 3DS token's one accepted batch, last so the new game leaves the earlier cases' ids alone. Paired in
    # setup_cases on the home server only; each accepted batch is a runs row (the 3DS's "Last send").
    three_ds = json.loads((directory / f"{HOST}.fakes.json").read_bytes())["secrets"].get("3ds.token")
    if three_ds:
        bearer = {"Authorization": "Bearer " + three_ds}
        assert send(obs, [THREE_DS_DAY], headers=bearer) == {"stored": 1, "duplicates": 0}
        assert send(obs, [THREE_DS_DAY], headers=bearer) == {"stored": 0, "duplicates": 1}


# ---- WP16 R4c: report decisions ----

def decision_cases(request, post):
    """Resolve, art, story, goal and preference decisions. Each POST compares every table; pages reload after edits."""
    def key(source, game_id):
        return {"source": source, "source_game_id": game_id}

    def send(path, value, status=200, headers=BROWSER):
        body = value if isinstance(value, bytes) else json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode()
        return post(path, status, headers, body)[1]

    def reload(*keys):
        request("/", 200, COOKIE)
        for k in keys:
            path = "/game/" + k["source"].replace(":", "%3A") + "%7C" + k["source_game_id"]
            request(path, 200, COOKIE)
            if k["source"] not in ("played", "start"):
                request(path + "/achievements", 200, COOKIE)

    resolve, art, story, goals, prefs = "/v1/resolve", "/v1/art", "/v1/story", "/v1/goals", "/v1/prefs"
    quest, crown, ember, moss = key("steam", "480"), key("steam", "900008"), key("steam", "900004"), key("steam", "900005")
    switch, lantern, starfall = key("nintendo", "0100900000000004"), key("psn", "CUSA90002_00"), key("psn", "PPSA90001_00")
    starfall_steam, hidden = key("steam", "900001"), key("psn", "CUSA90010_00")

    # The checks every browser action shares, with the decision limits.
    for path in (resolve, art, story, goals, prefs):
        for headers in [{}, PHONE, {"Authorization": "Bearer bad"}]:
            post(path, 401, headers)
        for headers in [COOKIE, COOKIE | ORIGIN, BROWSER | {"X-CSRF": "bad"}, BROWSER | {"Origin": "http://evil.test"}]:
            post(path, 403, headers)
        request(path, 404, BROWSER)
        post(path, 411, BROWSER)
        post(path, 411, BROWSER | {"Transfer-Encoding": "chunked"}, b"{}")
        post(path, 413, BROWSER | {"Content-Length": 65537})
        post(path, 400, BROWSER | {"Content-Length": 10}, b"{}")
        for bad in [b"", b"null", b"{", b"[1", b"\xff"]:
            send(path, bad, 400)
        send(path, b" {} ".ljust(65536), 400, FULL)

    # Resolve: refusals store nothing, though ids are still taken for the actions built before the failure.
    for bad in [[], [{"action": "hide", "keys": [quest]}] * 33, [1], {"action": "x"}, {"action": "merge", "a": quest, "b": quest},
                {"action": "merge", "a": quest}, {"action": "merge", "a": quest, "b": key("steam", "nope")},
                {"action": "split", "keys": []}, {"action": "split", "keys": [quest] * 65}, {"action": "split"},
                {"action": "split", "keys": "x"}, {"action": "reset", "keys": [quest, {"source": "steam"}]},
                {"action": "primary", "a": key("s" * 201, "1")}, {"action": "primary", "a": key("steam", 480)},
                {"action": "restore", "keys": [quest]}, {"action": "hide", "keys": [key("steam", "nope")]},
                {"action": "assign", "interval": {"device": "PS5", "start": "yesterday"}, "game": quest},
                {"action": "assign", "interval": {"device": " " * 3, "start": CTX["now"]}, "game": quest},
                {"action": "assign", "interval": {"device": "x" * 33, "start": CTX["now"]}, "game": quest},
                {"action": "assign", "interval": {"start": CTX["now"]}, "game": quest},
                {"action": "assign", "interval": [], "game": quest},
                {"action": "assign", "interval": {"device": "PS5"}, "game": quest},
                [{"action": "primary", "a": quest}, {"action": "split", "keys": [quest, key("steam", "nope")]}],
                [{"action": "merge", "a": key("played", "1"), "b": key("played", "2")}],
                [{"action": "merge", "a": key("played", "1"), "b": quest}]]:
        send(resolve, bad, 400)
    request("/game/steam%7C900004", 200, COOKIE)
    assert send(resolve, {"action": "merge", "a": ember, "b": switch}, headers=FULL) == {"stored": 1}
    reload(ember)
    # Order inside one request and across requests at the same fixed second.
    assert send(resolve, [{"action": "split", "keys": [starfall, starfall_steam, starfall]},
                          {"action": "merge", "a": starfall_steam, "b": moss}]) == {"stored": 4}
    assert send(resolve, {"action": "split", "a": moss, "together": "false"}) == {"stored": 1}
    assert send(resolve, {"action": "split", "keys": [lantern, key("xbox", "9000003")], "together": False}) == {"stored": 2}
    assert send(resolve, [{"action": "primary", "a": starfall}, {"action": "reset", "keys": [switch]}]) == {"stored": 2}
    reload(starfall, moss, lantern, ember)
    assert send(resolve, {"action": "hide", "keys": [moss, key("psn", "PPSA90005_00")]}) == {"stored": 1}
    assert send(resolve, {"action": "restore", "keys": [hidden]}) == {"stored": 1}
    reload()
    send(resolve, {"action": "hide", "keys": [moss]}, 400)
    assert send(resolve, {"action": "restore", "keys": [moss]}) == {"stored": 1}
    assert send(resolve, {"action": "assign", "interval": {"device": " PS5 ", "start": "2026-12-15T20:00:00.5Z"},
                          "game": quest}) == {"stored": 1}
    assert send(resolve, [{"action": "reset", "keys": [starfall, starfall_steam, moss]}] * 2) == {"stored": 6}
    reload(starfall, moss, quest)

    # Preferences, including a game added by hand and platform corrections.
    played, other = key("played", "7001"), key("played", "7002")
    for igdb, title, platforms in [(7001, "Harbour Lights", [167, 130]), (7002, "Lunar Field", []), (7003, "Skipped", [999])]:
        entry = {"source": "manual", "kind": "played", "observed_at": CTX["now"], "dedupe_key": f"played:seed-{igdb}",
                 "payload": {"igdbId": igdb, "title": title, "played": True, "platforms": platforms}}
        assert send("/v1/restore", [entry], headers=FULL)["stored"] == 1
    for bad in [{}, {"game": quest, "pref": "colour", "value": 1}, {"game": quest, "pref": "rating", "value": 6},
                {"game": quest, "pref": "rating", "value": "4"}, {"game": key("steam", "nope"), "pref": "rating", "value": 4},
                {"game": key("played", "9"), "pref": "favourite", "value": 1},
                {"game": quest, "pref": "platform", "value": [167], "trackedPlatform": "ps5"},
                {"game": quest, "pref": "platform", "value": [167], "trackedPlatform": "nope"}]:
        send(prefs, bad, 400)
    # GameHeader lists the saved preferences in JVM HashMap order of an enum (identity hashes), which changes between
    # runs; a reloaded game page has at most one of rating, favourite and bookmark set.
    for value in [{"game": played, "pref": "rating", "value": 4}, {"game": other, "pref": "favourite", "value": 1},
                  {"game": crown, "pref": "bookmark", "value": 1}, {"game": quest, "pref": "rating", "value": 3},
                  {"game": quest, "pref": "rating", "value": 0},
                  {"game": quest, "pref": "platform", "value": [6, 14], "trackedPlatform": "steam"}]:
        assert send(prefs, value) == {"stored": 1}
    reload(played, other, quest, crown)

    # Story decisions, Completed on a game added by hand, and trophies (no recompute).
    end = {"source": "steam", "source_game_id": "480", "ach_id": "ACH_STORY_END"}
    for bad in [{"game": quest, "action": "nope"}, {"game": key("steam", "nope"), "action": "no_story"},
                {"game": quest, "action": "story_ach", "ach": end | {"source_game_id": "900008"}},
                {"game": played, "action": "no_story"}, {"game": key("played", "9"), "action": "finished"}]:
        send(story, bad, 400)
    for value in [{"game": quest, "action": "no_story"}, {"game": quest, "action": "story_ach", "ach": end},
                  {"game": crown, "action": "finished", "date": "2026-12-01"}, {"game": crown, "action": "perfect"},
                  {"game": crown, "action": "dlc", "dlc": "The Long Road", "mode": "track",
                   "ach": {"source": "steam", "source_game_id": "900008", "ach_id": "LONG_ROAD"}},
                  {"game": played, "action": "finished"}, {"game": other, "action": "reset"},
                  {"game": other, "action": "finished"}, {"game": quest, "action": "reset"}]:
        assert send(story, value) == {"stored": 1}
    reload(quest, crown, played, other)

    # Attach a game added by hand: platforms, rating, favourite and Completed carry over, then the entry goes.
    assert send(resolve, [{"action": "merge", "a": played, "b": ember}, {"action": "primary", "a": switch}]) == {"stored": 2}
    request("/game/played%7C7001", 404, COOKIE)
    reload(ember)
    # Lantern Keep is finished already, so only the favourite carries over.
    assert send(resolve, {"action": "merge", "a": lantern, "b": other}) == {"stored": 1}
    request("/game/played%7C7002", 404, COOKIE)
    send(resolve, {"action": "merge", "a": other, "b": lantern}, 400)
    reload(lantern)

    # Goals: a list as text, progress that finishes the story, refusals, then clearing.
    for bad in [{"game": key("steam", "nope"), "action": "clear"},
                {"game": crown, "action": "progress", "goal": "beat-the-king", "done": True},
                {"game": crown, "action": "list", "text": "[nope] Beat the king"}, {"game": crown, "action": "maybe"}]:
        send(goals, bad, 400)
    text = "Story: Beat the king\n[chest] Open every chest / 3\n# note\n"
    assert send(goals, {"game": crown, "action": "list", "text": text}) == {"stored": 1}
    for bad in [{"game": crown, "action": "progress", "goal": "nope", "done": True}]:
        send(goals, bad, 400)
    for value in [{"game": crown, "action": "progress", "goal": "open-every-chest", "done": False, "count": 2},
                  {"game": crown, "action": "progress", "goal": "beat-the-king", "done": True, "at": "2026-12-17T23:30:00Z"},
                  {"game": crown, "action": "progress", "goal": "beat-the-king", "done": True, "at": "2026-12-17T23:30:00Z"},
                  {"game": quest, "action": "list", "goals": [{"id": "side", "name": "Side quests", "group": "full", "icon": "flag"}]},
                  {"game": crown, "action": "progress", "goal": "beat-the-king", "done": False}]:
        assert send(goals, value) == {"stored": 1}
    reload(crown, quest)
    assert send(goals, {"game": crown, "action": "clear"}) == {"stored": 1}
    reload(crown)

    # Artwork and IGDB matches, applied to the art and match tables in the same transaction.
    for bad in [{"use": "nope", "keys": [quest]}, {"use": "platform"}, {"use": "platform", "sgdbId": 5, "keys": [quest]},
                {"use": "sgdb", "igdbId": 5, "keys": [quest]}, {"use": "igdb", "sgdbId": 5, "igdbId": 5, "keys": [quest]},
                {"use": "igdb", "igdbId": 1.5, "keys": [quest]}, {"use": "igdb", "igdbId": "nope", "keys": [quest]},
                {"use": "sgdb", "sgdbId": 0, "keys": [quest]}, {"use": "sgdb", "sgdbId": 12345678901, "keys": [quest]},
                {"use": "sgdb", "sgdbId": True, "keys": [quest]}, {"use": "image", "sgdbId": 5, "role": "poster", "keys": [quest]},
                {"use": "platform", "keys": [{"source": "steam"}]}]:
        send(art, bad, 400)
    for value, changed in [({"use": "platform", "keys": [quest, quest, starfall_steam]}, 2), ({"use": "sgdb", "a": quest}, 1),
                           ({"use": "sgdb", "sgdbId": "https://www.steamgriddb.com/game/5532594/x", "keys": [quest]}, 1),
                           ({"use": "sgdb", "sgdbId": 12, "keys": [crown, ember]}, 2),
                           ({"use": "igdb", "igdbId": 7, "keys": [crown]}, 1),
                           ({"use": "igdb", "igdbId": "https://www.igdb.com/games/portal-2", "keys": [crown]}, 1),
                           ({"use": "image", "sgdbId": 12, "role": "poster", "image": "auto", "keys": [crown]}, 1),
                           ({"use": "thumbnail", "sgdbId": "12", "image": "backdrop", "keys": [ember]}, 1),
                           ({"use": "platform", "keys": [key("steam", "unknown")]}, 1)]:
        assert send(art, value) == {"changed": changed}
    reload(quest, crown, ember, starfall)


def png(size, red=20, noise=False):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    pixels = (b"\0" + bytes([red, 120, 40, 180]) * size) * size
    if noise:
        pixels = b"".join(b"\0" + hashlib.shake_256(bytes([i])).digest(size * 4) for i in range(size))
    header = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


JSON_COLUMNS = {("observations", "payload"), ("source_state", "state"), ("achievements", "detail_json"),
                ("story_result", "members"), ("igdb_meta", "json")}


def canonical_json(value):
    # Keep JSON true distinct from 1 and compare numbers by value without rounding through a float.
    if isinstance(value, dict):
        return ("object", tuple((k, canonical_json(v)) for k, v in sorted(value.items())))
    if isinstance(value, list):
        return ("array", tuple(map(canonical_json, value)))
    if isinstance(value, bool):
        return ("bool", value)
    if isinstance(value, Decimal) and value == value.to_integral_value():
        return int(value)
    return value


def snapshot(file):
    """Retain column names, every id, duplicate rows and raw SQLite blobs."""
    with closing(sqlite3.connect(file.as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("BEGIN")
        result = {}
        for name, in db.execute("SELECT name FROM sqlite_master WHERE type='table'"):
            cursor = db.execute(f'SELECT * FROM "{name}"')
            columns = tuple(field[0] for field in cursor.description)
            indices = [i for i, col in enumerate(columns) if (name, col) in JSON_COLUMNS]
            rows = []
            for row in cursor:
                values = list(row)
                for i in indices:
                    if values[i] is not None:
                        values[i] = canonical_json(json.loads(values[i], parse_float=Decimal))
                rows.append(tuple(values))
            result[name] = columns, sorted(rows, key=repr)
        return result


def compare(directory, stage, rec):
    """The host's tables and fakes, recorded as what changed since the last recorded state."""
    db = snapshot(directory / f"{HOST}.db")
    rec.state(stage, db, fakes(directory))
    return db


def fakes(directory):
    """The test host's fake secret store, bookings and outbound requests (R4e), canonical per part. Secrets holding
    JSON text are compared parsed."""
    data = json.loads((directory / f"{HOST}.fakes.json").read_bytes(), parse_float=Decimal)
    for key, value in data["secrets"].items():
        try:
            data["secrets"][key] = canonical_json(json.loads(value, parse_float=Decimal))
        except ValueError:
            pass
    return {part: canonical_json(value) for part, value in data.items()}


def plain(value):
    """A canonical value (canonical_json, snapshot rows) as JSON: objects with sorted keys, true and false as themselves, a
    fractional Decimal as {"decimal": text}, a blob as {"blob": base64} (or its SHA-256 and length when long)."""
    if isinstance(value, tuple) and len(value) == 2 and value[0] == "object" and isinstance(value[1], tuple):
        return {k: plain(v) for k, v in value[1]}
    if isinstance(value, tuple) and len(value) == 2 and value[0] == "array" and isinstance(value[1], tuple):
        return [plain(v) for v in value[1]]
    if isinstance(value, tuple) and len(value) == 2 and value[0] == "bool":
        return value[1]
    if isinstance(value, list):
        return [plain(v) for v in value]
    if isinstance(value, Decimal):
        return {"decimal": str(value)}
    if isinstance(value, bytes):
        if len(value) <= 96:
            return {"blob": base64.b64encode(value).decode()}
        return {"blob_sha256": hashlib.sha256(value).hexdigest(), "length": len(value)}
    if isinstance(value, float) and value.is_integer():
        return {"real": repr(value)}  # SQLite REAL 2.0 is not INTEGER 2
    return value


def body_json(value):
    """A response's parsed JSON with numbers by value (2.0 is 2), as the two hosts were compared."""
    if isinstance(value, dict):
        return {k: body_json(v) for k, v in value.items()}
    if isinstance(value, list):
        return [body_json(v) for v in value]
    if isinstance(value, float) and value.is_integer():
        return int(value)
    return value


def dumps(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


class Recorder:
    """The run as JSON Lines: per request its first line, status, headers and body (JSON parsed, its strings up to INLINE
    characters and the whole up to LINE; text up to INLINE characters; anything longer or binary by SHA-256 and length),
    then per checkpoint the rows each table gained or lost and the fakes that changed (a table change of more than ROWS
    rows by count and SHA-256). Comparing stops at the first line that differs; blessing writes the lines."""
    INLINE = 600
    LINE = 6000
    ROWS = 40

    def shrink(self, value):
        """Long strings in a JSON body (the HTML of a search answer) by SHA-256 and length."""
        if isinstance(value, dict):
            return {k: self.shrink(v) for k, v in value.items()}
        if isinstance(value, list):
            return [self.shrink(v) for v in value]
        if isinstance(value, str) and len(value) > self.INLINE:
            return f"<{len(value)} characters, sha256 {hashlib.sha256(value.encode()).hexdigest()}>"
        return value

    def __init__(self, mode, bless):
        self.file = API / "expected" / f"{mode}.jsonl"
        self.bless = bless
        self.lines = []
        self.expected = None if bless else self.file.read_text(encoding="utf-8").splitlines()
        self.db = {}
        self.fakes = {}
        self.case = 0

    def line(self, value):
        text = dumps({"case": self.case, **value})
        if self.expected is not None:
            n = len(self.lines)
            want = self.expected[n] if n < len(self.expected) else "(end of the recording)"
            if text != want:
                context = "\n".join(self.lines[-3:])
                raise AssertionError(f"{self.file.relative_to(ROOT)} line {n + 1} differs\n"
                                     f"before:   {context[-1500:]}\nexpected: {want[:3000]}\nactual:   {text[:3000]}\n"
                                     "(an intended change: run with --bless and review the diff)")
        self.lines.append(text)

    def response(self, wire, status, result):
        first = wire.split(b"\n", 1)[0].rstrip(b"\r")
        # Not the bytes' hash: a restore sends back what the export answered, in that host's key order.
        request = {"request": first.decode("latin-1")[:200], "bytes": len(wire)}
        if result is None:
            self.line(request | {"status": None})
            return
        line, headers, body = result
        if isinstance(body, (dict, list)) or headers.get("Content-Type") in ("application/json", "application/manifest+json"):
            shown = {"json": self.shrink(body_json(body))}
            if len(dumps(shown)) > self.LINE:
                shown = {"json_sha256": hashlib.sha256(dumps(shown).encode()).hexdigest(), "length": len(dumps(shown))}
        else:
            try:
                text = body.decode("utf-8")
            except UnicodeDecodeError:
                text = None
            if text is not None and len(text) <= self.INLINE:
                shown = {"text": text}
            else:
                shown = {"sha256": hashlib.sha256(body).hexdigest(), "length": len(body)}
        self.line(request | {"status": line, "headers": headers} | shown)

    def state(self, stage, db, fakes):
        for table in sorted(db.keys() | self.db.keys()):
            columns, rows = db.get(table, ((), []))
            old_columns, old = self.db.get(table, ((), []))
            if columns != old_columns:
                self.line({"stage": stage, "table": table, "columns": list(columns)})
            new_rows = Counter(dumps([plain(v) for v in r]) for r in rows)
            old_rows = Counter(dumps([plain(v) for v in r]) for r in old)
            gone, added = sorted((old_rows - new_rows).elements()), sorted((new_rows - old_rows).elements())
            if len(gone) + len(added) > self.ROWS:
                digest = hashlib.sha256("\n".join(["-"] + gone + ["+"] + added).encode()).hexdigest()
                self.line({"stage": stage, "table": table, "removed": len(gone), "added": len(added), "sha256": digest})
                continue
            for r in gone:
                self.line({"stage": stage, "table": table, "-": json.loads(r)})
            for r in added:
                self.line({"stage": stage, "table": table, "+": json.loads(r)})
        self.db = db
        for part in sorted(fakes.keys() | self.fakes.keys()):
            new, old = fakes.get(part), self.fakes.get(part)
            if new == old:
                continue
            if (new and old and new[0] == old[0] == "array" and new[1][:len(old[1])] == old[1]):
                for item in new[1][len(old[1]):]:
                    self.line({"stage": stage, "fakes": part, "append": plain(item)})
            else:
                self.line({"stage": stage, "fakes": part, "=": plain(new)})
        self.fakes = fakes

    def finish(self):
        if self.bless:
            self.file.parent.mkdir(exist_ok=True)
            self.file.write_text("".join(line + "\n" for line in self.lines), encoding="utf-8")
            return
        assert len(self.lines) == len(self.expected), (
            f"{self.file.relative_to(ROOT)}: the run ended after {len(self.lines)} of {len(self.expected)} lines")


def seed(mode, directory):
    """The seed database: rust/golden/api/seed/<handmade|saved>.sql, the database the Kotlin GoldenApi.kt built (the
    hand-made corpus data, Discover's shelves from catalogue.json, the failure triggers; "saved" adds two saved games)."""
    sql = (API / "seed" / ("saved.sql" if mode == "saved" else "handmade.sql")).read_text(encoding="utf-8")
    with closing(sqlite3.connect(directory / "handmade.db")) as db:
        db.executescript(sql)
        db.commit()
    shutil.copyfile(directory / "handmade.db", directory / f"{HOST}.db")


def drain(proc):
    proc.stdin.write(b"drain\n")
    proc.stdin.flush()
    if not select.select([proc.stdout], [], [], 30)[0]:
        raise TimeoutError("derive")
    state = proc.stdout.readline().strip()
    assert state in (b"derived", b"idle"), state
    return state


def main():
    if not __debug__:
        raise SystemExit("Assertions required")
    bless = sys.argv[1:] == ["--bless"]
    if sys.argv[1:] not in ([], ["--bless"]):
        raise SystemExit("usage: run.py [--bless]")
    build = subprocess.check_output(["cargo", "build", "--locked", "--example", "golden_api", "--message-format=json"],
                                    cwd=RUST, text=True)
    rust = [next(m["executable"] for m in map(json.loads, build.splitlines()) if m.get("executable"))]
    for mode in ("home", "shield", "saved", "unprovisioned"):
        with tempfile.TemporaryDirectory(prefix="playd-api-") as tmp:
            directory = Path(tmp)
            seed(mode, directory)
            rec = Recorder(mode, bless)
            with server(rust + [mode], directory) as host:
                count = suite(host, mode, directory, rec)
                rec.case = "end"
                final = compare(directory, "final", rec)
                if mode in ("saved", "unprovisioned"):
                    assert final == snapshot(directory / "handmade.db")
            rec.finish()
            print(f"{mode}: {count} API cases and database states {'recorded' if bless else 'matched'} "
                  f"({len(rec.lines)} lines)")


if __name__ == "__main__":
    main()
