# SITCON 2027 紀念品攤位 POS — 商業發行說明（v2.1.0）

- **版本號**：`2.1.0`（`versionCode: 3`）
- **套件識別碼**：`org.sitcon.merch`
- **目標平台**：Android 10+（minSdk 29 / targetSdk 33，專為 NB55 手持 POS 與現代桌面／行動瀏覽器最佳化）
- **發行簽章**：RSA-4096 獨立正式簽章金鑰（APK Signature Scheme v3）

---

## v2.1.0 新增亮點（對齊 SITCON 2027 現場實務流程）

### 1. 會眾 7-byte NTAG213/215/216 名牌整合與每人限領控管
- **唯讀名牌驗證與防呆**：對齊 `sitcon-tw/2027-game` 與 `2027-game-app` 標準，嚴格校驗 14 位大寫十六進位 NTAG UID（`^[0-9A-F]{14}$`），並實作 `OPERATOR_SELF_SCAN` 防呆，防止工作人員誤刷自己的名牌。
- **每人限領（`perBadgeLimit`）**：商品目錄支援第 4 欄 `品名,單價[,庫存[,每人限領]]`，結帳自動檢查該名牌已領數量並將去識別化雜湊寫入 SQLite v5 `badge_hash`（永不存明文 UID）；網頁 POS 亦支援 USB HID 讀卡機輸入。
- **大地遊戲即時橋接（隱私 Opt-in）**：`ORDER_CREATED` 事件標準附帶 `deliveryId`（`pos-<單號>`）、`total`、`hasBadge`、`badgeHash`，於 NB55 手動開啟「大地遊戲 NTAG 橋接」後附帶 `badgeUid`；隨附零依賴 `examples/game_bridge.mjs` 可直接串接 `sitcon-tw/2027-game` 發放卡包（`remotePacks`）與完成攤位任務（`boothComplete`）。

### 2. 管理員（`admin`）vs 收銀員（`cashier`）最小權限分級（RBAC）
- 支援於 NB55「網頁登入核准」直接選擇核准為管理員或一般收銀員，並可於「快速綁卡」與「管理卡片」切換角色（強制鎖定禁止降級／解綁最後一位已綁卡管理員）。
- 收銀員僅可執行結帳、列印、查單與對帳；所有高風險端點（設定儲存、作廢訂單、補貨、匯入人員、印表機設定、稽核與備份匯出）於 `WebServer` 強制回傳 `403 ROLE_ADMIN_REQUIRED`，前端介面同步收斂。

### 3. `/api/v1/*` 樂觀鎖、冪等保護與結構化 `errorCode`
- 全面導入機器可讀 `errorCode`（如 `ROLE_ADMIN_REQUIRED`、`CONFLICT_STOCK_MISMATCH`、`IDEMPOTENCY_CONFLICT`、`OPERATOR_SELF_SCAN`、`BADGE_REQUIRED`、`BADGE_LIMIT_EXCEEDED`）。
- 庫存調整與單品更新支援樂觀鎖欄位 `expectedRemaining`／`expectedStockLimit`（不符時原子退回並回傳 `409 Conflict` 與最新 `currentItem`）。
- 所有外部寫入端點支援 `Idempotency-Key` 標頭或 `idempotencyKey`／`deliveryId` 欄位（同鍵同內容回傳 `deduplicated: true`，同鍵異內容回傳 `409 IDEMPOTENCY_CONFLICT`）。

### 4. 智慧 CSV 人員匯入（相容 `2027-staff-reg` Google Sheet 匯出）
- 自動辨識中英文標頭（`編號/代號/學號/帳號/id/sid/github/handle`、`暱稱/姓名/name/nickname`、`角色/權限/職稱/role`、`卡/uid/nfc`），支援匯入與匯出角色欄位，並持續保護已綁卡管理員不被網頁遠端覆蓋。

### 5. 網頁 POS 明確連線狀態與離線結帳鎖定
- 對齊 `2027-game-app`「禁止靜默降級」原則：頂部列新增即時同步狀態燈（`已同步`／`重連中…`／`已斷線`），連線中斷時自動顯示警示橫幅並鎖定結帳送出，避免離線重複入帳或庫存錯帳；復線後自動解鎖。

### 6. 組織標準 `AGENTS.md`
- 遵循 `sitcon-tw` 組織協作規範新增 `AGENTS.md`，完整記錄架構、安全不變量、建置與 QA 指令。

---

## v2.0.0 安全與商用基線（完整保留）
- 雙端毫秒級 Long-Poll `/api/sync`、筆電全鍵盤免滑鼠結帳（`⌘↵` + `Enter`）、雙印表機分流與 5 段濃度、雙層 ECDSA P-256 臨時 Root CA + AEAD 白名單、AndroidKeyStore AES-256-GCM AAD 隔離、`__Host-` HttpOnly Cookie、抗 Slowloris 與預留 `/api/v1/webhooks` & `/api/v1/payments` 接口。
