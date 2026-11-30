#!/bin/sh
# Construit dist/Rafale-<version>.dmg (glisser Rafale dans Applications) sans toucher à l'app installée
set -e
cd "$(dirname "$0")"
V=$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' Info.plist)
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
APP_DIR="$STAGE" ./make-app.sh
ln -s /Applications "$STAGE/Applications"
mkdir -p dist
rm -f "dist/Rafale-$V.dmg"
hdiutil create -volname Rafale -srcfolder "$STAGE" -fs HFS+ -format UDZO -ov "dist/Rafale-$V.dmg"
echo "DMG : $(pwd)/dist/Rafale-$V.dmg"
