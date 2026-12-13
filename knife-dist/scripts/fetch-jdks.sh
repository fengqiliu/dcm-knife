#!/bin/sh
# Download Temurin 21 (GA, latest update) for each target platform into knife-dist/jdks/<platform>/.
# The full JDK archive is needed because jlink reads <platform>/jmods.
# Run from anywhere:  sh knife-dist/scripts/fetch-jdks.sh
# Requires: curl, unzip (windows archive), tar (linux and macOS archives).

# ---- edit these to change the JDK source -------------------------------------------------
ADOPTIUM_API="https://api.adoptium.net/v3/binary/latest/21/ga"
WIN_X64_URL="$ADOPTIUM_API/windows/x64/jdk/hotspot/normal/eclipse"
LINUX_X64_URL="$ADOPTIUM_API/linux/x64/jdk/hotspot/normal/eclipse"
LINUX_AARCH64_URL="$ADOPTIUM_API/linux/aarch64/jdk/hotspot/normal/eclipse"
MAC_X64_URL="$ADOPTIUM_API/mac/x64/jdk/hotspot/normal/eclipse"
MAC_AARCH64_URL="$ADOPTIUM_API/mac/aarch64/jdk/hotspot/normal/eclipse"
# ------------------------------------------------------------------------------------------

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
JDKS_DIR="$SCRIPT_DIR/../jdks"
mkdir -p "$JDKS_DIR"
JDKS_DIR=$(CDPATH= cd -- "$JDKS_DIR" && pwd -P)

fetch() { # <platform> <url> <zip|tgz>
  platform=$1; url=$2; kind=$3
  target="$JDKS_DIR/$platform"
  if [ -d "$target/jmods" ]; then
    echo "[fetch-jdks] $platform: already present, skipping ($target)"
    return 0
  fi
  archive="$JDKS_DIR/$platform.$kind"
  echo "[fetch-jdks] $platform: downloading $url"
  curl -fsSL --retry 3 -o "$archive" "$url"
  rm -rf "$target" "$JDKS_DIR/$platform.tmp"
  mkdir -p "$JDKS_DIR/$platform.tmp"
  if [ "$kind" = zip ]; then
    unzip -q "$archive" -d "$JDKS_DIR/$platform.tmp"
  else
    tar -xzf "$archive" -C "$JDKS_DIR/$platform.tmp"
  fi
  # the archive holds a single top-level directory such as jdk-21.0.9+10;
  # macOS archives keep the JDK under <dir>/Contents/Home
  inner=$(ls "$JDKS_DIR/$platform.tmp")
  if [ -d "$JDKS_DIR/$platform.tmp/$inner/Contents/Home" ]; then
    mv "$JDKS_DIR/$platform.tmp/$inner/Contents/Home" "$target"
  else
    mv "$JDKS_DIR/$platform.tmp/$inner" "$target"
  fi
  rm -rf "$JDKS_DIR/$platform.tmp"
  rm -f "$archive"
  [ -d "$target/jmods" ] || { echo "[fetch-jdks] $platform: no jmods directory in $target" >&2; exit 1; }
  echo "[fetch-jdks] $platform: ready ($(sed -n 's/^JAVA_RUNTIME_VERSION=//p' "$target/release" | tr -d '\r'))"
}

fetch win-x64 "$WIN_X64_URL" zip
fetch linux-x64 "$LINUX_X64_URL" tgz
fetch linux-aarch64 "$LINUX_AARCH64_URL" tgz
fetch mac-x64 "$MAC_X64_URL" tgz
fetch mac-aarch64 "$MAC_AARCH64_URL" tgz
