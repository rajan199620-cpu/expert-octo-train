#!/bin/bash
# Usage: ANDROID_HOME=/path/to/sdk KEYSTORE=/path/to/key.jks ./build.sh <source dir> <output.apk>
# Needs build-tools 35.0.0 and platform android-35. The keystore is created if missing (password: android).
set -euo pipefail
SRC=$1 OUT=$(realpath -m "$2") BT=$ANDROID_HOME/build-tools/35.0.0 JAR=$ANDROID_HOME/platforms/android-35/android.jar
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
mkdir -p "$W/classes" "$W/dex" "$(dirname "$OUT")"
"$BT/aapt2" compile --dir "$SRC/res" -o "$W/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest "$SRC/AndroidManifest.xml" --java "$W/gen" -o "$W/a.apk" "$W/res.zip"
javac -nowarn -source 8 -target 8 -Xlint:-options -cp "$JAR" -d "$W/classes" $(find "$SRC/src" "$W/gen" -name '*.java')
"$BT/d8" --release --min-api 24 --lib "$JAR" --output "$W/dex" $(find "$W/classes" -name '*.class')
(cd "$W/dex" && zip -q "$W/a.apk" classes.dex)
"$BT/zipalign" -f 4 "$W/a.apk" "$W/b.apk"
[ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android -alias k \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=No Shorts"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --out "$OUT" "$W/b.apk"
rm -f "$OUT.idsig"
