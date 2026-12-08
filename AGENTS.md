# AGENTS.md — SITCON 2027 紀念品攤位 POS

本檔案遵循 `sitcon-tw` 組織協作慣例（對齊 `2027-game`、`2027-game-app`），提供 AI 助手與開發者快速理解本專案架構、安全不變量、建置與測試流程之單一索引。

## 專案總覽

- **Android 套件**：NB55 主機端 `org.sitcon.merch` ＋ 通用 Android 收銀端 `org.sitcon.merch.client`（minSdk 29 / targetSdk 33，零第三方依賴純 Java + Android SDK 建置）
- **核心目標**：NB55 手持收銀機（**主機端**，內建熱感出單機＋NFC 讀卡）＋內嵌 HTTPS/1.1 雙向即時同步網頁／iOS／通用 Android **收銀端**＋各台獨立出單路由＋HMAC 簽章外部整合 API（`/api/v1/*`）

## 關鍵檔案索引

| 檔案 | 職責 |
| --- | --- |
| `src/org/sitcon/merch/Db.java` | SQLite Schema v8（`merch_order` 含 `badge_hash` / `client_order_id` / `shift` / `terminal` / `transfer_account`、`staff` 含 `role`、`audit_log`、`security_log`、`sync_event`、`ext_idempotency`） |
| `src/org/sitcon/merch/AppCore.java` | 共享業務核心：原子結帳鎖（`checkoutLock`）、7-byte NTAG 驗證與 `operatorSelfScan` 防呆、\$0 折扣碼 `COUPON_NO_EFFECT` 防呆、每人限領（`perBadgeLimit`）、RBAC 與 7 組最後管理員守門（`validateBindAdminGuard`）、CSV 匯入回滾撤銷、批次調庫去重、樂觀鎖與持久化冪等、庫存快取、`web_host_desired` 意圖保存、離鎖自動滾動備份、雙向即時同步匯流排 |
| `src/org/sitcon/merch/WebHostService.java` | 前景 HTTPS 主機服務：`START_STICKY` 程序重啟自動恢復（搭配 `web_host_desired`）、`WakeLock`/`WifiLock` 與 mDNS（`_sitconpos._tcp.`）廣播 |
| `src/org/sitcon/merch/WebServer.java` | 內嵌 HTTPS/1.1 伺服器、前置 IP 白名單、抗 Slowloris、早期 401/403 300ms 牆鐘排空 POST Body、HttpOnly `__Host-` Cookie、RBAC `403 ROLE_ADMIN_REQUIRED`、分台出單路由、`rasterRenderLock` 串行點陣渲染防 OOM（`/api/order/preview`、`/api/order/escpos` 支援 `z=1`/`head=`/`split=1`、`/api/printer/escpos-head`、`/api/printer/test-escpos`、`/api/report/print` `escpos=true`）、稽核寫入節流、`/api/coupon/check` `COUPON_NO_EFFECT`、`/api/v1/*` HMAC 簽章與 `409 Conflict` |
| `src/org/sitcon/merch/LocalTls.java` | 雙層 ECDSA P-256 X.509 v3（臨時 Root CA → `cA=FALSE` Leaf）、AEAD 加密套件白名單、強制 AndroidKeyStore AES-256-GCM + AAD 隔離 |
| `src/org/sitcon/merch/MainActivity.java` | NB55 主機端原生介面（黑色系）：`結帳 | 紀錄 | 報表 | 設定` 四分頁、NFC 登入與會眾名牌感應、管理員／收銀員核准、兩欄商品卡＋內嵌結帳、`dbExec` 非阻塞結帳與 `checkoutInFlight` 防重入、收銀時保持螢幕常亮開關（`FLAG_KEEP_SCREEN_ON`）、訂單收據預覽、表格目錄編輯器、雙機分流印表機與非阻塞藍牙管理 |
| `shared/src/org/sitcon/merch/b1/` | NB55 主機端與 Android 收銀端共用的 NIIMBOT B1 receipt 韌體協定（`B1Protocol`：原生封包、NFC 卡號解析、名牌感應事件（會眾名牌感應到即帶入）、`ESC B` 蜂鳴；`EscPosRaster`：384 dots ESC/POS 點陣圖編碼、`GS ( Z` 壓縮與退回 `GS v 0`、`ESC h` 收據頭雜湊、`splitForB1` ≤600 列分段）。兩支 `build.sh` 皆會編入；NB55 `EscPosBtPrinter` 與 Android `LocalBtPrinter` 皆於 B1 >600 列自動分段＋`ESC h 118`（不在末段送完立刻發 `ESC h 0`，防搶在馬達 state 2 倒退前清零）；Android 收銀端本機直連 B1 時與 BLE 互斥並走同一條 SPP 讀名牌（因 B1 在 BLE 連線期間不接受 SPP）；iOS `B1BleNfcReader.swift` 與網頁 `index.html` 維持相同規則（會眾名牌一律即時帶入、非會眾卡同長度只提示一次、中途寫入中止後延遲 1.8 秒才恢復名牌輪詢） |
| `android-client/` | 通用 Android 收銀端 App（`org.sitcon.merch.client`，SITCON 綠）：與 NB55 統一四分頁與 8 卡設定、平板（≥ 720dp）響應式雙欄分屏與 Android 15 Insets、本機藍牙直連出單與報表分段列印（`LocalBtPrinter.java` / `local_bt`，5 秒連線看門狗、BLE↔SPP 互斥與非阻塞斷線）、登出世代號（`sessionGen`）防過期背景回呼、即時名牌格式檢查與員工卡彈窗、三層極速區網探索、依主機分存 TLS SHA-256 指紋綁定、原生 NFC 感應、Android SAF CSV/JSON 匯出 |
| `ios/` | 原生 iOS/iPadOS 收銀端 App（SwiftUI / XcodeGen）：對齊 Pixel 10 介面與 8 卡管理員後台、本機 BLE 直連 B1 單一連線讀名牌／快速收據（`ESC h`＋`GS ( Z`）／超長單與報表無縫分段列印／列印進度條與按鈕鎖定、即時名牌格式檢查與員工卡彈窗、逐欄位設定草稿比對、Bonjour + 快速 `/24` 區網探索、TLS SHA-256 指紋綁定（5 秒 TTL、16-byte 兩行排版）、CoreNFC、iOS 26 底部邊緣修正（`#if compiler(>=6.2)` 相容 Xcode 16.4 CI） |
| `assets/web/index.html` | 單頁網頁收銀端（SITCON 綠 4 分頁＋平板雙欄分屏＋手機 375/412px 零溢位＋桌面頂部列無重疊＋8 卡設定）：3 秒心跳 `/api/ping` + 長輪詢 `/api/sync`、離線狀態提示／鎖定與一鍵「立即重連」、Web Bluetooth 本機直連 B1（`local_ble` 讀名牌／出單／報表分段／即時頂部燈號）、存根聯補印、角色權限收斂、全鍵盤結帳流（`⌘↵` + `Enter`）、表格化商品目錄編輯器 |
| `examples/pos_client.py` / `pos_client.mjs` | 官方零依賴 Python / Node.js `/api/v1` 參考 SDK（強制 TLS CA + Leaf Pinning + HMAC-SHA256） |
| `examples/game_bridge.mjs` | 串接 POS `/api/v1/events` 與 `sitcon-tw/2027-game`（`remotePacks` / `boothComplete`）的零依賴橋接器 |
| `qa/run_commercial_qa.py` & `qa/CommercialQaRunner.java` | 標準化商業 QA 測試套件（30 項，支援 `--ci` 模式），自動驗證主機／收銀端 APK、TLS 1.3、SDK Pinning、HMAC、NTAG、RBAC、4 輪深審與 JVM 行為單元測試 |

## 不可違反的安全與現場不變量

1. **會眾 NTAG 名牌唯讀**：SITCON 2027 會眾名牌為唯讀 7-byte NTAG213/215/216（`^[0-9A-F]{14}$`）。**嚴禁寫入名牌**；本機資料庫僅保存去識別化 HMAC 雜湊（`badge_hash`）；`extApiGameBridgeEnabled`（`/api/v1/events` 附帶明文 `badgeUid`）**預設關閉**，須由管理員明確開啟。
2. **禁止靜默降級**：網頁端與 NB55 連線中斷時必須明確顯示「已斷線」並鎖定結帳送出，不得靜默吞掉錯誤。
3. **最小權限 RBAC**：`admin`（管理員）與 `cashier`（收銀員）嚴格分離；禁止降級、解綁或刪除最後一位已綁 NFC 卡的管理員；受限網頁端點一律強制回傳 `403 ROLE_ADMIN_REQUIRED`。
4. **預設安全關閉**：網頁主機預設關閉、外部 API 預設關閉、HTTPS 預設開啟、HMAC 強制簽章預設開啟、完整備份還原僅限 NB55 實體機操作（網頁端永遠回傳 `403 PHYSICAL_DEVICE_ONLY`）。
5. **角色定位與結帳互動一致**：NB55 App 定位為 **主機端**（黑色系），其餘 Android／iOS／網頁端定位為 **收銀端**（Android 綠色系）；全平台提供現金實收快捷鍵（`剛好 / +$100 / +$500 / +$1000`）與即時找零，網頁端保持 `⌘↵` 開啟確認框、`Enter` 直接送出。
6. **B1 蜂鳴指令只送給 B1**：`ESC B` 僅在連線對象名稱判定為 B1 時附加（`B1Protocol.isB1Name`），且 `b1_beep` 預設關閉；舊版 SITCON 韌體與通用出單機收到會印出亂碼。
7. **絕不提交敏感檔案**：`*.keystore`、`.release.pass`、`*.pem`、`*.apk`、`out/`、`dist/`、`qa/out/` 均由 `.gitignore` 排除，任何 commit 前務必確認零機敏資料。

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
- 變更版本號時，須同步更新 `AndroidManifest.xml`、`android-client/AndroidManifest.xml`（`versionCode` / `versionName`）、`ios/project.yml`、`AppCore.APP_VERSION`、`package-release.sh`、`docs/openapi-v1.yaml`、`API.md`、`README.md`、`docs/USER_MANUAL.md`、`RELEASE_NOTES.md`、`qa/CommercialQaRunner.java` 與 `qa/run_commercial_qa.py`。
