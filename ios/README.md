# SITCON 2027 紀念品攤位 POS — iOS 原生收銀端

使用 **SwiftUI（iOS 16+）** 打造的原生收銀端（v2.7.2），透過區域網路 HTTPS 連線至現場 **NB55 紀念品攤位主機端（v2.6.0+）**，支援 iPhone 與 iPad 雙介面。

## 核心特色

- **CoreNFC 與 B1 BLE 雙模感應名牌**：支援以 iPhone 頂端 CoreNFC 感應（需付費開發者帳號開啟 NFC Capability）或直接以 **NIIMBOT B1 BLE 單一連線感應 7-byte NTAG 會眾名牌**（免費個人 Apple ID 即可使用）；iPad 亦支援 B1 BLE 或手動輸入，欄位即時驗證 14 位 HEX 格式（綠勾／橘警），誤刷工作人員卡（`OPERATOR_SELF_SCAN`）自動清欄並跳出「名牌無效」彈窗提醒重新感應。
- **本機 BLE 直連 B1 出單與報表（`local_ble`）**：以讀名牌的同一條 BLE 連線直接由 iPhone／iPad 驅動 B1 印出收執聯、存根聯、補印、作廢單、測試頁與交班／全場長報表；支援 `ESC h` 預送收據頭＋`GS ( Z` 壓縮加速、>600 列超長訂單與報表自動分段無縫續印（`ESC h 118`）、頂部即時列印進度條與按鈕防連點鎖定、以及 B1 出單提示音與蜂鳴器測試（需新版 B1 receipt 韌體）。
- **區網自動探索（Bonjour / mDNS）**：與 NB55 同 Wi-Fi 時自動偵測現場主機，點一下即可連線，免手動輸入 IP 與埠號（預設埠 `8081`）。
- **TLS SHA-256 憑證指紋綁定（免安裝描述檔）**：首次連線自動擷取 NB55 主機憑證 SHA-256 指紋供人工核對綁定，後續連線嚴格驗證指紋防範中間人攻擊，不再出現 Safari 憑證警告；私網 IP 自動停用行動網路搶路由（避免熱點無外網時被 5G/LTE 干擾）。
- **完整雙端同步與防超賣機制**：
  - 3 秒輕量心跳（`/api/ping`）偵測離線並即時鎖定結帳按鈕。
  - 12 秒長輪詢同步（`/api/sync`）即時更新庫存、折扣碼、印表機狀態與現行班別。
  - UUID 冪等鍵（`clientOrderId`）防止網路抖動重複扣庫存；付款方式／折扣碼變更時自動重設冪等鍵，網路逾時無法確認結果時明確警示並保留原冪等鍵；設定頁採逐欄位比對（`synced*Base`）防止過期草稿覆寫遠端補貨庫存。
- **iPhone / iPad 自適應介面（全面對齊 Pixel 10）**：
  - 四分頁共用頂部 `SITCON 收銀端` Header（班別、人員、印表機狀態）與全域離線橫幅。
  - iPad 橫向／寬螢幕：左商品目錄、右購物車與結帳面板雙欄佈局。
  - iPhone 行動版：兩欄商品網格＋內嵌購物車／折扣碼／名牌／付款方式卡片一頁式捲動結帳。
- **完整收銀、帳務與 8 卡片管理員後台**：
  - 結帳（現金找零快捷鍵、轉帳帳號、LINE Pay 交易編號、折扣碼、備註、10 秒存根聯自動列印倒數＋略過；`local_ble` 雙聯等待收執聯印完再開存根確認）。
  - 訂單紀錄（現行班別／全場 KPI、搜尋、管理員匯出訂單 CSV、遠端熱感收據 PNG 預覽、補印收執聯／存根聯、管理員作廢歸還庫存）。
  - 班別與全場報表（班別／收銀台膠囊篩選、各維度彙總、錢箱現金核對、遠端或本機 BLE 分段列印與交班確認、匯出報表 CSV）。
  - 設定頁對齊 Pixel 10 八卡片順序（本機出單機與墨水濃度、收據選項、收銀端連線與 16-byte 兩行排版 TLS 指紋、基本設定、折扣碼、商品目錄與快速補貨、授權人員與匯出 CSV、完整備份 JSON 與 120 筆稽核紀錄）；支援自訂 App Icon、啟動畫面與 iOS 26 底部邊緣適配（相容 Xcode 16.4+ 編譯）。

## 使用 Xcode 開啟與安裝到 iPhone / iPad

1. 安裝 [Xcode 16+](https://developer.apple.com/xcode/) 與 [XcodeGen](https://github.com/yonaskolb/XcodeGen)：
   ```bash
   brew install xcodegen
   ```
2. 產生 Xcode 專案並開啟：
   ```bash
   cd ios
   xcodegen generate
   open SITCONMerchPOS.xcodeproj
   ```
3. 於 Xcode 左側點選 `SITCONMerchPOS` Target → **Signing & Capabilities**：
   - 選擇你的 Apple Developer Team（預設設定已相容免費個人 Apple ID，直接可編譯安裝實機；若使用付費開發者帳號並需要 iPhone CoreNFC 感應名牌，點 `+ Capability` 加入 **Near Field Communication Tag Reading** 即可）。
   - 若 Bundle Identifier 衝突，將 `org.sitcon.merch.ios` 改為你的專屬 ID。
4. 連接 iPhone / iPad 並按 **⌘R** 編譯安裝。

## 連線至 NB55 流程

1. 確認 iPhone / iPad 與 NB55 連在同一個攤位 Wi-Fi（或 NB55 熱點）。
2. 開啟 App 後可從「自動偵測現場 NB55 主機」直接點選主機，或手動輸入 NB55 顯示的 HTTPS 網址（例如 `https://192.168.1.100:8081`，僅輸入 IP 會自動補上 `:8081`）與本機收銀台名稱（例如 `iPhone-A台`）。
3. 首次連線時核對 NB55 螢幕上的 TLS SHA-256 指紋並點擊「信任此主機並連線」。
4. 若有設定存取碼則輸入存取碼，接著於 NB55 核對 4 位數驗證碼並點選「核准登入」即可開始收銀。
