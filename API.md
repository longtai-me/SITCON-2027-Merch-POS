# SITCON 2027 紀念品攤位 POS — 外部系統整合 API（`/api/v1`）

本文件說明如何在**非獨立熱點／共用 Wi-Fi** 環境下，安全串接 NB55 內嵌的 **HTTPS（TLS 1.2/1.3）外部整合 API（`/api/v1/*`）**，供外部**庫存管理系統**與**折扣碼管理系統**進行讀取、寫入與增量同步。

---

## 1. 啟用方式（僅限 NB55 實體機操作）

為防止遠端提權，HTTPS 憑證管理、網頁 IP 白名單、外部 API 開關、金鑰輪替／撤銷、驗證模式與權限範圍（Scope）**僅能在 NB55 實體機上操作**，網頁端僅顯示唯讀狀態。

1. 在 NB55 進入 **設定 → 網頁主機**：
   - 確認 **連線協定** 為 **內建 HTTPS（建議）**（預設已開啟，支援 TLS 1.2 / 1.3）。
   - 點擊 **啟動網頁主機**（預設埠 `8081`，畫面會顯示 `https://<NB55_IP>:8081`）。
   - 若剛切換至會場 Wi-Fi，畫面出現「目前 Wi-Fi IP 尚未寫入憑證 SAN」提示時，請點 **更新憑證**。
   - 點 **匯出 .pem**（輸出至 `Download/SITCON2027_POS_TLS.pem`）或 **複製指紋**，交給外部系統做 Certificate Pinning。
   - 視需求填寫 **網頁 IP 白名單**（僅讓攤位筆電連入網頁 POS；本機 USB `127.0.0.1` 永遠允許）。
2. 在 **設定 → 外部整合 API（/api/v1）**：
   - 點擊 **啟用外部 API**（首次會自動產生 256-bit 金鑰 `sitcon_<64 hex>`，明文僅顯示一次，請立即複製保存）。
   - 確認驗證模式為 **強制 HMAC-SHA256 防重放（建議）**（預設已啟用，停用明文 Bearer）。
   - 調整權限範圍（**庫存**：讀寫／唯讀／關閉；**折扣碼**：讀寫／唯讀／關閉）。
   - 填寫 **IP 白名單**（支援單一 IP 與 IPv4/IPv6 CIDR，如 `192.168.1.50, 10.0.0.0/24`）後按底部 **儲存設定**。

---

## 2. 非獨立熱點／共用 Wi-Fi 多層安全架構

| 防護層 | 實作方式 |
| --- | --- |
| 內建 HTTPS（TLS 1.2/1.3） | NB55 本機產生「一次性本機 Root CA（簽發後即銷毀 CA 私鑰）＋ 純伺服器葉憑證（ECDSA P-256、`cA=FALSE`、僅 `digitalSignature`、含 IP SAN）」兩層憑證鏈；強制僅啟用 TLS 1.3 / 1.2 與嚴格 AEAD 白名單套件（全面排除 CBC/SHA-1）並送出 `Strict-Transport-Security`。 |
| Certificate Pinning 防 MITM | NB55 顯示葉憑證 **SHA-256 指紋**並提供本機 Root CA `.pem` 匯出，外部系統載入該 `.pem` 或比對指紋即可完全阻絕假基地台與主動中間人攻擊。 |
| 強制 HMAC-SHA256 請求簽章 | 預設強制使用 `X-Timestamp` + `X-Nonce` + `X-Signature` 簽章驗證，**API 金鑰永遠不會在網路上傳輸**，無法被竊聽，也無法在途中竄改路徑、參數或 Body。 |
| Timestamp + Nonce 防重放 | 拒絕時間差超過 **±60 秒** 的請求；驗簽通過後將 `X-Nonce` 寫入 150 秒防重放快取，重複送出立遭拒絕（`401`）並節流寫入獨立安全日誌 `security_log`（不污染業務稽核 `audit_log`）。 |
| AndroidKeyStore 硬體保護 | TLS 葉憑證私鑰、外部 API HMAC 密鑰與 NFC 卡號 HMAC 金鑰皆以 **AndroidKeyStore AES-256-GCM** 加密保存（`allowBackup="false"`）。 |
| 最小權限完全隔離 | 權限嚴格限定於 `inventory:read/write` 與 `coupons:read/write`，**完全無法**存取結帳、作廢、訂單明細、列印、工作人員、NFC 卡、網頁 PIN 或完整系統備份。 |
| IP 白名單與獨立每 IP 限流 | 網頁 POS 與外部 API 各自支援獨立 IPv4/IPv6 位元級 CIDR 白名單（禁止 `/0` 全放行）；外部 API 驗證錯誤僅針對來源 IP 鎖定（5 次鎖 60 秒、10 次鎖 5 分鐘，不誤殺其他合法端點），每 IP 上限 **60 次／分鐘**（附 `Retry-After`）。 |
| 嚴格協定與注入防護 | 禁止透過 URL 參數傳遞金鑰或簽章（`400`）；拒絕重複關鍵標頭與 `Transfer-Encoding`（`400`）；非 JSON 內容回傳 `415`；先驗標頭與權限再讀 Body（含 Slowloris 總逾時 `408`）；不開放 CORS（`OPTIONS` 回傳 `405`）；所有寫入與 POS 結帳共用 `checkoutLock` 鎖定並寫入 SQLite `audit_log`。 |

---

## 3. HMAC-SHA256 簽章規範（預設強制模式）

每筆 `/api/v1/*` 請求須帶以下三個 HTTP 標頭（**切勿在標頭傳送明文 API 金鑰**）：

- `X-Timestamp`：目前 Unix 時間戳（整數秒，與 NB55 誤差須在 `±60` 秒內）
- `X-Nonce`：每次請求獨一無二的隨機字串（16～64 字，僅限 `[A-Za-z0-9._-]`，建議使用 16 bytes 隨機 hex = 32 字）
- `X-Signature`：64 字小寫十六進位 `HMAC-SHA256(key = UTF-8(API_KEY), message = UTF-8(canonical))`

### Canonical 字串格式（5 行以 LF `\n` 連接，末尾無換行）

```text
<HTTP_METHOD_UPPER>
<RAW_REQUEST_TARGET>
<X-Timestamp>
<X-Nonce>
<SHA256_HEX_LOWER_OF_RAW_BODY>
```

- `<HTTP_METHOD_UPPER>`：大寫 HTTP 方法，例如 `GET`、`POST`、`PUT`、`DELETE`
- `<RAW_REQUEST_TARGET>`：HTTP 請求列的完整路徑含查詢字串，例如 `/api/v1/events?sinceId=42&limit=100`
- `<SHA256_HEX_LOWER_OF_RAW_BODY>`：原始請求 Body 位元組的 SHA-256 小寫 hex（無 Body 時即空字串 SHA-256：`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`）

> 若僅用於離線測試而想暫時允許 `Authorization: Bearer <API_KEY>`，可在 NB55 切換為「HMAC 或 Bearer（降級模式）」；於公開／共用 Wi-Fi 請務必維持預設的「強制 HMAC-SHA256 防重放」。

---

## 4. 共用慣例與狀態碼

- **Base URL**：`https://<NB55_IP>:8081`
- **成功回應**：HTTP `200`，JSON 包含 `"ok": true` 與目前同步游標 `"latestEventId"`；支援冪等鍵之寫入端點另含 `"deduplicated": false|true`。
- **錯誤回應**：`{"ok": false, "errorCode": "MACHINE_CODE", "error": "錯誤說明"}`
  - `400`：JSON／參數格式錯誤、禁用字元、重複關鍵標頭、`Transfer-Encoding` 或試圖以 URL 參數傳遞金鑰／簽章
  - `401`：缺少簽章標頭、時間戳逾時（±60s）、重複 Nonce（重放攻擊）、或 HMAC 驗證失敗
  - `403`：外部 API 未啟用、來源 IP 不在白名單、或缺少對應 Scope（`SCOPE_INSUFFICIENT`）
  - `404`：端點或指定資源（如商品／折扣碼）不存在（`NOT_FOUND`）
  - `408`：請求標頭或內容傳輸逾時（`REQUEST_TIMEOUT`，防 Slowloris）
  - `409`：樂觀鎖庫存衝突（`CONFLICT_STOCK_MISMATCH`，附最新 `currentItem`）或同一個 `idempotencyKey`／`deliveryId` 重複用於不同內容（`IDEMPOTENCY_CONFLICT`）
  - `415`：寫入端點之 `Content-Type` 非 `application/json`（`UNSUPPORTED_MEDIA_TYPE`）
  - `429`：同 IP 驗證錯誤暫時鎖定、併發驗證衝突或超過每分鐘 60 次呼叫上限（`RATE_LIMITED`，附 `Retry-After` 秒數）
  - `501`：已預留之商業擴充接口（附 `"code": "RESERVED_INTERFACE"` 與 `"errorCode": "RESERVED_INTERFACE"`）

> **標準機器可讀規格與官方 SDK 範例**：
> - OpenAPI 3.1 規格：[docs/openapi-v1.yaml](./docs/openapi-v1.yaml)
> - Python 3 零依賴參考客戶端：[examples/pos_client.py](./examples/pos_client.py)
> - Node.js 18+ 零依賴參考客戶端：[examples/pos_client.mjs](./examples/pos_client.mjs)
> - SITCON 2027 大地遊戲即時橋接器：[examples/game_bridge.mjs](./examples/game_bridge.mjs)

---

## 5. 端點規格

### 5.1 健康檢查、版本與能力探索
`GET /api/v1/health`（任何通過簽章驗證的請求皆可呼叫）

```json
{
  "ok": true,
  "service": "sitcon-merch-pos",
  "appVersion": "2.7.1",
  "apiVersion": "v1",
  "org": "SITCON 2027 學生計算機年會 · 紀念品攤位",
  "tls": true,
  "authMode": "hmac-required",
  "gameBridgeEnabled": false,
  "certSha256": "30e0f4b6edce2fbff72d0834614eb8e0252653ee9ef29ee1f05ea2a87b323b5f",
  "scopes": ["inventory:read", "inventory:write", "coupons:read", "coupons:write"],
  "capabilities": [
    "inventory.read", "inventory.write", "inventory.optimistic_lock", "inventory.idempotency",
    "coupons.read", "coupons.write", "events.poll", "events.game_bridge",
    "summary.read", "rbac.admin_cashier", "webhooks.reserved", "payments.reserved"
  ],
  "serverTime": 1796245000000,
  "latestEventId": 42
}
```

### 5.1.1 唯讀營收與分類摘要（供戰情儀表板／ERP 輪詢）
`GET /api/v1/summary`（需要 `inventory:read`，不含顧客與工作人員個資）

```json
{
  "ok": true,
  "appVersion": "2.7.1",
  "latestEventId": 42,
  "todayStats": { "total": 12500, "count": 21 },
  "allStats": { "total": 28400, "count": 49 },
  "byCategory": [
    { "name": "服飾", "total": 18000 },
    { "name": "周邊小物", "total": 10400 }
  ]
}
```
> **說明**：`byCategory[].total` 為各分類商品之**銷售毛額**（依有效訂單逐列以 `單價 × 數量` 加總，未扣除整單折扣碼折抵），因此各分類加總可能大於實收 `allStats.total`。

### 5.2 查詢所有商品或單一 SKU 即時庫存
- 全部商品：`GET /api/v1/inventory`（需要 `inventory:read`）
- 單一 SKU：`GET /api/v1/inventory/item?name=<品名>[&cat=<分類>]` 或 `GET /api/v1/inventory/item?sku=<SKU>`（需要 `inventory:read`）

```json
{
  "ok": true,
  "latestEventId": 42,
  "items": [
    {
      "cat": "服飾",
      "name": "SITCON 2027 紀念 T (M)",
      "sku": "T27-M",
      "price": 350,
      "stockLimit": 50,
      "sold": 12,
      "remaining": 38,
      "unlimited": false,
      "perBadgeLimit": 0
    }
  ]
}
```

### 5.3 增量補貨／扣減庫存（單筆或批次原子更新，支援樂觀鎖與冪等鍵）
`POST /api/v1/inventory/adjust`（需要 `inventory:write`；可帶 `Idempotency-Key` 標頭或 `idempotencyKey`/`deliveryId` 欄位）

```json
{
  "idempotencyKey": "restock-20270313-1400",
  "reason": "午後盤點調整",
  "adjustments": [
    { "cat": "服飾", "name": "SITCON 2027 紀念 T (M)", "delta": 20, "expectedRemaining": 38 },
    { "cat": "服飾", "name": "SITCON 2027 紀念 T (L)", "delta": -2 }
  ]
}
```
> 單筆亦支援直接傳 `{"cat":"服飾","name":"...","delta":20,"expectedRemaining":38,"reason":"..."}`。`delta` 為非零整數（`±9999`），調整後 `stockLimit` 上限為 `1,000,000`。**同一批次不可重複調整相同商品**（無論以 `sku` 或 `cat+name` 指定到同一品項），重複將全批原子退回並回傳 `HTTP 400`。若提供 `expectedRemaining` 或 `expectedStockLimit` 且與現況不符，將全批原子退回並回傳 `HTTP 409`（`errorCode: "CONFLICT_STOCK_MISMATCH"` 與最新 `currentItem`）。

### 5.4 設定單一商品價格／絕對庫存／每人限領或新增商品
`PUT /api/v1/inventory/item`（需要 `inventory:write`；支援 `Idempotency-Key`、`expectedRemaining`、`expectedStockLimit`、`perBadgeLimit`）

```json
{
  "cat": "套組與兌換",
  "name": "大會紀念貼紙（兌換）",
  "price": 0,
  "remaining": 200,
  "perBadgeLimit": 1,
  "expectedRemaining": 150,
  "createIfMissing": false
}
```
> `remaining` 優先於 `stockLimit`（自動換算 `stockLimit = sold + remaining`）；設 `unlimited: true` 為不限庫存；`perBadgeLimit`（`0..99`，`0` 表示不限）可設定每張會眾 NTAG 名牌限領數量；`createIfMissing: true` 可建立新品（須附 `price`）。

### 5.5 完整同步商品目錄
`PUT /api/v1/inventory/catalog`（需要 `inventory:write`）

```json
{
  "categories": [
    {
      "name": "服飾",
      "items": [
        { "name": "SITCON 2027 紀念 T (M)", "price": 350, "stockLimit": 50, "perBadgeLimit": 0 }
      ]
    }
  ]
}
```

### 5.6 查詢所有折扣碼與已使用次數
`GET /api/v1/coupons`（需要 `coupons:read`）

```json
{
  "ok": true,
  "latestEventId": 42,
  "coupons": [
    {
      "code": "EARLY10",
      "type": "percent",
      "value": 10,
      "label": "九折優惠",
      "maxUses": 100,
      "used": 14,
      "remainingUses": 86,
      "exhausted": false
    }
  ]
}
```

### 5.7 新增／更新折扣碼（單筆或批次 Upsert）
`POST /api/v1/coupons` 或 `PUT /api/v1/coupons`（需要 `coupons:write`）

```json
{
  "coupons": [
    { "code": "VIP2027", "type": "fixed", "value": 150, "label": "貴賓折抵", "maxUses": 20 },
    { "code": "SPONSOR15", "type": "percent", "value": 15, "label": "贊助商八五折", "maxUses": 50 }
  ]
}
```

### 5.8 刪除折扣碼
`DELETE /api/v1/coupons/<CODE>` 或 `DELETE /api/v1/coupons?code=<CODE>`（需要 `coupons:write`）

### 5.9 驗證折扣碼試算（唯讀）
`POST /api/v1/coupons/verify`（需要 `coupons:read`）

```json
{ "code": "EARLY10", "subtotal": 750 }
```

### 5.10 增量同步事件流（Pull-Based Sync Feed & 2027 大地遊戲橋接）
`GET /api/v1/events?sinceId=0&limit=100`（需要 `inventory:read` 或 `coupons:read`）

事件類型包含 `ORDER_CREATED`、`ORDER_VOIDED`、`INVENTORY_CHANGED`、`COUPONS_CHANGED`（SQLite 保留最新 5,000 筆），系統會依金鑰 Scope 自動過濾事件與欄位，並回傳 `nextSinceId` 供下一次輪詢接續。

`ORDER_CREATED` 事件 payload 固定包含 `orderNo`、`deliveryId`（`"pos-" + orderNo`，供下游冪等發放）、`ts`、`total`、`hasBadge`；若結帳時感應會眾 NTAG 名牌，會附帶去識別化 `badgeHash`，僅在 NB55 手動開啟 **「大地遊戲 NTAG 橋接」** 時才會額外附帶 14 位大寫十六進位 `badgeUid`，搭配 [examples/game_bridge.mjs](./examples/game_bridge.mjs) 即可直接對接 `sitcon-tw/2027-game` 的 `remotePacks` 與 `boothComplete`。
> **隱私與維運取捨**：為避免明文個資落地，明文 `badgeUid` 僅暫存於 NB55 記憶體 **10 分鐘**（主機重啟亦立即清空）；若橋接程式停機或遊戲 API 連續失敗超過 10 分鐘，後續輪詢之事件將不再附帶 `badgeUid`（該期間訂單須改由人工補發）。另訂單作廢（`ORDER_VOIDED`）不會自動回收已發放之卡包。

---

## 6. 串接實作範例（HTTPS Certificate Pinning ＋ HMAC 防重放）

### Python 完整客戶端範例（零第三方套件）

```python
import hashlib
import hmac
import json
import secrets
import ssl
import time
import urllib.request

POS_BASE = "https://192.168.43.1:8081"
POS_SECRET = "sitcon_你的64字元金鑰"
POS_CA_PEM = "./SITCON2027_POS_TLS.pem"  # 從 NB55「匯出 .pem」取得

# 使用 NB55 匯出的憑證進行嚴格 TLS 1.2/1.3 驗證（防竊聽 + 防 MITM）
SSL_CTX = ssl.create_default_context(cafile=POS_CA_PEM)
SSL_CTX.minimum_version = ssl.TLSVersion.TLSv1_2


def pos_request(method: str, target: str, payload=None):
    body = b"" if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    ts = str(int(time.time()))
    nonce = secrets.token_hex(16)
    body_sha = hashlib.sha256(body).hexdigest()
    canonical = f"{method.upper()}\n{target}\n{ts}\n{nonce}\n{body_sha}"
    sig = hmac.new(POS_SECRET.encode("utf-8"), canonical.encode("utf-8"), hashlib.sha256).hexdigest()

    headers = {
        "X-Timestamp": ts,
        "X-Nonce": nonce,
        "X-Signature": sig,
    }
    if body:
        headers["Content-Type"] = "application/json; charset=utf-8"

    req = urllib.request.Request(f"{POS_BASE}{target}", data=(body if body else None), headers=headers, method=method.upper())
    with urllib.request.urlopen(req, context=SSL_CTX, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


# 1. 健康檢查與即時庫存
print(pos_request("GET", "/api/v1/health"))
print(pos_request("GET", "/api/v1/inventory"))

# 2. 補貨 +15 件
print(pos_request("POST", "/api/v1/inventory/adjust", {
    "cat": "服飾",
    "name": "SITCON 2027 紀念 T (M)",
    "delta": 15,
    "reason": "外部庫存系統調撥"
}))

# 3. 新增／更新折扣碼
print(pos_request("POST", "/api/v1/coupons", {
    "code": "SPEAKER2027",
    "type": "fixed",
    "value": 100,
    "label": "講者專屬",
    "maxUses": 50
}))

# 4. 增量同步輪詢
cursor = pos_request("GET", "/api/v1/health")["latestEventId"]
while True:
    res = pos_request("GET", f"/api/v1/events?sinceId={cursor}&limit=100")
    for ev in res.get("events", []):
        print(f"[#{ev['id']}] {ev['type']}: {ev['payload']}")
    cursor = res.get("nextSinceId", cursor)
    time.sleep(5)
```

### Bash + `openssl` + `curl` 範例

```bash
POS_BASE="https://192.168.43.1:8081"
POS_SECRET="sitcon_你的64字元金鑰"
POS_PEM="./SITCON2027_POS_TLS.pem"

pos_call() {
  local METHOD="$1" TARGET="$2" BODY="${3:-}"
  local TS NONCE BODY_SHA CANON SIG
  TS="$(date +%s)"
  NONCE="$(openssl rand -hex 16)"
  BODY_SHA="$(printf '%s' "$BODY" | openssl dgst -sha256 -hex | awk '{print $NF}')"
  CANON="$(printf '%s\n%s\n%s\n%s\n%s' "$METHOD" "$TARGET" "$TS" "$NONCE" "$BODY_SHA")"
  SIG="$(printf '%s' "$CANON" | openssl dgst -sha256 -hmac "$POS_SECRET" -hex | awk '{print $NF}')"
  if [ -n "$BODY" ]; then
    curl -sS --cacert "$POS_PEM" -X "$METHOD" "${POS_BASE}${TARGET}" \
      -H "Content-Type: application/json; charset=utf-8" \
      -H "X-Timestamp: $TS" -H "X-Nonce: $NONCE" -H "X-Signature: $SIG" \
      -d "$BODY"
  else
    curl -sS --cacert "$POS_PEM" -X "$METHOD" "${POS_BASE}${TARGET}" \
      -H "X-Timestamp: $TS" -H "X-Nonce: $NONCE" -H "X-Signature: $SIG"
  fi
}

pos_call GET /api/v1/health
pos_call GET /api/v1/summary
pos_call GET /api/v1/inventory
pos_call POST /api/v1/coupons '{"code":"VIP2027","type":"fixed","value":150,"label":"貴賓折抵","maxUses":20}'
```

---

## 6. 預留商業擴充接口契約

為避免未來串接新模組時破壞現有路徑與安全框架，以下路徑已納入 `/api/v1/*`（同樣受 IP 白名單、HTTPS 與強制 HMAC-SHA256 保護），目前回傳標準化 `HTTP 501`：

| 預留路徑 | 規劃用途 | 目前回應 |
| --- | --- | --- |
| `/api/v1/webhooks`（`GET`/`POST`/`DELETE`） | 主動推送 `ORDER_CREATED` / `ORDER_VOIDED` / `INVENTORY_CHANGED` 事件至外部系統（含簽章） | `501` `{"ok":false,"code":"RESERVED_INTERFACE",...}` |
| `/api/v1/payments`（`POST`/`GET`） | 外部行動支付（如 LINE Pay / 街口 / 行動條碼）交易狀態查詢與回調入帳 | `501` `{"ok":false,"code":"RESERVED_INTERFACE",...}` |

> 目前所有增量同步需求均可直接使用已上線的 `GET /api/v1/events?sinceId=<cursor>&limit=100` 拉取式事件流，具備斷線續傳與零防火牆穿透開洞優勢。
