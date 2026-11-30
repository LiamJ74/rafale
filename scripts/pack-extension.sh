#!/bin/sh
# Construit dist/rafale-extension-<version>.zip pour le Chrome Web Store et Edge Add-ons.
# Le champ "key" (ID fixe pour le chargement en mode développeur) est retiré : les stores attribuent leur propre ID.
set -e
cd "$(dirname "$0")/.."
V=$(python3 -c 'import json;print(json.load(open("extension/manifest.json"))["version"])')
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
cp -R extension "$T/ext"
python3 - "$T/ext/manifest.json" <<'PY'
import json,sys; p=sys.argv[1]; m=json.load(open(p)); m.pop("key",None); json.dump(m,open(p,"w"),ensure_ascii=False,indent=2)
PY
find "$T/ext" -name .DS_Store -delete
mkdir -p dist; rm -f "dist/rafale-extension-$V.zip"
(cd "$T/ext" && zip -qr -9 "$OLDPWD/dist/rafale-extension-$V.zip" .)
echo "$(pwd)/dist/rafale-extension-$V.zip"
