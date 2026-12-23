"""WP16 R5a to R5c: the Rust host (`playd` and the `host_probe` example) against recorded answers.

Secrets (raw and passphrase keys, and stores the Kotlin server wrote), the CLI's outputs and exit codes, the scheduler's
booking decisions over a table of clocks, one collect run with the fake and EA sources at a fixed clock with scripted HTTP,
(R5b) 68 cases of Steam, PSN, Nintendo and Xbox on a fake clock (`--sources` runs only those) and (R5c) the collect phases and
the catalogue. Only fake values, in temp directories; secret values are compared by SHA-256 and never printed.

    python3 rust/golden/host/run.py            compare with rust/golden/host/expected/*.json
    python3 rust/golden/host/run.py --bless    rewrite them from this run (then review `git diff rust/golden/host`)

The recordings were first written by the Kotlin server (HostProbe.kt, removed after R8); see rust/golden/README.md.
"""
import hashlib
import json
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUST = ROOT / "rust"
HOST = RUST / "golden/host"
FIXTURES = RUST / "golden/fixtures"
EA_FIXTURES = FIXTURES / "ea"


def sha(v):
    return hashlib.sha256(v.encode()).hexdigest()


def run(cmd, env=None, stdin=""):
    p = subprocess.run(cmd, input=stdin.encode(), capture_output=True, env=env, timeout=120)
    return p.returncode, p.stdout.decode(), p.stderr.decode()


class Side:
    """The Rust host's two programs: `playd` (main) and the `host_probe` example (probe)."""

    def __init__(self):
        build = subprocess.check_output(
            ["cargo", "build", "--locked", "-p", "playd", "-p", "playd-host", "--bin", "playd", "--example", "host_probe",
             "--message-format=json"],
            cwd=RUST, text=True)
        exes = [m["executable"] for m in map(json.loads, build.splitlines()) if m.get("executable")]
        self.probe = [next(e for e in exes if e.endswith("host_probe"))]
        self.main = [next(e for e in exes if e.endswith("/playd"))]


def first_difference(want, got, path="$"):
    """Where two JSON values first differ, as `path: expected …, got …`."""
    if isinstance(want, dict) and isinstance(got, dict):
        for k in sorted(want.keys() | got.keys()):
            if k not in got or k not in want:
                return f"{path}.{k}: expected {json.dumps(want.get(k))[:1500]}, got {json.dumps(got.get(k))[:1500]}"
            if want[k] != got[k]:
                return first_difference(want[k], got[k], f"{path}.{k}")
    if isinstance(want, list) and isinstance(got, list):
        for i, (a, b) in enumerate(zip(want, got)):
            if a != b:
                return first_difference(a, b, f"{path}[{i}]")
        if len(want) != len(got):
            return f"{path}: expected {len(want)} entries, got {len(got)}"
    return f"{path}: expected {json.dumps(want, ensure_ascii=False)[:1500]}, got {json.dumps(got, ensure_ascii=False)[:1500]}"


class Expected:
    """rust/golden/host/expected/<section>.json: compared, or (--bless) written."""

    def __init__(self, bless):
        self.bless = bless

    def check(self, section, actual):
        f = HOST / "expected" / f"{section}.json"
        text = json.dumps(actual, indent=1, sort_keys=True, ensure_ascii=False) + "\n"
        if self.bless:
            f.parent.mkdir(exist_ok=True)
            f.write_text(text, encoding="utf-8")
            return
        want = json.loads(f.read_text(encoding="utf-8"))
        got = json.loads(text)
        assert want == got, (f"{f.relative_to(ROOT)} differs (an intended change: run with --bless and review the diff)\n"
                             + first_difference(want, got))


def probe(cmd, *args, stdin=""):
    code, out, err = run(cmd + list(args), stdin=stdin)
    assert code == 0, (cmd[-1], args[0], err[-2000:])
    return out


VALUES = {
    "fixture.plain": "fixture-value",
    "fixture.unicode": "fïxture ✓ \U0001F3AE",
    "fixture.long": "x" * 16000,
    "fixture.json": '{"sid":"FIXTURE-SID","remid":"FIXTURE-REM"}',
}


def secrets(s, tmp):
    """Rust writes and reads its own store (raw and passphrase keys), and reads the stores the Kotlin server wrote
    (rust/golden/host/kotlin-secrets/, made with the fixed fake keys beside them) to the same values."""
    keys = {"raw": os.urandom(32), "passphrase": b"  fixture passphrase of more than thirty-two chars \n"}
    want = {k: sha(v) for k, v in VALUES.items()}
    cases = 0
    for kind, key in keys.items():
        key_file = tmp / f"{kind}.key"
        key_file.write_bytes(key)
        key_file.chmod(0o600)
        lines = "".join(f"{k}\t{v}\n" for k, v in VALUES.items())
        d = tmp / f"secrets-{kind}"
        probe(s.probe, "secrets-write", str(d), str(key_file), stdin=lines)
        assert json.loads(probe(s.probe, "secrets-read", str(d), str(key_file))) == want, kind
        for f in d.iterdir():
            data = f.read_bytes()
            assert not any(v.encode() in data for v in VALUES.values() if len(v) > 4)
        cases += 1
        frozen = HOST / "kotlin-secrets" / kind
        key_file = tmp / f"kotlin-{kind}.key"
        key_file.write_bytes((HOST / "kotlin-secrets" / f"{kind}.key").read_bytes())
        key_file.chmod(0o600)
        assert json.loads(probe(s.probe, "secrets-read", str(frozen), str(key_file))) == want, ("kotlin", kind)
        cases += 1
    return cases


def cli(s, tmp, expected):
    key = tmp / "cli.key"
    key.write_bytes(os.urandom(32))
    key.chmod(0o600)
    fake_token = "ab" * 32
    steps = [
        (["token"], ""),
        (["help"], ""),
        (["bogus"], ""),
        (["secret"], ""),
        (["secret", "set"], ""),
        (["secret", "frob"], ""),
        (["secret", "set", "Bad Key"], "v\n"),
        (["secret", "set", "signin.code"], "v\n"),
        (["secret", "set", "fixture.custom"], "fixture-value\n"),
        (["secret", "set", "fixture.empty"], "\n"),
        (["secret", "set", "fixture.big"], "y" * 17000),
        (["secret", "set", "fixture.crlf"], "fixture-crlf\r\n"),
        (["secret", "set", "receiver.token"], "not-a-token\n"),
        (["secret", "set", "receiver.token"], fake_token + "\n"),
        (["secret", "set", "steam.apikey"], "not hex\n"),
        (["secret", "set", "steam.id"], "76561197960287930\n"),
        (["secret", "set", "steam.id"], "https://steamcommunity.com/profiles/76561197960287930/\n"),
        (["secret", "set", "time.zone"], "Europe/London\n"),
        (["secret", "set", "time.zone"], "Mars/Olympus\n"),
        (["secret", "list"], ""),
        (["secret", "delete", "fixture.custom"], ""),
        (["secret", "delete", "fixture.custom"], ""),
        (["secret", "delete", "receiver.token"], ""),
        (["secret", "delete", "signin.owner"], ""),
        (["secret", "delete", "Bad/Key"], ""),
        (["token"], ""),
    ]
    d = tmp / "cli"
    env = {"PATH": os.environ["PATH"], "PLAYD_DATA": str(d), "PLAYD_KEY_FILE": str(key)}
    outs = []
    # Without a data directory first: the key exists, nothing is stored.
    for args, stdin in steps:
        outs.append(run(s.main + args, env, stdin))
    nokey = dict(env, PLAYD_KEY_FILE=str(tmp / "missing.key"))
    outs.append(run(s.main + ["secret", "list"], nokey))
    inside = dict(env, PLAYD_KEY_FILE=str(d / "k"))
    outs.append(run(s.main + ["token"], inside))
    code = run(s.main + ["setup-code"], env)
    # The code is random: check its shape.
    shape = re.compile(r"^Sign-in code: [A-Z0-9]{4}-[A-Z0-9]{4}\nEnter it on Playd's sign-in page within 15 minutes\. It works once\.\n$")
    assert code[0] == 0 and shape.match(code[1]), code[1][:15]
    def paths(text):
        return text.replace(str(d), "<data>").replace(str(tmp), "<tmp>")

    recorded = [{"args": args, "code": c, "stdout": paths(out), "stderr": paths(err)}
                for (args, _), (c, out, err) in zip(steps + [(["secret", "list (no key)"], ""), (["token (key inside)"], "")], outs)]
    # The store as the probe reads it: the same keys and (but for the random sign-in code) the same values.
    hashes = json.loads(probe(s.probe, "secrets-read", str(d / "secrets"), str(key)))
    assert "signin.code" in hashes
    for k in ("signin.code", "signin.owner"):
        hashes.pop(k, None)
    expected.check("cli", {"runs": recorded, "store": hashes})
    return len(outs) + 1


def scheduler(s, expected):
    t = "2026-12-15T10:00:00Z"
    first = [[None, t], ["2026-12-15T09:30:00Z", t], ["2026-12-15T09:00:30Z", t], ["2026-12-15T08:00:00Z", t],
             ["2026-12-15T09:59:30Z", t], ["2026-12-15T09:00:00Z", t], ["2026-12-15T11:30:00Z", t],
             ["2026-12-15T10:30:00Z", t], ["2026-12-15T09:01:00.500Z", t], ["2020-01-01T00:00:00Z", t]]
    refresh = []
    for last in (None, "2026-12-15T09:58:00Z", "2026-12-15T09:40:00Z", "2026-12-15T10:05:00Z", "2026-12-14T10:00:00Z"):
        for consoles in (["ps5"], ["xbox"], ["switch"], ["ps5", "xbox"], ["xbox", "ps5"], ["xbox", "switch", "xbox"],
                         ["switch", "ps5", "switch"]):
            refresh.append({"now": t, "last_early": last, "consoles": consoles})
    refresh.append({"now": "2026-12-15T10:00:00.250Z", "last_early": "2026-12-15T09:57:59.750Z", "consoles": ["ps5"]})
    table = json.dumps({"first": first, "refresh": refresh})
    b = json.loads(probe(s.probe, "scheduler", stdin=table))
    assert len(b["first"]) == len(first) and len(b["refresh"]) == len(refresh)
    expected.check("scheduler", {"first": [{"case": c, "booked": x} for c, x in zip(first, b["first"])],
                                 "refresh": [{"case": c, "booked": x} for c, x in zip(refresh, b["refresh"])]})
    return len(first) + len(refresh)


def cell(v):
    """JSON text by its parsed value (org.json writes keys in hash order, Rust sorted); anything else as it is."""
    if isinstance(v, str) and v[:1] in "{[":
        try:
            return json.dumps(json.loads(v), sort_keys=True)
        except ValueError:
            pass
    return v


def snapshot(db):
    with sqlite3.connect(db) as c:
        tables = [r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
        out = {}
        for t in tables:
            cols = [r[1] for r in c.execute(f"PRAGMA table_info('{t}')")]
            rows = [tuple(map(cell, r)) for r in c.execute(f"SELECT * FROM '{t}'")]
            if t == "runs":
                # DeriveRunner records its row with the JVM's own clock, not the run's.
                rows = [r[:1] + ("<now>", "<now>") + r[3:] if r[0] == "derive" else r for r in rows]
            rows = sorted(map(repr, rows))
            out[t] = (cols, rows)
        return out


def timeless(line):
    """A log line without the times derive and story measure themselves (their counts stay)."""
    if line.startswith("derive:"):
        return re.sub(r"\((read|derive|write) \d+", r"(\1 N", re.sub(r"(, (derive|write)) \d+", r"\1 N", re.sub(r"\d+ ms", "N ms", line)))
    if line.startswith("story:"):
        return re.sub(r"\d+ ms", "N ms", line)
    return line


def collect(s, tmp, expected):
    jar = '{"sid":"FIXTURE-SID1","remid":"FIXTURE-REM1","_nx_mpcid":"FIXTURE-MP1"}'
    d = tmp / "collect"
    d.mkdir()
    (d / "secrets.json").write_text(json.dumps({"ea.session": jar}))
    probe(s.probe, "collect", str(d), str(EA_FIXTURES))
    a = json.loads((d / "after.json").read_text())
    # Derive and story time themselves.
    a["log"] = [timeless(m) for m in a["log"]]
    canonical = "\n".join(f"{k}={v}" for k, v in sorted(json.loads(jar).items()))
    assert a["secrets"]["ea.session"] != sha(canonical), "EA's rotated cookie is stored"
    sa = snapshot(d / "play.db")
    runs = sa["runs"][1]
    assert any("'ea'" in r for r in runs) and any("'fake'" in r for r in runs)
    expected.check("collect", {"after": a, "tables": sa})
    return len(sa), sum(len(v[1]) for v in sa.values())


# ---- WP16 R5b: Steam, PSN, Nintendo and Xbox (scripted answers from the fixtures, fake tokens only) ----

T0 = "2026-12-15T10:00:00Z"
KEYS = {"steam.apikey": "FIXTURE-STEAM-KEY", "steam.id": "76561197960287930", "psn.refresh": "FIXTURE-REFRESH-1",
        "nintendo.session": "FIXTURE.SESSION-TOKEN", "xbox.openxbl": "FIXTURE-XBL-KEY"}


def fx(rel):
    return (FIXTURES / rel).read_text()


def ok(body, **kw):
    return {"status": 200, "body": body, **kw}


def fail(status, body="", **kw):
    return {"status": status, "body": body, **kw}


def only(*names, **extra):
    """The fake keys of these sources (Steam needs its id too)."""
    out = {k: v for k, v in KEYS.items() if k.split(".")[0] in names}
    out.update(extra)
    return out


def psn_tokens(n, refresh=True, exp=5184000):
    o = {"access_token": f"FIXTURE-ACCESS-{n}", "token_type": "bearer", "expires_in": 3600}
    if refresh:
        o["refresh_token"] = f"FIXTURE-REFRESH-{n + 1}"
        if exp is not None:
            o["refresh_token_expires_in"] = exp
    return json.dumps(o)


def psn_pages(split):
    """titles.json cut into pages of `split` titles, each with its nextOffset (none on the last)."""
    t = json.loads(fx("psn/titles.json"))["titles"]
    pages = []
    for i in range(0, len(t), split):
        p = {"titles": t[i:i + split], "totalItemCount": len(t)}
        if i + split < len(t):
            p["nextOffset"] = i + split
        pages.append(json.dumps(p))
    return pages


NINTENDO_DEVICES = json.dumps({"ownedDevices": [{"device": {"id": "FIXTURE-DEV-1", "platformGeneration": "P01"}},
                                                {"device": {"id": "FIXTURE DEV/2+x", "platformGeneration": "P00"}},
                                                {"device": {"platformGeneration": "P01"}}]})
NINTENDO_DAILY_2 = json.dumps({"dailySummaries": [{"date": "2026-12-14", "players": [{"playedGames": [
    {"meta": {"applicationId": "0100DDDD00000004", "title": "Old Console Game",
              "imageUri": {"large": "https://atum-img-lp1.cdn.nintendo.net/i/c/fixture_256"}}, "playingTime": 25}]}]}]})


def xbox_history(ach=False):
    o = json.loads(fx("xbox/titlehistory.json"))
    if ach:
        o["content"]["titles"][0]["achievement"] = {"currentAchievements": 12, "totalAchievements": 50, "currentGamerscore": 240,
                                                    "totalGamerscore": 1000, "progressPercentage": 24}
        o["content"]["titles"][1]["achievement"] = {"currentAchievements": 10, "totalAchievements": 10, "currentGamerscore": 200,
                                                    "totalGamerscore": 200, "progressPercentage": 100, "baseGameCompleted": 1}
    return json.dumps(o)


def xok(body, remaining=100, **kw):
    return ok(body, headers={"x-ratelimit-remaining": f" {remaining} "}, **kw)


def nintendo_ok():
    return [ok('{"id_token":"FIXTURE-ID-TOKEN","expires_in":900}'), ok(NINTENDO_DEVICES), ok(fx("nintendo/daily.json")), ok(NINTENDO_DAILY_2)]


def xbox_ok(history=None):
    stats, none = fx("xbox/stats.json"), fx("xbox/stats-none.json")
    return [xok(history or xbox_history(), 120), xok(stats, 119), xok(none, 118), fail(404, '{"code":404}'), xok(stats, 117)]


def run_at(now, answers, refresh_psn=False):
    return {"now": now, "answers": answers, "refresh_psn": refresh_psn}


H1 = "2026-12-15T11:00:00Z"
H3 = "2026-12-15T13:00:00Z"
D1 = "2026-12-16T10:30:00Z"
LOC = "com.scee.psxandroid.scecompcall://redirect/?code=FIXTURE-CODE%2B1&cid=x"


def source_cases():
    titles = fx("psn/titles.json")
    owned, recent = fx("steam/owned.json"), fx("steam/recent.json")
    xh = xbox_history()
    cases = {
        # Every source, full then incremental: Steam owned -> recent -> owned a day on; PSN refresh -> skipped -> due again
        # (rotated token); Nintendo twice; Xbox history and stats with what the plan picks each time.
        "all-runs": {"secrets": dict(KEYS), "runs": [
            run_at(T0, [ok(owned), ok(psn_tokens(1)), ok(titles, headers={"content-encoding": "gzip"})] + nintendo_ok() + xbox_ok()),
            run_at(H1, [ok(recent)] + nintendo_ok() + [xok(xh, 90), xok(fx("xbox/stats.json"), 89)]),
            run_at(H3, [ok(recent), ok(psn_tokens(2, exp=None)), ok(titles)] + nintendo_ok() + [xok(xh, 80)]),
            run_at(D1, [ok(owned), ok(psn_tokens(3)), ok(titles)] + nintendo_ok() + [xok(xh, 70)]),
        ]},
        # A TV early run forces the PSN titles (Refresh.forcePsn) an hour after the last fetch.
        "psn-forced": {"secrets": only("psn"), "runs": [
            run_at(T0, [ok(psn_tokens(1)), ok(titles)]),
            run_at(H1, [ok(psn_tokens(2)), ok(titles)], refresh_psn=True),
            run_at("2026-12-15T11:01:00Z", [], refresh_psn=True),
        ]},
        "psn-pages": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1))] + [ok(p) for p in psn_pages(2)])]},
        "psn-page-cap": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1))] + [
            ok(json.dumps({"titles": json.loads(titles)["titles"][i % 6:i % 6 + 1], "nextOffset": i + 1})) for i in range(11)])]},
        "psn-total-paging": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1))] + [
            ok(json.dumps({"titles": json.loads(titles)["titles"][i:i + 4], "totalItemCount": 6})) for i in (0, 4)])]},
        # The refresh token is rejected, the NPSSO works (authorize 302, code, tokens), and the new refresh token is stored.
        "psn-npsso": {"secrets": only("psn", **{"psn.npsso": "FIXTURE-NPSSO"}), "runs": [run_at(T0, [
            fail(400, '{"error":"invalid_grant"}'), fail(302, headers={"location": LOC}), ok(psn_tokens(5, exp=None)), ok(titles)])]},
        "psn-npsso-only": {"secrets": {"psn.npsso": " FIXTURE-NPSSO "}, "runs": [run_at(T0, [
            fail(302, headers={"location": LOC}), ok(psn_tokens(5, refresh=False)), ok(titles)])]},
        # Titles refused after the refresh grant: the NPSSO is tried next.
        "psn-titles-401-then-npsso": {"secrets": only("psn", **{"psn.npsso": "FIXTURE-NPSSO"}), "runs": [run_at(T0, [
            ok(psn_tokens(1)), fail(401), fail(302, headers={"location": LOC}), ok(psn_tokens(7, refresh=False)), ok(titles)])]},
        "psn-all-rejected": {"secrets": only("psn", **{"psn.npsso": "FIXTURE-NPSSO"}), "runs": [run_at(T0, [
            fail(403), fail(302, headers={"location": "com.scee.psxandroid.scecompcall://redirect/?error=login_required"})])]},
        "psn-authorize-200": {"secrets": {"psn.npsso": "FIXTURE-NPSSO"}, "runs": [run_at(T0, [ok("<html/>")])]},
        "psn-authorize-401": {"secrets": {"psn.npsso": "FIXTURE-NPSSO"}, "runs": [run_at(T0, [fail(401)])]},
        "psn-authorize-500": {"secrets": {"psn.npsso": "FIXTURE-NPSSO"}, "runs": [run_at(T0, [fail(500)])]},
        "psn-authorize-bad-escape": {"secrets": {"psn.npsso": "FIXTURE-NPSSO"}, "runs": [run_at(T0, [
            fail(302, headers={"location": "x://r?code=%zz"})])]},
        "psn-token-bad-json": {"secrets": only("psn"), "runs": [run_at(T0, [ok("{not json")])]},
        "psn-token-no-access": {"secrets": only("psn"), "runs": [run_at(T0, [ok('{"refresh_token":"FIXTURE-R"}')])]},
        "psn-token-429": {"secrets": only("psn"), "runs": [run_at(T0, [{"rate_limited": 30}])]},
        "psn-token-network": {"secrets": only("psn"), "runs": [run_at(T0, [{"network": "SocketTimeoutException"}])]},
        "psn-token-500": {"secrets": only("psn"), "runs": [run_at(T0, [fail(503, "busy")])]},
        "psn-titles-bad-json": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1)), ok('{"x":1}')])]},
        "psn-titles-page-2-401": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1))] + [ok(psn_pages(3)[0]), fail(401)])]},
        "psn-titles-429": {"secrets": only("psn"), "runs": [run_at(T0, [ok(psn_tokens(1)), {"rate_limited": None}])]},
        "psn-no-auth": {"secrets": {}, "seed": {"psn": {"titles_at": "2026-12-14T00:00:00Z"}}, "runs": [run_at(T0, [])]},
        # A stored refresh_exp in the past: the refresh token is skipped; one in the future is kept on the next state.
        "psn-refresh-expired": {"secrets": only("psn"), "seed": {"psn": {"refresh_exp": "2026-12-01T00:00:00Z"}}, "runs": [run_at(T0, [])]},
        "psn-refresh-exp-kept": {"secrets": only("psn"), "seed": {"psn": {"refresh_exp": "2027-01-30T00:00:00Z", "force_next": True}},
                                 "runs": [run_at(T0, [ok(psn_tokens(1, refresh=False)), ok(titles)])]},
        "psn-skipped-seeded": {"secrets": only("psn"), "seed": {"psn": {"titles_at": "2026-12-15T09:00:00Z", "refresh_exp": "x"}},
                               "runs": [run_at(T0, [])]},
        "steam-403": {"secrets": only("steam"), "runs": [run_at(T0, [fail(403, "FIXTURE-STEAM-KEY")])]},
        "steam-401": {"secrets": only("steam"), "runs": [run_at(T0, [fail(401)])]},
        "steam-500": {"secrets": only("steam"), "runs": [run_at(T0, [fail(500)])]},
        "steam-429": {"secrets": only("steam"), "runs": [run_at(T0, [{"rate_limited": 60}])]},
        "steam-network": {"secrets": only("steam"), "runs": [run_at(T0, [{"network": "UnknownHostException"}])]},
        "steam-no-games": {"secrets": only("steam"), "runs": [run_at(T0, [ok('{"response":{}}')])]},
        "steam-bad-json": {"secrets": only("steam"), "runs": [run_at(T0, [ok("[1,2]")])]},
        "steam-bad-appid": {"secrets": only("steam"), "runs": [run_at(T0, [ok('{"response":{"games":[{"appid":"x1"}]}}')])]},
        "steam-recent-empty": {"secrets": only("steam"), "runs": [run_at(T0, [ok(owned)]), run_at(H1, [ok('{"response":{}}')])]},
        "steam-no-id": {"secrets": {"steam.apikey": "FIXTURE-STEAM-KEY"}, "runs": [run_at(T0, [])]},
        "steam-url-id": {"secrets": only("steam", **{"steam.id": "https://steamcommunity.com/profiles/76561197960287930/",
                                                     "steam.apikey": " FIXTURE KEY/+ "}), "runs": [run_at(T0, [ok(recent)])]},
        "nintendo-token-400": {"secrets": only("nintendo"), "runs": [run_at(T0, [fail(400, '{"error":"invalid_grant"}')])]},
        "nintendo-token-401": {"secrets": only("nintendo"), "runs": [run_at(T0, [fail(401)])]},
        "nintendo-token-500": {"secrets": only("nintendo"), "runs": [run_at(T0, [fail(500)])]},
        "nintendo-token-bad": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok("[]")])]},
        "nintendo-token-empty": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":""}')])]},
        "nintendo-access-token": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"access_token":12345}'), ok(NINTENDO_DEVICES),
                                                                                     ok(fx("nintendo/daily.json")), ok(NINTENDO_DAILY_2)])]},
        "nintendo-update-required": {"secrets": only("nintendo"), "seed": {"nintendo": {"app_version": "2.8.0", "app_build": "800"}},
                                     "runs": [run_at(T0, [ok('{"id_token":"T"}'), fail(400, '{"errorCode":"update_required"}')])]},
        "nintendo-override-kept": {"secrets": only("nintendo"), "seed": {"nintendo": {"app_version": "2.8.0", "app_build": ""}},
                                   "runs": [run_at(T0, nintendo_ok())]},
        "nintendo-moon-400": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), fail(400, '{"x":1}')])]},
        "nintendo-moon-401": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), ok(NINTENDO_DEVICES), fail(401)])]},
        "nintendo-moon-429": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), {"rate_limited": 5}])]},
        "nintendo-moon-network": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), {"network": "ConnectException"}])]},
        "nintendo-devices-bad": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), ok('{"devices":[]}')])]},
        "nintendo-daily-bad": {"secrets": only("nintendo"), "runs": [run_at(T0, [ok('{"id_token":"T"}'), ok(NINTENDO_DEVICES), ok("nope")])]},
        "xbox-ach-rows": {"secrets": only("xbox"), "runs": [run_at(T0, xbox_ok(xbox_history(ach=True)))]},
        "xbox-low-budget": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh, 15)])]},
        "xbox-low-after-stats": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), xok(fx("xbox/stats.json"), 19)])]},
        "xbox-no-header": {"secrets": only("xbox"), "runs": [run_at(T0, [ok(xh), ok(fx("xbox/stats.json")), xok(fx("xbox/stats.json"), 50), ok(fx("xbox/stats.json"))])]},
        "xbox-429": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), xok(fx("xbox/stats.json")), {"rate_limited": 1800}])]},
        "xbox-429-no-retry": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), {"rate_limited": None}])]},
        "xbox-stats-401": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), fail(401)])]},
        "xbox-stats-500": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), xok(fx("xbox/stats.json")), fail(500)])]},
        "xbox-stats-network": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), {"network": "SocketTimeoutException"}])]},
        "xbox-stats-bad": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh), xok("{}")])]},
        # Slow answers: the stats calls stop at the 12 s budget (fake clock).
        "xbox-time-budget": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh, ms=4000)] + [xok(fx("xbox/stats.json"), ms=4000)] * 5)]},
        "xbox-history-403": {"secrets": only("xbox"), "runs": [run_at(T0, [fail(403)])]},
        "xbox-history-404": {"secrets": only("xbox"), "runs": [run_at(T0, [fail(404)])]},
        "xbox-history-429": {"secrets": only("xbox"), "runs": [run_at(T0, [{"rate_limited": 5}])]},
        "xbox-history-network": {"secrets": only("xbox"), "runs": [run_at(T0, [{"network": "UnknownHostException"}])]},
        "xbox-history-bad": {"secrets": only("xbox"), "runs": [run_at(T0, [xok('{"x":1}')])]},
        "xbox-no-xuid": {"secrets": only("xbox"), "runs": [run_at(T0, [xok(xh.replace('"xuid":"0000000000000001",', ''))] + xbox_ok()[1:])]},
        "none-set": {"secrets": {}, "runs": [run_at(T0, [])]},
    }
    return cases


# A line each case's log must have, so a case can't drift into matching trivially.
EXPECT = {
    "all-runs": "steam: GetRecentlyPlayedGames, 2 games", "psn-forced": "psn: fetch forced (force_next)",
    "psn-pages": "refresh token stored; 6 titles", "psn-page-cap": "psn: page cap (10) reached",
    "psn-npsso": "psn: auth via NPSSO, refresh token stored", "psn-titles-401-then-npsso": "psn: titles rejected after refresh token",
    "psn-all-rejected": "psn: failed (PSN needs a new NPSSO)", "psn-authorize-bad-escape": "psn: failed (IllegalArgumentException)",
    "psn-token-bad-json": "psn token response not understood", "psn-titles-bad-json": "psn titles response not understood",
    "psn-titles-page-2-401": "psn: failed (psn HTTP 401)", "psn-token-429": "psn: failed (psn rate limited (429))",
    "psn-skipped-seeded": "psn: skipped, next titles fetch after", "steam-403": "steam HTTP 403 (key rejected?)",
    "steam-no-games": "profile game details private?", "steam-bad-appid": "steam: failed (JSONException)",
    "steam-bad-json": "steam response not understood", "nintendo-token-400": "Nintendo needs a new sign-in",
    "nintendo-update-required": "Nintendo needs a newer Parental Controls app version", "nintendo-moon-401": "Nintendo needs a new sign-in",
    "nintendo-token-bad": "nintendo token response not understood", "nintendo-devices-bad": "nintendo devices response not understood",
    "nintendo-daily-bad": "nintendo daily summaries response not understood", "nintendo-access-token": "nintendo: 2 device(s), 3 game-days",
    "xbox-low-budget": "stopped: rate budget low (15 left)", "xbox-429": "rate limited (429, retry after 1800 s)",
    "xbox-429-no-retry": "retry after ? s", "xbox-stats-401": "OpenXBL key rejected", "xbox-stats-500": "stopped: stats call failed",
    "xbox-stats-bad": "xbox stats response not understood", "xbox-time-budget": "stopped: time budget",
    "xbox-history-bad": "xbox title history response not understood", "xbox-no-header": "50 requests left this hour",
}


SPACED = {"ca.account.sony.com": "psn", "m.np.playstation.com": "psn", "accounts.nintendo.com": "nintendo",
          "app.lp1.znma.srv.nintendo.net": "nintendo", "xbl.io": "xbox"}


def assert_spacing(name, requests):
    """Two requests of one spaced source are at least 1.1 s apart on the fake clock (Kotlin's GAP_MS)."""
    last = {}
    gaps = 0
    for r in requests:
        if "end_of_run" in r:
            last = {}
            continue
        src = SPACED.get(r["url"].split("/")[2])
        if src is None:
            continue
        if src in last:
            assert r["t"] - last[src] >= 1100, (name, src, r["t"] - last[src])
            gaps += 1
        last[src] = r["t"] + 0
    return gaps


def source_runs(s, tmp, expected):
    env = dict(os.environ, TZ="America/New_York")
    total = requests = gaps = 0
    recorded = {}
    for name, case in source_cases().items():
        d = tmp / f"sources-{name}"
        d.mkdir()
        (d / "case.json").write_text(json.dumps(case))
        code, _, err = run(s.probe + ["sources", str(d), str(d / "case.json")], env=env)
        assert code == 0, (name, err[-2000:])
        a = json.loads((d / "after.json").read_text())
        for w in a["watched"]:
            for r in w["rows"]:
                r["detail"] = cell(r["detail"])
        recorded[name] = {"after": a, "tables": snapshot(d / "play.db")}
        gaps += assert_spacing(name, a["requests"])
        if name in EXPECT:
            assert any(EXPECT[name] in m for m in a["log"]), (name, EXPECT[name], a["log"])
        if name == "xbox-ach-rows":
            assert sum(len(w["rows"]) for w in a["watched"]) == 2, name
        requests += sum(1 for r in a["requests"] if "end_of_run" not in r)
        total += 1
    expected.check("sources", recorded)
    return total, requests, gaps


# ---- WP16 R5c: the collect phases and the catalogue ----

NOW = "2026-12-15T10:00:00Z"
STEAM = {"steam.apikey": "FAKE0STEAM0KEY0FAKE0STEAM0KEY000", "steam.id": "76561190000000000"}
SGDB = {"steamgriddb.apikey": "fake-sgdb-key-for-tests"}
IGDB = {"igdb.clientid": "fake-igdb-client", "igdb.secret": "fake-igdb-secret"}
MASKS = {"igdb-token": "test-token-not-real", "psn-access": "FAKE-PSN-ACCESS", "psn-access2": "FAKE-PSN-ACCESS-2",
         "psn-refresh2": "FAKE-PSN-REFRESH-2", "xuid": "FAKE-XUID-0001"}


def state(source, value):
    return f"INSERT OR REPLACE INTO source_state(source, state) VALUES('{source}', '{json.dumps(value)}')"


def game(gid, name, source, sid, day="2026-12-14", platform=None):
    return [f"INSERT INTO games(id, name) VALUES({gid}, '{name}')",
            f"INSERT INTO game_aliases(source, source_game_id, game_id, how) VALUES('{source}', '{sid}', {gid}, 'id')",
            f"INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis) "
            f"VALUES({gid}, '{platform or source}', '{day}', 60, 1, 'exact')"]


def ach_row(source, sid, earned, total, detail=None):
    d = "NULL" if detail is None else "'" + json.dumps(detail) + "'"
    return (f"INSERT INTO achievements(source, source_game_id, earned, total, detail_json, fetched_at, status) "
            f"VALUES('{source}', '{sid}', {earned}, {total}, {d}, '2026-12-01T00:00:00Z', 'ok')")


def phase_ok(file=None, body=None, **kw):
    a = {"status": kw.pop("status", 200)}
    if file:
        a["file"] = file
    if body is not None:
        a["body"] = body
    a.update(kw)
    return a


STEAM_PLAY = state("steam", {"games": {"4000": {"steam": 120, "lp": 1700500000}, "4001": {"steam": 30, "lp": 1700000000},
                                       "4002": {"deck": 5, "lp": 1600000000}}})
PSN_TROPHY_TITLES = json.dumps({"trophyTitles": [
    {"npServiceName": "trophy2", "npCommunicationId": "NPWR00001_00", "trophyTitleName": "Example Quest",
     "trophyTitlePlatform": "PS5", "hasTrophyGroups": False, "definedTrophies": {"bronze": 3, "silver": 1, "gold": 0, "platinum": 0},
     "progress": 40, "earnedTrophies": {"bronze": 2, "silver": 0, "gold": 0, "platinum": 0},
     "lastUpdatedDateTime": "2026-12-14T20:00:00Z"}], "totalItemCount": 1})
PSN_TOKEN = json.dumps({"access_token": "FAKE-PSN-ACCESS-2", "token_type": "bearer", "expires_in": 3599,
                        "refresh_token": "FAKE-PSN-REFRESH-2", "refresh_token_expires_in": 5183999, "scope": "psn:mobile.v2.core"})
XBOX_HISTORY = json.dumps({"content": {"xuid": "FAKE-XUID-0001", "titles": [
    {"titleId": "1000000001", "name": "Synthetic Racer", "type": "Game", "devices": ["XboxSeries"],
     "titleHistory": {"lastTimePlayed": "2026-12-14T20:00:00.0000000Z"},
     "achievement": {"currentAchievements": 3, "totalAchievements": 10, "currentGamerscore": 30, "totalGamerscore": 1000, "progressPercentage": 30}},
    {"titleId": "1000000002", "name": "Synthetic Arcade 360", "type": "Game", "devices": ["Xbox360"],
     "titleHistory": {"lastTimePlayed": "2026-12-13T20:00:00.0000000Z"},
     "achievement": {"currentAchievements": 2, "totalAchievements": 12, "currentGamerscore": 20, "totalGamerscore": 200, "progressPercentage": 16}}]}})
SGDB_GAMES = game(1, "Portal 2", "steam", "620") + game(2, "Astro Bot", "psn", "PPSA01325_00", "2026-12-13", "ps5")
DISCOVER_DONE = state("discover_date", {"day": "2026-12-15"})


def phase_cases():
    """(name, case) pairs: each phase's success, paging, no credentials, pause, 401/429/Retry-After, budget and bad JSON."""
    c = []

    def add(name, phase, secrets=None, answers=(), seed=(), **kw):
        c.append((name, dict({"phase": phase, "now": NOW, "secrets": secrets or {}, "answers": list(answers),
                              "seed": list(seed), "masks": MASKS}, **kw)))

    # Achievements
    add("ach-nothing", "ach", STEAM)
    add("ach-steam", "ach", STEAM, [phase_ok("ach/steam_player.json"), phase_ok("ach/steam_player.json"), phase_ok("ach/steam_percent.json"),
                                     phase_ok("ach/steam_schema.json")], [STEAM_PLAY])
    add("ach-steam-private", "ach", STEAM, [phase_ok(body='{"playerstats":{"error":"Profile is not public","success":false}}', status=403)],
        [STEAM_PLAY])
    add("ach-steam-429", "ach", STEAM, [{"kind": "429", "retry": 60}], [STEAM_PLAY])
    add("ach-steam-net", "ach", STEAM, [phase_ok("ach/steam_player.json"), {"kind": "net", "what": "SocketTimeoutException"}], [STEAM_PLAY])
    add("ach-steam-slow", "ach", STEAM, [phase_ok("ach/steam_player.json", ms=30_000), phase_ok("ach/steam_player.json")], [STEAM_PLAY])
    add("ach-steam-bad-json", "ach", STEAM, [phase_ok(body="<html>not json</html>")], [STEAM_PLAY])
    add("ach-steam-bytes-spent", "ach", STEAM, [phase_ok("ach/steam_player.json")], [STEAM_PLAY], rx=2_000_000)
    add("ach-steam-wall", "ach", STEAM, [phase_ok("ach/steam_player.json")], [STEAM_PLAY], wall=18_000)
    items_seed = [ach_row("steam", "4000", 2, 4), ach_row("steam", "4003", 1, 5)] + game(3, "Made Up", "steam", "4003")
    add("ach-steam-items", "ach", STEAM, [phase_ok("ach/steam_player.json"), phase_ok("ach/steam_player.json"), phase_ok("ach/steam_percent.json"),
                                           phase_ok("ach/steam_schema.json"), phase_ok("ach/steam_schema.json")], items_seed)
    mapping = json.dumps({"titles": [{"npTitleId": "PPSA00006_00", "trophyTitles": [
        {"npServiceName": "trophy2", "npCommunicationId": "NPWR00006_00", "trophyTitleName": "Sixth", "trophyTitlePlatform": "PS5",
         "definedTrophies": {"bronze": 10, "silver": 2, "gold": 1, "platinum": 1}, "progress": 12,
         "earnedTrophies": {"bronze": 2, "silver": 0, "gold": 0, "platinum": 0}, "lastUpdatedDateTime": "2026-12-10T10:00:00Z"}]},
        {"npTitleId": "CUSA00004_00"}]})
    add("ach-psn-handoff", "ach", {}, [phase_ok(body=mapping, match="npTitleIds"), phase_ok(body=PSN_TROPHY_TITLES), phase_ok("ach/psn_defs.json"),
                                       phase_ok("ach/psn_earned.json")],
        psn={"access": "FAKE-PSN-ACCESS", "titles": "psn/titles.json"})
    add("ach-psn-401", "ach", {}, [phase_ok(body="", status=401)], psn={"access": "FAKE-PSN-ACCESS", "titles": "psn/titles.json"})
    psn_items = [ach_row("psn", "PPSA00001_00", 2, 4, {"np": "NPWR00001_00", "plat": "ps5"}),
                 state("psn", {"refresh_exp": "2027-03-01T00:00:00Z", "titles_at": "2026-12-15T07:00:00Z"})]
    psn_secret = {"psn.refresh": "FAKE-PSN-REFRESH-1"}
    add("ach-psn-items-refresh", "ach", psn_secret, [phase_ok(body=PSN_TOKEN), phase_ok("ach/psn_defs.json"), phase_ok("ach/psn_earned.json")], psn_items)
    add("ach-psn-items-paged", "ach", psn_secret,
        [phase_ok(body=PSN_TOKEN), phase_ok(body='{"trophies":[{"trophyId":0,"trophyName":"A","trophyType":"bronze"}],"nextOffset":1,"totalItemCount":2}'),
         phase_ok(body='{"trophies":[{"trophyId":1,"trophyName":"B","trophyType":"gold"}],"totalItemCount":2}'), phase_ok("ach/psn_earned.json")],
        psn_items)
    add("ach-psn-items-rejected", "ach", psn_secret, [phase_ok(body='{"error":"invalid_grant"}', status=400)], psn_items)
    add("ach-psn-items-no-refresh", "ach", {}, [], psn_items)
    add("ach-psn-items-404", "ach", psn_secret, [phase_ok(body=PSN_TOKEN), phase_ok(body="", status=404)], psn_items)
    xbox_state = state("xbox", {"t": {"1000000001": {"lp": 1}, "1000000002": {"lp": 1}}})
    xb = {"body": XBOX_HISTORY, "xuid": "FAKE-XUID-0001", "remaining": 100}
    xkey = {"xbox.openxbl": "fake-openxbl-key"}
    add("ach-xbox", "ach", xkey, [phase_ok("ach/xbox_one.json", headers={"x-ratelimit-remaining": "99"}),
                                  phase_ok("ach/xbox_360.json", headers={"x-ratelimit-remaining": "98"})], [xbox_state], xbox=xb)
    add("ach-xbox-items", "ach", xkey, [phase_ok("ach/xbox_one.json"), phase_ok("ach/xbox_360.json")],
        [xbox_state, ach_row("xbox", "1000000001", 3, 10)] + game(4, "Synthetic Racer", "xbox", "1000000001"), xbox=xb)
    add("ach-xbox-low-quota", "ach", xkey, [], [xbox_state], xbox=dict(xb, remaining=19))
    add("ach-xbox-401", "ach", xkey, [phase_ok(body="", status=401)], [xbox_state], xbox=xb)
    add("ach-xbox-paged", "ach", xkey,
        [phase_ok(body='{"content":{"achievements":[{"progressState":"Achieved","progression":{"timeUnlocked":"2023-05-01T10:00:00Z"},"name":"A"}]},"pagingInfo":{"continuationToken":"tok 1"}}'),
         phase_ok("ach/xbox_one.json"), phase_ok(body="not json")], [xbox_state], xbox=xb)

    # SteamGridDB
    sgdb_answers = [phase_ok("sgdb/game-portal2.json", match="/games/steam/620"), phase_ok("sgdb/search-astro.json", match="/autocomplete/"),
                    phase_ok("sgdb/grids-portal2.json", match="/grids/game/17830"), phase_ok("sgdb/logos-portal2.json", match="/logos/game/17830"),
                    phase_ok("sgdb/heroes-portal2.json", match="/heroes/game/17830"), phase_ok("sgdb/icons-portal2.json", match="/icons/game/17830"),
                    phase_ok("sgdb/grids-astro.json", match="/grids/"), phase_ok("sgdb/logos-astro.json", match="/logos/"),
                    phase_ok("sgdb/heroes-astro.json", match="/heroes/"), phase_ok("sgdb/icons-astro.json", match="/icons/")]
    add("sgdb-no-key", "sgdb", {}, sgdb_answers, SGDB_GAMES)
    add("sgdb-run", "sgdb", SGDB, sgdb_answers, SGDB_GAMES)
    add("sgdb-401", "sgdb", SGDB, [phase_ok(body='{"success":false,"errors":["Unauthorized"]}', status=401)], SGDB_GAMES)
    add("sgdb-429", "sgdb", SGDB, [{"kind": "429", "retry": 1200}], SGDB_GAMES)
    add("sgdb-429-no-retry", "sgdb", SGDB, [phase_ok("sgdb/search-portal2.json"), {"kind": "429"}], SGDB_GAMES)
    add("sgdb-500s", "sgdb", SGDB, [phase_ok(body="", status=500), phase_ok(body="", status=502)], SGDB_GAMES)
    add("sgdb-paused", "sgdb", SGDB, sgdb_answers, SGDB_GAMES + [state("sgdb", {"block_until": "2026-12-15T12:00:00Z"})])
    add("sgdb-pause-over", "sgdb", SGDB, sgdb_answers, SGDB_GAMES + [state("sgdb", {"block_until": "2026-12-15T09:00:00Z"})])
    add("sgdb-bytes", "sgdb", SGDB, sgdb_answers, SGDB_GAMES, rx=940_000)
    add("sgdb-slow", "sgdb", SGDB, [dict(a, ms=4_000) for a in sgdb_answers], SGDB_GAMES)
    add("sgdb-capped", "sgdb", SGDB, sgdb_answers, SGDB_GAMES, rx=948_000)
    add("sgdb-bad-json", "sgdb", SGDB, [phase_ok(body="{"), phase_ok(body="[]")], SGDB_GAMES)
    add("sgdb-empty", "sgdb", SGDB, sgdb_answers)

    # IGDB
    igdb_seed = game(1, "Portal 2", "steam", "620") + game(5, "The Legend of Zelda: Ocarina of Time", "switch", "oot") + [DISCOVER_DONE]
    igdb_answers = [phase_ok("igdb/token.json"), phase_ok("igdb/ext_steam.json"), phase_ok("igdb/games.json"), phase_ok("igdb/ttb.json"), phase_ok("igdb/search_oot.json"),
                    phase_ok("igdb/games.json"), phase_ok("igdb/ttb.json")]
    add("igdb-no-creds", "igdb", {}, igdb_answers, igdb_seed)
    add("igdb-run", "igdb", IGDB, igdb_answers, igdb_seed)
    stored = dict(IGDB, **{"igdb.token": "test-token-not-real", "igdb.token.expires": "1893456000"})
    add("igdb-stored-token", "igdb", stored, igdb_answers[1:], igdb_seed)
    add("igdb-token-401", "igdb", stored, [phase_ok(body="", status=401), phase_ok("igdb/token.json"), phase_ok("igdb/ext_steam.json")], igdb_seed)
    add("igdb-429", "igdb", IGDB, [phase_ok("igdb/token.json"), {"kind": "429", "retry": 3600}], igdb_seed)
    add("igdb-429-no-retry", "igdb", IGDB, [phase_ok("igdb/token.json"), {"kind": "429"}], igdb_seed)
    add("igdb-bad-creds", "igdb", IGDB, [phase_ok(body='{"message":"invalid client secret","status":403}', status=403)], igdb_seed)
    add("igdb-bad-json", "igdb", IGDB, [phase_ok("igdb/token.json"), phase_ok(body="not json"), phase_ok(body="{}")], igdb_seed)
    add("igdb-paused", "igdb", IGDB, igdb_answers, igdb_seed + [state("igdb", {"block_until": "2026-12-15T11:00:00Z"})])
    add("igdb-bytes", "igdb", IGDB, igdb_answers, igdb_seed, rx=930_000)
    add("igdb-slow", "igdb", IGDB, [phase_ok("igdb/token.json", ms=25_000)] + igdb_answers[1:], igdb_seed)
    add("igdb-discover", "igdb", IGDB, [phase_ok(body='[{"game_id":72,"value":9.5},{"game_id":1029,"value":3.0}]', match="popularity_primitives"),
                                        phase_ok("igdb/token.json"), phase_ok(body="[]"), phase_ok(body="[]"), phase_ok(body="[]"), phase_ok("igdb/games.json"),
                                        phase_ok("igdb/games.json"), phase_ok(body="not json")],
        igdb_seed[:-1])
    add("igdb-discover-only", "igdb", stored, [phase_ok(body="[]")] * 8, [])

    # The catalogue (the report's requests)
    add("ask-not-set-up", "ask", {}, args={"endpoint": "games", "query": "fields name; limit 1;"})
    add("ask-ok", "ask", IGDB, [phase_ok("igdb/token.json"), phase_ok("igdb/search_oot.json")],
        args={"endpoint": "games", "query": 'search "ocarina"; fields name; limit 10;'})
    add("ask-paused", "ask", IGDB, seed=[state("igdb", {"block_until": "2026-12-15T11:00:00Z"})],
        args={"endpoint": "games", "query": "fields name;"})
    add("ask-429", "ask", IGDB, [phase_ok("igdb/token.json"), {"kind": "429", "retry": 90}], args={"endpoint": "games", "query": "fields name;"})
    add("ask-net", "ask", stored, [{"kind": "net", "what": "UnknownHostException"}], args={"endpoint": "multiquery", "query": "x"})
    add("configured", "configured", IGDB)
    add("saved-details", "saved", IGDB, [phase_ok("igdb/token.json"), phase_ok("igdb/games.json"), phase_ok("igdb/ttb.json")], args={"ids": [72, 303811, 72]})
    add("saved-details-none", "saved", IGDB, [], seed=["INSERT INTO igdb_meta(id, json, fetched_at) VALUES(72, '{}', '2026-12-01T00:00:00Z')"],
        args={"ids": [72]})
    add("saved-detail-one", "saved-one", stored, [phase_ok("igdb/games.json"), phase_ok("igdb/ttb.json")], args={"id": 72})
    sgdb_match = ["INSERT INTO sgdb_game(source, source_game_id, status, sgdb_id, name, tries, how) VALUES('steam', '620', 'ok', 17830, 'Portal 2', 0, 'steam')"]
    add("art-not-configured", "art", {}, args={"id": 17830, "role": "poster"})
    add("art-reload", "art", SGDB, args={"id": 17830, "role": "poster"})
    add("art-ok", "art", SGDB, [phase_ok("sgdb/grids-portal2.json")], sgdb_match, args={"id": 17830, "role": "poster"})
    add("art-logo-404", "art", SGDB, [phase_ok("sgdb/notfound.json", status=404)], sgdb_match, args={"id": 17830, "role": "logo"})
    add("art-401", "art", SGDB, [phase_ok(body="", status=401)], sgdb_match, args={"id": 17830, "role": "backdrop"})
    add("art-paused", "art", SGDB, [], sgdb_match + [state("sgdb", {"block_until": "2026-12-15T12:00:00Z"})], args={"id": 17830, "role": "poster"})
    add("saved-art", "saved-art", SGDB, sgdb_answers,
        args={"title": "Portal 2", "igdb": 72, "year": 2011, "steam": "https://store.steampowered.com/app/620/"})

    # Replay covers (`/replay/cover/<id>`'s stream), on a fake connection
    src = "https://cdn2.steamgriddb.com/grid/7668636048c4fbe8df8ffb388679e933.png"
    for name, args in [("cover-png", {"src": src, "status": 200, "type": "image/png", "length": 3000, "size": 3000}),
                       ("cover-type-params", {"src": src, "status": 200, "type": " Image/JPEG; charset=binary", "size": 20}),
                       ("cover-svg", {"src": src, "status": 200, "type": "image/svg+xml", "size": 20}),
                       ("cover-no-type", {"src": src, "status": 200, "size": 20}),
                       ("cover-redirect", {"src": src, "status": 302, "type": "image/png", "size": 0}),
                       ("cover-declared-big", {"src": src, "status": 200, "type": "image/webp", "length": 5 * 1024 * 1024 + 1, "size": 1}),
                       ("cover-streamed-big", {"src": src, "status": 200, "type": "image/avif", "size": 5 * 1024 * 1024 + 7}),
                       ("cover-upgraded", {"src": "http://cdn2.steamgriddb.com/grid/a.gif?x=1", "status": 200, "type": "image/gif", "size": 9}),
                       ("cover-other-host", {"src": "https://example.com/a.png", "status": 200, "type": "image/png", "size": 9}),
                       ("cover-none", {"status": 200, "type": "image/png", "size": 9}),
                       ("cover-io-error", {"src": src, "fail": True, "status": 200, "size": 0})]:
        add(name, "cover", args=args)
    return c


def phases(s, tmp, expected):
    rows = 0
    cases = phase_cases()
    recorded = {}
    for name, case in cases:
        d = tmp / f"phase-{name}"
        d.mkdir()
        (d / "case.json").write_text(json.dumps(case))
        probe(s.probe, "phase", str(d), str(FIXTURES))
        sa = snapshot(d / "play.db")
        assert name not in recorded, name
        recorded[name] = {"after": json.loads((d / "after.json").read_text()), "tables": sa}
        rows += sum(len(v[1]) for v in sa.values())
    expected.check("phases", recorded)
    return len(cases), rows


def main():
    if not __debug__:
        raise SystemExit("Assertions required")
    args = sys.argv[1:]
    bless = "--bless" in args
    if set(args) - {"--bless", "--sources"}:
        raise SystemExit("usage: run.py [--sources] [--bless]")
    s = Side()
    expected = Expected(bless)
    verb = "recorded" if bless else "matched"
    with tempfile.TemporaryDirectory(prefix="playd-host-") as t:
        tmp = Path(t)
        if "--sources" in args:
            cases, requests, gaps = source_runs(s, tmp, expected)
            print(f"sources {verb} {cases} cases ({requests} requests, {gaps} spaced gaps checked)")
            return
        print(f"secrets: {secrets(s, tmp)} stores read back (Rust's own and the Kotlin server's)")
        print(f"cli {verb} {cli(s, tmp, expected)} commands")
        print(f"scheduler {verb} {scheduler(s, expected)} cases")
        tables, rows = collect(s, tmp, expected)
        print(f"collect {verb} {tables} tables ({rows} rows), the log, requests, bookings and secrets")
        cases, requests, gaps = source_runs(s, tmp, expected)
        print(f"sources {verb} {cases} cases ({requests} requests, {gaps} spaced gaps checked): tables, log, requests, sleeps, "
              "bookings, hand-overs, ach rows and secrets")
        n, rows = phases(s, tmp, expected)
        print(f"phases and catalogue {verb} {n} cases ({rows} rows), the logs, requests, sleeps and secrets")


if __name__ == "__main__":
    main()
