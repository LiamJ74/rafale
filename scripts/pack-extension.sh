#!/bin/sh
# Builds the store upload: dist/rafale-extension-<version>.zip
# The "key" field pins the extension ID for unpacked/dev installs; stores assign their own ID, so it is removed here.
set -eu
cd "$(dirname "$0")/.."
version=$(python3 -c 'import json; print(json.load(open("extension/manifest.json"))["version"])')
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp -R extension/. "$tmp/"
python3 - "$tmp/manifest.json" <<'EOF'
import json, sys
p = sys.argv[1]
m = json.load(open(p))
m.pop("key", None)
json.dump(m, open(p, "w"), indent=2)
EOF
mkdir -p dist
out="$PWD/dist/rafale-extension-$version.zip"
rm -f "$out"
(cd "$tmp" && zip -qr -X "$out" . -x '.*')
echo "$out"
