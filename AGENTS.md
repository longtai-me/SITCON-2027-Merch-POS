# AGENTS.md — SITCON 2027 紀念品攤位 POS

本檔案遵循 `sitcon-tw` 組織協作慣例（對齊 `2027-game`、`2027-game-app`），提供 AI 助手與開發者快速理解本專案架構、安全不變量、建置與測試流程之單一索引。

## 專案總覽

- **Android 套件**：`org.sitcon.merch`（minSdk 29 / targetSdk 33，零第三方依賴純 Java + Android SDK 建置）
- **核心目標**：NB55 手持收銀機（內建熱感出單機＋NFC 讀卡）＋內嵌 HTTPS/1.1 雙向即時同步網頁 POS＋HMAC 簽章外部整合 API（`/api/v1/*`）

## 關鍵檔案索引

| 檔案 | 職責 |
| --- | --- |
| `src/org/sitcon/merch/Db.java` | SQLite Schema v5（`merch_order` 含 `badge_hash`、`staff` 含 `role`、`audit_log`、`security_log`、`sync_event`） |
| `src/org/sitcon/merch/AppCore.java` | 共享業務核心：原子結帳鎖（`checkoutLock`）、7-byte NTAG 驗證與 `operatorSelfScan` 防呆、每人限領（`perBadgeLimit`）、RBAC、智慧 CSV、樂觀鎖與冪等快取、雙向即時同步匯流排 |
| `src/org/sitcon/merch/WebServer.java` | 內嵌 HTTPS/1.1 伺服器、前置 IP 白名單、抗 Slowloris、HttpOnly `__Host-` Cookie、RBAC `403 ROLE_ADMIN_REQUIRED`、`/api/v1/*` HMAC 簽章與 `409 Conflict` |
| `src/org/sitcon/merch/LocalTls.java` | 雙層 ECDSA P-256 X.509 v3（臨時 Root CA → `cA=FALSE` Leaf）、AEAD 加密套件白名單、強制 AndroidKeyStore AES-256-GCM + AAD 隔離 |
| `src/org/sitcon/merch/MainActivity.java` | NB55 原生介面：NFC 登入與會眾名牌感應、管理員／收銀員核准與管理、雙機分流印表機與 5 段濃度、外部 API 與大地遊戲橋接開關 |
| `assets/web/index.html` | 單頁網頁 POS：長輪詢 `/api/sync`、離線狀態明確提示與結帳鎖定、角色權限收斂、全鍵盤結帳流（`⌘↵` + `Enter`） |
| `examples/pos_client.py` / `pos_client.mjs` | 官方零依賴 Python / Node.js `/api/v1` 參考 SDK（強制 TLS CA + Leaf Pinning + HMAC-SHA256） |
| `examples/game_bridge.mjs` | 串接 POS `/api/v1/events` 與 `sitcon-tw/2027-game`（`remotePacks` / `boothComplete`）的零依賴橋接器 |
| `qa/run_commercial_qa.py` & `qa/CommercialQaRunner.java` | 標準化商業 QA 測試套件（支援 `--ci` 模式），自動驗證 APK、TLS 1.3、SDK Pinning、HMAC、NTAG、RBAC 與 OpenAPI |

## 不可違反的安全與現場不變量

1. **會眾 NTAG 名牌唯讀**：SITCON 2027 會眾名牌為唯讀 7-byte NTAG213/215/216（`^[0-9A-F]{14}$`）。**嚴禁寫入名牌**；本機資料庫僅保存去識別化 HMAC 雜湊（`badge_hash`）；`extApiGameBridgeEnabled`（`/api/v1/events` 附帶明文 `badgeUid`）**預設關閉**，須由管理員明確開啟。
2. **禁止靜默降級**：網頁端與 NB55 連線中斷時必須明確顯示「已斷線」並鎖定結帳送出，不得靜默吞掉錯誤。
3. **最小權限 RBAC**：`admin`（管理員）與 `cashier`（收銀員）嚴格分離；禁止降級、解綁或刪除最後一位已綁 NFC 卡的管理員；受限網頁端點一律強制回傳 `403 ROLE_ADMIN_REQUIRED`。
4. **預設安全關閉**：網頁主機預設關閉、外部 API 預設關閉、HTTPS 預設開啟、HMAC 強制簽章預設開啟、完整備份還原僅限 NB55 實體機操作（網頁端永遠回傳 `403 PHYSICAL_DEVICE_ONLY`）。
5. **結帳互動不回退**：現金實收僅維持單一輸入欄（**不加** `$1000/$500/$100` 快捷鍵）；網頁端保持 `⌘↵` 開啟確認框、`Enter` 直接送出。
6. **絕不提交敏感檔案**：`*.keystore`、`.release.pass`、`*.pem`、`*.apk`、`out/`、`dist/`、`qa/out/` 均由 `.gitignore` 排除，任何 commit 前務必確認零機敏資料。

## 建置與測試指令

```bash
# 1. 編譯 Debug APK（供開發或 CI 使用）
sh ./build.sh

# 2. 執行標準化商業 QA 測試（CI 模式，使用 sitcon-merch.apk）
python3 ./qa/run_commercial_qa.py --ci

# 3. 正式商業簽章建置、完整 QA 與壓縮打包（產出 dist/SITCON-Merch-POS-v*.zip）
sh ./package-release.sh
```

## 檔案編輯與文件同步規範

- 變更任何 `/api/v1/*` 契約、錯誤碼或事件結構時，必須同步更新 `API.md`、`docs/openapi-v1.yaml` 與 `qa/run_commercial_qa.py`。
- 變更版本號時，須同步更新 `AndroidManifest.xml`（`versionCode` / `versionName`）、`AppCore.APP_VERSION`、`package-release.sh`、`docs/openapi-v1.yaml`、`RELEASE_NOTES.md` 與 `qa/CommercialQaRunner.java`。
