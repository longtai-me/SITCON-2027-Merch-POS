#!/bin/sh
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}}"
BT="${ANDROID_BUILD_TOOLS:-$SDK/build-tools/34.0.0}"
JAR="${ANDROID_PLATFORM_JAR:-$SDK/platforms/android-33/android.jar}"

SIGN_KS="../debug.keystore"
SIGN_PASS="pass:android"
OUT_APK="sitcon-pos-client.apk"

if [ "$1" = "--release" ] || [ "${SIGN_MODE:-}" = "release" ]; then
  if [ ! -f "../release.keystore" ]; then
    echo "找不到 ../release.keystore，請先於根目錄執行：sh gen-release-key.sh" >&2
    exit 1
  fi
  SIGN_KS="../release.keystore"
  if [ -n "${RELEASE_KS_PASS:-}" ]; then
    SIGN_PASS="env:RELEASE_KS_PASS"
  elif [ -f "../.release.pass" ]; then
    SIGN_PASS="file:../.release.pass"
  else
    echo "找不到 ../.release.pass，請設定 RELEASE_KS_PASS 環境變數" >&2
    exit 1
  fi
  OUT_APK="sitcon-pos-client-release.apk"
elif [ ! -f "$SIGN_KS" ]; then
  keytool -genkeypair -keystore "$SIGN_KS" -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

rm -rf out && mkdir -p out/classes out/res
"$BT/aapt2" compile --dir res -o out/res.zip
"$BT/aapt2" link -o out/base.apk -I "$JAR" --manifest AndroidManifest.xml -A assets out/res.zip
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR" -cp "$JAR" -d out/classes $(find src ../shared/src -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 29 --output out $(find out/classes -name '*.class')
(cd out && zip -q base.apk classes.dex)
"$BT/zipalign" -f 4 out/base.apk out/aligned.apk
"$BT/apksigner" sign --ks "$SIGN_KS" --ks-pass "$SIGN_PASS" --out "$OUT_APK" out/aligned.apk
echo "built: $(pwd)/$OUT_APK (keystore: $SIGN_KS)"
