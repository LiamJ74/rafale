#!/bin/sh
# Construit dist/RafaleSetup-<version>.exe à partir de ../dist (Rafale.exe publié au préalable)
set -e
cd "$(dirname "$0")"
V=$(sed -n 's:.*<Version>\(.*\)</Version>.*:\1:p' ../src/Rafale.csproj)
mkdir -p obj/Release/net48
rm -f obj/Release/net48/payload.zip
(cd ../dist && zip -qr -9 ../setup/obj/Release/net48/payload.zip Rafale.exe aria2c.exe aria2-COPYING.txt extension)
dotnet build -c Release -o out -v q -nologo
mkdir -p ../dist
cp out/RafaleSetup.exe "../dist/RafaleSetup-$V.exe"
echo "Installateur : $(cd ../dist && pwd)/RafaleSetup-$V.exe"
