import Foundation

// MARK: - API Base & Auth Models

struct APIErrorResponse: Decodable {
    let ok: Bool?
    let error: String?
    let errorCode: String?
    let needPin: Bool?
    let needWebLogin: Bool?
}

struct BasicResponse: Decodable {
    let ok: Bool
    let message: String?
    let error: String?
}

struct PingResponse: Decodable {
    let ok: Bool
    let rev: Int64?
    let ts: Int64?
}

struct WebLoginRequestResponse: Decodable {
    let ok: Bool
    let reqId: String?
    let code: String?
    let clientIp: String?
    let error: String?
}

struct WebStaff: Codable, Equatable {
    let sid: String
    let name: String
    let role: String
    let isAdmin: Bool

    enum CodingKeys: String, CodingKey {
        case sid, name, role, isAdmin
    }

    init(sid: String = "", name: String = "", role: String = "cashier", isAdmin: Bool = false) {
        self.sid = sid
        self.name = name
        self.role = role
        self.isAdmin = isAdmin
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sid = try c.decodeIfPresent(String.self, forKey: .sid) ?? ""
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        role = try c.decodeIfPresent(String.self, forKey: .role) ?? "cashier"
        isAdmin = try c.decodeIfPresent(Bool.self, forKey: .isAdmin) ?? (role.lowercased() == "admin")
    }
}

struct WebLoginStatusResponse: Decodable {
    let ok: Bool
    let status: String
    let code: String?
    let staff: WebStaff?
    let error: String?
}

// MARK: - Info & Sync Models

struct POSInfo: Decodable {
    let ok: Bool
    let appVersion: String?
    let rev: Int64?
    let needPin: Bool?
    let needWebLogin: Bool?
    let pinEnabled: Bool?
    let webTlsActive: Bool?
    let tlsFingerprint: String?
    let org: String?
    let prefix: String?
    let methods: [String]?
    let catalog: [CatalogCategory]?
    let coupons: [CouponItem]?
    let footer: String?
    let stub: Bool?
    let testWatermark: Bool?
    let cashFloat: Int?
    let currentShift: String?
    let nextShift: String?
    let shifts: [String]?
    let shiftsRaw: String?
    let couponsRaw: String?
    let catalogRaw: String?
    let staffRaw: String?
    let nb55Terminal: String?
    let availableShifts: [String]?
    let availableTerminals: [String]?
    let staffCount: Int?
    let boundCardCount: Int?
    let adminCardCount: Int?
    let printer: PrinterStatus?
    let todayStats: OrderStats?
    let allStats: OrderStats?
    let webStaff: WebStaff?
    let error: String?
}

struct SyncResponse: Decodable {
    let ok: Bool
    let changed: Bool?
    let rev: Int64?
    let flags: Int?
    let retryMs: Int?
    let info: POSInfo?
    let needPin: Bool?
    let needWebLogin: Bool?
    let error: String?
}

struct CatalogCategory: Decodable, Identifiable, Equatable {
    var id: String { name }
    let name: String
    let items: [CatalogItem]
}

struct CatalogItem: Decodable, Identifiable, Equatable {
    var id: String { sku.isEmpty ? "\(cat)|\(name)" : sku }
    let cat: String
    let name: String
    let sku: String
    let price: Int
    let stockLimit: Int
    let perBadgeLimit: Int
    let remaining: Int

    var isSoldOut: Bool {
        stockLimit >= 0 && remaining <= 0
    }

    var isLowStock: Bool {
        stockLimit >= 0 && remaining > 0 && remaining <= 5
    }
}

struct CouponItem: Decodable, Identifiable, Equatable {
    var id: String { code }
    let code: String
    let isPercent: Bool
    let value: Int
    let label: String
    let maxUses: Int
    let used: Int
}

struct CouponCheckResponse: Decodable {
    let ok: Bool
    let code: String?
    let label: String?
    let discount: Int?
    let used: Int?
    let maxUses: Int?
    let error: String?
}

struct PrinterTargetOption: Decodable, Identifiable, Equatable {
    let id: String
    let label: String
}

struct PrinterStatus: Decodable, Equatable {
    let mode: String?
    let stubMode: String?
    let effectiveStubMode: String?
    let splitConfigured: Bool?
    let routingSummary: String?
    let density: Int?
    let densityLabel: String?
    /// B1 出單提示音（ESC B，新版 B1 receipt 韌體）；舊主機不回傳時為 nil。
    let b1Beep: Bool?
    let hasNb55: Bool?
    let useBt: Bool?
    let connected: Bool?
    let status: String?
    let savedAddr: String?
    let savedName: String?
    let availableTargets: [PrinterTargetOption]?
}

struct OrderStats: Decodable, Equatable {
    let total: Int
    let cash: Int
    let count: Int
}

// MARK: - Cart & Checkout Models

struct CartLine: Identifiable, Equatable {
    var id: String { key }
    let key: String
    let cat: String
    let name: String
    let sku: String
    let price: Int
    var qty: Int
    let perBadgeLimit: Int
    let stockLimit: Int
    let remaining: Int

    var amount: Int { price * qty }
}

struct CheckoutRequestLine: Encodable {
    let cat: String
    let name: String
    let sku: String
    let price: Int
    let qty: Int
}

struct CheckoutRequest: Encodable {
    let lines: [CheckoutRequestLine]
    let method: String
    let couponCode: String
    let paid: Int
    let note: String
    let clientOrderId: String
    let badgeUid: String
    let terminal: String
    let printerTarget: String
    let paymentRef: String
    let transferAccount: String
}

struct CheckoutResponse: Decodable {
    let ok: Bool
    let deduplicated: Bool?
    let order: POSOrder?
    let printed: Bool?
    let printError: String?
    let failoverNote: String?
    let stub: Bool?
    let stubAutoPrinted: Bool?
    let stubError: String?
    let receiptVia: String?
    let stubVia: String?
    let printer: PrinterStatus?
    let error: String?
    let errorCode: String?
}

// MARK: - Orders Models

struct POSOrderLine: Decodable, Identifiable, Equatable {
    var id: String { "\(cat)|\(name)|\(price)|\(qty)" }
    let cat: String
    let name: String
    let sku: String?
    let price: Int
    let qty: Int
    let amount: Int
}

struct POSOrder: Decodable, Identifiable, Equatable {
    let id: Int64
    let no: String
    let ts: Int64
    let timeStr: String
    let method: String
    let cashier: String
    let note: String
    let shift: String
    let terminal: String
    let transferAccount: String
    let paymentRef: String?
    let couponCode: String
    let subtotal: Int
    let discount: Int
    let total: Int
    let paid: Int
    let changeAmt: Int
    let voided: Bool
    let voidReason: String
    let voidBy: String
    let voidAt: Int64
    let hasBadge: Bool
    let lines: [POSOrderLine]

    var effectivePaymentRef: String {
        let ref = (paymentRef ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return ref.isEmpty ? transferAccount : ref
    }
}

struct OrdersResponse: Decodable {
    let ok: Bool
    let currentShift: String?
    let shiftStats: OrderStats?
    let todayStats: OrderStats?
    let allStats: OrderStats?
    let byCategory: [NameTotalItem]?
    let orders: [POSOrder]?
    let error: String?
}

struct NameTotalItem: Decodable, Identifiable, Equatable {
    var id: String { name }
    let name: String
    let total: Int
}

struct PrintOrderResponse: Decodable {
    let ok: Bool
    let message: String?
    let printer: PrinterStatus?
    let error: String?
}

struct VoidOrderResponse: Decodable {
    let ok: Bool
    let message: String?
    let order: POSOrder?
    let error: String?
}

// MARK: - Report & Shift Models

struct ReportBreakdownRow: Decodable, Identifiable, Equatable {
    var id: String { name }
    let name: String
    let count: Int
    let total: Int
    let cash: Int?
}

struct ReportShiftOrderRow: Decodable, Identifiable, Equatable {
    let id: Int64
    let no: String
    let ts: Int64
    let timeStr: String
    let cashier: String
    let method: String
    let total: Int
    let terminal: String
    let transferAccount: String
    let paymentRef: String?
    let note: String
}

struct ReportShiftDetail: Decodable, Identifiable, Equatable {
    var id: String { shift }
    let shift: String
    let count: Int
    let total: Int
    let cash: Int
    let orders: [ReportShiftOrderRow]
}

struct ReportCategoryItem: Decodable, Identifiable, Equatable {
    var id: String { name }
    let name: String
    let qty: Int
    let total: Int
    let remaining: Int
}

struct ReportCategorySection: Decodable, Identifiable, Equatable {
    var id: String { name }
    let name: String
    let total: Int
    let items: [ReportCategoryItem]
}

struct ReportCouponRow: Decodable, Identifiable, Equatable {
    var id: String { code }
    let code: String
    let count: Int
    let discount: Int
}

struct POSReport: Decodable, Equatable {
    let ok: Bool
    let mode: String
    let shiftFilter: String
    let terminalFilter: String
    let availableShifts: [String]
    let availableTerminals: [String]
    let title: String
    let period: String
    let total: Int
    let cashTotal: Int
    let cashFloat: Int
    let totalDiscount: Int
    let totalQty: Int
    let validCount: Int
    let voidTotal: Int
    let voidCount: Int
    let firstNo: String
    let lastNo: String
    let byMethod: [ReportBreakdownRow]
    let byTerminal: [ReportBreakdownRow]
    let byCashier: [ReportBreakdownRow]
    let byShift: [ReportBreakdownRow]
    let shiftDetails: [ReportShiftDetail]
    let byCategory: [ReportCategorySection]
    let byCoupon: [ReportCouponRow]
    let voided: [POSOrder]
}

struct PrintReportResponse: Decodable {
    let ok: Bool
    let message: String?
    let currentShift: String?
    let nextShift: String?
    let printer: PrinterStatus?
    let error: String?
    /// `escpos: true`（本機 BLE 直連 B1）：主機不列印，回傳 base64 ESC/POS 分段，每段印完再送下一段。
    let chunks: [String]?
}

struct ShiftActionResponse: Decodable {
    let ok: Bool
    let prevShift: String?
    let currentShift: String?
    let nextShift: String?
    let message: String?
    let info: POSInfo?
    let error: String?
}

struct RestockResponse: Decodable {
    let ok: Bool
    let message: String?
    let info: POSInfo?
    let error: String?
}

struct TestPrintResponse: Decodable {
    let ok: Bool
    let no: String?
    let stub: Bool?
    let stubAutoPrinted: Bool?
    let message: String?
    let printer: PrinterStatus?
    let error: String?
}

struct AdminSettingsPayload: Encodable {
    let prefix: String
    let nb55Terminal: String
    let footer: String
    let shiftsRaw: String
    let coupons: String
    let catalog: String
    let staffRaw: String
    let stub: Bool
    let testWatermark: Bool
}

struct AdminSettingsResponse: Decodable {
    let ok: Bool
    let message: String?
    let info: POSInfo?
    let error: String?
}

struct AuditLogEntry: Decodable, Identifiable {
    let id = UUID()
    let timeStr: String
    let action: String
    let actor: String
    let source: String
    let detail: String

    enum CodingKeys: String, CodingKey {
        case timeStr, action, actor, source, detail
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        timeStr = try c.decodeIfPresent(String.self, forKey: .timeStr) ?? ""
        action = try c.decodeIfPresent(String.self, forKey: .action) ?? ""
        actor = try c.decodeIfPresent(String.self, forKey: .actor) ?? ""
        source = try c.decodeIfPresent(String.self, forKey: .source) ?? ""
        detail = try c.decodeIfPresent(String.self, forKey: .detail) ?? ""
    }
}

struct AuditsResponse: Decodable {
    let ok: Bool
    let audits: [AuditLogEntry]?
    let error: String?
}

// MARK: - Formatting Helpers

enum POSFormat {
    private static let decimalFormatter: NumberFormatter = {
        let f = NumberFormatter()
        f.numberStyle = .decimal
        return f
    }()

    static func currency(_ value: Int) -> String {
        let sign = value < 0 ? "-" : ""
        let absVal = abs(value)
        let formatted = decimalFormatter.string(from: NSNumber(value: absVal)) ?? "\(absVal)"
        return "\(sign)$\(formatted)"
    }
}
