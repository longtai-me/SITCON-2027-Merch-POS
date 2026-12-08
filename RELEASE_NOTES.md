# SITCON 2027 紀念品攤位 POS — 商業發行說明（v2.7.2）

- **最新版本**：`2.7.2`（`versionCode: 14`）
- **套件識別碼**：`org.sitcon.merch`（NB55 主機端）＋ `org.sitcon.merch.client`（通用 Android 收銀端）＋ `org.sitcon.merch.ios`（iOS 原生收銀端）
- **目標平台**：Android 10+（minSdk 29 / targetSdk 33）、iOS 16+（SwiftUI）與現代桌面／行動瀏覽器
- **發行簽章**：RSA-4096 獨立正式簽章金鑰（APK Signature Scheme v3）
- **商業 QA 驗證**：`30 / 30 PASS`（詳見 [docs/QA_REPORT.md](./docs/QA_REPORT.md)）

---

## v2.7.2 NIIMBOT B1 新版 receipt 韌體整合與 B1 相關程式重構（`2026-12-07 00:31 +0800`）

### 重構
- **共用 B1 協定模組 `shared/src/org/sitcon/merch/b1`**：NB55 `EscPosBtPrinter` 與 Android `LocalBtPrinter` 原本各自重複的 B1 判斷、濃度封包、出單機排序與 ESC/POS 點陣圖編碼，合併為 `B1Protocol` 與 `EscPosRaster` 單一來源（純 Java 核心可於 JVM 單元測試）；Android `B1BleNfcReader` 改用共用的串流封包解析器與名牌去抖。
- **封包重新同步修正（四端）**：名牌讀卡封包前多出一個 `0x55` 時，舊解析器會一次丟掉 2 bytes 而吃掉真正的封包頭；現在 Android／iOS／Web 一律只丟 1 byte 重新對齊，並略過 `55 55 55` 的錯位。

### 配合新版 B1 receipt 韌體
- **名牌感應即帶入（Android／iOS／Web）**：會眾名牌只要被 B1 感應到就帶入名牌欄，不再要求先拿開；結帳後名牌仍在 B1 上會直接帶入下一筆（名牌欄有值時本來就暫停輪詢）。非會眾卡（悠遊卡等）同一種長度只提示一次，直到讀到「無卡」。
- **B1 出單提示音（預設關閉）**：主機設定 `b1_beep`（`/api/printer/config` 的 `b1Beep` 欄位、`/api/printer` 狀態回傳 `b1Beep`），開啟後 B1 收到整張收據時嗶一聲（`ESC B 1 1`，約為開始出紙時）；只在連線對象名稱判定為 B1 時附加，NB55 內建與通用出單機不受影響；Android 本機直連同樣遵循。
- **測試蜂鳴器**：新增 `POST /api/printer/test-beep`（依收銀台出單路由，不出紙，寫入 `PRINTER_TEST_BEEP` 稽核），NB55、Android、iOS、網頁設定頁皆提供按鈕；Android 本機直連時直接對身邊 B1 測試。
- **Android 收銀端單一連線出單＋讀名牌**：實測 B1 在 BLE 連線期間完全不回應經典藍牙 page（`PAGE_TIMEOUT`），所以 BLE 名牌感應與本機 SPP 直連出單無法同時連線。新版 receipt 韌體的 ESC/POS 引擎閒置時會把原生 `55 55 1A 01 55` 封包交給原廠處理並從 SPP 回覆卡號，因此本機直連出單機為 B1 時，`B1BleNfcReader` 改走 `LocalBtPrinter.pollB1Badge()`（與出單共用同一把鎖，不會交錯），完全不開 BLE；介面、提示音與名牌判斷與 BLE 模式相同。
- **相容性**：BLE 名牌感應封包（`1A 01 55`）、濃度封包（`0x21`）與 ESC/POS 出單與舊版 SITCON 韌體完全相容；蜂鳴功能與經 SPP 讀名牌需要新版 receipt 韌體。

### 修正
- **結帳頁看不到商品（NB55 與 Android 收銀端）**：`148d7b6` 將商品卡高度改為 `MATCH_PARENT`，放在高度 `WRAP_CONTENT` 的列中、且卡片內容區為 0 高＋weight，整列塌成約 2px，商品卡全部看不見。改回 `WRAP_CONTENT`（卡片仍有 96dp 最小高度），QA 加入版面守門。

### BLE 直連極速出單、分段長報表與全端深度體檢加固（`2026-12-07`–`2026-12-08`，Commit `96504b4..fe17f14`）
- **iPhone／網頁單一 BLE 連線出單＋印報表＋讀名牌（`local_ble`）**：B1 receipt 韌體將 BLE 寫入送進 ESC/POS 引擎並由 BLE notify 回覆。主機提供 `GET /api/order/escpos`（支援 `z=1`、`head=`、`split=1`）、`GET /api/printer/escpos-head`、`GET /api/printer/test-escpos` 與 `POST /api/report/print`（`escpos=true`）。支援 `ESC h` 預送收據頭與 `GS ( Z` XOR 零值游程壓縮（資料量縮減約 2.7×）；約每 4 KB 於點陣帶邊界以 `DLE EOT 1` 同步並檢查離線／缺紙旗標即時中止。
- **長報表與超長訂單（>600 列）四端自動分段無縫續印**：NB55 SPP、Android `local_bt`、iOS `local_ble` 與 Web `local_ble` 皆改以 `EscPosRaster.splitForB1()`（≤600 列一段，空白帶留於下段開頭避開齒輪背隙）搭配 `ESC h 118` 無縫續印，徹底避開 B1 720 列提早開印重印缺陷；同時移除末段完成當下立即送 `ESC h 0` 的競態（改延後至下次閒置操作清零，並與新版韌體單次自動歸零雙重保護）。
- **iOS 介面與 CI 相容升級**：新增啟動載入畫面、App Icon、頂部列印進度條與按鈕防連點鎖定、設定頁「主機出單機／主機預設出紙」垂直排版與 16-byte 兩行 SHA-256 指紋；補上 iOS 26 底部白色區塊修正（`#if compiler(>=6.2)` 相容 GitHub Actions Xcode 16.4 CI）、TOFU 憑證核對 Sheet 高度（`.fraction(0.72)`／不符時 `.large`）防裁切「取消連線」、CoreNFC 取消不鎖死 B1 讀卡、BLE 寫入逾時與藍牙關閉解鎖。
- **NB55／Android／Web 體檢與全端模擬複驗加固**：
  - NB55：`WebServer` 以 `Semaphore(1, true)` 串行化點陣算圖（含 `/api/order/preview`）防併發 OOM、測試／本機報表稽核寫入 15 秒節流、`ReceiptRenderer` 兩階段量測防長頁尾截斷、`MainActivity` 全管理員對話框納入閒置鎖定自動關閉與 RBAC 重驗、360dp 結帳底列單行響應字級。
  - Android 收銀端：補齊 BLE↔SPP 互斥切換、`LocalBtPrinter` `closeLock`／原協定 `55 55` 殘留濾除／連線後再分段與末段保留 `b1Beep`／重試保留 `pendingDisconnect`、`B1BleNfcReader` 真實連線狀態與退避、全背景同步補齊 `sessionGen` 登出防覆寫、`etFloat` 清空歸零。
  - Web POS：修正快速補貨 `applyInfo`、登出清敏感 DOM 與停輪詢、同步 `b1BleExclusive` 鎖與 6 秒單次寫入逾時、中途失敗／`armHead` 1.8 秒冷卻、`local_ble` 報表斷線前置檢查、雙聯等待收執聯印完再開存根、手機版（375px／412px）16 組水平溢位歸零、桌面版（1165–1440px）頂部列簡短印表機名與零重疊＋即時燈號切換。
- **自動化測試與全端模擬驗收**：`qa/CommercialQaRunner.java` 擴充至 **31 項 B1 協定 JVM 測試**＋`WEB_B1_BLE_SPLIT`；`qa/run_commercial_qa.py` 維持 **30/30 PASS**；GitHub Actions（Android QA＋iOS Xcode）全綠；並完成 Thumb-1 韌體、Playwright 真實 Chrome（88 組多寬度／亮暗色）與 iOS 26.4 模擬器 XCUITest 全端複驗。

---

## v2.7.1 第四輪白箱深審加固、網頁主機自動恢復與現場收尾（`2026-12-06 16:56 +0800`，Commit `37fdec4..0068037`）

### 現場可靠度與操作防呆改善
- **NB55 網頁主機程序重啟自動恢復**：`AppCore` 新增 `web_host_desired` 意圖狀態（預設關閉，維持安全不變量）；`WebHostService` 正常啟動回傳 `START_STICKY`、明確停止回傳 `START_NOT_STICKY` 且啟動失敗不清除意圖；`MainActivity.onCreate()` 補上第二道拉起保險。NB55 程序被系統回收或重啟後自動恢復 HTTPS 主機，既有記憶體 Session 一律失效並維持實體機核准關卡。
- **Android／iOS 名牌即時格式驗證與員工卡醒目攔截**：輸入或感應會眾名牌時即時正規化並檢核 14 位十六進位 NTAG UID（有效顯示綠色 `✓ 有效名牌（尾碼 ****XXXX）`，無效顯示橘色警告並清空 `badgeUid`）；結帳遇 `OPERATOR_SELF_SCAN`／`INVALID_NTAG_UID` 自動清欄並彈出醒目「名牌無效」對話框提醒重新感應。
- **\$0 折扣碼防呆（`COUPON_NO_EFFECT`）**：`AppCore` 結帳與 `WebServer` `/api/coupon/check` 遇折扣碼對該筆訂單折抵為 \$0 時，以 `400 COUPON_NO_EFFECT` 明確拒絕並提示移除（不更動 `/api/v1/coupons/verify` 契約）。
- **NB55「收銀時保持螢幕常亮」開關**：設定頁「收據選項」新增 `keep_awake` 開關（預設開啟），登入與 `onResume()` 套用 `FLAG_KEEP_SCREEN_ON`，登出鎖定（`showLogin()`）與 `onPause()` 自動釋放。
- **Web POS 清理**：移除 `/api/checkout` payload 中未使用的 `printReceipt: true` 欄位。

### 第四輪白箱深審與新功能 P0 全數清零（`QA-SEC-04`）
- **Android 本機藍牙（`local_bt`）修補**：`applyInfo()` 豁免 `"local_bt"` 避免結帳或同步一次就被洗回 `"default"`；`showVoidDialog()` 作廢單改由本機藍牙直出；`LocalBtPrinter` 移除主執行緒 `synchronized disconnect()` 消除 ANR、新增 10 秒 RFCOMM 連線逾時看門狗與 `isConnected()` 區域變數快照、`best = 0` 避免未指定 MAC 時誤連耳機／車機。
- **NB55 後端與並行硬化**：`ReceiptRenderer` 修正滿高收據／報表 `Bitmap.createBitmap()` 原位回傳被 `finally recycle()` 閃退；`AppCore` 補齊 `validateBindAdminGuard`（7 組綁卡／降級守門）、CSV 匯入回滾撤銷與 `validateAndPlanAdjustBatch` 批次調庫去重、`autoBackupPending` 離鎖重跑避免漏備份；`MainActivity` 結帳與 DB 存取移出主執行緒（`dbExec`）並加裝 `checkoutInFlight` 防重複入帳、`EscPosBtPrinter` 非阻塞斷線與 10 秒看門狗；`WebServer` 4 狀態欄位補 `volatile`、`gen-release-key.sh` 改用 `-storepass:env`。
- **Android／iOS／Web 客戶端修補**：Android `btnSaveAll`／內嵌折扣碼改於 UI 執行緒快照、`PosApiClient` 加 16 MB 回應上限與不確定結帳結果警示；iOS 移除 `project.yml` 無效 `resources:` 恢復 `Assets.xcassets` 綠主題、SettingsView 逐欄位 `synced*Base` 防止過期草稿覆寫補貨庫存、付款／折扣變動重設冪等鍵並限制自訂商品單價上限、修正 `ReportView` URL 編碼與 `Task.isCancelled`；Web POS 修正 `refreshInfoOnly()` 解構與 `catch`、登出／踢線 `closeAllModals()`、存根聯補印提示與手機版跑版。
- **自動化測試升級**：`qa/CommercialQaRunner.java` 新增 7 組綁卡守門、CSV 回滾撤銷、批次去重與 `COUPON_NO_EFFECT` JVM 單元測試；`qa/run_commercial_qa.py` 新增 `QA-SEC-04`（總計 **29/29 PASS**）。

---

## v2.7.0 平板雙欄分屏、Web POS 全面改版與本機藍牙直連出單（`2026-12-06 14:23 +0800`，Commit `a5253ae..0249853`）

- **Android 本機藍牙直連出單機（`local_bt`）**：新增 `LocalBtPrinter.java`，每台 Android 手機／平板收銀端可直接配對並連線自己身邊的 58mm ESC/POS 藍牙出單機（支援 NIIMBOT B1 ESC/POS 與通用出單機），結帳、雙聯存根聯、補印與作廢單皆本機直出免經 NB55 轉發，多台同時收銀零排隊；同時完整保留經 NB55 分流的 `bt:<MAC>` 與 `none` 模式。
- **Android 平板響應式雙欄分屏**：寬度 ≥ 720dp（如 Redmi Pad Pro）自動啟用左欄 3 欄商品卡片（橫向 ≥ 1000dp）、右欄獨立捲動購物車／折扣碼／名牌／付款方式＋底部固定結帳列；設定頁橫向雙欄 8 卡片；完整適配 Android 15 系統列 `WindowInsets` 與旋轉自動重排。
- **Web POS 全面對齊 Pixel 10／平板設計**：
  - 升級為 **`結帳 | 紀錄 | 報表 | 設定`** 四分頁與 SITCON 綠「收銀端」主題，頂部 Header 新增即時班別膠囊。
  - 結帳頁採用平板雙欄分屏（左欄 3 欄整張可點擊商品卡、右欄獨立捲動已選商品含 `−/＋/✕` 步進鍵＋折扣碼＋名牌＋付款方式＋現金快速鍵＋底部固定結帳列）。
  - 離線橫幅新增一鍵「立即重連」按鈕；紀錄頁改為 2 欄 KPI 且收據預覽彈窗補齊訂單摘要與「補印存根聯」；設定頁拆分為 8 張獨立卡片。
- **iOS SwiftUI 對齊 Pixel 10 與完整管理員後台**：統一四分頁頂部 `SITCON 收銀端` Header 與全域離線橫幅；iPhone 改採內嵌結帳（iPad 維持雙欄分屏）；補齊 8 卡片管理員設定（墨水濃度、收據選項、連線與指紋、基本設定、折扣碼、目錄與快速補貨、授權人員、CSV／JSON 匯出與 120 筆稽核紀錄）；修正 TLS 憑證 5 秒 TTL 防誤報、NB55 返回鍵與收據條紋接縫。

---

## v2.6.2 跨平台深度安全與穩定度稽核修復（`2026-12-06 03:59 +0800`，Commit `0f4a69c..95cc8cc`）

- **16 項跨端深審 P0 ＋ 5 項複查缺口全數清零**：覆蓋 NB55 後端、Android 收銀端、iOS SwiftUI、Web POS、OpenAPI 3.1 與 QA 測試套件。
- **NB55 低記憶體逐帶渲染與鎖定安全**：`ReceiptRenderer` 與 `EscPosBtPrinter` 改採 256 列逐帶渲染，徹底消除長報表 Java Heap OOM；修正 `Db.nextNo()` 連字號前綴撞號、`AppCore` 處理主機重啟 `sinceRev > stateRev`、`MainActivity` 閒置鎖定自動關閉所有敏感對話框並複驗權限。
- **客戶端安全與 QA 覆蓋**：Android 收銀端改為依主機分存 TLS 指紋並補齊並發鎖；iOS 修正 `LANHostBrowser` 與 `NWPathMonitor` 介面切換偵測；`qa/run_commercial_qa.py` 新增 **`QA-PKG-06`** 驗證 Android 獨立收銀端 APK 簽章與 Manifest 合規。

---

## v2.6.1 NB55 主機端與 Android 收銀端 4 分頁體驗全面統一（`2026-12-06 03:06 +0800`，Commit `6059d66..337f6cd`）

- **主機端／收銀端定位與 4 分頁架構統一**：明確區分 **NB55「主機端」**（純黑主題）與 **Android「收銀端」**（SITCON 綠主題），兩端全面對齊 `結帳 | 紀錄 | 報表 | 設定` 四分頁、頂部 Header 膠囊、兩欄商品卡＋內嵌結帳卡片、紀錄列表與訂單熱感收據 PNG 預覽彈窗。
- **Android 收銀端 100% 管理員功能齊平**：補齊管理員設定頁（NB55 印表機與藍牙管理、視覺化商品目錄編輯器、快速補貨、折扣碼、授權人員與 CSV 匯出、JSON 備份、120 筆稽核紀錄）、現金快捷鍵與報表各班別細項；修正 1px 商品格塌陷與目錄／人員顯示格式。
- **NB55 主機端體驗與網路穩定度升級**：新增頂部班別膠囊、現金快速按鈕、藍牙中斷鍵、視覺化商品目錄編輯器與淺色導覽列；`WebServer` 針對早期 401/403 新增 300ms 牆鐘有界 POST Body 排空保護，避免 TCP RST 截斷回應；`WebHostService` 改為非同步啟動並防止停止競態。
- **全套商業文件同步**：同步更新操作手冊、README、iOS/Android README、發行說明與 `AGENTS.md`。

---

## v2.6.0 跨平台原生收銀端（iOS SwiftUI ＋ Android 獨立 App）與分台出單機路由（`2026-12-05 22:26 +0800`，Commit `c967131..846d161`）

- **原生 iOS / iPadOS SwiftUI 收銀端（`ios/`）**：
  - 支援 iPhone **CoreNFC** 原生感應 7-byte NTAG 會眾名牌（突破 iOS Safari 無法讀 NFC 限制）。
  - 內建強制 HTTPS + TLS SHA-256 指紋綁定（免安裝描述檔）、三層極速 LAN 探索（平行 `/24` 掃描＋閘道＋Bonjour < 0.5 秒找到 NB55）、商品卡內嵌加減數量與瞬斷 `-1005` 自動重試。
- **獨立 Android 手機／平板收銀端（`android-client/`）**：
  - 獨立套件 `org.sitcon.merch.client`，Android 10+ 裝置皆可免簽章到期安裝，內建原生 NFC 感應會眾名牌、TLS 指紋綁定與區網自動探索。
- **跨端分台出單機路由（Per-Terminal Printer Routing）**：
  - NB55、Android 收銀端、iOS 與 Web POS 同步支援每台收銀端獨立指定出單目標（跟隨主機預設 `default`／NB55 內建 `nb55`／主機預設藍牙 `bt`／特定已配對藍牙 `bt:<MAC>`／不出單 `none`）。
- **現場連線穩定度強化**：NB55 補上 `WakeLock`／`WifiLock` 與 mDNS（`_sitconpos._tcp.`）廣播，防止螢幕休眠造成收銀端斷線。

---

## v2.5.2 全介面文案、互動邏輯與行動版面大整理
- **存根聯 10 秒倒數兩端對齊**：NB55 與網頁端皆於 10 秒歸零自動列印，並同時提供「略過」按鈕隨時跳過。
- **交班確認精準防呆**：僅於列印「目前班別＋全部收銀台」報表後才詢問是否交班；重印歷史班別或單一台報表不再誤彈交班。
- **切換報表自動清空「實點現金」**，避免殘留上一班金額算出假溢短款。
- **網頁版 PIN 支援英數鍵盤**（移除 `inputmode="numeric"`）、收銀員設定頁自動隱藏管理員卡片、收銀台改名前端即時校驗、印表機／零用金 API 補齊 `!data.ok` 錯誤提示、未存檔「雙聯出單」不再搶先改頂部狀態。
- **行動版跑版修正**：修正窄螢幕訂單表多 `div` 橫擠跑版、iPhone 安全區壓扁底部導覽列、行動版雙重結帳鈕；頂部列合併顯示「`班A · 網頁-A台`」且平板保留狀態圓點。
- **全站術語與金額格式統一**：統一「折扣碼」「付款方式」「1 極淡～5 極濃」「登出 / 切換人員」「製表人員／交班人員」，移除開發者內部術語。
- **熱感長報表保底簽名欄**：達 24,000px 上限前自動截斷細項並印出提示，確保底部「攤位負責人／財務點交」簽名欄永不消失；單號區間改前綴時不再誤截。

---

## v2.5.1 複驗收尾加固（全數 5 項細節清零）
1. **消除最後 3 處 Fail-Open 角色預設**：`Db.allStaff()`、`Db.adminCardCount()` 與備份匯出統一改為 `cashier` 預設。
2. **NB55 本機端 RBAC 與網頁端完全對齊**：收銀員於 NB55 紀錄／報表頁不可修改 `cashFloat`，亦隱藏 CSV 匯出按鈕。
3. **舊版升級一次性自動清理**：首次啟動自動清除外部儲存區舊明文 `auto_backup_*.json` 與 `sync_event` 舊列殘留的 `"badgeUid"` 欄位。
4. **移除無參數 Fail-Open `buildInfoJson()` 並強化重啟後 `clientOrderId` 逐列比對**（核對 `method`、`couponCode` 與各品項 SKU／品名／單價／數量）。
5. **移除舊版非原子記憶體冪等死碼**（`checkExtIdempotency` / `saveExtIdempotency` / `extIdempCache`）。

---

## v2.5.0 第三輪白箱資安稽核全數 10 項修補

1. **RBAC 權限邊界全面收斂**：`POST /api/shift/handover`、`POST /api/report/cash-float`、`GET /api/export/*.csv`、`GET /api/printer/bt-devices` 強制要求管理員權限；`POST /api/report/print` 僅限管理員變更零用金並強制記稽核日誌；`GET /api/info` 依角色遮蔽管理員敏感設定。
2. **會眾明文 NTAG UID 永不落盤**：移除 `sync_event` 明文 UID 落盤，改為短效記憶體環形暫存（TTL 10 分鐘），關閉大地遊戲橋接立即清空且讀取端一律過濾。
3. **自動滾動備份移回 App 私有內部儲存區**：改寫入 `ctx.getFilesDir()/backups`（0700 隔離）並改用毫秒級檔名防止撞檔。
4. **外部 API 寫入冪等鍵原子化＋持久化（SQLite v8）**：新增 `ext_idempotency` 資料表，所有外部寫入端點統一於 `checkoutLock` 臨界區內原子完成「檢查 → 寫入 → 儲存」。
5. **遺失卡解綁即刻撤銷 Session ＋ 還原保護最後一位管理員**：`revokeWebSessionsForStaff` 於解綁／刪除／降級立即登出既有連線；還原備份前先完整校驗設定並在所有管理員將遭降級時中止交易；單管理員卡警告改查 `adminCardCount`。
6. **全面 Fail-Closed 權限與角色預設**：`MainActivity.isAdminStaff()`、前端 `isAdmin()` 與 `Db.Staff` / `WebSession` 角色預設全面收斂為最小權限 `cashier`。
7. **網路層 DoS 防護強化**：`auditSecurity` 改非同步有界佇列絕不阻塞 `acceptLoop`；TLS 握手加裝 5 秒總截止看門狗；外部 API Body 讀取逾時計入失敗次數。
8. **結帳輸入淨化與防偽造**：所有結帳文字拒收控制字元、禁止網頁端冒充本機收銀台名稱或注入檔名路徑字元、`normalizeItemName` 升級 NFKC 正規化、`clientOrderId` 檢查載荷一致性、無效商品列回傳 `400`。
9. **統一折扣碼上限常數（`MAX_COUPONS = 200`）與 `/api/v1/summary` 隔離現金細項**：消除 200/300 上限矛盾，且外部摘要 API 不再暴露即時現金持有量。
10. **工程加固**：Android 13+ API 金鑰剪貼簿標記 `EXTRA_IS_SENSITIVE`、TLS 協定白名單 Fail-Closed、HSTS 改 `max-age=86400`、`idempotency-key` 納入單值標頭防呆、`game_bridge.mjs` 強制 HTTPS 與 10 秒逾時。

---

## v2.4.1 UI 修正
- 修正網頁設定「表格式商品目錄編輯器」與報表「各班別結帳細項」誤套用 `.orders-table` 容器查詢樣式導致欄位錯位與顯示訂單欄標籤的問題，改用獨立 `.cat-editor-table` / `.detail-table` 表格樣式。

---

## v2.4.0 新增亮點（現場效能、對帳完整度與操作體驗升級）

### 1. 3 秒輕量心跳離線偵測（`GET /api/ping`）
- 新增零資料庫負擔之 `GET /api/ping` 端點，網頁 POS 每 3 秒執行一次 2.5 秒逾時心跳檢查；斷線時約 5.5 秒內即時鎖定結帳，不再需等待 25 秒以上之長輪詢逾時。

### 2. 交班／全場報表新增「依收銀員彙總（`byCashier`）」
- NB55 報表頁、網頁報表頁與 58mm 熱感紙列印報表同步新增 **【各收銀員彙總】**，清楚列出每位收銀員之有效筆數、營業總額與現金應收。

### 3. LINE Pay／轉帳皆可填入「交易編號／轉帳帳戶」
- 選擇 **「LINE Pay」** 或 **「轉帳」** 時自動顯示對應輸入欄（LINE Pay 顯示「LINE Pay 交易編號」，轉帳顯示「轉帳帳戶／後五碼」），同步寫入訂單、熱感收據、詳細報表、CSV 與 JSON 備份。

### 4. 庫存與折扣碼使用次數記憶體快取
- `AppCore.soldCountsCached()` 與 `couponUsageCached()` 於穩態查詢直接回傳快取快照，僅在結帳、作廢、補貨、設定變更或備份還原時自動失效重建，大幅提升尖峰多台網頁 POS 併發效能。

### 5. 網頁設定「表格式商品目錄編輯器」
- 網頁設定頁「商品目錄與庫存」預設提供表格式編輯器（分類、品名、單價、庫存、限領、SKU、新增／刪除列），與純文字格式雙向同步，徹底避免少打逗號造成的格式錯誤。

---

## v2.3.2 既有功能（操作流程精簡與無限班別交班）
- **移除結帳頁切換班別按鈕**：防止結帳誤觸切班，統一由列印班別報表後交班切換。
- **列印「全場總表」不再跳出交班提示**：僅於列印單一班別結帳報表後詢問是否交班。
- **紀錄頁「今日營業」改為「`班X 營業`」**：即時統計目前班別營業額、筆數與現金應收，與「全場累計」清楚區隔。

---

## v2.3.1 既有亮點（無限延伸班別、列印後一鍵交班、作廢人員明確標示）

### 1. 無限延伸班別（班A → 班B → 班C → … → 班Z → 班AA）
- 預設班別改為 `班A / 班B / 班C` 起跳，且不受班別數量上限限制；超過預設清單後自動以英文字母進位規則無限延伸（`班D`、`班E`…`班Z`、`班AA`），亦支援數字序號自訂班別自動遞增。

### 2. 列印報表後自動提示「是否交班？」
- 在 NB55 或網頁 POS 點擊「列印報表」成功出單後，立即跳出確認視窗詢問 **「報表已列印，是否交班？」**；確認後呼叫 `POST /api/shift/handover`，自動切換至下一個班別並即時同步廣播至所有收銀台，同時寫入 `SHIFT_HANDOVER` 稽核紀錄。

### 3. 結帳報表與全場總報表明確列出每筆作廢訂單之「作廢人員」
- 無論是單一班別結帳報表或全場總報表，在熱感紙列印與螢幕報表皆為每筆作廢訂單獨立標示 **`作廢人員：XXX`**（含所屬班別、單號、時間、金額與作廢原因），避免 58mm 窄紙截斷或遺漏責任歸屬。

---

## v2.3.0 既有功能（單日多班別對帳、收銀台分帳、詳細總報表與轉帳帳戶）

### 1. 單日活動「依班別對帳」＋ 全場總報表
- 針對 SITCON 單日年會情境，將原「當日／全場」報表升級為 **「依班別（各班獨立對帳）」vs「全場總表」**，預設班別為 `早班 / 午班 / 晚班`（可於設定自訂）。
- 結帳頁與網頁頂部列顯示目前班別，管理員可一鍵切換班別並透過即時同步廣播至所有連線收銀台；每筆訂單入帳時自動標記所屬班別（SQLite v7 `shift`）。

### 2. 多收銀台分帳對帳
- NB55 本機（預設 `NB55-主機`，可於設定修改）與每台網頁 POS 筆電／平板（可點頂部「台：…」自行命名如 `網頁-A台`、`網頁-B台`，儲存於 `localStorage`）皆會隨訂單記錄 `terminal`。
- 報表支援篩選 **「全部收銀台」或任一單一收銀台**，方便交班時針對各收銀台獨立核對錢箱現金與營收。

### 3. 詳細列印總報表（保留既有區塊＋新增各收銀台彙總與各班別結帳細項）
- 完整保留既有報表所有區塊（營業淨額、現金應收、錢箱盤點、付款方式、優惠券、商品銷量與庫存、每小時銷售、作廢訂單、簽名欄）。
- 額外新增：
  - **【各收銀台彙總】**（各收銀台筆數、營業額、現金應收）
  - **【各班別彙總】**（全場總報表時呈現各班總計）
  - **【各班別結帳細項】**：依班別分組，嚴格依 **1. 結帳人員 → 2. 結帳時間** 排序，列出每筆訂單之 **時間（`HH:mm`）、支付方式、金額、轉帳帳戶（若為轉帳）與備註**，並同步擴充 58mm 熱感紙長單繪圖上限至 24,000px。

### 4. 轉帳付款新增「轉帳帳戶／後五碼」欄位
- NB55 與網頁 POS 選擇付款方式為 **「轉帳」** 時，自動展開「轉帳帳戶／後五碼」輸入欄（選填），同步寫入 SQLite（`transfer_account`）、結帳確認視窗、熱感收據明細、訂單紀錄、詳細報表、CSV 匯出與完整 JSON 備份。

---

## v2.2.0 既有穩定性與資料完整性基線

### 1. 網頁結帳斷網錯誤處理與 15 秒請求逾時保護
- 修正網頁端送出結帳（`POST /api/checkout`）遇到網路中斷時未捕獲例外導致畫面卡住的問題。
- `api()` 請求新增預設 15 秒 `AbortController` 逾時保護；若送出時發生斷線或逾時，明確提示收銀員並切入重連狀態，同時保留同一個 `clientOrderId` 冪等鍵，恢復連線後重試絕不重複扣款。

### 2. SQLite v6 持久化防重複扣款冪等鍵
- `merch_order` 新增 `client_order_id` 欄位與唯一索引（`UNIQUE INDEX merch_order_idemp WHERE client_order_id<>''`）。
- 即使 NB55 在結帳瞬間重啟或被系統清除記憶體，網頁重送同筆訂單時仍會透過 SQLite 命中原訂單並回傳 `deduplicated: true`，徹底杜絕重複入帳。

### 3. 商品固定 SKU 識別（防止改名造成庫存與報表分裂）
- 商品目錄新增可選第 5 欄 `SKU`（`品名,單價[,庫存[,每人限領[,SKU]]]`），預設目錄已配置固定代碼（`T27-S`～`T27-2XL`、`BAG27`、`STK27`、`PC27`）。
- 現場修正商品錯字或更名時，系統透過 SKU 持續歸戶同一筆庫存與已售數量，並自動相容舊版無 SKU 訂單；`/api/v1/inventory/*` 亦全面支援以 `sku` 查詢與調整。

### 4. 自動滾動備份（防單點故障）
- 預設開啟背景自動備份：每累計 **10 筆訂單**或每 **15 分鐘**以原子寫入（`.tmp` → `.json` + `fsync`）自動產出完整備份快照，保留最新 **10 份**於裝置 `backups/` 目錄，可於 NB55「設定 → 備份與稽核」檢視狀態與開關。

### 5. CI 現代化與 SITCON 2027 預設目錄基準
- GitHub Actions 升級至最新 Node 24 相容版本（`checkout@v5`、`setup-java@v5`、`setup-python@v6`、`setup-node@v5`），消除全部棄用警告。
- 預設商品目錄對齊 SITCON 2027 公開確認項目與 2026 官方售價基準。

---

## 既有安全與現場核心基線（v2.0.0–v2.1.0 完整保留）
- 會眾 7-byte NTAG213/215/216 唯讀名牌驗證、`operatorSelfScan` 防呆、每人限領 `perBadgeLimit` 與 Opt-in `2027-game` 橋接器（`examples/game_bridge.mjs`）。
- 管理員／收銀員 RBAC 分權（`403 ROLE_ADMIN_REQUIRED`）、`2027-staff-reg` 智慧 CSV 匯入、外部 API 樂觀鎖（`409 CONFLICT_STOCK_MISMATCH`）與冪等衝突（`409 IDEMPOTENCY_CONFLICT`）。
- 雙層 ECDSA P-256 臨時 Root CA + AEAD 白名單、AndroidKeyStore AES-256-GCM AAD 隔離、`__Host-` HttpOnly Cookie 與抗 Slowloris。
