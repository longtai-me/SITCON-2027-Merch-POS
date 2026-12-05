# SITCON 2027 紀念品攤位 POS — 商業發行說明（v2.2.0）

- **版本號**：`2.2.0`（`versionCode: 4`）
- **套件識別碼**：`org.sitcon.merch`
- **目標平台**：Android 10+（minSdk 29 / targetSdk 33，專為 NB55 手持 POS 與現代桌面／行動瀏覽器最佳化）
- **發行簽章**：RSA-4096 獨立正式簽章金鑰（APK Signature Scheme v3）

---

## v2.2.0 新增亮點（現場穩定性與資料完整性強化）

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
