#!/usr/bin/env bash
# Build the phone sender APK with the plain Android SDK tools (no Gradle, nothing downloaded).
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/classes" "$OUT/compiled"
cp -R res/. "$OUT/res/"

# Launcher icon: white TV glyph on the violet tile the TV app uses.
ffmpeg -loglevel error -y -f lavfi -i "color=c=0x6D4AFF:s=192x192" -vf \
  "drawbox=x=40:y=52:w=112:h=74:color=white:t=10,drawbox=x=72:y=136:w=48:h=10:color=white:t=fill" \
  -frames:v 1 "$OUT/res/drawable/icon.png"

"$BT/aapt2" compile --dir "$OUT/res" -o "$OUT/compiled/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$OUT/unsigned.apk" \
  --min-sdk-version 29 --target-sdk-version 34 "$OUT/compiled/res.zip" --java "$OUT/gen"

javac --release 8 -nowarn -cp "$JAR" \
  -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --min-api 29 --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')

(cd "$OUT" && zip -q -j unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias androiddebugkey --out tvcast-phone.apk "$OUT/aligned.apk"
echo "Built $(pwd)/tvcast-phone.apk"
