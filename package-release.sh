#!/bin/sh
set -e
cd "$(dirname "$0")"

VERSION="2.7.1"
BUNDLE_NAME="SITCON-Merch-POS-v${VERSION}"
DIST_DIR="dist/${BUNDLE_NAME}"
ZIP_PATH="dist/${BUNDLE_NAME}.zip"

echo "[1/4] 編譯正式簽章版 APK（NB55 主機＋通用 Android 副收銀端 v${VERSION}）..."
sh ./build.sh --release
sh ./android-client/build.sh --release

echo "[2/4] 執行標準化商業 QA 測試並產出測試報告..."
python3 ./qa/run_commercial_qa.py

echo "[3/4] 組裝商業發行套件：${DIST_DIR}"
rm -rf "$DIST_DIR" "$ZIP_PATH"
mkdir -p "${DIST_DIR}/docs" "${DIST_DIR}/examples"

cp sitcon-merch-release.apk "${DIST_DIR}/sitcon-merch-release.apk"
cp android-client/sitcon-pos-client-release.apk "${DIST_DIR}/sitcon-pos-client-release.apk"
cp README.md "${DIST_DIR}/README.md"
cp AGENTS.md "${DIST_DIR}/AGENTS.md"
cp LICENSE "${DIST_DIR}/LICENSE"
cp SECURITY.md "${DIST_DIR}/SECURITY.md"
cp RELEASE_NOTES.md "${DIST_DIR}/RELEASE_NOTES.md"
cp API.md "${DIST_DIR}/API.md"
cp docs/USER_MANUAL.md "${DIST_DIR}/docs/USER_MANUAL.md"
cp docs/openapi-v1.yaml "${DIST_DIR}/docs/openapi-v1.yaml"
cp docs/QA_REPORT.md "${DIST_DIR}/docs/QA_REPORT.md"
cp examples/pos_client.py "${DIST_DIR}/examples/pos_client.py"
cp examples/pos_client.mjs "${DIST_DIR}/examples/pos_client.mjs"
cp examples/game_bridge.mjs "${DIST_DIR}/examples/game_bridge.mjs"
chmod +x "${DIST_DIR}/examples/pos_client.py" "${DIST_DIR}/examples/pos_client.mjs" "${DIST_DIR}/examples/game_bridge.mjs"

echo "[4/4] 產生 SHA256SUMS.txt 並打包商業發佈壓縮檔..."
(
  cd "$DIST_DIR"
  shasum -a 256 \
    sitcon-merch-release.apk \
    sitcon-pos-client-release.apk \
    README.md \
    AGENTS.md \
    LICENSE \
    SECURITY.md \
    RELEASE_NOTES.md \
    API.md \
    docs/USER_MANUAL.md \
    docs/openapi-v1.yaml \
    docs/QA_REPORT.md \
    examples/pos_client.py \
    examples/pos_client.mjs \
    examples/game_bridge.mjs > SHA256SUMS.txt
)
(
  cd dist
  zip -rq "${BUNDLE_NAME}.zip" "${BUNDLE_NAME}" -x "*.DS_Store" "*__MACOSX*"
)

echo ""
echo "=== 商業軟體打包完成 ==="
echo "發行目錄：$(pwd)/${DIST_DIR}"
echo "發佈壓縮檔：$(pwd)/${ZIP_PATH}"
shasum -a 256 "${ZIP_PATH}"
