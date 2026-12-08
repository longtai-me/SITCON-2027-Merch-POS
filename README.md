# SITCON 2027 紀念品攤位 POS 系統

[![CI](https://github.com/longtai-me/SITCON-2027-Merch-POS/actions/workflows/ci.yml/badge.svg)](https://github.com/longtai-me/SITCON-2027-Merch-POS/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/longtai-me/SITCON-2027-Merch-POS)](https://github.com/longtai-me/SITCON-2027-Merch-POS/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](./LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%E2%80%9333)-3DDC84.svg)](./AndroidManifest.xml)

零外部第三方依賴、可完全離線運作於會場現場的商用級 **NB55 手持 POS 主機端 ＋ 內嵌 HTTPS 網頁收銀端 ＋ 原生 iOS／通用 Android 收銀端 App ＋ 外部庫存／折扣碼整合 API（`/api/v1`）** 全平台系統。

---

## 核心特色

- **雙端毫秒級即時同步、斷線保護與主機重啟自動恢復**：NB55 手持 POS 作為單一可信主機與 SQLite 資料庫核心，各收銀端透過內建 **HTTPS（TLS 1.2/1.3）** 連線與 3 秒輕量心跳（`/api/ping`）偵測；斷線時明確標示「已斷線」、自動鎖定結帳送出並支援一鍵「立即重連」；NB55 網頁主機經管理員啟用後，程序若遭系統回收或重啟將自動恢復運作（`START_STICKY` + `web_host_desired`，既有 Session 一律失效並維持實體機核准）。
- **無限延伸班別對帳、收銀台分帳與詳細熱感總報表**：支援 `班A → 班B → … → 班AA` 無限交班、各收銀台（NB55 主機、網頁／手機／平板各台）與各收銀員（`byCashier`）獨立彙總；列印總報表保留既有區塊並附帶【各收銀台彙總】【各收銀員彙總】與【各班別結帳細項】，支援轉帳帳戶與 LINE Pay 交易編號紀錄，熱感長報表採 256 列逐帶低記憶體渲染防 OOM。
- **對齊 SITCON 2027 會眾名牌與大地遊戲流程**：內建唯讀 **7-byte NTAG213/215/216** 名牌感應、全端即時 14 碼 HEX 格式檢查（綠勾／橘警）、`operatorSelfScan` 員工卡醒目彈窗攔截、商品每人限領（`perBadgeLimit`）、\$0 折扣碼防呆（`COUPON_NO_EFFECT`），以及零依賴 `examples/game_bridge.mjs`（可選開啟橋接 `sitcon-tw/2027-game` 自動發放卡包與完成攤位任務）。
- **管理員／收銀員最小權限分級（RBAC）**：NB55 可依身分核准收銀端為 `admin` 或 `cashier`，受限操作強制回傳 `403 ROLE_ADMIN_REQUIRED`，並相容 `2027-staff-reg` Google Sheet 人員 CSV 智慧匯入（含最後管理員守門與異動撤銷 Session）。
- **筆電全鍵盤極速免滑鼠結帳與 Web POS 4 分頁改版**：Web POS 升級為 SITCON 綠「收銀端」4 分頁、平板／桌面雙欄分屏（3 欄商品卡＋右側獨立結帳面板）、8 卡設定後台與存根聯補印；支援 `⌘/Ctrl + Enter` 開啟確認、`Enter` 直接結帳列印／印存根聯／失敗重試，內建連點防護與單次冪等鍵。
- **雙印表機智慧分流與各收銀台獨立出單（支援本機藍牙／BLE 直連）**：支援「B1 / ESC/POS 經典藍牙出單機印收執聯 ＋ NB55 內建機同步印存根聯」免等撕紙；Android 收銀端支援 **本機藍牙 SPP 直連（`local_bt`）**，iOS 與網頁收銀端支援 **本機 BLE 直連 B1（`local_ble`）**，每台裝置可直接以單一連線兼顧讀名牌、出收據／存根聯／作廢單與分段無縫列印交班報表，同時保留透過 NB55 分流（NB55 內建／主機預設藍牙／`bt:<MAC>`）或不出單模式。
- **NIIMBOT B1 receipt 韌體整合**：NB55 主機端與 Android 收銀端共用 `shared/src/org/sitcon/merch/b1`（B1 原生封包、名牌讀卡解析、`GS ( Z` 壓縮與 ≤600 列自動分段 ESC/POS 點陣圖編碼），四端統一名牌讀卡解析（會眾名牌放上 B1 即自動帶入）；支援 `ESC h` 預送收據頭、長報表／超長訂單無縫續印（`ESC h 118`）、可開關的 **B1 出單提示音**與「測試蜂鳴器」（需新版 B1 receipt 韌體，預設關閉）。
- **原生 iOS（`ios/`）與通用 Android（`android-client/`）收銀端 App（功能 100% 齊平）**：NB55 定位為 **主機端**（純黑主題，內建收銀時保持螢幕常亮開關）、其他裝置定位為 **收銀端**（SITCON 綠主題），全面統一 `結帳 | 紀錄 | 報表 | 設定` 四分頁與 8 卡管理員後台；Android 平板（≥ 720dp）與 iPad 自動啟用響應式雙欄分屏與 Android 15 安全間距；內建三層極速區網偵測（< 0.5 秒找到 NB55）、依主機分存 TLS SHA-256 指紋綁定與原生 NFC 名牌感應。
- **共用 Wi-Fi 企業級資安防護（通過四輪白箱深度審查）**：
  - 雙層本機臨時 Root CA（簽發後即銷毀 CA 私鑰）＋ 純伺服器葉憑證（ECDSA P-256、`cA=FALSE`、`digitalSignature`、`serverAuth`、IP SAN）＋ 6 組純 AEAD 加密套件白名單。
  - 強制 `AndroidKeyStore` AES-256-GCM 硬體保護與用途 AAD 隔離（`tls_privkey` / `card_hmac_key` / `ext_api_key`），零明文降級。
  - 實體 NFC 卡片管理員登入鎖、NB55 實體核准收銀端登入（支援多筆待核准清單）、PBKDF2 100,000 次、`__Host-` HttpOnly SameSite=Strict Cookie、全 `/api/*` 強制 `X-Requested-With: fetch`。
  - 抗 Slowloris 5 秒精準逾時、早期 401/403 300ms 牆鐘排空殘留 POST Body（防 TCP RST 截斷回應與防慢速滴流）、TLS 前置 IPv4/IPv6 CIDR 白名單攔截、單飛 TOCTOU 鎖、`Semaphore(2)` PBKDF2 保護、以及獨立節流 `security_log`（絕不洗掉核心業務 `audit_log`）。
- **商業外部系統整合接口（`/api/v1/*`）**：
  - 強制 **HTTPS + HMAC-SHA256 + Timestamp（±60s）+ Nonce 防重放**，支援樂觀鎖（`409 CONFLICT_STOCK_MISMATCH`）、寫入冪等鍵（`409 IDEMPOTENCY_CONFLICT`）、結構化 `errorCode`、庫存與目錄同步、折扣碼 CRUD、唯讀營收摘要與增量事件流（`/api/v1/events`）。
  - 已預留 `/api/v1/webhooks` 與 `/api/v1/payments` 商業擴充接口（標準 `501 RESERVED_INTERFACE`），附完整 **OpenAPI 3.1 規格**與零依賴 Python／Node.js SDK。

---

## 系統架構

```text
┌─────────────────────────────┐         HTTPS (TLS 1.3 AEAD)        ┌────────────────────────────┐
│  收銀端（網頁 / iOS / Android）│ ◀──── __Host- HttpOnly Cookie ────▶ │   NB55 手持 POS（主機端）   │
│  index.html / ios / android │ ◀────── Long-Poll /api/sync ─────── │  ・Android App + NFC 讀卡   │
└──────────────┬──────────────┘                                     │  ・內建 58mm 熱感印表機     │
               │ local_ble (iOS/Web)                                │  ・SQLite (audit + sec log) │
               │ local_bt  (Android)                                │  ・AndroidKeyStore Vault    │
┌──────────────┼──────────────┐   HTTPS + CA Pin + HMAC-SHA256      │  ・WebServer (Port 8081)    │
│  外部庫存 / 折扣碼 / ERP 系統 │ ◀─────── /api/v1/* (隔離) ────────▶ │             │              │
│  (examples/pos_client.*)    │                                     └─────────────┼──────────────┘
└──────────────┼──────────────┘                                                   │ Bluetooth SPP
               └───────────────────────────▶ ┌────────────────────────────┐ ◀─────┘
                                             │ B1 / 商用 ESC/POS 出單機    │
                                             └────────────────────────────┘
```

---

## 快速開始

### 1. 下載正式版安裝（推薦）

直接前往 [Releases](https://github.com/longtai-me/SITCON-2027-Merch-POS/releases) 下載最新 `SITCON-Merch-POS-v2.7.2.zip`（含正式簽章 NB55 主機端 `sitcon-merch-release.apk`、通用 Android 收銀端 `sitcon-pos-client-release.apk`、`SHA256SUMS.txt`、使用手冊、API 文件與參考 SDK）：

```bash
shasum -a 256 -c SHA256SUMS.txt
adb -d install -r sitcon-merch-release.apk         # NB55 主機端
adb -d install -r sitcon-pos-client-release.apk    # 任意 Android 10+ 收銀端手機／平板
```

### 2. 從原始碼編譯與執行標準化商業 QA

環境需求：JDK 11+、Android SDK Command-line Tools（`build-tools;34.0.0`、`platforms;android-33`）、Python 3.10+、Node.js 18+、OpenSSL。

```bash
# 編譯開發版 APK（若無 debug.keystore 會自動建立本機暫用金鑰）
./build.sh

# 產生獨立 RSA-4096 正式簽章金鑰（絕勿提交至 Git）
./gen-release-key.sh

# 一鍵編譯正式版（含 NB55 主機端與通用 Android 收銀端）+ 執行 30 項商業 QA 測試 + 打包 dist/ 發行壓縮包
./package-release.sh
```

---

## 完整文件與資源

| 文件 | 說明 |
| --- | --- |
| [操作使用說明手冊](./docs/USER_MANUAL.md) | 首次初始化、NFC 管理員綁卡、雙機分流列印、共用 Wi-Fi 安全設定、鍵盤結帳流、交班對帳與現場排障 |
| [外部系統整合 API 文件](./API.md) | `/api/v1/*` HMAC-SHA256 簽章規範、端點範例、權限 Scope 與預留接口契約 |
| [OpenAPI 3.1 機器規格](./docs/openapi-v1.yaml) | 可直接匯入 Postman / Swagger / API Gateway 之完整規格檔 |
| [標準化商業測試報告](./docs/QA_REPORT.md) | 打包簽章、TLS 1.3、SDK Pinning、HMAC、NTAG、RBAC 與資安矩陣測試紀錄 |
| [版本發行說明](./RELEASE_NOTES.md) | v2.1.0～v2.7.2 逐版變更紀錄、商業交付清單與安全基線 |
| [iOS 原生收銀端（SwiftUI）](./ios/README.md) | iPhone／iPad 原生收銀端 App（XcodeGen、TLS 指紋綁定、CoreNFC、Bonjour 極速探索、獨立出單） |
| [通用 Android 收銀端](./android-client/README.md) | 任意 Android 10+ 手機／平板收銀端 App（全功能齊平、原生 NFC 名牌感應、TLS 指紋綁定、分台出單） |
| [協作指南（AGENTS.md）](./AGENTS.md) | 對齊 `sitcon-tw` 組織規範的架構索引與不變量 |
| [安全政策](./SECURITY.md) | 威脅模型、金鑰保管架構與漏洞通報方式 |
| [Python 參考 SDK](./examples/pos_client.py) | 零依賴 Python 3 客戶端（CA + Leaf Pinning + HMAC-SHA256） |
| [Node.js 參考 SDK](./examples/pos_client.mjs) | 零依賴 Node.js 18+ 客戶端（CA + Leaf Pinning + HMAC-SHA256） |
| [大地遊戲橋接器](./examples/game_bridge.mjs) | 串接 POS 事件流與 `sitcon-tw/2027-game` 發放卡包／完成攤位任務 |

---

## 授權條款

本專案採用 [MIT License](./LICENSE) 授權。
