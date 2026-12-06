# SITCON 2027 紀念品攤位 POS — 標準化商業測試報告（v2.7.2）

- **測試執行時間**：`2026-12-07 00:32:04`
- **受測版本**：`org.sitcon.merch` v2.7.2（`versionCode: 14`）
- **正式發行檔**：`sitcon-merch-release.apk`（`299,849` bytes）
- **APK SHA-256**：`93e0085b0a36bdf60cb47421be5a2a835de3d0604655589a7343f20f510303df`
- **正式簽章憑證 SHA-256**：`855e4a2cc84808e6b7d2ba2909478fd62f65526d2da10273787aff7d04087da9`
- **測試結果總計**：**30 / 30 PASS（100% 通過，0 失敗）**

---

## 測試明細總表

| 測試編號 | 測試分類 | 測試項目 | 驗證結果 | 實測佐證 |
| --- | --- | --- | --- | --- |
| `QA-PKG-01` | Packaging | Release APK 檔案存在與雜湊計算 | **PASS** | 299,849 bytes, SHA-256=93e0085b0a36bdf6... |
| `QA-PKG-02` | Packaging | APK 4-byte zipalign 對齊檢查 | **PASS** | Verification successful |
| `QA-PKG-03` | Packaging | 正式簽章金鑰驗證（RSA-4096 / APK v3） | **PASS** | CN=SITCON 2027 Merch POS, cert=855e4a2cc84808e6... |
| `QA-PKG-04` | Packaging | Manifest 版本與商業合規（v2.7.2 / non-debuggable） | **PASS** | org.sitcon.merch v2.7.2 (code 14), minSdk 29 / targetSdk 33 |
| `QA-PKG-05` | Packaging | APK 資源完整性檢查 | **PASS** | 12 entries verified |
| `QA-PKG-06` | Packaging | Android 獨立收銀端 APK 簽章與 Manifest 合規 | **PASS** | org.sitcon.merch.client v2.7.2 (code 14), zipalign + apksigner + non-debuggable PASS |
| `QA-BIZ-01` | Core & Crypto | 雙層憑證約束、IPv4/IPv6 CIDR、綁卡／匯入／批次去重行為單元測試 | **PASS** | cA=FALSE / CIDR /0 拒絕 / 7 組綁卡守門 / CSV 回滾撤銷 / 批次去重與 409 行為測試全過 |
| `QA-B1-01` | B1 Firmware | NIIMBOT B1 receipt 韌體協定共用模組、名牌抬起去抖與出單提示音 | **PASS** | 20 項 JVM 測試（封包／分段解析／壞校驗重同步／列印中無卡不放行名牌／ESC/POS 點陣圖）＋ NB55／Android／iOS／Web 四端一致 |
| `QA-CRYPTO-01` | Core & Crypto | 跨語言 HMAC-SHA256 請求簽章向量比對（4 組） | **PASS** | Java ↔ Python UTF-8/CJK 簽章位元級一致 |
| `QA-TLS-01` | TLS & SDK | AEAD 強加密套件白名單與 TLS 1.2/1.3 強制檢查 | **PASS** | 6 suites verified, zero CBC/SHA1/RSA |
| `QA-TLS-02` | TLS & SDK | OpenSSL 雙層 Root CA → Leaf 憑證鏈嚴格驗證 | **PASS** | openssl verify -CAfile: OK |
| `QA-SDK-01` | TLS & SDK | 官方 Python SDK 實機 TLS 1.3 + Pinning + HMAC 驗簽 | **PASS** | TLSv1.3 / TLS_AES_256_GCM_SHA384 / hmacOk=True |
| `QA-SDK-02` | TLS & SDK | 官方 Python SDK 假憑證指紋阻斷測試（負向測試） | **PASS** | 正確拋出 ssl.SSLError 阻絕 MITM |
| `QA-SDK-03` | TLS & SDK | 官方 Node.js SDK 實機 TLS 1.3 + Pinning + HMAC 驗簽 | **PASS** | TLSv1.3 / TLS_AES_256_GCM_SHA384 / hmacOk=True |
| `QA-SDK-04` | TLS & SDK | 官方 Node.js SDK 假憑證指紋阻斷測試（負向測試） | **PASS** | 正確中斷連線阻絕 MITM |
| `QA-TLS-03` | TLS & SDK | curl --cacert 實機 TLS 1.3 互通驗證 | **PASS** | TLSv1.3 / TLS_AES_256_GCM_SHA384 |
| `QA-SEC-01` | Security Matrix | WebServer 協定硬化、抗 Slowloris、TOCTOU 與 __Host- Cookie 驗證 | **PASS** | 全數通過（含 TLS 前置過濾與 415/408/403） |
| `QA-SEC-02` | Security Matrix | KeyStore AAD 隔離、Fail-Closed 金鑰、原子鎖與藍牙白名單驗證 | **PASS** | 全數通過（兩輪共 14 項審查規則 100% 覆蓋） |
| `QA-API-01` | API Contract | 商業外部整合 API 與預留接口完整度檢查 | **PASS** | 11 條現行＋預留端點（含 409 Conflict / 501 RESERVED_INTERFACE） |
| `QA-S27-01` | SITCON 2027 Flow | 7-byte NTAG 名牌驗證、防呆與每人限領控管檢查 | **PASS** | SQLite v5 badge_hash / operatorSelfScan / perBadgeLimit / Opt-in 橋接 |
| `QA-S27-02` | SITCON 2027 Flow | Admin/Cashier RBAC 強制分權與 2027-staff-reg CSV 匯入檢查 | **PASS** | 7 條管理員受限端點回 403 / 禁降級最後管理員 / 智慧標頭辨識 |
| `QA-S27-03` | SITCON 2027 Flow | 樂觀鎖 409、冪等鍵、網頁離線鎖定、game_bridge.mjs 與 AGENTS.md 驗證 | **PASS** | 409 Conflict / offline lock / game_bridge.mjs 單元測試通過 |
| `QA-REL-01` | Reliability | 斷網結帳保護、SQLite 持久化冪等、固定 SKU 與自動滾動備份驗證 | **PASS** | Schema v6 唯一冪等索引 / SKU 歸戶 / 10 份滾動快照 / 15s 逾時保護 |
| `QA-SFT-01` | Shift & Terminal | 無限班別交班、收銀台分帳、詳細總報表（含作廢人員）與轉帳帳戶驗證 | **PASS** | Schema v7 / 班A→班B→...→班AA 無限延伸 / 僅班別報表提示交班 / 紀錄顯示 X 班營業 |
| `QA-OPS-01` | Ops & Perf | 3 秒心跳離線偵測、依收銀員統計、LINE Pay 交易編號、庫存快取與表格目錄編輯器驗證 | **PASS** | /api/ping 3s / byCashier / LINE Pay+轉帳交易編號 / O(1) 庫存快取 / 表格編輯器 |
| `QA-SEC-03` | Security Matrix | 第三輪白箱安全稽核（10 項＋5 項複驗收尾）全數驗證 | **PASS** | 全 Fail-Closed / 雙端 RBAC 對齊 / 舊機升級自動清理 / SQLite v8 原子冪等 / TLS 看門狗 |
| `QA-SEC-04` | Security & Reliability | 第四輪深審與複查修復（綁卡／CSV 守門、入帳防重複、批次去重、離鎖備份與非阻塞藍牙） | **PASS** | 跨主機／Android／iOS 全數命中驗證並通過 JVM 行為單元測試 |
| `QA-WEB-01` | Frontend & Docs | 網頁 POS 前端 JS 語法與零前端憑證檢查 | **PASS** | node --check PASS, zero sessionStorage tokens |
| `QA-DOC-01` | Frontend & Docs | 官方 Python / Node.js 參考 SDK 語法檢查 | **PASS** | py_compile + node --check PASS |
| `QA-DOC-02` | Frontend & Docs | 商業文件套件完整性檢查（手冊／API／OpenAPI 3.1／發行說明／AGENTS.md） | **PASS** | 5 份正式文件與 12 個 OpenAPI 路徑契約一致 |

---

## 商業上線簽核結論

- **簽章與打包**：已通過 `zipalign -c 4`、`apksigner verify`（RSA-4096 / APK v3）與非偵錯（non-debuggable）發行合規檢查。
- **安全與協定**：已通過兩輪白箱深度審查共 14 項安全控制點、雙層 CA/Leaf TLS 1.3 實機握手、以及官方 Python／Node.js SDK 正負向 Certificate Pinning 與 HMAC-SHA256 驗簽測試。
- **接口與文件**：現行與預留商業接口（含 `501 RESERVED_INTERFACE`）與 `docs/openapi-v1.yaml`、`API.md`、`docs/USER_MANUAL.md` 完全對齊。
- **簽核狀態**：**核准發行（APPROVED FOR PRODUCTION RELEASE）**。
