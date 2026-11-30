#!/bin/sh
# Copie la page et les installateurs à jour sur le NAS. Usage : site/deploy.sh user@hôte:/chemin/du/site
set -e
cd "$(dirname "$0")/.."
DEST=${1:?destination rsync, ex. root@truenas.local:/mnt/pool/rafale-site}
mkdir -p site/files
cp macos/dist/Rafale-*.dmg windows/dist/RafaleSetup-*.exe site/files/
V=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' android/app/build.gradle.kts)
cp android/app/build/outputs/apk/debug/app-debug.apk "site/files/Rafale-$V.apk"
rsync -av --delete --exclude deploy.sh --exclude .gitignore site/ "$DEST/"
