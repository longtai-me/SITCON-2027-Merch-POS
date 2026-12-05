import Foundation
import SwiftUI
import UIKit

enum AuthStage: Equatable {
    case connect
    case pinRequired
    case approvalRequired(reqId: String, code: String, clientIp: String)
    case authenticated
}

struct ToastBanner: Equatable, Identifiable {
    let id = UUID()
    let message: String
    let isError: Bool
}

struct HandoverPrompt: Equatable {
    let prevShift: String
    let nextShift: String
}

@MainActor
final class POSStore: ObservableObject {
    private static let kServerURL = "sitcon_pos_server_url"
    private static let kPinnedFP = "sitcon_pos_pinned_fp"
    private static let kTerminalName = "sitcon_pos_terminal_name"

    let api = POSAPIClient()
    let nfcReader = NFCBadgeReader()

    // MARK: - Connection & Auth
    @Published var serverURL: String {
        didSet { UserDefaults.standard.set(serverURL, forKey: Self.kServerURL) }
    }
    @Published var pinnedFingerprint: String {
        didSet { UserDefaults.standard.set(pinnedFingerprint, forKey: Self.kPinnedFP) }
    }
    @Published var terminalName: String {
        didSet { UserDefaults.standard.set(terminalName, forKey: Self.kTerminalName) }
    }

    @Published var authStage: AuthStage = .connect
    @Published var pendingCertPrompt: TLSUntrustedCertInfo?
    @Published var isConnecting = false
    @Published var isOffline = false
    @Published var info: POSInfo?
    @Published var toast: ToastBanner?

    // MARK: - Checkout State
    @Published var cart: [CartLine] = []
    @Published var selectedCategory: String = ""
    @Published var paymentMethod: String = "現金"
    @Published var cashPaidText: String = ""
    @Published var paymentRef: String = ""
    @Published var orderNote: String = ""
    @Published var badgeUid: String = ""
    @Published var couponInput: String = ""
    @Published var appliedCoupon: CouponCheckResponse?
    @Published var isSubmittingCheckout = false
    @Published var pendingStubOrder: POSOrder?
    private var activeClientOrderId: String = ""

    // MARK: - Orders & Reports State
    @Published var ordersResponse: OrdersResponse?
    @Published var isLoadingOrders = false
    @Published var report: POSReport?
    @Published var isLoadingReport = false
    @Published var pendingHandover: HandoverPrompt?

    // MARK: - Background Tasks
    private var approvalPollTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var syncTask: Task<Void, Never>?
    private var toastDismissTask: Task<Void, Never>?
    private var consecutivePingFailures = 0

    init() {
        let savedURL = UserDefaults.standard.string(forKey: Self.kServerURL) ?? "https://192.168.1.100:8443"
        let savedFP = UserDefaults.standard.string(forKey: Self.kPinnedFP) ?? ""
        let defaultName: String
        #if targetEnvironment(simulator)
        defaultName = "iOS-收銀台"
        #else
        defaultName = UIDevice.current.userInterfaceIdiom == .pad ? "iPad-收銀台" : "iPhone-收銀台"
        #endif
        let savedTerm = UserDefaults.standard.string(forKey: Self.kTerminalName) ?? defaultName

        self.serverURL = savedURL
        self.pinnedFingerprint = savedFP
        self.terminalName = savedTerm
    }

    deinit {
        approvalPollTask?.cancel()
        heartbeatTask?.cancel()
        syncTask?.cancel()
        toastDismissTask?.cancel()
    }

    // MARK: - Computed Helpers

    var currentStaff: WebStaff {
        info?.webStaff ?? WebStaff()
    }

    var isAdmin: Bool {
        currentStaff.isAdmin
    }

    var currentShift: String {
        let s = (info?.currentShift ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return s.isEmpty ? "班A" : s
    }

    var availableMethods: [String] {
        let m = info?.methods ?? []
        return m.isEmpty ? ["現金", "轉帳", "LINE Pay", "其他"] : m
    }

    var categories: [CatalogCategory] {
        info?.catalog ?? []
    }

    var cartSubtotal: Int {
        cart.reduce(0) { $0 + $1.amount }
    }

    var cartDiscount: Int {
        guard let c = appliedCoupon, c.ok else { return 0 }
        return min(cartSubtotal, max(0, c.discount ?? 0))
    }

    var cartTotal: Int {
        max(0, cartSubtotal - cartDiscount)
    }

    var cartItemCount: Int {
        cart.reduce(0) { $0 + $1.qty }
    }

    var cartRequiresBadge: Bool {
        cart.contains { $0.perBadgeLimit > 0 }
    }

    var cashPaidValue: Int {
        Int(cashPaidText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? cartTotal
    }

    var cashChange: Int {
        guard paymentMethod == "現金" else { return 0 }
        return cashPaidValue - cartTotal
    }

    // MARK: - Toast

    func showToast(_ message: String, isError: Bool = false) {
        toastDismissTask?.cancel()
        withAnimation(.easeInOut(duration: 0.2)) {
            toast = ToastBanner(message: message, isError: isError)
        }
        toastDismissTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: isError ? 4_000_000_000 : 2_600_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: 0.2)) {
                self?.toast = nil
            }
        }
    }

    // MARK: - Connection & Auth Flow

    func connect() async {
        stopBackgroundLoops()
        isConnecting = true
        defer { isConnecting = false }

        do {
            try api.configure(baseURLString: serverURL, pinnedFingerprint: pinnedFingerprint)
            let fetched = try await api.fetchInfo()
            applyInfo(fetched)

            if fetched.needPin == true {
                authStage = .pinRequired
            } else if fetched.needWebLogin == true {
                await beginWebLoginRequest()
            } else {
                enterAuthenticatedState()
            }
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func trustPendingCertificateAndRetry() async {
        guard let cert = pendingCertPrompt else { return }
        pinnedFingerprint = cert.fingerprint
        pendingCertPrompt = nil
        await connect()
    }

    func submitPin(_ pin: String) async {
        let trimmed = pin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            showToast("請輸入網頁存取碼", isError: true)
            return
        }
        isConnecting = true
        defer { isConnecting = false }
        do {
            let res = try await api.submitPin(trimmed)
            guard res.ok else {
                showToast(res.error ?? "存取碼錯誤", isError: true)
                return
            }
            let fetched = try await api.fetchInfo()
            applyInfo(fetched)
            if fetched.needWebLogin == true {
                await beginWebLoginRequest()
            } else {
                enterAuthenticatedState()
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func beginWebLoginRequest() async {
        approvalPollTask?.cancel()
        isConnecting = true
        defer { isConnecting = false }
        do {
            let res = try await api.requestWebLogin()
            guard res.ok, let reqId = res.reqId, let code = res.code else {
                showToast(res.error ?? "無法發起登入申請", isError: true)
                return
            }
            authStage = .approvalRequired(reqId: reqId, code: code, clientIp: res.clientIp ?? "")
            startApprovalPolling(reqId: reqId)
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    private func startApprovalPolling(reqId: String) {
        approvalPollTask?.cancel()
        approvalPollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                guard let self, !Task.isCancelled else { return }
                do {
                    let st = try await self.api.pollWebLoginStatus(reqId: reqId)
                    if st.status == "approved" {
                        let fetched = try await self.api.fetchInfo()
                        self.applyInfo(fetched)
                        self.enterAuthenticatedState()
                        self.showToast("已登入：\(self.currentStaff.name)")
                        return
                    } else if st.status == "rejected" {
                        self.showToast("NB55 已拒絕此登入申請", isError: true)
                        self.authStage = .connect
                        return
                    } else if st.status == "expired" {
                        self.showToast("驗證碼已逾期，請重新申請", isError: true)
                        self.authStage = .connect
                        return
                    }
                } catch {
                    // Keep polling on transient error unless auth reset
                }
            }
        }
    }

    func cancelLoginAndDisconnect() {
        stopBackgroundLoops()
        authStage = .connect
    }

    func logout() async {
        stopBackgroundLoops()
        _ = try? await api.logout()
        api.clearCookies()
        info = nil
        ordersResponse = nil
        report = nil
        clearCart()
        authStage = .connect
        showToast("已登出")
    }

    private func enterAuthenticatedState() {
        isOffline = false
        consecutivePingFailures = 0
        authStage = .authenticated
        startHeartbeat()
        startSyncLoop()
    }

    private func stopBackgroundLoops() {
        approvalPollTask?.cancel()
        approvalPollTask = nil
        heartbeatTask?.cancel()
        heartbeatTask = nil
        syncTask?.cancel()
        syncTask = nil
    }

    private func applyInfo(_ newInfo: POSInfo) {
        self.info = newInfo
        if let cats = newInfo.catalog, !cats.isEmpty {
            if selectedCategory.isEmpty || !cats.contains(where: { $0.name == selectedCategory }) {
                selectedCategory = cats[0].name
            }
        }
        if let methods = newInfo.methods, !methods.isEmpty, !methods.contains(paymentMethod) {
            paymentMethod = methods[0]
        }
        reconcileCartStock()
    }

    // MARK: - 3-Second Heartbeat & Long-Poll Sync

    private func startHeartbeat() {
        heartbeatTask?.cancel()
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                guard let self, !Task.isCancelled else { return }
                do {
                    _ = try await self.api.ping()
                    self.consecutivePingFailures = 0
                    if self.isOffline {
                        self.isOffline = false
                        self.showToast("已恢復與 NB55 主機連線")
                        await self.refreshInfo()
                    }
                } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
                    self.handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
                    return
                } catch {
                    self.consecutivePingFailures += 1
                    if self.consecutivePingFailures >= 2 && !self.isOffline {
                        self.isOffline = true
                    }
                }
            }
        }
    }

    private func startSyncLoop() {
        syncTask?.cancel()
        syncTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                let rev = self.info?.rev ?? 0
                do {
                    let res = try await self.api.syncLongPoll(since: rev, wait: 12)
                    if res.changed == true, let updated = res.info {
                        self.applyInfo(updated)
                    }
                    if let retryMs = res.retryMs, retryMs > 0 {
                        try? await Task.sleep(nanoseconds: UInt64(retryMs) * 1_000_000)
                    }
                } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
                    self.handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
                    return
                } catch {
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                }
            }
        }
    }

    private func handleSessionExpired(needPin: Bool, needWebLogin: Bool) {
        stopBackgroundLoops()
        if needPin {
            authStage = .pinRequired
            showToast("請重新輸入網頁存取碼", isError: true)
        } else if needWebLogin {
            authStage = .connect
            showToast("連線已登出，請重新核准登入", isError: true)
        }
    }

    func refreshInfo() async {
        do {
            let fetched = try await api.fetchInfo()
            applyInfo(fetched)
        } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
            handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
        } catch {
            // Silent on background refresh
        }
    }

    // MARK: - Cart Operations

    func addToCart(_ item: CatalogItem) {
        if item.isSoldOut {
            showToast("「\(item.name)」已售完", isError: true)
            return
        }
        let key = item.id
        if let idx = cart.firstIndex(where: { $0.key == key }) {
            let nextQty = cart[idx].qty + 1
            if item.stockLimit >= 0 && nextQty > item.remaining {
                showToast("「\(item.name)」庫存僅剩 \(item.remaining)", isError: true)
                return
            }
            if item.perBadgeLimit > 0 && nextQty > item.perBadgeLimit {
                showToast("「\(item.name)」每人限領 \(item.perBadgeLimit) 件", isError: true)
                return
            }
            cart[idx].qty = nextQty
        } else {
            cart.append(CartLine(
                key: key,
                cat: item.cat,
                name: item.name,
                sku: item.sku,
                price: item.price,
                qty: 1,
                perBadgeLimit: item.perBadgeLimit,
                stockLimit: item.stockLimit,
                remaining: item.remaining
            ))
        }
        invalidateActiveOrderId()
        revalidateCouponIfNeeded()
    }

    func updateCartQty(key: String, delta: Int) {
        guard let idx = cart.firstIndex(where: { $0.key == key }) else { return }
        let next = cart[idx].qty + delta
        if next <= 0 {
            cart.remove(at: idx)
        } else {
            if cart[idx].stockLimit >= 0 && next > cart[idx].remaining {
                showToast("「\(cart[idx].name)」庫存僅剩 \(cart[idx].remaining)", isError: true)
                return
            }
            if cart[idx].perBadgeLimit > 0 && next > cart[idx].perBadgeLimit {
                showToast("「\(cart[idx].name)」每人限領 \(cart[idx].perBadgeLimit) 件", isError: true)
                return
            }
            cart[idx].qty = next
        }
        invalidateActiveOrderId()
        revalidateCouponIfNeeded()
    }

    func clearCart() {
        cart.removeAll()
        appliedCoupon = nil
        couponInput = ""
        cashPaidText = ""
        paymentRef = ""
        orderNote = ""
        badgeUid = ""
        invalidateActiveOrderId()
    }

    private func invalidateActiveOrderId() {
        activeClientOrderId = ""
    }

    private func reconcileCartStock() {
        guard let cats = info?.catalog else { return }
        var lookup: [String: CatalogItem] = [:]
        for c in cats {
            for item in c.items {
                lookup[item.id] = item
            }
        }
        for i in cart.indices {
            if let fresh = lookup[cart[i].key] {
                cart[i] = CartLine(
                    key: fresh.id,
                    cat: fresh.cat,
                    name: fresh.name,
                    sku: fresh.sku,
                    price: fresh.price,
                    qty: cart[i].qty,
                    perBadgeLimit: fresh.perBadgeLimit,
                    stockLimit: fresh.stockLimit,
                    remaining: fresh.remaining
                )
            }
        }
    }

    func applyCoupon() async {
        let code = couponInput.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        guard !code.isEmpty else {
            appliedCoupon = nil
            return
        }
        guard cartSubtotal > 0 else {
            showToast("請先加入商品再套用折扣碼", isError: true)
            return
        }
        do {
            let res = try await api.checkCoupon(code: code, subtotal: cartSubtotal)
            if res.ok {
                appliedCoupon = res
                couponInput = res.code ?? code
                showToast("已套用折扣碼：\(res.label ?? code)（折 \(POSFormat.currency(res.discount ?? 0))）")
            } else {
                appliedCoupon = nil
                showToast(res.error ?? "折扣碼無效", isError: true)
            }
        } catch {
            appliedCoupon = nil
            showToast(error.localizedDescription, isError: true)
        }
    }

    func removeCoupon() {
        appliedCoupon = nil
        couponInput = ""
        invalidateActiveOrderId()
    }

    private func revalidateCouponIfNeeded() {
        guard let code = appliedCoupon?.code, !code.isEmpty else { return }
        if cartSubtotal <= 0 {
            appliedCoupon = nil
            return
        }
        Task {
            if let res = try? await api.checkCoupon(code: code, subtotal: cartSubtotal), res.ok {
                self.appliedCoupon = res
            } else {
                self.appliedCoupon = nil
            }
        }
    }

    // MARK: - CoreNFC Badge Scan

    func scanAttendeeBadge() {
        nfcReader.startScanning { [weak self] uid in
            guard let self else { return }
            self.badgeUid = uid
            self.showToast("已感應會眾名牌：\(uid)")
        }
        if let err = nfcReader.lastError {
            showToast(err, isError: true)
        }
    }

    // MARK: - Checkout

    func submitCheckout() async {
        guard !isSubmittingCheckout else { return }
        guard !isOffline else {
            showToast("目前與 NB55 主機離線，已鎖定結帳避免超賣", isError: true)
            return
        }
        guard !cart.isEmpty else {
            showToast("購物車為空，請先選擇商品", isError: true)
            return
        }
        let cleanBadge = badgeUid.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        if cartRequiresBadge && cleanBadge.isEmpty {
            showToast("購物車含限領商品，請先感應或輸入會眾名牌 UID", isError: true)
            return
        }
        let paidAmt: Int
        if paymentMethod == "現金" {
            paidAmt = cashPaidValue
            if paidAmt < cartTotal {
                showToast("實收現金不足（應收 \(POSFormat.currency(cartTotal))）", isError: true)
                return
            }
        } else {
            paidAmt = cartTotal
        }

        if activeClientOrderId.isEmpty {
            activeClientOrderId = "IOS-\(UUID().uuidString.prefix(12))"
        }

        let cleanRef = (paymentMethod == "轉帳" || paymentMethod == "LINE Pay")
            ? paymentRef.trimmingCharacters(in: .whitespacesAndNewlines)
            : ""

        let req = CheckoutRequest(
            lines: cart.map { CheckoutRequestLine(cat: $0.cat, name: $0.name, sku: $0.sku, price: $0.price, qty: $0.qty) },
            method: paymentMethod,
            couponCode: appliedCoupon?.code ?? "",
            paid: paidAmt,
            note: orderNote.trimmingCharacters(in: .whitespacesAndNewlines),
            clientOrderId: activeClientOrderId,
            badgeUid: cleanBadge,
            terminal: terminalName.trimmingCharacters(in: .whitespacesAndNewlines),
            paymentRef: cleanRef,
            transferAccount: cleanRef
        )

        isSubmittingCheckout = true
        defer { isSubmittingCheckout = false }

        do {
            let res = try await api.checkout(req)
            guard res.ok, let order = res.order else {
                showToast(res.error ?? "結帳失敗", isError: true)
                return
            }
            var msg = "已完成 \(order.no)（\(POSFormat.currency(order.total))）"
            if res.deduplicated == true {
                msg = "已還原先前結帳單 \(order.no)"
            } else if let perr = res.printError, !perr.isEmpty {
                msg += "，列印警告：\(perr)"
            } else if res.stubAutoPrinted == true {
                msg += "，已分機印出收執聯＋存根聯"
            }
            showToast(msg, isError: !(res.printError ?? "").isEmpty)
            clearCart()
            if res.stub == true {
                pendingStubOrder = order
            }
            await refreshInfo()
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, _) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else {
                showToast(msg, isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func printOrder(id: Int64, label: String) async -> Bool {
        do {
            let res = try await api.printOrder(id: id, label: label)
            if res.ok {
                showToast(res.message ?? "已送出列印")
                return true
            } else {
                showToast(res.error ?? "列印失敗", isError: true)
                return false
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
            return false
        }
    }

    // MARK: - Orders

    func loadOrders(query: String = "") async {
        isLoadingOrders = true
        defer { isLoadingOrders = false }
        do {
            ordersResponse = try await api.fetchOrders(query: query)
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, _) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else {
                showToast(msg, isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func voidOrder(id: Int64, reason: String, printReceipt: Bool) async -> Bool {
        do {
            let res = try await api.voidOrder(id: id, reason: reason, print: printReceipt)
            if res.ok {
                showToast(res.message ?? "已作廢訂單")
                await loadOrders()
                await refreshInfo()
                return true
            } else {
                showToast(res.error ?? "作廢失敗", isError: true)
                return false
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
            return false
        }
    }

    // MARK: - Reports & Handover

    func loadReport(mode: String, shift: String, terminal: String) async {
        isLoadingReport = true
        defer { isLoadingReport = false }
        do {
            report = try await api.fetchReport(mode: mode, shift: shift, terminal: terminal)
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, _) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else {
                showToast(msg, isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func saveCashFloat(_ amount: Int) async {
        do {
            let res = try await api.updateCashFloat(amount)
            if res.ok {
                showToast("開攤零用金已更新為 \(POSFormat.currency(amount))")
                await refreshInfo()
            } else {
                showToast(res.error ?? "更新失敗", isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func printReport(mode: String, shift: String, terminal: String, cashFloat: Int?, countedCash: Int?) async {
        do {
            let res = try await api.printReport(
                mode: mode,
                shift: shift,
                terminal: terminal,
                cashFloat: isAdmin ? cashFloat : nil,
                countedCash: countedCash
            )
            if res.ok {
                showToast(res.message ?? "報表已列印")
                let activeShift = res.currentShift ?? currentShift
                let next = res.nextShift ?? (info?.nextShift ?? "")
                if isAdmin && mode != "all" && shift == activeShift && terminal.isEmpty && !next.isEmpty {
                    pendingHandover = HandoverPrompt(prevShift: activeShift, nextShift: next)
                }
            } else {
                showToast(res.error ?? "列印報表失敗", isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func confirmHandover() async {
        pendingHandover = nil
        do {
            let res = try await api.handoverShift()
            if res.ok {
                if let updated = res.info {
                    applyInfo(updated)
                }
                showToast(res.message ?? "已完成交班")
            } else {
                showToast(res.error ?? "交班失敗", isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    // MARK: - Settings Actions

    func validateAndSaveTerminalName(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "收銀台名稱不可為空" }
        guard trimmed.count <= 24 else { return "收銀台名稱最多 24 字" }
        if trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..") {
            return "名稱不可包含 /、\\ 或 .."
        }
        if let nb55 = info?.nb55Terminal, !nb55.isEmpty, trimmed == nb55 {
            return "不可與 NB55 主機收銀台名稱（\(nb55)）重複"
        }
        terminalName = trimmed
        showToast("已更新收銀台名稱：\(trimmed)")
        return nil
    }

    func restock(cat: String, name: String, delta: Int) async {
        do {
            let res = try await api.restockItem(cat: cat, name: name, delta: delta)
            if res.ok {
                if let updated = res.info { applyInfo(updated) }
                showToast(res.message ?? "已更新庫存")
            } else {
                showToast(res.error ?? "補貨失敗", isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func runTestPrint() async {
        do {
            let res = try await api.testPrint()
            if res.ok {
                showToast(res.message ?? "已送出測試頁")
            } else {
                showToast(res.error ?? "測試列印失敗", isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }
}
