#!/bin/sh
# Compile et installe Rafale.app dans ~/Applications
set -e
cd "$(dirname "$0")"
swift build -c release
APP="${APP_DIR:-$HOME/Applications}/Rafale.app"
[ -n "$APP_DIR" ] || pkill -x Rafale 2>/dev/null || true   # build vers un autre dossier (dmg) : on ne touche pas à l'app ouverte
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp .build/release/Rafale .build/release/rafale-host "$APP/Contents/MacOS/"
cp Info.plist "$APP/Contents/"
EXT=extension; [ -d "$EXT" ] || EXT=../extension   # dans le dépôt, l'extension est à la racine
cp -R "$EXT" "$APP/Contents/Resources/extension"
cp Resources/Rafale.icns "$APP/Contents/Resources/"
DOCS=docs; [ -d "$DOCS" ] || DOCS=../docs  # thèmes : source unique partagée par toutes les plateformes
cp "$DOCS/themes.json" "$APP/Contents/Resources/"
cp -R Resources/*.lproj "$APP/Contents/Resources/"
# identité locale stable (le trousseau garde « Toujours autoriser » entre deux builds), sinon ad hoc
ID=$(security find-identity -p codesigning 2>/dev/null | awk '/"Rafale Dev"/{print $2; exit}')
codesign --force --deep -s "${ID:--}" "$APP"
[ -n "$APP_DIR" ] || /System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister -f "$APP"
echo "Installé : $APP"
