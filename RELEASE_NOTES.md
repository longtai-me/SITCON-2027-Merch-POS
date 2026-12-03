# SITCON 2027 紀念品攤位 POS — 商業發行說明（v2.0.0）

- **版本號**：`2.0.0`（`versionCode: 2`）
- **套件識別碼**：`org.sitcon.merch`
- **目標平台**：Android 10+（minSdk 29 / targetSdk 33，專為 NB55 手持 POS 與現代桌面／行動瀏覽器最佳化）
- **發行簽章**：RSA-4096 獨立正式簽章金鑰（APK Signature Scheme v3）

---

## 本版重點交付項目

### 1. 商用核心功能
- 雙端即時同步結帳（NB55 實體機 ＋ 內建 HTTPS 網頁 POS，毫秒級 Long-Poll `/api/sync`）。
- 筆電全鍵盤免滑鼠結帳流程（`⌘↵` 開啟確認、`Enter` 送出／列印存根聯／失敗重試）。
- 雙印表機分流（B1 藍牙出單機印收執聯、NB55 內建機同步印存根聯）與 5 段墨水濃度。
- 現金實收找零、0 元兌換品、固定／百分比折扣碼、快速補貨、作廢歸還庫存與交班錢箱實盤對帳報表。

### 2. 共用 Wi-Fi 企業級安全加固（通過兩輪白箱深度審查）
- **傳輸安全**：雙層本機臨時 Root CA（簽發後銷毀私鑰）＋ 純伺服器葉憑證（ECDSA P-256、`cA=FALSE`、`digitalSignature`、`serverAuth`、IP SAN），嚴格 6 組 TLS 1.2/1.3 AEAD 套件白名單。
- **金鑰保管**：強制 AndroidKeyStore AES-256-GCM 搭配用途 AAD 隔離（`tls_privkey`、`card_hmac_key`、`ext_api_key`），無明文降級，既有 NFC 金鑰 Fail-Closed 不覆寫。
- **驗證與防跨站**：PBKDF2 100,000 次雜湊、`__Host-` HttpOnly + SameSite=Strict + Secure Cookie、全 `/api/*` 強制 `X-Requested-With: fetch`、單飛鎖防併發 TOCTOU、`Semaphore(2)` 防 CPU 耗盡、無全域鎖定誤殺。
- **抗阻斷與協定硬化**：TLS 前置白名單攔截、精準 5 秒 Slowloris 總逾時、漸進式 Body 讀取、重複標頭與 `Transfer-Encoding` 阻斷、Host 埠號驗證、IPv4/IPv6 位元級 CIDR（拒 `/0`）。
- **稽核隔離**：業務稽核 `audit_log`（5,000 筆）與網路安全日誌 `security_log`（1,000 筆節流）完全分離；網頁端停用遠端備份還原與未配對藍牙連線。

### 3. 外部系統商業串接接口（`/api/v1/*`）
- 支援庫存查改、單一 SKU 查詢（`GET /api/v1/inventory/item`）、批次庫存調整、目錄全量同步、折扣碼 CRUD 與試算、唯讀營收摘要（`GET /api/v1/summary`）及增量事件流（`GET /api/v1/events`）。
- 預留 `/api/v1/webhooks` 與 `/api/v1/payments` 商業擴充接口（經完整 HMAC 驗證後回傳標準化 `501 RESERVED_INTERFACE`）。
- 隨附 [OpenAPI 3.1 規格](./docs/openapi-v1.yaml)、[完整 API 文件](./API.md)、[操作使用手冊](./docs/USER_MANUAL.md)、以及零依賴 Python／Node.js 參考 SDK（`examples/`）。
