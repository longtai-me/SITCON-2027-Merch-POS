import Foundation
import Network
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
    private static let kPrinterTarget = "sitcon_pos_printer_target"
    private static let kKeepAwake = "sitcon_pos_keep_awake"

    let api = POSAPIClient()
    let nfcReader = NFCBadgeReader()
    let b1NfcReader = B1BleNfcReader()
    let lanBrowser = LANHostBrowser()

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
    @Published var printerTarget: String {
        didSet { UserDefaults.standard.set(printerTarget, forKey: Self.kPrinterTarget) }
    }
    @Published var keepScreenAwake: Bool {
        didSet {
            UserDefaults.standard.set(keepScreenAwake, forKey: Self.kKeepAwake)
            updateIdleTimer()
        }
    }

    @Published var authStage: AuthStage = .connect
    @Published var pendingCertPrompt: TLSUntrustedCertInfo?
    @Published var isConnecting = false
    @Published var isOffline = false
    @Published var hasLocalNetworkPath = true
    @Published var info: POSInfo?
    @Published var toast: ToastBanner?
    @Published var syncDataVersion: Int = 0

    // MARK: - Checkout State
    @Published var cart: [CartLine] = []
    @Published var selectedCategory: String = ""
    @Published var paymentMethod: String = "現金" {
        didSet { if oldValue != paymentMethod { invalidateActiveOrderId() } }
    }
    @Published var cashPaidText: String = "" {
        didSet { if oldValue != cashPaidText { invalidateActiveOrderId() } }
    }
    @Published var paymentRef: String = ""
    @Published var orderNote: String = ""
    @Published var badgeUid: String = "" {
        didSet {
            if oldValue != badgeUid {
                syncB1NfcListenContext()
            }
        }
    }
    @Published var couponInput: String = ""
    @Published var appliedCoupon: CouponCheckResponse? {
        didSet { if oldValue?.code != appliedCoupon?.code || oldValue?.discount != appliedCoupon?.discount { invalidateActiveOrderId() } }
    }
    @Published var isSubmittingCheckout = false {
        didSet {
            if oldValue != isSubmittingCheckout {
                syncB1NfcListenContext()
            }
        }
    }
    private var isCoreNfcScanning = false
    @Published var pendingStubOrder: POSOrder?
    @Published var pendingBadgeError: String?
    @Published var b1NfcConnectedName: String?
    @Published var b1NfcIsPolling = false
    @Published var b1NfcIsScanning = false
    @Published var b1NfcAutoListen = true
    @Published var b1NfcDiscovered: [DiscoveredB1Device] = []
    @Published var showB1NfcPicker = false
    private var isCheckoutVisible = false
    private var activeClientOrderId: String = ""

    var normalizedBadgeUid: String {
        badgeUid.uppercased().filter { !$0.isWhitespace && $0 != ":" && $0 != "-" }
    }

    var isBadgeFormatValid: Bool {
        let norm = normalizedBadgeUid
        return norm.count == 14 && norm.allSatisfy { $0.isHexDigit }
    }

    // MARK: - Orders & Reports State
    @Published var ordersResponse: OrdersResponse?
    @Published var isLoadingOrders = false
    @Published var report: POSReport?
    @Published var isLoadingReport = false
    @Published var pendingHandover: HandoverPrompt?

    // MARK: - Background Tasks & Lifecycle
    private var connectTask: Task<Void, Never>?
    private var approvalPollTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var syncTask: Task<Void, Never>?
    private var toastDismissTask: Task<Void, Never>?
    private var couponRevalidateTask: Task<Void, Never>?
    private let pathMonitor = NWPathMonitor()
    private let pathQueue = DispatchQueue(label: "org.sitcon.merch.ios.netpath")

    private var consecutivePingFailures = 0
    private var lastSyncRev: Int64 = 0
    private var lastSuccessfulRequestAt: Date = .distantPast
    private var isInBackground = false
    private var isReconnecting = false
    private var hasWiFiOrWiredPath = true

    init() {
        let savedURL = UserDefaults.standard.string(forKey: Self.kServerURL) ?? "https://192.168.1.100:8081"
        let savedFP = UserDefaults.standard.string(forKey: Self.kPinnedFP) ?? ""
        let defaultName: String
        #if targetEnvironment(simulator)
        defaultName = "iOS-收銀台"
        #else
        defaultName = UIDevice.current.userInterfaceIdiom == .pad ? "iPad-收銀台" : "iPhone-收銀台"
        #endif
        let savedTerm = UserDefaults.standard.string(forKey: Self.kTerminalName) ?? defaultName
        let savedPrinterTarget = UserDefaults.standard.string(forKey: Self.kPrinterTarget) ?? "default"
        let savedAwake = UserDefaults.standard.object(forKey: Self.kKeepAwake) as? Bool ?? true

        self.serverURL = savedURL
        self.pinnedFingerprint = savedFP
        self.terminalName = savedTerm
        self.printerTarget = savedPrinterTarget
        self.keepScreenAwake = savedAwake

        startPathMonitor()
        setupB1NfcReader()
    }

    // MARK: - Print activity (progress bar + print buttons disabled while anything prints)

    struct PrintActivity: Equatable {
        var label: String
        /// nil = indeterminate (rendering on the host / host printer); 0...1 = BLE transfer to the B1.
        var fraction: Double?
    }

    @Published private(set) var printActivity: PrintActivity?
    var isPrintBusy: Bool { printActivity != nil }
    private var printJobs = 0

    private func beginPrint(_ label: String) {
        printJobs += 1
        printActivity = PrintActivity(label: label, fraction: nil)
    }

    private func endPrint() {
        printJobs = max(0, printJobs - 1)
        if printJobs == 0 { printActivity = nil }
    }

    private func setupB1NfcReader() {
        b1NfcReader.onPrintProgress = { [weak self] f in
            guard let self, self.printActivity != nil else { return }
            self.printActivity?.fraction = min(1, max(0, f))
        }
        b1NfcAutoListen = b1NfcReader.autoListenEnabled
        b1NfcReader.onLinkReady = { [weak self] in self?.scheduleHeadArm() }
        b1NfcReader.onStateChanged = { [weak self] in
            guard let self else { return }
            if self.b1NfcConnectedName != self.b1NfcReader.connectedName {
                self.b1NfcConnectedName = self.b1NfcReader.connectedName
            }
            if self.b1NfcIsPolling != self.b1NfcReader.isPollingBadge {
                self.b1NfcIsPolling = self.b1NfcReader.isPollingBadge
            }
            if self.b1NfcIsScanning != self.b1NfcReader.isScanningDevices {
                self.b1NfcIsScanning = self.b1NfcReader.isScanningDevices
            }
            if self.b1NfcAutoListen != self.b1NfcReader.autoListenEnabled {
                self.b1NfcAutoListen = self.b1NfcReader.autoListenEnabled
            }
            if self.b1NfcDiscovered != self.b1NfcReader.discovered {
                self.b1NfcDiscovered = self.b1NfcReader.discovered
            }
        }
        b1NfcReader.onUIDScanned = { [weak self] uid, devName in
            guard let self else { return }
            self.badgeUid = uid
            let tail = String(uid.suffix(4))
            self.showToast("已透過 \(devName) 感應名牌（尾碼 ****\(tail)）")
        }
        b1NfcReader.onStatusMessage = { [weak self] msg, isErr in
            self?.showToast(msg, isError: isErr)
        }
    }

    deinit {
        pathMonitor.cancel()
        connectTask?.cancel()
        approvalPollTask?.cancel()
        heartbeatTask?.cancel()
        syncTask?.cancel()
        toastDismissTask?.cancel()
        couponRevalidateTask?.cancel()
    }

    // MARK: - Network Path & ScenePhase Lifecycle

    private func startPathMonitor() {
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let available = (path.status == .satisfied)
            let lanAvailable = available && (path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet))
            Task { @MainActor [weak self] in
                guard let self else { return }
                let wasAvailable = self.hasLocalNetworkPath
                let wasLanAvailable = self.hasWiFiOrWiredPath
                self.hasLocalNetworkPath = available
                self.hasWiFiOrWiredPath = lanAvailable
                if (!available || (wasLanAvailable && !lanAvailable)) && self.authStage == .authenticated {
                    self.isOffline = true
                } else if ((available && !wasAvailable) || (lanAvailable && !wasLanAvailable))
                            && self.authStage == .authenticated
                            && !self.isInBackground {
                    await self.reconnectNow(silent: true)
                }
            }
        }
        pathMonitor.start(queue: pathQueue)
    }

    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .background:
            isInBackground = true
            stopBackgroundLoops()
            lanBrowser.stop()
            b1NfcReader.stopDiscovery()
            syncB1NfcListenContext()
            UIApplication.shared.isIdleTimerDisabled = false
        case .inactive:
            break
        case .active:
            let returningFromBg = isInBackground
            isInBackground = false
            updateIdleTimer()
            syncB1NfcListenContext()
            if returningFromBg {
                if authStage == .authenticated {
                    Task { await reconnectNow(silent: true) }
                } else if case .approvalRequired(let reqId, _, _) = authStage {
                    startApprovalPolling(reqId: reqId)
                }
            }
        @unknown default:
            break
        }
    }

    private func updateIdleTimer() {
        UIApplication.shared.isIdleTimerDisabled = (authStage == .authenticated && keepScreenAwake && !isInBackground)
    }

    // MARK: - Computed Helpers

    var currentStaff: WebStaff {
        info?.webStaff ?? WebStaff()
    }

    var isAdmin: Bool {
        currentStaff.isAdmin
    }

    /// 本機 BLE 直連 B1：同一條 BLE 連線讀名牌＋出單（需支援 BLE 出單的新版 B1 receipt 韌體）。
    static let localBleTarget = "local_ble"

    var usesLocalBle: Bool { printerTarget == Self.localBleTarget }

    var availablePrinterTargets: [PrinterTargetOption] {
        var list: [PrinterTargetOption]
        if let l = info?.printer?.availableTargets, !l.isEmpty {
            list = l
        } else {
            list = [
                PrinterTargetOption(id: "default", label: "跟隨主機預設"),
                PrinterTargetOption(id: "nb55", label: "NB55 內建熱感印表機"),
                PrinterTargetOption(id: "b1", label: "主機預設藍牙出單機"),
                PrinterTargetOption(id: "none", label: "不出單（僅記帳）")
            ]
        }
        if b1NfcReader.hasSavedDevice || usesLocalBle {
            let name = b1NfcReader.savedDeviceName ?? "B1"
            list.append(PrinterTargetOption(id: Self.localBleTarget, label: "本機 BLE 直連（\(name)）"))
        }
        return list
    }

    /// 主機端看到的出單目標：本機 BLE 直連時，訂單由主機只記帳（none），收據由本機送到 B1。
    private var hostPrinterTarget: String { usesLocalBle ? "none" : printerTarget }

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
            try? await Task.sleep(nanoseconds: isError ? 4_200_000_000 : 2_600_000_000)
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: 0.2)) {
                self?.toast = nil
            }
        }
    }

    private func markRequestSucceeded() {
        lastSuccessfulRequestAt = Date()
        consecutivePingFailures = 0
        if isOffline {
            isOffline = false
            showToast("已恢復與 NB55 主機連線")
        }
    }

    // MARK: - Connection & Auth Flow

    func startConnect() {
        connectTask?.cancel()
        connectTask = Task { await connect() }
    }

    func cancelConnect() {
        connectTask?.cancel()
        connectTask = nil
        api.resetSessions()
        isConnecting = false
        showToast("已取消連線")
    }

    func connect() async {
        stopBackgroundLoops()
        isConnecting = true
        defer { isConnecting = false }

        let normalized = POSAPIClient.normalizeBaseURLString(serverURL)
        if normalized != serverURL {
            serverURL = normalized
        }

        do {
            try api.configure(baseURLString: serverURL, pinnedFingerprint: pinnedFingerprint, resetConnectionPool: true)
            let fetched = try await api.fetchInfo(timeout: 6)
            markRequestSucceeded()
            applyInfo(fetched)

            if fetched.needPin == true {
                authStage = .pinRequired
            } else if fetched.needWebLogin == true {
                await beginWebLoginRequest()
            } else {
                enterAuthenticatedState()
            }
        } catch is CancellationError {
            return
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func reconnectNow(silent: Bool = false) async {
        guard authStage == .authenticated else {
            await connect()
            return
        }
        if isReconnecting { return }
        isReconnecting = true
        defer { isReconnecting = false }
        stopBackgroundLoops()
        api.resetSessions()
        do {
            let fetched = try await api.fetchInfo(timeout: 6)
            if fetched.needPin == true || fetched.needWebLogin == true {
                handleSessionExpired(needPin: fetched.needPin == true, needWebLogin: fetched.needWebLogin == true)
                return
            }
            markRequestSucceeded()
            applyInfo(fetched)
            syncDataVersion &+= 1
            if !isInBackground {
                startHeartbeat()
                startSyncLoop()
            }
            if !silent {
                showToast("已重新連線並同步最新狀態")
            }
        } catch is CancellationError {
            if authStage == .authenticated && !isInBackground {
                startHeartbeat()
                startSyncLoop()
            }
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            isOffline = true
            pendingCertPrompt = certInfo
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, _) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else {
                isOffline = true
                if !isInBackground {
                    startHeartbeat()
                    startSyncLoop()
                }
                if !silent { showToast(msg, isError: true) }
            }
        } catch {
            isOffline = true
            if !silent {
                showToast(error.localizedDescription, isError: true)
            }
            if !isInBackground {
                startHeartbeat()
                startSyncLoop()
            }
        }
    }

    func clearPinnedFingerprint() {
        pinnedFingerprint = ""
        api.updatePinnedFingerprint("")
        api.resetSessions()
        showToast("已清除綁定指紋，下次連線將重新核對")
        if authStage == .authenticated {
            Task { await reconnectNow(silent: true) }
        }
    }

    func trustPendingCertificateAndRetry() async {
        guard let cert = pendingCertPrompt else { return }
        pinnedFingerprint = cert.fingerprint
        pendingCertPrompt = nil
        if authStage == .authenticated {
            do {
                try api.configure(baseURLString: serverURL, pinnedFingerprint: pinnedFingerprint, resetConnectionPool: true)
                await reconnectNow(silent: false)
            } catch {
                showToast(error.localizedDescription, isError: true)
            }
        } else {
            await connect()
        }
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
            markRequestSucceeded()
            let fetched = try await api.fetchInfo(timeout: 6)
            applyInfo(fetched)
            if fetched.needPin == true {
                authStage = .pinRequired
                showToast("存取碼驗證尚未生效，請重新輸入", isError: true)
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
            markRequestSucceeded()
            authStage = .approvalRequired(reqId: reqId, code: code, clientIp: res.clientIp ?? "")
            startApprovalPolling(reqId: reqId)
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    private func startApprovalPolling(reqId: String) {
        approvalPollTask?.cancel()
        approvalPollTask = Task { [weak self] in
            var consecutiveErrors = 0
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                guard let self, !Task.isCancelled else { return }
                do {
                    let st = try await self.api.pollWebLoginStatus(reqId: reqId)
                    consecutiveErrors = 0
                    self.markRequestSucceeded()

                    if st.status == "approved" {
                        // Retry fetchInfo up to 3 times without re-polling the consumed one-time reqId
                        var fetched: POSInfo?
                        for attempt in 0..<3 {
                            if attempt > 0 {
                                try? await Task.sleep(nanoseconds: 600_000_000)
                            }
                            if let infoRes = try? await self.api.fetchInfo(timeout: 6) {
                                fetched = infoRes
                                break
                            }
                        }
                        guard let fetched else {
                            self.showToast("NB55 已核准，但載入資料失敗，請重新連線", isError: true)
                            self.authStage = .connect
                            return
                        }
                        if fetched.needPin == true {
                            self.authStage = .pinRequired
                            self.showToast("存取碼狀態已變更，請重新輸入", isError: true)
                            return
                        }
                        if fetched.needWebLogin == true {
                            self.authStage = .connect
                            self.showToast("未取得有效登入 Cookie，請重試登入", isError: true)
                            return
                        }
                        self.applyInfo(fetched)
                        self.enterAuthenticatedState()
                        self.showToast("已登入：\(self.currentStaff.name)")
                        return
                    } else if st.status == "cancelled" || st.status == "rejected" {
                        self.showToast("NB55 已拒絕此登入申請", isError: true)
                        self.authStage = .connect
                        return
                    } else if st.status == "expired" {
                        self.showToast("驗證碼已逾期，請重新申請", isError: true)
                        self.authStage = .connect
                        return
                    }
                } catch is CancellationError {
                    if Task.isCancelled { return }
                    try? await Task.sleep(nanoseconds: 300_000_000)
                } catch POSAPIError.untrustedCertificate(let certInfo) {
                    self.pendingCertPrompt = certInfo
                    self.authStage = .connect
                    return
                } catch let POSAPIError.httpError(status, msg, needPin, _, _) {
                    if needPin {
                        self.authStage = .pinRequired
                        self.showToast(msg, isError: true)
                        return
                    }
                    if status == 401 || status == 403 {
                        self.authStage = .connect
                        self.showToast(msg, isError: true)
                        return
                    }
                    consecutiveErrors += 1
                    if consecutiveErrors >= 3 {
                        self.authStage = .connect
                        self.showToast("輪詢失敗：\(msg)", isError: true)
                        return
                    }
                } catch {
                    consecutiveErrors += 1
                    if consecutiveErrors >= 3 {
                        self.authStage = .connect
                        self.showToast("等待核准時與主機斷線：\(error.localizedDescription)", isError: true)
                        return
                    }
                }
            }
        }
    }

    func cancelLoginAndDisconnect() {
        connectTask?.cancel()
        stopBackgroundLoops()
        api.clearCookies()
        api.resetSessions()
        authStage = .connect
        syncB1NfcListenContext()
        updateIdleTimer()
    }

    func logout() async {
        stopBackgroundLoops()
        _ = try? await api.logout()
        api.clearCookies()
        api.resetSessions()
        info = nil
        ordersResponse = nil
        report = nil
        lastSyncRev = 0
        clearCart()
        authStage = .connect
        updateIdleTimer()
        showToast("已登出")
    }

    private func enterAuthenticatedState() {
        isOffline = false
        consecutivePingFailures = 0
        authStage = .authenticated
        lanBrowser.stop()
        updateIdleTimer()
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
        if let rev = newInfo.rev {
            self.lastSyncRev = max(self.lastSyncRev, rev)
        }
        if let cats = newInfo.catalog, !cats.isEmpty {
            if selectedCategory.isEmpty || !cats.contains(where: { $0.name == selectedCategory }) {
                selectedCategory = cats[0].name
            }
        }
        if let methods = newInfo.methods, !methods.isEmpty, !methods.contains(paymentMethod) {
            paymentMethod = methods[0]
        }
        if !usesLocalBle, let avail = newInfo.printer?.availableTargets, !avail.isEmpty,
           !avail.contains(where: { $0.id == printerTarget }) {
            printerTarget = "default"
        }
        reconcileCartStock()
    }

    // MARK: - Smart 3-Second Heartbeat & Long-Poll Sync

    private func startHeartbeat() {
        heartbeatTask?.cancel()
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                guard let self, !Task.isCancelled else { return }

                // Skip redundant TLS handshake if another API/sync succeeded within last 3 seconds
                if !self.isOffline && Date().timeIntervalSince(self.lastSuccessfulRequestAt) < 3.0 {
                    continue
                }

                do {
                    _ = try await self.api.ping()
                    let wasOffline = self.isOffline
                    self.markRequestSucceeded()
                    if wasOffline {
                        await self.refreshInfo()
                    }
                } catch is CancellationError {
                    if Task.isCancelled { return }
                    try? await Task.sleep(nanoseconds: 300_000_000)
                } catch POSAPIError.untrustedCertificate(let certInfo) {
                    self.isOffline = true
                    self.pendingCertPrompt = certInfo
                    return
                } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
                    if needPin || needWebLogin {
                        self.handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
                        return
                    }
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
            var backoffSec: UInt64 = 1
            while !Task.isCancelled {
                guard let self else { return }
                let since = self.lastSyncRev
                do {
                    let res = try await self.api.syncLongPoll(since: since, wait: 12)
                    backoffSec = 1
                    self.markRequestSucceeded()
                    if let rev = res.rev {
                        self.lastSyncRev = rev
                    }
                    if res.changed == true, let updated = res.info {
                        self.applyInfo(updated)
                        let flags = res.flags ?? 0
                        if (flags & 19) != 0 {
                            self.syncDataVersion &+= 1
                        }
                    }
                    let pauseMs = max(150, res.retryMs ?? 150)
                    try? await Task.sleep(nanoseconds: UInt64(pauseMs) * 1_000_000)
                } catch is CancellationError {
                    if Task.isCancelled { return }
                    try? await Task.sleep(nanoseconds: 300_000_000)
                } catch POSAPIError.untrustedCertificate(let certInfo) {
                    self.isOffline = true
                    self.pendingCertPrompt = certInfo
                    return
                } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
                    if needPin || needWebLogin {
                        self.handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
                        return
                    }
                    try? await Task.sleep(nanoseconds: backoffSec * 1_000_000_000)
                    backoffSec = min(4, backoffSec * 2)
                } catch {
                    try? await Task.sleep(nanoseconds: backoffSec * 1_000_000_000)
                    backoffSec = min(4, backoffSec * 2)
                }
            }
        }
    }

    private func handleSessionExpired(needPin: Bool, needWebLogin: Bool) {
        stopBackgroundLoops()
        api.clearCookies()
        if needPin {
            authStage = .pinRequired
            showToast("請重新輸入網頁存取碼", isError: true)
        } else if needWebLogin {
            authStage = .connect
            showToast("連線已登出，請重新核准登入", isError: true)
        }
        syncB1NfcListenContext()
        updateIdleTimer()
    }

    func refreshInfo() async {
        do {
            let fetched = try await api.fetchInfo(timeout: 8)
            if fetched.needPin == true || fetched.needWebLogin == true {
                handleSessionExpired(needPin: fetched.needPin == true, needWebLogin: fetched.needWebLogin == true)
                return
            }
            markRequestSucceeded()
            applyInfo(fetched)
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch let POSAPIError.httpError(_, _, needPin, needWebLogin, _) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            }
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

    func addCustomItem(name: String, price: Int) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, price >= 0, price <= 100_000 else {
            showToast(price > 100_000 ? "自訂商品單價上限為 $100,000" : "請輸入有效品名與金額", isError: true)
            return
        }
        let key = "其他|\(trimmed)|\(price)"
        if let idx = cart.firstIndex(where: { $0.key == key }) {
            guard cart[idx].qty < 999 else {
                showToast("單項數量上限為 999 件", isError: true)
                return
            }
            cart[idx].qty += 1
        } else {
            cart.append(CartLine(
                key: key,
                cat: "其他",
                name: trimmed,
                sku: "",
                price: price,
                qty: 1,
                perBadgeLimit: 0,
                stockLimit: -1,
                remaining: -1
            ))
        }
        invalidateActiveOrderId()
        revalidateCouponIfNeeded()
        showToast("已加入自訂商品：\(trimmed)（\(POSFormat.currency(price))）")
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

    func removeFromCart(key: String) {
        cart.removeAll { $0.key == key }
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
        guard let cats = info?.catalog, !cart.isEmpty else { return }
        var lookup: [String: CatalogItem] = [:]
        for c in cats {
            for item in c.items {
                lookup[item.id] = item
            }
        }
        var adjustedMessages: [String] = []
        var updatedCart: [CartLine] = []
        for line in cart {
            guard let fresh = lookup[line.key] else {
                updatedCart.append(line)
                continue
            }
            var newQty = line.qty
            if fresh.stockLimit >= 0 {
                if fresh.remaining <= 0 {
                    adjustedMessages.append("「\(fresh.name)」已售完，已自購物車移除")
                    continue
                } else if newQty > fresh.remaining {
                    newQty = fresh.remaining
                    adjustedMessages.append("「\(fresh.name)」庫存剩 \(fresh.remaining)，已自動調整數量")
                }
            }
            if fresh.perBadgeLimit > 0 && newQty > fresh.perBadgeLimit {
                newQty = fresh.perBadgeLimit
                adjustedMessages.append("「\(fresh.name)」每人限領 \(fresh.perBadgeLimit) 件")
            }
            updatedCart.append(CartLine(
                key: fresh.id,
                cat: fresh.cat,
                name: fresh.name,
                sku: fresh.sku,
                price: fresh.price,
                qty: newQty,
                perBadgeLimit: fresh.perBadgeLimit,
                stockLimit: fresh.stockLimit,
                remaining: fresh.remaining
            ))
        }
        if updatedCart != cart {
            let orderPayloadChanged = updatedCart.count != cart.count || zip(updatedCart, cart).contains { a, b in
                a.key != b.key || a.qty != b.qty || a.price != b.price
            }
            cart = updatedCart
            if orderPayloadChanged {
                invalidateActiveOrderId()
                revalidateCouponIfNeeded()
            }
        }
        if !adjustedMessages.isEmpty {
            showToast(adjustedMessages.joined(separator: "；"), isError: true)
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
            markRequestSucceeded()
            if res.ok && (res.discount ?? 0) > 0 {
                appliedCoupon = res
                couponInput = res.code ?? code
                showToast("已套用折扣碼：\(res.label ?? code)（折 \(POSFormat.currency(res.discount ?? 0))）")
            } else if res.ok {
                appliedCoupon = nil
                showToast("折扣碼對此訂單無可折抵金額", isError: true)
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
        couponRevalidateTask?.cancel()
        guard let code = appliedCoupon?.code, !code.isEmpty else { return }
        let subtotal = cartSubtotal
        if subtotal <= 0 {
            appliedCoupon = nil
            return
        }
        couponRevalidateTask = Task { [weak self] in
            guard let self else { return }
            do {
                let res = try await self.api.checkCoupon(code: code, subtotal: subtotal)
                guard !Task.isCancelled else { return }
                if res.ok && (res.discount ?? 0) > 0 && self.cartSubtotal == subtotal {
                    self.appliedCoupon = res
                } else if !res.ok || (res.discount ?? 0) <= 0 {
                    self.appliedCoupon = nil
                }
            } catch let POSAPIError.httpError(code, _, _, _, _) {
                if !Task.isCancelled && (code == 400 || code == 404) {
                    self.appliedCoupon = nil
                }
            } catch {
                // Keep current coupon on transient network error
            }
        }
    }

    // MARK: - CoreNFC & B1 BLE NFC Badge Scan

    func scanAttendeeBadge() {
        isCoreNfcScanning = true
        syncB1NfcListenContext()
        nfcReader.startScanning(
            onResult: { [weak self] uid in
                guard let self else { return }
                self.isCoreNfcScanning = false
                self.badgeUid = uid
                let tail = String(uid.suffix(4))
                self.showToast("已感應會眾名牌（尾碼 ****\(tail)）")
                self.syncB1NfcListenContext()
            },
            onError: { [weak self] errMsg in
                guard let self else { return }
                self.isCoreNfcScanning = false
                self.syncB1NfcListenContext()
                self.showToast(errMsg, isError: true)
            },
            onCancel: { [weak self] in
                guard let self else { return }
                self.isCoreNfcScanning = false
                self.syncB1NfcListenContext()
            }
        )
    }

    func setCheckoutVisible(_ visible: Bool) {
        isCheckoutVisible = visible
        syncB1NfcListenContext()
    }

    func syncB1NfcListenContext() {
        let active = isCheckoutVisible && authStage == .authenticated && !isInBackground && !isSubmittingCheckout && !isCoreNfcScanning
        let empty = badgeUid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        b1NfcReader.updateListenContext(active: active, currentBadgeEmpty: empty)
    }

    func tapScanBadgeViaB1() {
        if !badgeUid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            badgeUid = ""
        }
        if !b1NfcReader.quickActivateOrReconnect() {
            openB1NfcPicker()
        } else {
            syncB1NfcListenContext()
        }
    }

    func toggleB1NfcAutoListen() {
        b1NfcReader.setAutoListenEnabled(!b1NfcReader.autoListenEnabled)
        syncB1NfcListenContext()
    }

    func openB1NfcPicker() {
        showB1NfcPicker = true
        b1NfcReader.startDiscovery()
    }

    func closeB1NfcPicker() {
        b1NfcReader.stopDiscovery()
        showB1NfcPicker = false
    }

    func connectB1Nfc(_ id: UUID) {
        b1NfcReader.setAutoListenEnabled(true)
        b1NfcReader.connect(deviceId: id)
        showB1NfcPicker = false
        syncB1NfcListenContext()
    }

    func disconnectB1Nfc(forget: Bool = false) {
        b1NfcReader.disconnect(forget: forget)
    }

    func stopB1NfcPolling() {
        b1NfcReader.setAutoListenEnabled(false)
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
        let cleanBadge = normalizedBadgeUid
        if !cleanBadge.isEmpty && !isBadgeFormatValid {
            showToast("名牌 UID 格式無效（須為 14 位十六進位 HEX）", isError: true)
            return
        }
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
            printerTarget: hostPrinterTarget,
            paymentRef: cleanRef,
            transferAccount: cleanRef
        )

        isSubmittingCheckout = true
        defer { isSubmittingCheckout = false }

        do {
            let res = try await api.checkout(req)
            markRequestSucceeded()
            guard res.ok, let order = res.order else {
                showToast(res.error ?? "結帳失敗", isError: true)
                return
            }
            var msg = "已完成 \(order.no)（\(POSFormat.currency(order.total))）"
            let hasWarn = !(res.printError ?? "").isEmpty || !(res.stubError ?? "").isEmpty
            if res.deduplicated == true {
                msg = "已還原先前結帳單 \(order.no)"
            } else if let perr = res.printError, !perr.isEmpty {
                msg += "，列印警告：\(perr)"
            } else if let serr = res.stubError, !serr.isEmpty {
                msg += "，存根聯警告：\(serr)"
            } else if res.stubAutoPrinted == true {
                msg += "，已分機印出收執聯＋存根聯"
            } else if !usesLocalBle, let fnote = res.failoverNote, !fnote.isEmpty {
                msg += fnote
            }
            showToast(msg, isError: hasWarn)
            clearCart()
            syncDataVersion &+= 1
            let localBle = usesLocalBle && res.deduplicated != true
            let wantLocalStub = localBle && info?.stub == true
            if localBle {
                let oid = order.id
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let ok = await self.printOrderViaLocalBle(id: oid, label: "收執聯")
                    if ok && wantLocalStub {
                        self.pendingStubOrder = order
                    }
                }
            }
            if res.stub == true {
                // Delay presenting stub sheet until any active mobile cart sheet finishes dismissing
                Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: 380_000_000)
                    self?.pendingStubOrder = order
                }
            }
            await refreshInfo()
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, errorCode) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else if errorCode == "OPERATOR_SELF_SCAN" || errorCode == "INVALID_NTAG_UID" {
                badgeUid = ""
                pendingBadgeError = msg
            } else if errorCode == "COUPON_NO_EFFECT" || errorCode == "COUPON_INVALID" {
                appliedCoupon = nil
                showToast(msg, isError: true)
            } else {
                showToast(msg, isError: true)
            }
        } catch {
            showToast("無法確認結帳結果（\(error.localizedDescription)），請先至「紀錄」確認是否已入帳；若未入帳可保持內容不變直接重試（不會重複扣款）", isError: true)
        }
    }

    private func handleActionError(_ error: Error) {
        if case POSAPIError.untrustedCertificate(let certInfo) = error {
            pendingCertPrompt = certInfo
        } else if case POSAPIError.httpError(_, let msg, let needPin, let needWebLogin, _) = error {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else {
                showToast(msg, isError: true)
            }
        } else {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func printOrder(id: Int64, label: String) async -> Bool {
        if usesLocalBle { return await printOrderViaLocalBle(id: id, label: label) }
        beginPrint(label)
        defer { endPrint() }
        do {
            let res = try await api.printOrder(id: id, label: label, printerTarget: printerTarget)
            markRequestSucceeded()
            if res.ok {
                showToast(res.message ?? "已送出列印")
                return true
            } else {
                showToast(res.error ?? "列印失敗", isError: true)
                return false
            }
        } catch {
            handleActionError(error)
            return false
        }
    }

    // MARK: - Orders

    func loadOrders(query: String = "") async {
        isLoadingOrders = true
        defer { isLoadingOrders = false }
        do {
            ordersResponse = try await api.fetchOrders(query: query)
            markRequestSucceeded()
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, errorCode) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else if errorCode == "OPERATOR_SELF_SCAN" || errorCode == "INVALID_NTAG_UID" {
                badgeUid = ""
                pendingBadgeError = msg
            } else if errorCode == "COUPON_NO_EFFECT" || errorCode == "COUPON_INVALID" {
                appliedCoupon = nil
                showToast(msg, isError: true)
            } else {
                showToast(msg, isError: true)
            }
        } catch {
            showToast(error.localizedDescription, isError: true)
        }
    }

    func voidOrder(id: Int64, reason: String, printReceipt: Bool) async -> Bool {
        do {
            let res = try await api.voidOrder(id: id, reason: reason, print: printReceipt && !usesLocalBle, printerTarget: hostPrinterTarget)
            markRequestSucceeded()
            if res.ok {
                showToast(res.message ?? "已作廢訂單")
                if printReceipt && usesLocalBle {
                    Task { @MainActor [weak self] in _ = await self?.printOrderViaLocalBle(id: id, label: "作廢單") }
                }
                syncDataVersion &+= 1
                await loadOrders()
                await refreshInfo()
                return true
            } else {
                showToast(res.error ?? "作廢失敗", isError: true)
                return false
            }
        } catch {
            handleActionError(error)
            return false
        }
    }

    // MARK: - Reports & Handover

    func loadReport(mode: String, shift: String, terminal: String) async {
        isLoadingReport = true
        defer { isLoadingReport = false }
        do {
            report = try await api.fetchReport(mode: mode, shift: shift, terminal: terminal)
            markRequestSucceeded()
        } catch POSAPIError.untrustedCertificate(let certInfo) {
            pendingCertPrompt = certInfo
        } catch let POSAPIError.httpError(_, msg, needPin, needWebLogin, errorCode) {
            if needPin || needWebLogin {
                handleSessionExpired(needPin: needPin, needWebLogin: needWebLogin)
            } else if errorCode == "OPERATOR_SELF_SCAN" || errorCode == "INVALID_NTAG_UID" {
                badgeUid = ""
                pendingBadgeError = msg
            } else if errorCode == "COUPON_NO_EFFECT" || errorCode == "COUPON_INVALID" {
                appliedCoupon = nil
                showToast(msg, isError: true)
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
            markRequestSucceeded()
            if res.ok {
                showToast("開攤零用金已更新為 \(POSFormat.currency(amount))")
                await refreshInfo()
            } else {
                showToast(res.error ?? "更新失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    func printReport(mode: String, shift: String, terminal: String, cashFloat: Int?, countedCash: Int?) async {
        guard !isPrintBusy else { return }
        beginPrint(mode == "all" ? "全場總報表" : "班別報表")
        defer { endPrint() }
        do {
            let res: PrintReportResponse
            if usesLocalBle {
                guard let r = await printReportViaLocalBle(mode: mode, shift: shift, terminal: terminal,
                                                           cashFloat: isAdmin ? cashFloat : nil, countedCash: countedCash) else { return }
                res = r
            } else {
                res = try await api.printReport(
                    mode: mode,
                    shift: shift,
                    terminal: terminal,
                    cashFloat: isAdmin ? cashFloat : nil,
                    countedCash: countedCash,
                    printerTarget: printerTarget
                )
            }
            markRequestSucceeded()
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
            handleActionError(error)
        }
    }

    func confirmHandover() async {
        pendingHandover = nil
        do {
            let res = try await api.handoverShift()
            markRequestSucceeded()
            if res.ok {
                if let updated = res.info {
                    applyInfo(updated)
                }
                syncDataVersion &+= 1
                showToast(res.message ?? "已完成交班")
            } else {
                showToast(res.error ?? "交班失敗", isError: true)
            }
        } catch {
            handleActionError(error)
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
            markRequestSucceeded()
            if res.ok {
                if let updated = res.info { applyInfo(updated) }
                showToast(res.message ?? "已更新庫存")
            } else {
                showToast(res.error ?? "補貨失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    func runTestPrint() async {
        if usesLocalBle {
            _ = await runLocalBleJob(label: "測試頁", copyLabel: "收執聯") { [api] z, head in try await api.fetchTestEscPos(z: z, head: head) }
            return
        }
        beginPrint("測試頁")
        defer { endPrint() }
        do {
            let res = try await api.testPrint(printerTarget: printerTarget)
            markRequestSucceeded()
            if res.ok {
                showToast(res.message ?? "已送出測試頁")
            } else {
                showToast(res.error ?? "測試列印失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    func runTestBeep() async {
        guard !isPrintBusy else { return }
        if usesLocalBle {
            let prev = localBleChain
            beginPrint("蜂鳴測試")
            let job = Task { @MainActor [weak self] () -> Bool in
                _ = await prev?.value
                guard let self else { return false }
                defer { self.endPrint() }
                guard await self.ensureLocalBleLink() else { return false }
                do {
                    try await self.b1NfcReader.testBeep()
                    self.showToast("已讓 \(self.b1NfcReader.connectedName ?? "B1") 響一聲（BLE 直連）")
                    return true
                } catch {
                    self.showToast(error.localizedDescription, isError: true)
                    return false
                }
            }
            localBleChain = job
            _ = await job.value
            return
        }
        do {
            let res = try await api.testBeep(printerTarget: printerTarget)
            markRequestSucceeded()
            if res.ok {
                showToast(res.message ?? "已送出蜂鳴")
            } else {
                showToast(res.error ?? "測試蜂鳴器失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    // MARK: - Local BLE direct printing (B1 receipt firmware)

    private var localBleChain: Task<Bool, Never>?

    func printOrderViaLocalBle(id: Int64, label: String) async -> Bool {
        await runLocalBleJob(label: label, copyLabel: label) { [api] z, head in
            try await api.fetchOrderEscPos(orderId: id, label: label, z: z, head: head)
        }
    }

    /// The copy label checkout prints; its head is kept pre-sent in the B1 between sales.
    private static let armedCopyLabel = "收執聯"

    /// Jobs run one after another (receipt, then stub) on the same BLE link that reads badges.
    private func runLocalBleJob(label: String, copyLabel: String,
                                fetch: @escaping B1BleNfcReader.EscPosFetch) async -> Bool {
        let prev = localBleChain
        beginPrint(label)
        let job = Task { @MainActor [weak self] () -> Bool in
            _ = await prev?.value
            guard let self else { return false }
            defer { self.endPrint() }
            self.printActivity = PrintActivity(label: label, fraction: nil)
            guard await self.ensureLocalBleLink() else { return false }
            let dev = self.b1NfcReader.connectedName ?? "B1"
            defer { self.scheduleHeadArm() }
            do {
                try await self.b1NfcReader.printEscPos(
                    label: copyLabel,
                    fetch: { [weak self] z, head in
                        let r = try await fetch(z, head)
                        self?.markRequestSucceeded()
                        return r
                    },
                    density: self.info?.printer?.density,
                    beep: self.info?.printer?.b1Beep ?? false
                )
                self.showToast("✓ 已由 \(dev) 印出\(label)（BLE 直連）")
                return true
            } catch let e as B1BlePrintError {
                self.showToast("\(label)列印失敗：\(e.localizedDescription)", isError: true)
                return false
            } catch {
                self.handleActionError(error)
                return false
            }
        }
        localBleChain = job
        return await job.value
    }

    /// Shift / total report on the local B1 over BLE: the host renders it into ≤ 600-row chunks, printed one by one.
    /// Returns nil when printing failed (a toast was shown).
    private func printReportViaLocalBle(mode: String, shift: String, terminal: String,
                                        cashFloat: Int?, countedCash: Int?) async -> PrintReportResponse? {
        let prev = localBleChain
        var result: PrintReportResponse?
        let job = Task { @MainActor [weak self] () -> Bool in
            _ = await prev?.value
            guard let self else { return false }
            self.printActivity = PrintActivity(label: mode == "all" ? "全場總報表" : "班別報表", fraction: nil)
            guard await self.ensureLocalBleLink() else { return false }
            defer { self.scheduleHeadArm() }
            do {
                let res = try await self.api.printReport(mode: mode, shift: shift, terminal: terminal, cashFloat: cashFloat,
                                                         countedCash: countedCash, escpos: true,
                                                         z: self.b1NfcReader.fastFirmware == true)
                self.markRequestSucceeded()
                guard res.ok else { result = res; return false }
                let chunks = (res.chunks ?? []).compactMap { Data(base64Encoded: $0) }
                guard !chunks.isEmpty, chunks.count == res.chunks?.count else {
                    self.showToast("主機版本過舊，無法以 BLE 直連列印報表", isError: true)
                    return false
                }
                try await self.b1NfcReader.printChunks(chunks, density: self.info?.printer?.density)
                result = res
                return true
            } catch let e as B1BlePrintError {
                self.showToast("報表列印失敗：\(e.localizedDescription)", isError: true)
                return false
            } catch {
                self.handleActionError(error)
                return false
            }
        }
        localBleChain = job
        _ = await job.value
        return result
    }

    private var headArmTask: Task<Void, Never>?

    /// Pre-sends the next receipt's head into the B1 (fast receipt firmware): after a print (retrying while the B1
    /// is still printing it) and whenever the BLE link comes up. Each attempt queues behind print jobs.
    func scheduleHeadArm() {
        guard usesLocalBle else { return }
        headArmTask?.cancel()
        headArmTask = Task { @MainActor [weak self] in
            for attempt in 0..<10 {
                try? await Task.sleep(nanoseconds: attempt == 0 ? 600_000_000 : 2_000_000_000)
                guard !Task.isCancelled, let self, self.usesLocalBle, self.b1NfcReader.isLinkReady else { return }
                let prev = self.localBleChain
                let job = Task { @MainActor [weak self] () -> Bool in
                    _ = await prev?.value
                    guard let self else { return true }
                    let label = Self.armedCopyLabel
                    let r = await self.b1NfcReader.armHead(label: label) { [api = self.api] in
                        try await api.fetchEscPosHead(label: label)
                    }
                    return r != .retryLater
                }
                self.localBleChain = job
                if await job.value { return }
            }
        }
    }

    /// Reconnects the saved B1 over BLE if needed (up to ~8 s).
    private func ensureLocalBleLink() async -> Bool {
        if b1NfcReader.isLinkReady { return true }
        guard b1NfcReader.quickActivateOrReconnect() else {
            showToast("尚未選擇 B1，請先於結帳頁「選擇 B1」以 BLE 連線", isError: true)
            return false
        }
        for _ in 0..<40 {
            try? await Task.sleep(nanoseconds: 200_000_000)
            if b1NfcReader.isLinkReady { return true }
        }
        showToast("無法以 BLE 連線 B1，請確認 B1 已開機且未被其他裝置連線", isError: true)
        return false
    }

    func updatePrinterB1Beep(_ enabled: Bool) async {
        do {
            let res = try await api.updatePrinterB1Beep(enabled)
            markRequestSucceeded()
            if res.ok {
                showToast(enabled ? "已開啟 B1 出單提示音" : "已關閉 B1 出單提示音")
                await refreshInfo()
            } else {
                showToast(res.error ?? "更新 B1 出單提示音失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    func updatePrinterDensity(_ density: Int) async {
        do {
            let res = try await api.updatePrinterDensity(density)
            markRequestSucceeded()
            if res.ok {
                showToast(res.message ?? "已更新列印濃度")
                await refreshInfo()
            } else {
                showToast(res.error ?? "更新列印濃度失敗", isError: true)
            }
        } catch {
            handleActionError(error)
        }
    }

    func saveAdminSettings(_ payload: AdminSettingsPayload) async -> Bool {
        do {
            let res = try await api.saveSettings(payload)
            markRequestSucceeded()
            if res.ok {
                if let updated = res.info { applyInfo(updated) }
                showToast(res.message ?? "已儲存全部設定")
                return true
            } else {
                showToast(res.error ?? "儲存設定失敗", isError: true)
                return false
            }
        } catch {
            handleActionError(error)
            return false
        }
    }

    func fetchAudits(limit: Int = 120) async -> [AuditLogEntry] {
        do {
            let res = try await api.fetchAudits(limit: limit)
            markRequestSucceeded()
            return res.audits ?? []
        } catch {
            handleActionError(error)
            return []
        }
    }

    func exportTempFile(path: String, filename: String) async -> URL? {
        do {
            let data = try await api.downloadRaw(path: path)
            markRequestSucceeded()
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(filename)
            try data.write(to: url, options: .atomic)
            return url
        } catch {
            handleActionError(error)
            return nil
        }
    }
}
