import Foundation

enum POSAPIError: LocalizedError {
    case invalidBaseURL
    case untrustedCertificate(TLSUntrustedCertInfo)
    case httpError(status: Int, message: String, needPin: Bool, needWebLogin: Bool, errorCode: String?)
    case decodingError(String)
    case networkError(String)

    var errorDescription: String? {
        switch self {
        case .invalidBaseURL:
            return "伺服器網址格式無效，請輸入例如 https://192.168.1.100:8081"
        case .untrustedCertificate(let info):
            if info.isMismatch {
                return "NB55 主機憑證指紋已變更，請重新核對指紋後再連線"
            }
            return "首次連線至 \(info.host)，請核對 NB55 螢幕上的 TLS 憑證指紋"
        case .httpError(_, let message, _, _, _):
            return message
        case .decodingError(let msg):
            return "伺服器回應解析失敗：\(msg)"
        case .networkError(let msg):
            return msg
        }
    }
}

final class POSAPIClient {
    static let defaultPort = 8081

    private let stateLock = NSLock()
    private var mainDelegate = TLSClientDelegate()
    private var syncDelegate = TLSClientDelegate()
    private var session: URLSession?
    private var syncSession: URLSession?

    private var baseURL: URL?
    private var currentHost: String = ""
    private var currentPinnedFP: String = ""
    private var isPrivateLanHost: Bool = false

    func configure(baseURLString: String, pinnedFingerprint: String, resetConnectionPool: Bool = true) throws {
        let normalized = Self.normalizeBaseURLString(baseURLString)
        guard let url = URL(string: normalized), let host = url.host, !host.isEmpty else {
            throw POSAPIError.invalidBaseURL
        }
        guard url.scheme?.lowercased() == "https" else {
            throw POSAPIError.networkError("本收銀端僅支援 HTTPS 加密連線，請改用 https://")
        }
        stateLock.lock()
        self.baseURL = url
        self.currentHost = host
        self.currentPinnedFP = pinnedFingerprint
        self.isPrivateLanHost = Self.isPrivateLAN(host: host)
        let needReset = resetConnectionPool || session == nil || syncSession == nil
        let md = mainDelegate
        let sd = syncDelegate
        stateLock.unlock()

        if needReset {
            resetSessions()
        } else {
            md.configurePin(host: host, fingerprint: pinnedFingerprint)
            sd.configurePin(host: host, fingerprint: pinnedFingerprint)
        }
    }

    func updatePinnedFingerprint(_ fingerprint: String) {
        stateLock.lock()
        self.currentPinnedFP = fingerprint
        let host = self.currentHost
        let md = self.mainDelegate
        let sd = self.syncDelegate
        stateLock.unlock()
        md.configurePin(host: host, fingerprint: fingerprint)
        sd.configurePin(host: host, fingerprint: fingerprint)
    }

    private func makeMainSession(host: String, fp: String, isLan: Bool) -> (URLSession, TLSClientDelegate) {
        let del = TLSClientDelegate()
        del.configurePin(host: host, fingerprint: fp)
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 12
        cfg.timeoutIntervalForResource = 20
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.httpCookieStorage = .shared
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.httpMaximumConnectionsPerHost = 3
        cfg.allowsCellularAccess = !isLan
        if #available(iOS 13.0, *) {
            cfg.waitsForConnectivity = false
        }
        return (URLSession(configuration: cfg, delegate: del, delegateQueue: nil), del)
    }

    private func makeSyncSession(host: String, fp: String, isLan: Bool) -> (URLSession, TLSClientDelegate) {
        let del = TLSClientDelegate()
        del.configurePin(host: host, fingerprint: fp)
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 18
        cfg.timeoutIntervalForResource = 24
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.httpCookieStorage = .shared
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.httpMaximumConnectionsPerHost = 1
        cfg.allowsCellularAccess = !isLan
        if #available(iOS 13.0, *) {
            cfg.waitsForConnectivity = false
        }
        return (URLSession(configuration: cfg, delegate: del, delegateQueue: nil), del)
    }

    func resetMainSessionOnly() {
        stateLock.lock()
        let oldMain = session
        let (newMain, newDel) = makeMainSession(host: currentHost, fp: currentPinnedFP, isLan: isPrivateLanHost)
        session = newMain
        mainDelegate = newDel
        stateLock.unlock()
        oldMain?.finishTasksAndInvalidate()
    }

    func resetSessions() {
        stateLock.lock()
        let oldMain = session
        let oldSync = syncSession
        let (newMain, newMainDel) = makeMainSession(host: currentHost, fp: currentPinnedFP, isLan: isPrivateLanHost)
        let (newSync, newSyncDel) = makeSyncSession(host: currentHost, fp: currentPinnedFP, isLan: isPrivateLanHost)
        session = newMain
        mainDelegate = newMainDel
        syncSession = newSync
        syncDelegate = newSyncDel
        stateLock.unlock()
        oldMain?.invalidateAndCancel()
        oldSync?.invalidateAndCancel()
    }

    static func normalizeBaseURLString(_ raw: String) -> String {
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("/") { trimmed.removeLast() }
        if !trimmed.lowercased().hasPrefix("https://") && !trimmed.lowercased().hasPrefix("http://") {
            trimmed = "https://" + trimmed
        }
        if var comps = URLComponents(string: trimmed), comps.port == nil, let h = comps.host, !h.isEmpty {
            comps.port = defaultPort
            return comps.string ?? trimmed
        }
        return trimmed
    }

    private static func isPrivateLAN(host: String) -> Bool {
        let lower = host.lowercased()
        if lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower.hasSuffix(".local") {
            return true
        }
        if lower.hasPrefix("192.168.") || lower.hasPrefix("10.") || lower.hasPrefix("169.254.") || lower.hasPrefix("fe80:") {
            return true
        }
        let parts = lower.split(separator: ".")
        if parts.count == 4, parts[0] == "172", let second = Int(parts[1]), (16...31).contains(second) {
            return true
        }
        return false
    }

    func clearCookies() {
        stateLock.lock()
        let url = baseURL
        stateLock.unlock()
        guard let url, let cookies = HTTPCookieStorage.shared.cookies(for: url) else { return }
        for c in cookies {
            HTTPCookieStorage.shared.deleteCookie(c)
        }
    }

    // MARK: - Core Request Runner

    private func makeRequest(path: String, method: String = "GET", body: Data? = nil, timeout: TimeInterval = 12) throws -> URLRequest {
        stateLock.lock()
        let base = baseURL
        stateLock.unlock()
        guard let base, let url = URL(string: path, relativeTo: base) else {
            throw POSAPIError.invalidBaseURL
        }
        var req = URLRequest(url: url, timeoutInterval: timeout)
        req.httpMethod = method
        req.setValue("fetch", forHTTPHeaderField: "X-Requested-With")
        if body != nil {
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
            req.httpBody = body
        }
        return req
    }

    private func performRaw(
        _ req: URLRequest,
        useSyncSession: Bool = false,
        allowConnectionLostRetry: Bool = false
    ) async throws -> (Data, HTTPURLResponse) {
        let maxAttempts = allowConnectionLostRetry ? 2 : 1
        var attempt = 0
        while true {
            let (activeSession, activeDelegate, isLan) = stateLock.withLock {
                (useSyncSession ? syncSession : session,
                 useSyncSession ? syncDelegate : mainDelegate,
                 isPrivateLanHost)
            }

            guard let activeSession else {
                resetSessions()
                continue
            }
            attempt += 1

            do {
                let (data, response) = try await activeSession.data(for: req)
                guard let http = response as? HTTPURLResponse else {
                    throw POSAPIError.networkError("非預期的伺服器回應格式")
                }
                return (data, http)
            } catch let err as POSAPIError {
                throw err
            } catch let urlErr as URLError {
                if Task.isCancelled {
                    throw CancellationError()
                }
                if urlErr.code == .cancelled
                    || urlErr.code == .serverCertificateUntrusted
                    || urlErr.code == .secureConnectionFailed {
                    if let untrusted = activeDelegate.lastUntrusted(forHost: req.url?.host ?? "") {
                        throw POSAPIError.untrustedCertificate(untrusted)
                    }
                }
                if urlErr.code == .cancelled {
                    throw CancellationError()
                }
                if urlErr.code == .networkConnectionLost && attempt < maxAttempts {
                    if !useSyncSession {
                        resetMainSessionOnly()
                    }
                    try? await Task.sleep(nanoseconds: 180_000_000)
                    continue
                }
                throw POSAPIError.networkError(Self.friendlyNetworkError(urlErr, isLan: isLan))
            } catch {
                throw POSAPIError.networkError("連線失敗：\(error.localizedDescription)")
            }
        }
    }

    private static func friendlyNetworkError(_ err: URLError, isLan: Bool) -> String {
        switch err.code {
        case .timedOut:
            return isLan
                ? "連線逾時，請確認已連上攤位 Wi-Fi 且 NB55 網頁主機已啟動"
                : "連線逾時，請檢查網路狀態"
        case .cannotConnectToHost, .cannotFindHost:
            return isLan
                ? "無法連上 NB55 主機，請檢查 IP／埠號（預設 8081）與 iOS「設定 → SITCON POS → 區域網路」權限"
                : "無法連線至伺服器，請檢查網址與埠號"
        case .notConnectedToInternet:
            return "目前未連接 Wi-Fi，請確認 iPhone 已連上攤位無線網路"
        case .networkConnectionLost:
            return "與 NB55 主機的連線中斷 (-1005)，請確認網址協定（http/https）與 NB55 一致，且未被白名單封鎖"
        default:
            return "連線失敗 (\(err.code.rawValue))：\(err.localizedDescription)"
        }
    }

    private func sendJSON<T: Decodable>(
        path: String,
        method: String = "GET",
        payload: Encodable? = nil,
        timeout: TimeInterval = 12,
        useSyncSession: Bool = false,
        retryOnConnectionLost: Bool? = nil
    ) async throws -> T {
        let bodyData: Data?
        if let payload {
            bodyData = try JSONEncoder().encode(AnyEncodable(payload))
        } else {
            bodyData = nil
        }
        let req = try makeRequest(path: path, method: method, body: bodyData, timeout: timeout)
        let shouldRetry = retryOnConnectionLost ?? (method == "GET")
        let (data, http) = try await performRaw(req, useSyncSession: useSyncSession, allowConnectionLostRetry: shouldRetry)

        if !(200...299).contains(http.statusCode) {
            if let apiErr = try? JSONDecoder().decode(APIErrorResponse.self, from: data) {
                throw POSAPIError.httpError(
                    status: http.statusCode,
                    message: apiErr.error ?? "HTTP \(http.statusCode)",
                    needPin: apiErr.needPin ?? false,
                    needWebLogin: apiErr.needWebLogin ?? false,
                    errorCode: apiErr.errorCode
                )
            }
            throw POSAPIError.httpError(
                status: http.statusCode,
                message: "伺服器錯誤 (HTTP \(http.statusCode))",
                needPin: false,
                needWebLogin: false,
                errorCode: nil
            )
        }

        do {
            return try JSONDecoder().decode(T.self, from: data)
        } catch {
            throw POSAPIError.decodingError(error.localizedDescription)
        }
    }

    // MARK: - Auth & Health

    func fetchInfo(timeout: TimeInterval = 6) async throws -> POSInfo {
        try await sendJSON(path: "/api/info", timeout: timeout)
    }

    func submitPin(_ pin: String) async throws -> BasicResponse {
        try await sendJSON(path: "/api/auth", method: "POST", payload: ["pin": pin], timeout: 8, retryOnConnectionLost: true)
    }

    func requestWebLogin() async throws -> WebLoginRequestResponse {
        try await sendJSON(path: "/api/web-login/request", method: "POST", payload: EmptyPayload(), timeout: 8, retryOnConnectionLost: true)
    }

    func pollWebLoginStatus(reqId: String) async throws -> WebLoginStatusResponse {
        // Do not auto-retry consumed one-time reqId on connection drop
        try await sendJSON(path: "/api/web-login/status", method: "POST", payload: ["reqId": reqId], timeout: 6, retryOnConnectionLost: false)
    }

    func logout() async throws -> BasicResponse {
        try await sendJSON(path: "/api/web-login/logout", method: "POST", payload: EmptyPayload(), timeout: 5)
    }

    func ping() async throws -> PingResponse {
        try await sendJSON(path: "/api/ping", timeout: 4)
    }

    func syncLongPoll(since: Int64, wait: Int = 12) async throws -> SyncResponse {
        try await sendJSON(path: "/api/sync?since=\(since)&wait=\(wait)", timeout: 18, useSyncSession: true)
    }

    // MARK: - Checkout & Coupons

    func checkCoupon(code: String, subtotal: Int) async throws -> CouponCheckResponse {
        struct Body: Encodable {
            let code: String
            let subtotal: Int
        }
        return try await sendJSON(path: "/api/coupon/check", method: "POST", payload: Body(code: code, subtotal: subtotal), timeout: 8, retryOnConnectionLost: true)
    }

    func checkout(_ request: CheckoutRequest) async throws -> CheckoutResponse {
        try await sendJSON(path: "/api/checkout", method: "POST", payload: request, timeout: 18, retryOnConnectionLost: true)
    }

    // MARK: - Orders

    func fetchOrders(query: String = "", limit: Int = 300) async throws -> OrdersResponse {
        var comps = URLComponents()
        comps.path = "/api/orders"
        var items = [URLQueryItem(name: "limit", value: "\(limit)")]
        if !query.isEmpty {
            items.append(URLQueryItem(name: "q", value: query))
        }
        comps.queryItems = items
        let path = comps.string ?? "/api/orders?limit=\(limit)"
        return try await sendJSON(path: path, timeout: 10)
    }

    func fetchOrderPreviewPNG(orderId: Int64, label: String) async throws -> Data {
        var comps = URLComponents()
        comps.path = "/api/order/preview"
        comps.queryItems = [
            URLQueryItem(name: "id", value: "\(orderId)"),
            URLQueryItem(name: "label", value: label)
        ]
        let req = try makeRequest(path: comps.string ?? "/api/order/preview?id=\(orderId)", timeout: 10)
        let (data, http) = try await performRaw(req)
        guard (200...299).contains(http.statusCode) else {
            throw POSAPIError.httpError(status: http.statusCode, message: "無法載入收據預覽", needPin: false, needWebLogin: false, errorCode: nil)
        }
        return data
    }

    /// 58mm raster ESC/POS bytes (or ≤ 600-row chunks for very long receipts) of an order, for BLE direct printing (`local_ble`).
    /// `z`: GS ( Z compressed bands (fast B1 receipt firmware). `head`: hash of the head the B1 holds; the host
    /// then returns only the body (`isBody`) when it matches this receipt's head.
    func fetchOrderEscPos(orderId: Int64, label: String, z: Bool = false, head: String? = nil) async throws -> (chunks: [Data], isBody: Bool) {
        var comps = URLComponents()
        comps.path = "/api/order/escpos"
        comps.queryItems = [
            URLQueryItem(name: "id", value: "\(orderId)"),
            URLQueryItem(name: "label", value: label)
        ] + Self.fastItems(z: z, head: head, split: true)
        return try await fetchEscPos(path: comps.string ?? "/api/order/escpos?id=\(orderId)")
    }

    /// Host test receipt as ESC/POS bytes, for BLE direct printing.
    func fetchTestEscPos(label: String = "收執聯", z: Bool = false, head: String? = nil) async throws -> (chunks: [Data], isBody: Bool) {
        var comps = URLComponents()
        comps.path = "/api/printer/test-escpos"
        comps.queryItems = [URLQueryItem(name: "label", value: label)] + Self.fastItems(z: z, head: head, split: true)
        return try await fetchEscPos(path: comps.string ?? "/api/printer/test-escpos")
    }

    /// Receipt head (logo / title / copy label) to pre-send into the B1, with its hash. nil: host has none to offer
    /// (test watermark on, or an older host).
    func fetchEscPosHead(label: String) async throws -> (data: Data, hash: String)? {
        var comps = URLComponents()
        comps.path = "/api/printer/escpos-head"
        comps.queryItems = [URLQueryItem(name: "label", value: label), URLQueryItem(name: "z", value: "1")]
        let req = try makeRequest(path: comps.string ?? "/api/printer/escpos-head", timeout: 15)
        let (data, http) = try await performRaw(req)
        guard http.statusCode == 200, !data.isEmpty, let hash = http.value(forHTTPHeaderField: "X-B1-Head"), !hash.isEmpty else {
            return nil
        }
        return (data, hash)
    }

    private static func fastItems(z: Bool, head: String?, split: Bool = false) -> [URLQueryItem] {
        var items: [URLQueryItem] = []
        if z { items.append(URLQueryItem(name: "z", value: "1")) }
        if split { items.append(URLQueryItem(name: "split", value: "1")) }
        if let head, !head.isEmpty { items.append(URLQueryItem(name: "head", value: head)) }
        return items
    }

    private struct EscPosChunksResponse: Decodable {
        let part: String?
        let chunks: [String]?
    }

    private func fetchEscPos(path: String) async throws -> (chunks: [Data], isBody: Bool) {
        let req = try makeRequest(path: path, timeout: 15)
        let (data, http) = try await performRaw(req)
        guard (200...299).contains(http.statusCode), !data.isEmpty else {
            let msg = http.statusCode == 404 ? "主機版本過舊或找不到訂單（需 v2.7.2 以上）" : "無法取得收據列印資料（HTTP \(http.statusCode)）"
            throw POSAPIError.httpError(status: http.statusCode, message: msg, needPin: false, needWebLogin: false, errorCode: nil)
        }
        if http.value(forHTTPHeaderField: "X-B1-Part") == "chunks" {
            let decoded = try JSONDecoder().decode(EscPosChunksResponse.self, from: data)
            let list = (decoded.chunks ?? []).compactMap { Data(base64Encoded: $0) }
            guard !list.isEmpty, list.count == decoded.chunks?.count else {
                throw POSAPIError.httpError(status: 500, message: "分段收據資料異常", needPin: false, needWebLogin: false, errorCode: nil)
            }
            return (list, decoded.part == "body")
        }
        return ([data], http.value(forHTTPHeaderField: "X-B1-Part") == "body")
    }

    func printOrder(id: Int64, label: String, printerTarget: String = "default") async throws -> PrintOrderResponse {
        struct Body: Encodable {
            let id: Int64
            let label: String
            let printerTarget: String
        }
        return try await sendJSON(path: "/api/order/print", method: "POST", payload: Body(id: id, label: label, printerTarget: printerTarget), timeout: 15)
    }

    func voidOrder(id: Int64, reason: String, print: Bool, printerTarget: String = "default") async throws -> VoidOrderResponse {
        struct Body: Encodable {
            let id: Int64
            let reason: String
            let print: Bool
            let printerTarget: String
        }
        return try await sendJSON(path: "/api/order/void", method: "POST", payload: Body(id: id, reason: reason, print: print, printerTarget: printerTarget), timeout: 15)
    }

    // MARK: - Reports & Shifts

    func fetchReport(mode: String, shift: String, terminal: String) async throws -> POSReport {
        var comps = URLComponents()
        comps.path = "/api/report"
        var q: [URLQueryItem] = [URLQueryItem(name: "mode", value: mode)]
        if mode != "all" && !shift.isEmpty {
            q.append(URLQueryItem(name: "shift", value: shift))
        }
        if !terminal.isEmpty {
            q.append(URLQueryItem(name: "terminal", value: terminal))
        }
        comps.queryItems = q
        return try await sendJSON(path: comps.string ?? "/api/report?mode=\(mode)", timeout: 10)
    }

    func updateCashFloat(_ cashFloat: Int) async throws -> BasicResponse {
        struct Body: Encodable { let cashFloat: Int }
        return try await sendJSON(path: "/api/report/cash-float", method: "POST", payload: Body(cashFloat: cashFloat), timeout: 8)
    }

    /// `escpos`: return the report as B1 ESC/POS chunks instead of printing on the host (`z` = GS ( Z bands).
    func printReport(mode: String, shift: String, terminal: String, cashFloat: Int?, countedCash: Int?,
                     printerTarget: String = "default", escpos: Bool = false, z: Bool = false) async throws -> PrintReportResponse {
        struct Body: Encodable {
            let mode: String
            let shift: String
            let terminal: String
            let cashFloat: Int?
            let countedCash: Int?
            let printerTarget: String
            let escpos: Bool?
            let z: Bool?
        }
        return try await sendJSON(
            path: "/api/report/print",
            method: "POST",
            payload: Body(mode: mode, shift: shift, terminal: terminal, cashFloat: cashFloat, countedCash: countedCash,
                          printerTarget: printerTarget, escpos: escpos ? true : nil, z: escpos ? z : nil),
            timeout: 30
        )
    }

    func handoverShift() async throws -> ShiftActionResponse {
        try await sendJSON(path: "/api/shift/handover", method: "POST", payload: EmptyPayload(), timeout: 10)
    }

    func setShift(_ shift: String) async throws -> ShiftActionResponse {
        try await sendJSON(path: "/api/shift", method: "POST", payload: ["shift": shift], timeout: 10)
    }

    // MARK: - Admin & Printer

    func restockItem(cat: String, name: String, delta: Int) async throws -> RestockResponse {
        struct Body: Encodable {
            let cat: String
            let name: String
            let delta: Int
        }
        return try await sendJSON(path: "/api/restock", method: "POST", payload: Body(cat: cat, name: name, delta: delta), timeout: 10)
    }

    func testPrint(label: String = "收執聯", printerTarget: String = "default") async throws -> TestPrintResponse {
        struct Body: Encodable {
            let label: String
            let printerTarget: String
        }
        return try await sendJSON(path: "/api/printer/test", method: "POST", payload: Body(label: label, printerTarget: printerTarget), timeout: 15)
    }

    /// 測試 B1 蜂鳴器（不出紙）；由主機對此收銀台的出單路由送出 ESC B。
    func testBeep(printerTarget: String = "default") async throws -> BasicResponse {
        struct Body: Encodable { let printerTarget: String }
        return try await sendJSON(path: "/api/printer/test-beep", method: "POST", payload: Body(printerTarget: printerTarget), timeout: 15)
    }

    func updatePrinterB1Beep(_ enabled: Bool) async throws -> BasicResponse {
        struct Body: Encodable { let b1Beep: Bool }
        return try await sendJSON(path: "/api/printer/config", method: "POST", payload: Body(b1Beep: enabled), timeout: 12)
    }

    func updatePrinterDensity(_ density: Int) async throws -> BasicResponse {
        struct Body: Encodable { let density: Int }
        return try await sendJSON(path: "/api/printer/config", method: "POST", payload: Body(density: density), timeout: 12)
    }

    func saveSettings(_ payload: AdminSettingsPayload) async throws -> AdminSettingsResponse {
        try await sendJSON(path: "/api/settings", method: "POST", payload: payload, timeout: 15)
    }

    func fetchAudits(limit: Int = 120) async throws -> AuditsResponse {
        try await sendJSON(path: "/api/audits?limit=\(limit)", timeout: 10)
    }

    func downloadRaw(path: String, timeout: TimeInterval = 15) async throws -> Data {
        let req = try makeRequest(path: path, timeout: timeout)
        let (data, http) = try await performRaw(req)
        guard (200...299).contains(http.statusCode) else {
            throw POSAPIError.httpError(status: http.statusCode, message: "匯出失敗 (HTTP \(http.statusCode))", needPin: false, needWebLogin: false, errorCode: nil)
        }
        return data
    }
}

private struct EmptyPayload: Encodable {}

private struct AnyEncodable: Encodable {
    private let _encode: (Encoder) throws -> Void
    init(_ wrapped: Encodable) {
        _encode = wrapped.encode(to:)
    }
    func encode(to encoder: Encoder) throws {
        try _encode(encoder)
    }
}
