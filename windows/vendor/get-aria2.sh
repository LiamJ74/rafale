#!/bin/sh
# Downloads the official aria2 1.37.0 Windows build (x64, runs under emulation on ARM64) into vendor/aria2/.
# aria2 is GPL-2.0: its license (COPYING) ships next to the binary.
set -eu
cd "$(dirname "$0")/aria2"
url=https://github.com/aria2/aria2/releases/download/release-1.37.0/aria2-1.37.0-win-64bit-build1.zip
expected=be2099c214f63a3cb4954b09a0becd6e2e34660b886d4c898d260febfe9d70c2   # sha256 of aria2c.exe
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -fsSL "$url" -o "$tmp/aria2.zip"
unzip -q -j "$tmp/aria2.zip" '*/aria2c.exe' -d "$tmp"
actual=$(shasum -a 256 "$tmp/aria2c.exe" | cut -d' ' -f1)
[ "$actual" = "$expected" ] || { echo "checksum mismatch: $actual" >&2; exit 1; }
mv "$tmp/aria2c.exe" .
echo "aria2c.exe ready"
