#!/bin/bash
# Builds ScreenRecorder.apk without Gradle. Usage: ./build.sh [project folder] [output.apk]
# With an Android SDK: set ANDROID_HOME (needs platforms/android-34 and any recent build-tools).
# Without one, on Ubuntu: apt install openjdk-21-jdk aapt dalvik-exchange zipalign apksigner
# and set ANDROID_JAR to an Android 14 android.jar.
set -e
cd "$(dirname "$0")"
P=${1:-.}; OUT=${2:-ScreenRecorder.apk}; M=$P/app/src/main; B=build/$(basename "$OUT" .apk)
if [ -n "$ANDROID_HOME" ]; then
  ANDROID_JAR=${ANDROID_JAR:-$ANDROID_HOME/platforms/android-34/android.jar}
  # newest build-tools that still has aapt (d8 in 34.0.0 crashes on classes from newer JDKs)
  T=$(ls "$ANDROID_HOME"/build-tools/*/aapt | grep -v -- -rc | sort -V | tail -1)
  PATH=$(dirname "$T"):$PATH
fi
rm -rf "$B"; mkdir -p "$B/gen" "$B/classes"
RES=(); [ -d "$M/res" ] && RES=(-S "$M/res")
aapt package -f -m -J "$B/gen" -M "$M/AndroidManifest.xml" "${RES[@]}" -I "$ANDROID_JAR" -F "$B/raw.apk"
javac -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$B/classes" $(find "$M/java" "$B/gen" -name '*.java')
if command -v d8 >/dev/null; then
  d8 --release --min-api 29 --lib "$ANDROID_JAR" --output "$B" $(find "$B/classes" -name '*.class')
else
  dalvik-exchange --dex --min-sdk-version=26 --output="$B/classes.dex" "$B/classes"
fi
(cd "$B" && aapt add raw.apk classes.dex >/dev/null)
zipalign -f -p 4 "$B/raw.apk" "$B/aligned.apk"
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --min-sdk-version 29 --out "$OUT" "$B/aligned.apk"
echo "Built $OUT"
