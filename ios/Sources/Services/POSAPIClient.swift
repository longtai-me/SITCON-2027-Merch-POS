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
            return "伺服器網址格式無效，請輸入例如 https://192.168.1.100:8443"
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
            return "連線失敗：\(msg)"
        }
    }
}

final class POSAPIClient {
    private let tlsDelegate = TLSClientDelegate()
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 25
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.httpCookieStorage = .shared
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: cfg, delegate: tlsDelegate, delegateQueue: nil)
    }()

    private lazy var syncSession: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 20
        cfg.timeoutIntervalForResource = 25
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.httpCookieStorage = .shared
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: cfg, delegate: tlsDelegate, delegateQueue: nil)
    }()

    private var baseURL: URL?

    func configure(baseURLString: String, pinnedFingerprint: String) throws {
        var trimmed = baseURLString.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("/") { trimmed.removeLast() }
        if !trimmed.lowercased().hasPrefix("https://") && !trimmed.lowercased().hasPrefix("http://") {
            trimmed = "https://" + trimmed
        }
        guard let url = URL(string: trimmed), let host = url.host, !host.isEmpty else {
            throw POSAPIError.invalidBaseURL
        }
        self.baseURL = url
        tlsDelegate.configurePin(host: host, fingerprint: pinnedFingerprint)
    }

    func clearCookies() {
        guard let url = baseURL, let cookies = HTTPCookieStorage.shared.cookies(for: url) else { return }
        for c in cookies {
            HTTPCookieStorage.shared.deleteCookie(c)
        }
    }

    // MARK: - Core Request Runner

    private func makeRequest(path: String, method: String = "GET", body: Data? = nil, timeout: TimeInterval = 15) throws -> URLRequest {
        guard let base = baseURL, let url = URL(string: path, relativeTo: base) else {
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

    private func performRaw(_ req: URLRequest, useSyncSession: Bool = false) async throws -> (Data, HTTPURLResponse) {
        let activeSession = useSyncSession ? syncSession : session
        do {
            let (data, response) = try await activeSession.data(for: req)
            guard let http = response as? HTTPURLResponse else {
                throw POSAPIError.networkError("非預期的回應格式")
            }
            return (data, http)
        } catch let err as POSAPIError {
            throw err
        } catch {
            if let untrusted = tlsDelegate.consumeLastUntrusted() {
                throw POSAPIError.untrustedCertificate(untrusted)
            }
            throw POSAPIError.networkError(error.localizedDescription)
        }
    }

    private func sendJSON<T: Decodable>(
        path: String,
        method: String = "GET",
        payload: Encodable? = nil,
        timeout: TimeInterval = 15,
        useSyncSession: Bool = false
    ) async throws -> T {
        let bodyData: Data?
        if let payload {
            bodyData = try JSONEncoder().encode(AnyEncodable(payload))
        } else {
            bodyData = nil
        }
        let req = try makeRequest(path: path, method: method, body: bodyData, timeout: timeout)
        let (data, http) = try await performRaw(req, useSyncSession: useSyncSession)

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

    func fetchInfo() async throws -> POSInfo {
        try await sendJSON(path: "/api/info")
    }

    func submitPin(_ pin: String) async throws -> BasicResponse {
        try await sendJSON(path: "/api/auth", method: "POST", payload: ["pin": pin])
    }

    func requestWebLogin() async throws -> WebLoginRequestResponse {
        try await sendJSON(path: "/api/web-login/request", method: "POST", payload: EmptyPayload())
    }

    func pollWebLoginStatus(reqId: String) async throws -> WebLoginStatusResponse {
        try await sendJSON(path: "/api/web-login/status", method: "POST", payload: ["reqId": reqId])
    }

    func logout() async throws -> BasicResponse {
        try await sendJSON(path: "/api/web-login/logout", method: "POST", payload: EmptyPayload())
    }

    func ping() async throws -> PingResponse {
        try await sendJSON(path: "/api/ping", timeout: 4)
    }

    func syncLongPoll(since: Int64, wait: Int = 12) async throws -> SyncResponse {
        try await sendJSON(path: "/api/sync?since=\(since)&wait=\(wait)", timeout: 20, useSyncSession: true)
    }

    // MARK: - Checkout & Coupons

    func checkCoupon(code: String, subtotal: Int) async throws -> CouponCheckResponse {
        struct Body: Encodable {
            let code: String
            let subtotal: Int
        }
        return try await sendJSON(path: "/api/coupon/check", method: "POST", payload: Body(code: code, subtotal: subtotal))
    }

    func checkout(_ request: CheckoutRequest) async throws -> CheckoutResponse {
        try await sendJSON(path: "/api/checkout", method: "POST", payload: request, timeout: 20)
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
        return try await sendJSON(path: path)
    }

    func fetchOrderPreviewPNG(orderId: Int64, label: String) async throws -> Data {
        var comps = URLComponents()
        comps.path = "/api/order/preview"
        comps.queryItems = [
            URLQueryItem(name: "id", value: "\(orderId)"),
            URLQueryItem(name: "label", value: label)
        ]
        let req = try makeRequest(path: comps.string ?? "/api/order/preview?id=\(orderId)")
        let (data, http) = try await performRaw(req)
        guard (200...299).contains(http.statusCode) else {
            throw POSAPIError.httpError(status: http.statusCode, message: "無法載入收據預覽", needPin: false, needWebLogin: false, errorCode: nil)
        }
        return data
    }

    func printOrder(id: Int64, label: String) async throws -> PrintOrderResponse {
        struct Body: Encodable {
            let id: Int64
            let label: String
        }
        return try await sendJSON(path: "/api/order/print", method: "POST", payload: Body(id: id, label: label))
    }

    func voidOrder(id: Int64, reason: String, print: Bool) async throws -> VoidOrderResponse {
        struct Body: Encodable {
            let id: Int64
            let reason: String
            let print: Bool
        }
        return try await sendJSON(path: "/api/order/void", method: "POST", payload: Body(id: id, reason: reason, print: print))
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
        return try await sendJSON(path: comps.string ?? "/api/report?mode=\(mode)")
    }

    func updateCashFloat(_ cashFloat: Int) async throws -> BasicResponse {
        struct Body: Encodable { let cashFloat: Int }
        return try await sendJSON(path: "/api/report/cash-float", method: "POST", payload: Body(cashFloat: cashFloat))
    }

    func printReport(mode: String, shift: String, terminal: String, cashFloat: Int?, countedCash: Int?) async throws -> PrintReportResponse {
        struct Body: Encodable {
            let mode: String
            let shift: String
            let terminal: String
            let cashFloat: Int?
            let countedCash: Int?
        }
        return try await sendJSON(
            path: "/api/report/print",
            method: "POST",
            payload: Body(mode: mode, shift: shift, terminal: terminal, cashFloat: cashFloat, countedCash: countedCash)
        )
    }

    func handoverShift() async throws -> ShiftActionResponse {
        try await sendJSON(path: "/api/shift/handover", method: "POST", payload: EmptyPayload())
    }

    func setShift(_ shift: String) async throws -> ShiftActionResponse {
        try await sendJSON(path: "/api/shift", method: "POST", payload: ["shift": shift])
    }

    // MARK: - Admin & Printer

    func restockItem(cat: String, name: String, delta: Int) async throws -> RestockResponse {
        struct Body: Encodable {
            let cat: String
            let name: String
            let delta: Int
        }
        return try await sendJSON(path: "/api/restock", method: "POST", payload: Body(cat: cat, name: name, delta: delta))
    }

    func testPrint(label: String = "收執聯") async throws -> TestPrintResponse {
        try await sendJSON(path: "/api/printer/test", method: "POST", payload: ["label": label])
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
