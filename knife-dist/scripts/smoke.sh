#!/bin/sh
# Smoke test for a Linux or macOS package: unzip into a path with Chinese characters and spaces,
# run "version", start "scp store" on a free port and "echo" it, then index with "scp qr --reindex-only"
# and check (via /proc/<pid>/maps on Linux, lsof on macOS) that SQLite loaded its native library from
# lib/native, not from a temporary directory.
#
# Usage:   sh smoke.sh <dcmknife-<ver>-<linux|mac>-<arch>.zip>
# Docker:  docker run --rm -v <knife-dist/target>:/w -v <knife-dist/scripts>:/s eclipse-temurin:21-jre \
#            sh /s/smoke.sh /w/dcmknife-<ver>-linux-x64.zip
# The image only provides a Linux userland; the test uses the runtime bundled in the zip.
# Prints "SMOKE OK" and exits 0 on success.

set -eu

ZIP=${1:?usage: smoke.sh <zip>}

fail() { echo "SMOKE FAIL: $*" >&2; exit 1; }

if ! command -v unzip >/dev/null 2>&1; then
  # slim images such as eclipse-temurin:21-jre ship without unzip
  if command -v apt-get >/dev/null 2>&1; then
    apt-get update -qq >/dev/null 2>&1 && apt-get install -y -qq unzip >/dev/null 2>&1 || true
  fi
  command -v unzip >/dev/null 2>&1 || fail "unzip is required"
fi

ROOT=$(mktemp -d)
WORK="$ROOT/冒烟 测试"
SCP_PID=""
cleanup() {
  [ -n "$SCP_PID" ] && kill "$SCP_PID" 2>/dev/null || true
  rm -rf "$ROOT"
}
trap cleanup EXIT INT TERM
mkdir -p "$WORK"

unzip -q "$ZIP" -d "$WORK" || fail "cannot unzip $ZIP"
DK=$(ls -d "$WORK"/dcmknife-*/ | head -n 1)
DK=${DK%/}
[ -x "$DK/dcmknife" ] || fail "launcher is not executable: $DK/dcmknife"
[ -x "$DK/runtime/bin/java" ] || fail "runtime/bin/java is not executable"
for d in config data logs; do [ -d "$DK/$d" ] || fail "missing directory $d"; done
if [ "$(uname -s)" = Darwin ]; then EXT=dylib; else EXT=so; fi
SQLITE="$DK/lib/native/libsqlitejdbc.$EXT"
for lib in libsqlitejdbc libopencv_java; do
  [ -f "$DK/lib/native/$lib.$EXT" ] || fail "missing lib/native/$lib.$EXT"
done

# 1. version
"$DK/dcmknife" version --format json >"$WORK/version.out" 2>"$WORK/version.err" \
  || fail "version exited with $? ($(cat "$WORK/version.err"))"
grep -q '"ok":true' "$WORK/version.out" || fail "version did not report ok: $(cat "$WORK/version.out")"

# 2. scp store in the background
"$DK/dcmknife" scp store --port 0 --duration 20 --max-associations 1 --format jsonl \
  >"$WORK/scp.out" 2>"$WORK/scp.err" &
SCP_PID=$!

PORT=""
i=0
while [ $i -lt 30 ]; do
  PORT=$(grep '"scp_started"' "$WORK/scp.out" 2>/dev/null | head -n 1 | grep -o '"port":[0-9]*' | head -n 1 | grep -o '[0-9]*' || true)
  [ -n "$PORT" ] && break
  kill -0 "$SCP_PID" 2>/dev/null || fail "scp store exited early: $(cat "$WORK/scp.err")"
  sleep 1
  i=$((i + 1))
done
[ -n "$PORT" ] || fail "scp_started event not seen: $(cat "$WORK/scp.err")"

# scp store has opened data/index.db by now: SQLite must come from lib/native, not an extracted copy in /tmp
if [ -r "/proc/$SCP_PID/maps" ]; then
  grep -q "$SQLITE" "/proc/$SCP_PID/maps" \
    || fail "sqlite native library not loaded from lib/native: $(grep sqlitejdbc "/proc/$SCP_PID/maps" | head -n 1)"
elif command -v lsof >/dev/null 2>&1; then
  lsof -p "$SCP_PID" 2>/dev/null | grep -qF "$SQLITE" \
    || fail "sqlite native library not loaded from lib/native: $(lsof -p "$SCP_PID" 2>/dev/null | grep sqlitejdbc | head -n 1)"
else
  echo "smoke: neither /proc nor lsof available, native library location not checked" >&2
fi

# 3. echo it
"$DK/dcmknife" echo "DCMKNIFE@127.0.0.1:$PORT" --format json >"$WORK/echo.out" 2>"$WORK/echo.err" \
  || fail "echo exited with $? ($(cat "$WORK/echo.out"))"
grep -q '"ok":true' "$WORK/echo.out" || fail "echo did not report ok: $(cat "$WORK/echo.out")"

# 4. the scp exits by itself (max-associations 1, duration 20 as a safety net)
rc=0
wait "$SCP_PID" || rc=$?
SCP_PID=""
[ "$rc" -eq 0 ] || fail "scp store exited with $rc ($(cat "$WORK/scp.err"))"
tail -n 1 "$WORK/scp.out" | grep -q '"ok":true' || fail "scp store final result is not ok: $(tail -n 1 "$WORK/scp.out")"

# 5. QR index (SQLite) with the bundled native library
"$DK/dcmknife" scp qr --reindex-only --format json >"$WORK/qr.out" 2>"$WORK/qr.err" \
  || fail "scp qr --reindex-only exited with $? ($(cat "$WORK/qr.err"))"
grep -q '"ok":true' "$WORK/qr.out" || fail "scp qr did not report ok: $(cat "$WORK/qr.out")"
[ -f "$DK/data/index.db" ] || fail "data/index.db was not created"

echo "SMOKE OK"
