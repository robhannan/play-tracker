#!/bin/sh
# Remakes rust/golden/schema/ from the Kotlin home server (WP16 R1). Run from the repo root on a Mac or Linux machine with a JDK 17+,
# node/npm (the :core build), curl and the sqlite3 CLI; Gradle needs network access the first time.
#
#   v19.sql        the sqlite_master of a database the Kotlin server made on an empty data directory, and its user_version,
#                  rendered by RENDER below (one entry per row, sorted by type and name). playd-db's tests render a fresh Rust
#                  database the same way and compare.
#   kotlin-v19.db  a small database the Kotlin server made and filled: three made-up observations (below; no real play data)
#                  posted to /v1/observations, then a restart so the start-up derive fills games, game_aliases, play_days,
#                  lifetime_totals and sessions. playd-db's tests open a copy and read it back.
#
# The server runs on a throwaway key and data directory in a temporary directory, on port 18479, with TZ=UTC. The receiver
# token it makes is used once in a shell variable and never printed; the directory is deleted afterwards.
set -eu

out=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$out/../../.." && pwd)
tmp=$(mktemp -d)
trap 'pkill -f "io.github.robhannan.playtracker.server.MainKt" 2>/dev/null || true; rm -rf "$tmp"' EXIT

(cd "$root/android" && ./gradlew --console=plain -q :server:installDist)
playd="$root/android/server/build/install/playd/bin/playd"

head -c 32 /dev/urandom > "$tmp/playd.key"
chmod 600 "$tmp/playd.key"
export PLAYD_KEY_FILE="$tmp/playd.key" PLAYD_PORT=18479 TZ=UTC

# Starts the server on data directory $1, waits until it answers, runs $2, then stops it and folds the WAL into the file.
run() {
    PLAYD_DATA="$1" "$playd" serve > "$tmp/log.txt" 2>&1 &
    pid=$!
    i=0
    until curl -sf "http://127.0.0.1:$PLAYD_PORT/v1/health" > /dev/null; do
        i=$((i + 1)); [ $i -lt 60 ] || { cat "$tmp/log.txt" >&2; exit 1; }; sleep 0.5
    done
    sleep 2   # the start-up derive runs on its own thread
    eval "$2"
    kill "$pid"; wait "$pid" 2> /dev/null || true
    sqlite3 "$1/play.db" "PRAGMA wal_checkpoint(TRUNCATE);" > /dev/null
}

RENDER="SELECT '-- ' || type || ' ' || name || ' on ' || tbl_name || CASE WHEN sql IS NULL THEN '' ELSE char(10) || sql || ';' END FROM sqlite_master ORDER BY type, name;"

# 1. The schema of an empty data directory.
mkdir "$tmp/empty"
run "$tmp/empty" true
{
    echo "-- The Kotlin home server's schema at Db.VERSION 19: sqlite_master of a database it made on an empty data directory."
    echo "-- Made by rust/golden/schema/make.sh ($(sqlite3 --version | cut -d' ' -f1-2 | sed 's/^/sqlite3 /')); do not edit by hand."
    echo
    echo "PRAGMA user_version = $(sqlite3 "$tmp/empty/play.db" 'PRAGMA user_version;');"
    sqlite3 -noheader -list "$tmp/empty/play.db" "$RENDER"
} > "$out/v19.sql"

# 2. A filled database.
mkdir "$tmp/filled"
cat > "$tmp/obs.json" <<'EOF'
[{"dedupe_key":"mac:r1-fixture-0001","kind":"session","observed_at":"2026-12-15T20:06:00Z","payload":{"end":"2026-12-15T20:06:00Z","start":"2026-12-15T20:00:00Z","via":"steam"},"platform":"mac","source":"mac","source_game_id":"com.example.hades","title":"Hades"},
{"dedupe_key":"mac:r1-fixture-0002","kind":"session","observed_at":"2026-12-16T21:30:00Z","payload":{"end":"2026-12-16T21:30:00Z","start":"2026-12-16T21:00:00Z"},"platform":"mac","source":"mac","source_game_id":"com.example.native","title":"Native Game – Ünïcode 'quoted'"},
{"dedupe_key":"import-r1:total:1","kind":"total","observed_at":"2026-12-17T10:00:00Z","payload":{"minutes":125},"platform":"switch","source":"import:r1-fixture","source_game_id":"0100000000000001","title":"Example Switch Game"}]
EOF
post='t=$(PLAYD_DATA="$tmp/filled" "$playd" token); curl -sf -X POST -H "Authorization: Bearer $t" -H "Content-Type: application/json" --data-binary @"$tmp/obs.json" "http://127.0.0.1:$PLAYD_PORT/v1/observations" > /dev/null; unset t'
run "$tmp/filled" "$post"
run "$tmp/filled" true   # the restart's derive fills the derived tables
cp "$tmp/filled/play.db" "$out/kotlin-v19.db"
echo "wrote $out/v19.sql and $out/kotlin-v19.db"
