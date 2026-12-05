# SITCON 2027 紀念品攤位 POS — 通用 Android 手機／平板副收銀端

獨立於 NB55 專用主機的**通用 Android 副收銀端 App**（`package="org.sitcon.merch.client"`，Android 10+ 皆可安裝），可直接與現場 NB55 主機透過區域網路 HTTPS 連線協作收銀。

## 核心特色

- **開箱即用 Android 原生 NFC 感應會眾名牌**：免付費開發者帳號、無 7 天簽章到期限制，將 SITCON 7-byte NTAG 名牌靠近任何具備 NFC 的 Android 手機背面即可自動填入名牌 UID 驗證限領商品。
- **三層極速區網探索（< 0.5 秒）**：優先直探上次主機／閘道／Android 熱點 + 48 執行緒並行 `/24` 掃描 `:8081` + `NsdManager`（`_sitconpos._tcp.`），免手動查 IP。
- **TLS SHA-256 憑證指紋綁定**：免安裝 CA 描述檔，首次連線核對 NB55 螢幕指紋後嚴格鎖定驗證。
- **各台獨立指定出單機**：可於設定頁獨立指定由 NB55 內建印表機、主機預設藍牙、特定已配對藍牙出單機（`bt:<MAC>`）或不出單（僅記帳）。
- **完整防誤觸與即時同步**：3 秒心跳離線自動鎖定結帳、12 秒長輪詢庫存同步、商品卡片內建減量／移除、UUID 結帳冪等、10 秒存根聯自動列印倒數（含略過）、收據 PNG 預覽／補印／作廢、班別與全場報表及交班確認。

## 編譯與安裝

```bash
cd android-client
sh ./build.sh              # 產出除錯簽章版 sitcon-pos-client.apk
# 或使用根目錄正式金鑰：
sh ./build.sh --release    # 產出正式簽章版 sitcon-pos-client-release.apk

adb install -r sitcon-pos-client.apk
```
