"""WP16 R5a differential tests of the host foundation: Kotlin's :server against the Rust `playd` and `host_probe`.

Secrets both ways (raw and passphrase keys), the CLI's outputs and exit codes, the scheduler's booking decisions over a
table of clocks, and one collect run with the fake and EA sources at a fixed clock with scripted HTTP. Only fake values,
in temp directories; secret values are compared by SHA-256 and never printed.
"""
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUST = ROOT / "rust"
EA_FIXTURES = ROOT / "android/core/src/testFixtures/resources/ea"
PROBE_KT = "io.github.robhannan.playtracker.server.HostProbeKt"
MAIN_KT = "io.github.robhannan.playtracker.server.MainKt"


def sha(v):
    return hashlib.sha256(v.encode()).hexdigest()


def run(cmd, env=None, stdin=""):
    p = subprocess.run(cmd, input=stdin.encode(), capture_output=True, env=env, timeout=120)
    return p.returncode, p.stdout.decode(), p.stderr.decode()


class Sides:
    def __init__(self):
        cp = subprocess.check_output(["./gradlew", "-q", "-Pplayd.serverOnly=true", ":server:apiClasspath"],
                                     cwd=ROOT / "android", text=True).splitlines()[-1]
        java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
        self.kt_probe = [java, "-cp", cp, PROBE_KT]
        self.kt_main = [java, "-cp", cp, MAIN_KT]
        build = subprocess.check_output(
            ["cargo", "build", "--locked", "-p", "playd", "-p", "playd-host", "--bin", "playd", "--example", "host_probe",
             "--message-format=json"],
            cwd=RUST, text=True)
        exes = [m["executable"] for m in map(json.loads, build.splitlines()) if m.get("executable")]
        self.rs_probe = [next(e for e in exes if e.endswith("host_probe"))]
        self.rs_main = [next(e for e in exes if e.endswith("/playd"))]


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


def secrets_both_ways(s, tmp):
    keys = {"raw": os.urandom(32), "passphrase": b"  fixture passphrase of more than thirty-two chars \n"}
    cases = 0
    for kind, key in keys.items():
        key_file = tmp / f"{kind}.key"
        key_file.write_bytes(key)
        key_file.chmod(0o600)
        lines = "".join(f"{k}\t{v}\n" for k, v in VALUES.items())
        want = {k: sha(v) for k, v in VALUES.items()}
        for writer, reader in ((s.kt_probe, s.rs_probe), (s.rs_probe, s.kt_probe)):
            d = tmp / f"secrets-{kind}-{len(writer)}"
            probe(writer, "secrets-write", str(d), str(key_file), stdin=lines)
            assert json.loads(probe(reader, "secrets-read", str(d), str(key_file))) == want, (kind, writer[-1])
            assert json.loads(probe(writer, "secrets-read", str(d), str(key_file))) == want
            for f in d.iterdir():
                data = f.read_bytes()
                assert not any(v.encode() in data for v in VALUES.values() if len(v) > 4)
            cases += 1
    return cases


KT_USAGE_EXTRA = re.compile(r"\n  golden <out-dir>.*\n.*\(development only[^\n]*", re.S)


def cli(s, tmp):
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
    dirs = {}
    for name, main in (("kt", s.kt_main), ("rs", s.rs_main)):
        d = tmp / f"cli-{name}"
        dirs[name] = d
        env = {"PATH": os.environ["PATH"], "PLAYD_DATA": str(d), "PLAYD_KEY_FILE": str(key)}
        if "JAVA_HOME" in os.environ:
            env["JAVA_HOME"] = os.environ["JAVA_HOME"]
        outs = []
        # Without a data directory first: the key exists, nothing is stored.
        for args, stdin in steps:
            outs.append(run(main + args, env, stdin))
        nokey = dict(env, PLAYD_KEY_FILE=str(tmp / "missing.key"))
        outs.append(run(main + ["secret", "list"], nokey))
        inside = dict(env, PLAYD_KEY_FILE=str(d / "k"))
        outs.append(run(main + ["token"], inside))
        code = run(main + ["setup-code"], env)
        outs.append(code)
        dirs[name + "-outs"] = outs
    kt, rs = dirs["kt-outs"], dirs["rs-outs"]
    assert len(kt) == len(rs)
    for i, (a, b) in enumerate(zip(kt, rs)):
        norm = [(x.replace(str(dirs["kt"]), "<data>").replace(str(dirs["rs"]), "<data>")) for x in (a[1], a[2])]
        na = (a[0], *norm)
        nb = (b[0], *[x.replace(str(dirs["rs"]), "<data>") for x in (b[1], b[2])])
        na = (na[0], KT_USAGE_EXTRA.sub("", na[1]), KT_USAGE_EXTRA.sub("", na[2]))
        if i == len(kt) - 1:
            # The code is random: compare its shape.
            shape = re.compile(r"^Sign-in code: [A-Z0-9]{4}-[A-Z0-9]{4}\nEnter it on Playd's sign-in page within 15 minutes\. It works once\.\n$")
            assert na[0] == nb[0] == 0 and shape.match(na[1]) and shape.match(nb[1]), (na[1][:15], nb[1][:15])
            continue
        assert na == nb, (i, na, nb)
    # Each side's store as the other reads it: the same keys and (but for the random sign-in code) the same values.
    hashes = {}
    for name in ("kt", "rs"):
        d = dirs[name] / "secrets"
        a = json.loads(probe(s.kt_probe, "secrets-read", str(d), str(key)))
        b = json.loads(probe(s.rs_probe, "secrets-read", str(d), str(key)))
        assert a == b
        hashes[name] = a
    for h in hashes.values():
        for k in ("signin.code", "signin.owner"):
            h.pop(k, None)
    assert hashes["kt"] == hashes["rs"], (sorted(hashes["kt"]), sorted(hashes["rs"]))
    return len(kt)


def scheduler(s):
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
    a = json.loads(probe(s.kt_probe, "scheduler", stdin=table))
    b = json.loads(probe(s.rs_probe, "scheduler", stdin=table))
    assert a["first"] == b["first"], (a["first"], b["first"])
    for x, y, case in zip(a["refresh"], b["refresh"], refresh):
        assert x == y, (case, x, y)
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


def collect(s, tmp):
    jar = '{"sid":"FIXTURE-SID1","remid":"FIXTURE-REM1","_nx_mpcid":"FIXTURE-MP1"}'
    dirs = []
    for cmd in (s.kt_probe, s.rs_probe):
        d = tmp / f"collect-{len(dirs)}"
        d.mkdir()
        (d / "secrets.json").write_text(json.dumps({"ea.session": jar}))
        probe(cmd, "collect", str(d), str(EA_FIXTURES))
        dirs.append(d)
    a, b = (json.loads((d / "after.json").read_text()) for d in dirs)
    for x in (a, b):
        # Derive and story time themselves.
        x["log"] = [timeless(m) for m in x["log"]]
    assert a == b, json.dumps({k: (a[k], b[k]) for k in a if a[k] != b[k]})[:4000]
    canonical = "\n".join(f"{k}={v}" for k, v in sorted(json.loads(jar).items()))
    assert a["secrets"]["ea.session"] != sha(canonical), "EA's rotated cookie is stored"
    sa, sb = (snapshot(d / "play.db") for d in dirs)
    assert sa.keys() == sb.keys(), sorted(set(sa) ^ set(sb))
    differ = [t for t in sa if sa[t] != sb[t]]
    assert not differ, {t: (sa[t], sb[t]) for t in differ}
    runs = sa["runs"][1]
    assert any("'ea'" in r for r in runs) and any("'fake'" in r for r in runs)
    return len(sa), sum(len(v[1]) for v in sa.values())


def main():
    if not __debug__:
        raise SystemExit("Assertions required")
    s = Sides()
    with tempfile.TemporaryDirectory(prefix="playd-host-") as t:
        tmp = Path(t)
        print(f"secrets matched {secrets_both_ways(s, tmp)} write/read directions")
        print(f"cli matched {cli(s, tmp)} commands")
        print(f"scheduler matched {scheduler(s)} cases")
        tables, rows = collect(s, tmp)
        print(f"collect matched {tables} tables ({rows} rows), the log, requests, bookings and secrets")


if __name__ == "__main__":
    main()
