#!/bin/sh
set -e
cd "$(dirname "$0")"

KS="release.keystore"
PASS_FILE=".release.pass"

if [ -f "$KS" ]; then
  echo "已存在正式簽章金鑰：$KS（若要重新產生請先手動備份並移除）"
  exit 0
fi

PASS=$(LC_ALL=C head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)
umask 077
printf '%s\n' "$PASS" > "$PASS_FILE"
chmod 600 "$PASS_FILE"

export SITCON_KS_PASS="$PASS"
keytool -genkeypair -v \
  -keystore "$KS" \
  -alias sitcon2027 \
  -keyalg RSA -keysize 4096 \
  -validity 3650 \
  -storepass:env SITCON_KS_PASS -keypass:env SITCON_KS_PASS \
  -dname "CN=SITCON 2027 Merch POS, OU=SITCON, O=SITCON, L=Taipei, C=TW"
unset SITCON_KS_PASS

chmod 600 "$KS"
echo "已產生正式金鑰：$KS（密碼保存於 $PASS_FILE，權限 600）"
echo "編譯正式簽章版請執行：./build.sh --release"
echo "注意：從 debug 版切換到 release 版前，請先於 App「匯出備份」，移除舊版 App 再安裝新版後還原。"
