#!/usr/bin/env bash
# Build the TV receiver APK with the plain Android SDK tools and the NDK (no Gradle, nothing downloaded).
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/res/drawable-xhdpi" "$OUT/classes" "$OUT/compiled"

# Icon and banner: the idle screen's TV-with-waves mark on the Mac app's blue, drawn at build time.
swift art.swift "$OUT/res/drawable-xhdpi"

"$BT/aapt2" compile --dir "$OUT/res" -o "$OUT/compiled/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$OUT/unsigned.apk" \
  --min-sdk-version 27 --target-sdk-version 28 "$OUT/compiled/res.zip" --java "$OUT/gen"

javac --release 8 -nowarn -cp "$JAR" \
  -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --min-api 27 --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')

(cd "$OUT" && zip -q -j unsigned.apk classes.dex)

# The phone-as-a-mouse device (uinput needs ioctl, so a few lines of C). The TV is 32-bit ARM.
NDK="$(ls -d "$SDK"/ndk/* | sort -V | tail -1)"
CC="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/armv7a-linux-androideabi27-clang | head -1)"
mkdir -p "$OUT/lib/armeabi-v7a"
"$CC" -shared -fPIC -O2 -Wall -o "$OUT/lib/armeabi-v7a/libvmouse.so" jni/vmouse.c
(cd "$OUT" && zip -q unsigned.apk lib/armeabi-v7a/libvmouse.so)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --ks-key-alias androiddebugkey --out tvcast-receiver.apk "$OUT/aligned.apk"
echo "Built $(pwd)/tvcast-receiver.apk"
