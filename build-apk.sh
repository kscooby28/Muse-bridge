#!/bin/bash
# Manual APK build for Muse Bridge (Gradle's daemon IPC is broken in this
# environment, so we drive the SDK tools directly).
# Produces: ~/workspace/muse-bridge/<name>.apk (default muse-bridge-1.3-notify.apk;
# pass the output name as the first arg, e.g. muse-bridge-firebase.apk)
set -euo pipefail

SDK=~/workspace/android-sdk
export JAVA_HOME="$SDK/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$SDK"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
BT="$SDK/build-tools/34.0.0"
KOTLINC="$SDK/kotlinc/bin/kotlinc"
STDLIB="$SDK/kotlinc/lib/kotlin-stdlib.jar"

PROJ=~/workspace/muse-bridge/android/app/src/main
OUT=~/workspace/muse-bridge/build-apk
# v1.3-notify (Dec 16, 2026): notification mode setting
# (Prefs.getNotificationMode) — default ON for partner channel (phone
# stays asleep, tap-to-open notification, inject on tap), OFF for home
# (legacy wake-and-launch unchanged). Explicit settings toggle wins.
# v1.2-partner: channel is a RUNTIME setting in the app
# (Prefs.getChannel) — fresh installs preset to "partner"
# (/bridge/partner/inbox|outbox); a phone with existing settings resolves
# to "main" (legacy /bridge/inbox|outbox). One APK serves both phones;
# no build-time path patching.
VERSION_CODE="${VERSION_CODE:-6}"
VERSION_NAME="${VERSION_NAME:-1.3-notify}"
# Output APK name: pass as first arg, e.g. ./build-apk.sh muse-bridge-1.3-notify.apk
APK_NAME="${1:-muse-bridge-1.3-notify.apk}"
APK=~/workspace/muse-bridge/$APK_NAME
rm -rf "$OUT"; mkdir -p "$OUT"

echo "== 1. compile resources =="
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/compiled_res.zip"

echo "== 2. link (apk + R.java) =="
"$BT/aapt2" link -o "$OUT/app-base.apk" \
  --manifest "$PROJ/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "$OUT/compiled_res.zip"

echo "== 3. kotlinc =="
find "$PROJ/java" "$OUT/gen" \( -name '*.kt' -o -name '*.java' \) > "$OUT/sources.txt"
wc -l "$OUT/sources.txt"
"$KOTLINC" @"$OUT/sources.txt" \
  -cp "$ANDROID_JAR:$STDLIB" \
  -d "$OUT/classes" \
  -jvm-target 17 2>&1 | grep -v "^warning:" || true
# bundle kotlin-stdlib classes with our classes
mkdir -p "$OUT/allclasses"
cp -r "$OUT/classes/." "$OUT/allclasses/"
cd "$OUT/allclasses" && "$JAVA_HOME/bin/jar" xf "$STDLIB" && cd - > /dev/null
# strip signature files that must not be re-dexed
find "$OUT/allclasses" -name "*.SF" -o -name "*.RSA" -o -name "*.DSA" | xargs rm -f

echo "== 4. d8 (dex) =="
mkdir -p "$OUT/dex"
cd "$OUT/allclasses" && "$JAVA_HOME/bin/jar" cf "$OUT/program.jar" . && cd - > /dev/null
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 \
  --output "$OUT/dex" "$OUT/program.jar"

echo "== 5. assemble apk =="
# add classes.dex without disturbing existing entries:
# python preserves each entry's compress_type (resources.arsc stays STORED),
# then zipalign aligns everything, THEN we sign (signing last keeps alignment intact)
python3 - "$OUT/app-base.apk" "$OUT/dex/classes.dex" "$OUT/app-dex.apk" <<'EOF'
import zipfile, sys
src, dex, dst = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w') as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename), compress_type=item.compress_type)
    zout.write(dex, 'classes.dex', compress_type=zipfile.ZIP_DEFLATED)
EOF
"$BT/zipalign" -f -p 4 "$OUT/app-dex.apk" "$OUT/app-aligned.apk" > /dev/null

echo "== 6. sign with debug key =="
KS=~/workspace/muse-bridge/debug.keystore
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=Android Debug,O=Android,C=US" 2>/dev/null
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$APK" "$OUT/app-aligned.apk"

echo "== verify =="
"$BT/apksigner" verify --print-certs "$APK" | head -4
ls -la "$APK"
echo "BUILD OK: $APK"
