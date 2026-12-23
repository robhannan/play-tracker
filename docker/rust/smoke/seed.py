#!/usr/bin/env python3
"""A made-up play history of realistic size for the image smoke test (WP16 R6), sent through POST /v1/restore.

No real data: invented titles and ids ("Smoke game 12"), in the shape of rust/golden/derive/synthetic. By default 500 games
on PS5, PS4, Steam, Steam Deck and Xbox over the 3 years to today, about 3 of them played a day, each play day two
cumulative `total` observations (as a session's start and end), plus Mac sessions: about 7,000 rows and 490 games played, more than the SHIELD's real
database held when it moved to the home server (392 games, 730 play days; docs/PLAN.md, WP15 step 5).

  seed.py http://127.0.0.1:8473 [--games 500] [--days 1095]     (the receiver token on stdin, never on the command line)
"""
import argparse
import datetime as dt
import json
import random
import sys
import urllib.request

PLATFORMS = [("psn", "ps5"), ("psn", "ps4"), ("steam", "steam"), ("steam", "deck"), ("xbox", "xbox")]


def rows(games, days, seed):
    rnd = random.Random(seed)
    today = dt.datetime.now(dt.timezone.utc).replace(hour=0, minute=0, second=0, microsecond=0)
    start = today - dt.timedelta(days=days)
    minutes = [0] * games
    out = []
    iso = lambda t: t.strftime("%Y-%m-%dT%H:%M:%SZ")
    for d in range(days + 1):
        day = start + dt.timedelta(days=d)
        played = set()
        for _ in range(rnd.choice([1, 2, 3, 4, 5, 6])):
            # A few favourites get most of the play, as in a real library.
            g = int(rnd.paretovariate(1.2)) % games if rnd.random() < 0.5 else rnd.randrange(games)
            played.add(g)
        for g in sorted(played):
            source, platform = PLATFORMS[g % len(PLATFORMS)]
            # As the sources see a session: the first run after it starts has the new last_played and the old minutes,
            # a later one the minutes, so derive puts the play on this day rather than spreading it since the last time.
            start = day + dt.timedelta(hours=rnd.randrange(12, 21), minutes=rnd.randrange(60))
            added = rnd.randrange(15, 240)
            for seen, mins in ((start + dt.timedelta(minutes=5), minutes[g]), (start + dt.timedelta(minutes=added + 30), minutes[g] + added)):
                out.append({
                    "source": source, "kind": "total", "observed_at": iso(seen), "platform": platform,
                    "source_game_id": f"smoke{g}", "title": f"Smoke game {g}",
                    "payload": {"first_played": None, "last_played": iso(start), "minutes": mins},
                    "dedupe_key": f"smoke:{g}:{platform}:{int(seen.timestamp())}",
                })
            minutes[g] += added
        if d % 3 == 0:
            s = day + dt.timedelta(hours=20)
            out.append({
                "source": "mac", "kind": "session", "observed_at": iso(s + dt.timedelta(hours=1)), "platform": "mac",
                "source_game_id": "com.example.smoke", "title": "Smoke Mac game",
                "payload": {"start": iso(s), "end": iso(s + dt.timedelta(hours=1))},
                "dedupe_key": f"smoke:mac:{d}",
            })
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("base")
    p.add_argument("--games", type=int, default=500)
    p.add_argument("--days", type=int, default=1095)
    p.add_argument("--seed", type=int, default=6)
    a = p.parse_args()
    token = sys.stdin.readline().strip()
    data = rows(a.games, a.days, a.seed)
    stored = 0
    for i in range(0, len(data), 1000):
        body = json.dumps(data[i:i + 1000]).encode()
        req = urllib.request.Request(a.base + "/v1/restore", data=body, method="POST",
                                     headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=60) as r:
            stored += json.load(r)["stored"]
    games = len({r["source_game_id"] for r in data})
    print(f"seeded {len(data)} rows ({stored} stored), {games} games played over {a.days} days")


if __name__ == "__main__":
    main()
