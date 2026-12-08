import Foundation
import CoreBluetooth
import AudioToolbox
import UIKit

struct DiscoveredB1Device: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
}

enum B1BlePrintError: LocalizedError {
    case notConnected, busy, noReply, offline, paperOut, writeFailed(String)
    var errorDescription: String? {
        switch self {
        case .notConnected: return "B1 未以 BLE 連線，請先於結帳頁「選擇 B1」連線"
        case .busy: return "B1 正在列印上一張，請稍候"
        case .noReply: return "B1 沒有回應狀態查詢（請確認為支援 BLE 出單的新版 receipt 韌體）"
        case .offline: return "B1 未就緒：請確認已裝紙、上蓋已蓋好"
        case .paperOut: return "B1 缺紙，請裝入 58mm 感熱紙"
        case .writeFailed(let m): return "BLE 傳送失敗：\(m)"
        }
    }
}

/// Reads 7-byte ISO 14443-A (NTAG213/215/216) attendee badge UIDs via NIIMBOT B1's built-in NFC coil over BLE,
/// and (new receipt firmware) prints ESC/POS receipts over the same BLE link — one connection for both.
/// Supports continuous auto-listen while on Checkout and auto-reconnect to the last used B1.
@MainActor
final class B1BleNfcReader: NSObject {
    nonisolated static let serviceUUID = CBUUID(string: "E7810A71-73AE-499D-8C15-FAA9AEF0C3F2")
    private static let pollPacket = Data([0x55, 0x55, 0x1A, 0x01, 0x55, 0x4E, 0xAA, 0xAA])
    private static let savedIdKey = "b1_ble_nfc_uuid"
    private static let savedNameKey = "b1_ble_nfc_name"
    private static let autoListenKey = "b1_ble_nfc_auto_listen"

    private var central: CBCentralManager?
    private var peripheralsById: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var txRxChar: CBCharacteristic?
    private var rxBuffer: [UInt8] = []
    private var pollTimer: Timer?
    private var scanTimeoutTimer: Timer?
    private var pendingAutoConnectId: UUID?
    private var pendingStartScanAfterPowerOn = false
    private var lastAutoConnectAttempt: Date = .distantPast
    private var userInitiatedDisconnect = false

    /// Same rule as Android `B1Protocol.BadgeDebouncer`: a 7-byte attendee badge is filled in every time it is
    /// sensed (polling itself pauses while the badge field is filled); a non-badge card is announced once until
    /// an empty poll.
    private var warnedCardLen = 0
    /// Pause emitting while checkout already has a valid badge or is not on checkout tab.
    private var shouldListenNow = false

    /// BLE ESC/POS print in progress: badge polling pauses (B1 would answer "no card" anyway).
    private(set) var isPrinting = false
    private var writeWaiter: CheckedContinuation<Void, Error>?
    private var readyWaiter: CheckedContinuation<Void, Error>?
    private var pollResumeBlockUntil: Date = .distantPast
    private var pollResumeTask: Task<Void, Never>?
    /// Density already sent on this BLE connection (B1 keeps it until power-off); resent after reconnect.
    private var sentDensity: Int?
    private var statusWaiter: CheckedContinuation<UInt8?, Never>?
    /// B1 receipt firmware with `ESC h` head hold + `GS ( Z` compressed raster (nil = not probed on this link yet).
    private(set) var fastFirmware: Bool?
    /// Receipt head (logo / title / copy label) pre-sent and held in the B1 on this link.
    private var armedHead: (label: String, hash: String)?
    /// A head transfer broke off: whatever the B1 holds must be dropped before the next job.
    private var headMustDrop = false
    /// Fires once notifications are on (link usable): the store pre-sends the next receipt head.
    var onLinkReady: (() -> Void)?

    private(set) var isScanningDevices = false
    private(set) var isPollingBadge = false
    private(set) var connectedName: String?
    private(set) var discovered: [DiscoveredB1Device] = []
    private(set) var autoListenEnabled: Bool = true

    var onStateChanged: (() -> Void)?
    var onUIDScanned: ((String, String) -> Void)?
    var onStatusMessage: ((String, Bool) -> Void)?

    var savedDeviceName: String? {
        UserDefaults.standard.string(forKey: Self.savedNameKey)
    }

    var hasSavedDevice: Bool {
        UserDefaults.standard.string(forKey: Self.savedIdKey) != nil
    }

    override init() {
        if UserDefaults.standard.object(forKey: Self.autoListenKey) != nil {
            self.autoListenEnabled = UserDefaults.standard.bool(forKey: Self.autoListenKey)
        }
        super.init()
    }

    private func ensureCentral() -> CBCentralManager {
        if let c = central { return c }
        let c = CBCentralManager(delegate: self, queue: .main)
        central = c
        return c
    }

    func setAutoListenEnabled(_ enabled: Bool) {
        autoListenEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: Self.autoListenKey)
        syncPollingState()
        onStateChanged?()
    }

    /// Called by POSStore whenever checkout visibility, badge filled state, or app foreground state changes.
    func updateListenContext(active: Bool, currentBadgeEmpty: Bool) {
        shouldListenNow = active && currentBadgeEmpty
        if active && autoListenEnabled && activePeripheral == nil,
           let savedStr = UserDefaults.standard.string(forKey: Self.savedIdKey),
           let savedId = UUID(uuidString: savedStr) {
            let now = Date()
            if now.timeIntervalSince(lastAutoConnectAttempt) >= 8.0 {
                lastAutoConnectAttempt = now
                let c = ensureCentral()
                if c.state == .poweredOn {
                    connect(deviceId: savedId)
                } else {
                    pendingAutoConnectId = savedId
                }
            }
        }
        syncPollingState()
    }

    func clearLiftOffHold() {
        warnedCardLen = 0
    }

    func startDiscovery() {
        let c = ensureCentral()
        discovered = []
        peripheralsById.removeAll()
        if let p = activePeripheral, p.state == .connected {
            peripheralsById[p.identifier] = p
        }
        guard c.state == .poweredOn else {
            pendingStartScanAfterPowerOn = true
            if c.state == .unauthorized {
                onStatusMessage?("請至 iOS「設定 → 隱私權 → 藍牙」允許本 App 使用藍牙", true)
            } else if c.state == .poweredOff {
                onStatusMessage?("請先開啟藍牙", true)
            }
            onStateChanged?()
            return
        }
        pendingStartScanAfterPowerOn = false
        isScanningDevices = true
        // NIIMBOT B1 BLE advertisement only includes Flags + Local Name ("B1-..."), not the 128-bit GATT UUID.
        c.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        scanTimeoutTimer?.invalidate()
        let t = Timer(timeInterval: 12.0, repeats: false) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.stopDiscovery()
            }
        }
        RunLoop.main.add(t, forMode: .common)
        scanTimeoutTimer = t
        onStateChanged?()
    }

    func stopDiscovery() {
        scanTimeoutTimer?.invalidate()
        scanTimeoutTimer = nil
        pendingStartScanAfterPowerOn = false
        if isScanningDevices {
            central?.stopScan()
            isScanningDevices = false
            onStateChanged?()
        }
    }

    func connect(deviceId: UUID) {
        let c = ensureCentral()
        userInitiatedDisconnect = false
        stopDiscovery()
        if let existing = activePeripheral, existing.identifier == deviceId,
           (existing.state == .connected || existing.state == .connecting) {
            if existing.state == .connected && txRxChar != nil {
                syncPollingState()
            }
            return
        }
        if let existing = activePeripheral {
            failPrintWaiters(B1BlePrintError.notConnected)
            c.cancelPeripheralConnection(existing)
            activePeripheral = nil
            txRxChar = nil
            connectedName = nil
        }
        if let p = peripheralsById[deviceId] {
            connectPeripheral(p)
            return
        }
        let retrieved = c.retrievePeripherals(withIdentifiers: [deviceId])
        if let p = retrieved.first {
            peripheralsById[p.identifier] = p
            connectPeripheral(p)
        } else {
            pendingAutoConnectId = deviceId
            startDiscovery()
        }
    }

    /// One-tap trigger: enables auto-listen, clears lift-off hold, and reconnects saved B1 (returns false if none saved).
    @discardableResult
    func quickActivateOrReconnect() -> Bool {
        clearLiftOffHold()
        if !autoListenEnabled {
            setAutoListenEnabled(true)
        }
        if let p = activePeripheral, p.state == .connected, txRxChar != nil {
            shouldListenNow = true
            syncPollingState()
            return true
        }
        guard let savedStr = UserDefaults.standard.string(forKey: Self.savedIdKey),
              let savedId = UUID(uuidString: savedStr) else {
            return false
        }
        let c = ensureCentral()
        shouldListenNow = true
        if c.state == .poweredOn {
            connect(deviceId: savedId)
        } else {
            pendingAutoConnectId = savedId
            if c.state == .unauthorized {
                onStatusMessage?("請允許本 App 使用藍牙以連線 B1", true)
            } else if c.state == .poweredOff {
                onStatusMessage?("請先開啟藍牙", true)
            }
        }
        return true
    }

    func disconnect(forget: Bool = false) {
        userInitiatedDisconnect = true
        failPrintWaiters(B1BlePrintError.notConnected)
        stopPollingInternal()
        stopDiscovery()
        pendingAutoConnectId = nil
        warnedCardLen = 0
        if let p = activePeripheral {
            central?.cancelPeripheralConnection(p)
        }
        activePeripheral = nil
        txRxChar = nil
        connectedName = nil
        rxBuffer.removeAll()
        if forget {
            UserDefaults.standard.removeObject(forKey: Self.savedIdKey)
            UserDefaults.standard.removeObject(forKey: Self.savedNameKey)
        }
        onStateChanged?()
    }

    private func connectPeripheral(_ p: CBPeripheral) {
        let c = ensureCentral()
        sentDensity = nil
        fastFirmware = nil
        armedHead = nil
        headMustDrop = false
        rxBuffer.removeAll()
        activePeripheral = p
        p.delegate = self
        c.connect(p, options: nil)
        onStateChanged?()
    }

    var isLinkReady: Bool { activePeripheral?.state == .connected && txRxChar?.isNotifying == true }

    private func syncPollingState() {
        let ready = isLinkReady
        let cooledDown = Date() >= pollResumeBlockUntil
        let wantPoll = ready && autoListenEnabled && shouldListenNow && !isPrinting && cooledDown
        if wantPoll && !isPollingBadge {
            rxBuffer.removeAll()
            isPollingBadge = true
            onStateChanged?()
            sendPollOnce()
            let t = Timer(timeInterval: 0.42, repeats: true) { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.sendPollOnce()
                }
            }
            RunLoop.main.add(t, forMode: .common)
            pollTimer = t
        } else if !wantPoll && isPollingBadge {
            stopPollingInternal()
            onStateChanged?()
        }
    }

    /// After an aborted raster write on a still-open BLE link, pause 420 ms badge polling for 1.8 s so the B1
    /// crosses its 1.5 s STALE_STATE_MS timeout and drops back to ST_TEXT instead of eating poll packets as raster.
    private func delayPollAfterMidPrintAbort() {
        pollResumeBlockUntil = Date().addingTimeInterval(1.8)
        pollResumeTask?.cancel()
        pollResumeTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_850_000_000)
            guard !Task.isCancelled, let self else { return }
            self.syncPollingState()
        }
    }

    private func stopPollingInternal() {
        pollTimer?.invalidate()
        pollTimer = nil
        isPollingBadge = false
    }

    private func sendPollOnce() {
        guard isPollingBadge, let p = activePeripheral, p.state == .connected, let ch = txRxChar else {
            stopPollingInternal()
            onStateChanged?()
            return
        }
        let writeType: CBCharacteristicWriteType = ch.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
        p.writeValue(Self.pollPacket, for: ch, type: writeType)
    }

    // MARK: - BLE ESC/POS printing (B1 receipt firmware routes BLE writes into its ESC/POS engine)

    /// The B1 has no BLE flow control above the link layer: after about this many bytes (always at a raster band
    /// boundary) wait for a `DLE EOT 1` reply. Hardware-tested 2026-12-07: 20 KB receipt in 2.0 s, no loss.
    nonisolated static let ackEveryBytes = 4096

    /// `fetch(z, head)`: host ESC/POS for this receipt — `z` asks for `GS ( Z` compressed bands, `head` is the hash
    /// of the head the B1 holds; the host answers with only the body when that head matches (`isBody`), and splits
    /// very long receipts (> 600 rows) into multiple chunks so the B1 never hits its 720-row early-start threshold.
    typealias EscPosFetch = (_ z: Bool, _ head: String?) async throws -> (chunks: [Data], isBody: Bool)

    /// Prints a 58 mm raster ESC/POS job (from NB55 `/api/order/escpos`, 24-row bands, blank runs as ESC J).
    /// Data goes out as write-without-response; pacing is by `DLE EOT 1` replies every ~4 KB.
    /// With the fast receipt firmware the head was pre-sent (`armHead`) and only the compressed body crosses BLE.
    func printEscPos(label: String, fetch: @escaping EscPosFetch, density: Int?, beep: Bool) async throws {
        guard !isPrinting else { throw B1BlePrintError.busy }
        guard isLinkReady else { throw B1BlePrintError.notConnected }
        isPrinting = true
        stopPollingInternal()
        onStateChanged?()
        defer {
            isPrinting = false
            syncPollingState()
            onStateChanged?()
        }
        let armed = armedHead?.label == label ? armedHead : nil
        let askZ = fastFirmware == true
        // The host renders while the B1 answers: fetch in parallel with the status / head queries.
        let fetchTask = Task { @MainActor in try await fetch(askZ, armed?.hash) }
        defer { fetchTask.cancel() }
        // One status query only (a late badge-poll reply is ≥ 7 bytes, so it can't be mistaken for it).
        // The B1 reports "offline" (bit 3) for no paper and for an open lid alike; DLE EOT 4 misses no-paper.
        guard let s1 = await queryStatus(1, timeout: 1.5) else { throw B1BlePrintError.noReply }
        if (s1 & 0x93) == 0x12 && (s1 & 0x08) != 0 { throw B1BlePrintError.offline }
        var held = false
        if armedHead != nil || headMustDrop || fastFirmware == nil {
            // ESC h 2: '1' = the head is still held. Older firmware ignores it (no reply) -> plain path for good.
            let r = await queryReply(Data([0x1B, 0x68, 0x02]), timeout: 0.8)
            fastFirmware = r != nil
            held = r == 0x31
        }
        let wasArmed = armedHead != nil
        var chunks: [Data]
        var isBody: Bool
        do {
            (chunks, isBody) = try await fetchTask.value
            if (isBody && !(held && armed != nil)) || (askZ && fastFirmware != true) {
                (chunks, isBody) = try await fetch(fastFirmware == true, nil)   // head lost / old firmware: whole receipt
            }
        } catch {
            if held || wasArmed { headMustDrop = true }
            throw error
        }
        armedHead = nil
        if held && !isBody || headMustDrop || (wasArmed && !held && fastFirmware == true) {
            _ = await queryReply(Data([0x1B, 0x68, 0x00]), timeout: 1.0)  // drop a head we will not use
            headMustDrop = false
        }
        if let d = density, sentDensity != d {
            let v = UInt8(max(1, min(5, d)))
            try await writeAll(Data([0x55, 0x55, 0x21, 0x01, v, 0x21 ^ 0x01 ^ v, 0xAA, 0xAA]))
            try? await Task.sleep(nanoseconds: 150_000_000) // stock handler must apply it before the job starts
            sentDensity = d
        }
        let total = max(1, chunks.reduce(0) { $0 + $1.count })
        var before = 0
        var sentContBackfeed = false
        do {
            for (i, chunk) in chunks.enumerated() {
                if i > 0 {
                    try await waitUntilIdle(afterRows: chunks[i - 1].count / 16)
                    if fastFirmware == true {
                        _ = await queryReply(Data([0x1B, 0x68, Self.contBackfeedDots]), timeout: 1.0)
                        sentContBackfeed = true
                    }
                }
                let base = before
                try await sendPaced(chunk) { [weak self] done in self?.onPrintProgress?(Double(base + done) / Double(total)) }
                before += chunk.count
            }
            // Do NOT send ESC h 0 right after the last chunk: the motor may not have entered state 2 to read cont_extra yet.
            // New firmware (dde18ea3) consumes cont_extra once; setting headMustDrop cleans up older firmware (c48e19dc) on the next idle op.
            if sentContBackfeed && fastFirmware == true { headMustDrop = true }
        } catch {
            if sentContBackfeed && fastFirmware == true { headMustDrop = true }
            if isLinkReady { delayPollAfterMidPrintAbort() }
            throw error
        }
        if beep {
            try await writeAll(Data([0x1B, 0x42, 0x01, 0x01]))
            _ = await queryStatus(1, timeout: 2.0)
        }
    }

    /// Sends raster segments, waiting for a `DLE EOT 1` reply about every 4 KB and after the last one.
    /// Print transfer progress 0...1 (bytes confirmed by the B1), for the app's progress bar.
    var onPrintProgress: ((Double) -> Void)?

    /// `progress(done)`: bytes of `payload` the B1 has acknowledged so far.
    private func sendPaced(_ payload: Data, progress: ((Int) -> Void)? = nil) async throws {
        let segs = Self.splitEscPosSegments(payload)
        var sinceAck = 0
        var sent = 0
        for (i, seg) in segs.enumerated() {
            try await writeAll(seg, fast: true)
            sinceAck += seg.count
            sent += seg.count
            if sinceAck >= Self.ackEveryBytes || i == segs.count - 1 {
                sinceAck = 0
                guard let st = await queryStatus(1, timeout: 6.0) else { throw B1BlePrintError.noReply }
                if (st & 0x93) == 0x12 && (st & 0x08) != 0 { throw B1BlePrintError.offline }
                progress?(sent)
            }
        }
    }

    /// Prints a long document (shift report) as several jobs, each ≤ 600 rows so the B1 never starts printing before
    /// a job is complete (it would reprint it). The next chunk goes out only once the B1 is idle again.
    func printChunks(_ chunks: [Data], density: Int?) async throws {
        guard !isPrinting else { throw B1BlePrintError.busy }
        guard isLinkReady else { throw B1BlePrintError.notConnected }
        isPrinting = true
        stopPollingInternal()
        onStateChanged?()
        defer {
            isPrinting = false
            syncPollingState()
            onStateChanged?()
        }
        guard let s1 = await queryStatus(1, timeout: 1.5) else { throw B1BlePrintError.noReply }
        if (s1 & 0x93) == 0x12 && (s1 & 0x08) != 0 { throw B1BlePrintError.offline }
        if armedHead != nil || headMustDrop || fastFirmware != false {
            // A held receipt head must not end up on top of the report. Older firmware never answers ESC h.
            let r = await queryReply(Data([0x1B, 0x68, 0x00]), timeout: 0.8)
            fastFirmware = r != nil
            armedHead = nil
            headMustDrop = false
        }
        if let d = density, sentDensity != d {
            let v = UInt8(max(1, min(5, d)))
            try await writeAll(Data([0x55, 0x55, 0x21, 0x01, v, 0x21 ^ 0x01 ^ v, 0xAA, 0xAA]))
            try? await Task.sleep(nanoseconds: 150_000_000)
            sentDensity = d
        }
        let total = max(1, chunks.reduce(0) { $0 + $1.count })
        var before = 0
        var sentContBackfeed = false
        do {
            for (i, chunk) in chunks.enumerated() {
                if i > 0 {
                    try await waitUntilIdle(afterRows: chunks[i - 1].count / 16)
                    // Continuation (firmware ≥ report-chunk build): backfeed over the gap the last chunk's tear feed left.
                    // Older fast firmware just answers '0'.
                    if fastFirmware == true {
                        _ = await queryReply(Data([0x1B, 0x68, Self.contBackfeedDots]), timeout: 1.0)
                        sentContBackfeed = true
                    }
                }
                let base = before
                try await sendPaced(chunk) { [weak self] done in self?.onPrintProgress?(Double(base + done) / Double(total)) }
                before += chunk.count
            }
            // Do NOT send ESC h 0 right after the last chunk: the motor may not have entered state 2 to read cont_extra yet.
            // New firmware (dde18ea3) consumes cont_extra once; setting headMustDrop cleans up older firmware (c48e19dc) on the next idle op.
            if sentContBackfeed && fastFirmware == true { headMustDrop = true }
        } catch {
            if sentContBackfeed && fastFirmware == true { headMustDrop = true }
            if isLinkReady { delayPollAfterMidPrintAbort() }
            throw error
        }
    }

    /// Backfeed (dots, 8/mm) before a continued report chunk. The previous chunk ends 12.7 mm (head → tear bar)
    /// + 2 mm tail past the head; a normal job backfeeds 24 dots (9.7 mm top margin). Measured: 88 left ~3.7 mm; 118 aims at 0 (88 + 3.7 mm × 8).
    static let contBackfeedDots: UInt8 = 118

    /// Waits until the B1 has finished printing. Fast firmware: `ESC h 1` is accepted only by an idle B1 (then
    /// released with `ESC h 0`). Older firmware: a time estimate.
    private func waitUntilIdle(afterRows rows: Int) async throws {
        guard fastFirmware == true else {
            try? await Task.sleep(nanoseconds: UInt64(2_500_000_000 + rows * 4_000_000))
            return
        }
        let deadline = Date().addingTimeInterval(60)
        while Date() < deadline {
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard isLinkReady else { throw B1BlePrintError.notConnected }
            if await queryReply(Data([0x1B, 0x68, 0x01]), timeout: 1.0) == 0x31 {
                _ = await queryReply(Data([0x1B, 0x68, 0x00]), timeout: 1.0)
                return
            }
        }
        throw B1BlePrintError.noReply
    }

    enum HeadArmResult { case armed, retryLater, unavailable }

    /// Pre-sends the fixed top of the next receipt (`ESC h 1` + head bands); the B1 holds it, unprinted, until the
    /// body and cut arrive or the link drops. `retryLater`: the B1 is still printing. `unavailable`: old firmware,
    /// or the host has no separable head (test watermark).
    func armHead(label: String, fetchHead: @escaping () async throws -> (data: Data, hash: String)?) async -> HeadArmResult {
        guard !isPrinting, isLinkReady else { return .retryLater }
        if fastFirmware == false { return .unavailable }
        if let a = armedHead, a.label == label, !headMustDrop { return .armed }
        isPrinting = true
        stopPollingInternal()
        defer {
            isPrinting = false
            syncPollingState()
            onStateChanged?()
        }
        if armedHead != nil || headMustDrop {
            armedHead = nil
            guard await queryReply(Data([0x1B, 0x68, 0x00]), timeout: 1.0) != nil else { return .retryLater }
            headMustDrop = false
        }
        // Arm first (one round trip): while the B1 is still printing it answers '0' and nothing is fetched.
        guard let r = await queryReply(Data([0x1B, 0x68, 0x01]), timeout: 1.0) else {
            fastFirmware = false
            return .unavailable
        }
        fastFirmware = true
        guard r == 0x31 else { return .retryLater }
        guard let head = try? await fetchHead() else {
            _ = await queryReply(Data([0x1B, 0x68, 0x00]), timeout: 1.0)   // armed, nothing to hold: release
            return .unavailable
        }
        do {
            try await sendPaced(head.data)
            armedHead = (label, head.hash)
            return .armed
        } catch {
            headMustDrop = true
            if isLinkReady { delayPollAfterMidPrintAbort() }
            return .retryLater
        }
    }

    /// Beep once without printing (ESC B 1 1).
    func testBeep() async throws {
        guard !isPrinting else { throw B1BlePrintError.busy }
        guard isLinkReady else { throw B1BlePrintError.notConnected }
        isPrinting = true
        stopPollingInternal()
        defer { isPrinting = false; syncPollingState(); onStateChanged?() }
        try await writeAll(Data([0x1B, 0x42, 0x01, 0x01]))
        guard await queryStatus(1, timeout: 2.0) != nil else { throw B1BlePrintError.noReply }
    }

    /// Splits a host raster job at `GS v 0` band boundaries (a DLE EOT inside image data would be printed as dots).
    nonisolated static func splitEscPosSegments(_ d: Data) -> [Data] {
        let b = [UInt8](d)
        var out: [Data] = []
        var start = 0, i = 0
        while i < b.count {
            if i + 5 <= b.count && b[i] == 0x1D && b[i + 1] == 0x28 && b[i + 2] == 0x5A {   // GS ( Z pL pH data
                let end = min(b.count, i + 5 + (Int(b[i + 3]) | (Int(b[i + 4]) << 8)))
                out.append(Data(b[start..<end]))
                start = end
                i = end
            } else if i + 8 <= b.count && b[i] == 0x1D && b[i + 1] == 0x76 && b[i + 2] == 0x30 {
                let w = Int(b[i + 4]) | (Int(b[i + 5]) << 8)
                let h = Int(b[i + 6]) | (Int(b[i + 7]) << 8)
                let end = min(b.count, i + 8 + w * h)
                out.append(Data(b[start..<end]))
                start = end
                i = end
            } else {
                i += 1
            }
        }
        if start < b.count { out.append(Data(b[start..<b.count])) }
        return out
    }

    private func writeAll(_ data: Data, fast: Bool = false) async throws {
        guard let p = activePeripheral, p.state == .connected, let ch = txRxChar else { throw B1BlePrintError.notConnected }
        let useFast = fast && ch.properties.contains(.writeWithoutResponse)
        let chunk = max(20, min(useFast ? 244 : 180, p.maximumWriteValueLength(for: .withoutResponse)))
        var off = 0
        while off < data.count {
            guard p.state == .connected else { throw B1BlePrintError.notConnected }
            let n = min(chunk, data.count - off)
            let part = data.subdata(in: off..<(off + n))
            if useFast {
                // Never drop a packet: wait until CoreBluetooth can take another write-without-response (bounded timeout).
                while !p.canSendWriteWithoutResponse {
                    guard p.state == .connected else { throw B1BlePrintError.notConnected }
                    let timer = Task { @MainActor [weak self] in
                        try? await Task.sleep(nanoseconds: 6_000_000_000)
                        guard !Task.isCancelled, let self, let w = self.readyWaiter else { return }
                        self.readyWaiter = nil
                        w.resume(throwing: B1BlePrintError.noReply)
                    }
                    defer { timer.cancel() }
                    try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                        readyWaiter = c
                    }
                }
                p.writeValue(part, for: ch, type: .withoutResponse)
            } else {
                let timer = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: 6_000_000_000)
                    guard !Task.isCancelled, let self, let w = self.writeWaiter else { return }
                    self.writeWaiter = nil
                    w.resume(throwing: B1BlePrintError.noReply)
                }
                defer { timer.cancel() }
                try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                    writeWaiter = c
                    p.writeValue(part, for: ch, type: .withResponse)
                }
            }
            off += n
        }
    }

    private func queryStatus(_ n: UInt8, timeout: TimeInterval) async -> UInt8? {
        await queryReply(Data([0x10, 0x04, n]), timeout: timeout)
    }

    /// Writes a command that the B1 answers with one byte (DLE EOT n, ESC h n) and waits for that byte.
    private func queryReply(_ cmd: Data, timeout: TimeInterval) async -> UInt8? {
        guard let p = activePeripheral, p.state == .connected, let ch = txRxChar else { return nil }
        statusWaiter?.resume(returning: nil)
        statusWaiter = nil
        let timer = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
            guard !Task.isCancelled, let self, let w = self.statusWaiter else { return }
            self.statusWaiter = nil
            w.resume(returning: nil)
        }
        defer { timer.cancel() }
        return await withCheckedContinuation { (c: CheckedContinuation<UInt8?, Never>) in
            statusWaiter = c
            p.writeValue(cmd, for: ch, type: .withResponse)
        }
    }

    private func failPrintWaiters(_ err: Error) {
        sentDensity = nil
        fastFirmware = nil      // B1 drops a held head when the link goes; re-probe on the next link
        armedHead = nil
        headMustDrop = false
        writeWaiter?.resume(throwing: err)
        writeWaiter = nil
        readyWaiter?.resume(throwing: err)
        readyWaiter = nil
        statusWaiter?.resume(returning: nil)
        statusWaiter = nil
    }

    private func playSuccessFeedback() {
        let gen = UINotificationFeedbackGenerator()
        gen.prepare()
        gen.notificationOccurred(.success)
        AudioServicesPlaySystemSound(1057)
    }

    private func parseRxBuffer() {
        while true {
            var head = -1
            if rxBuffer.count >= 2 {
                for i in 0..<(rxBuffer.count - 1) {
                    if rxBuffer[i] == 0x55 && rxBuffer[i + 1] == 0x55 {
                        head = i
                        break
                    }
                }
            }
            if head < 0 {
                if rxBuffer.count > 1 {
                    rxBuffer = [rxBuffer[rxBuffer.count - 1]]
                }
                return
            }
            if head > 0 {
                rxBuffer.removeFirst(head)
            }
            guard rxBuffer.count >= 7 else { return }
            let cmd = rxBuffer[2]
            let dlen = Int(rxBuffer[3])
            let total = 2 + 1 + 1 + dlen + 1 + 2
            // Stray extra 0x55 (B1 never uses 0x55 as a command) or oversized length: resync by ONE byte
            if cmd == 0x55 || total > 128 {
                rxBuffer.removeFirst(1)
                continue
            }
            guard rxBuffer.count >= total else { return }
            let pkt = Array(rxBuffer.prefix(total))
            if pkt[total - 2] != 0xAA || pkt[total - 1] != 0xAA {
                rxBuffer.removeFirst(1)
                continue
            }
            rxBuffer.removeFirst(total)

            var cs: UInt8 = cmd ^ UInt8(dlen)
            for i in 0..<dlen { cs ^= pkt[4 + i] }
            guard cs == pkt[4 + dlen] else { continue }

            if cmd == 0x1B && dlen >= 1 {
                guard isPollingBadge else { continue }
                let uidLen = Int(pkt[4])
                if uidLen == 0 {
                    warnedCardLen = 0
                    continue
                }
                if uidLen == 7 && dlen >= 8 {
                    warnedCardLen = 0
                    let uidBytes = pkt[5..<12]
                    let hex = uidBytes.map { String(format: "%02X", $0) }.joined()
                    let devName = connectedName ?? "B1"
                    playSuccessFeedback()
                    shouldListenNow = false
                    stopPollingInternal()
                    onStateChanged?()
                    onUIDScanned?(hex, devName)
                    return
                } else if uidLen != 7 && dlen >= 1 + uidLen {
                    if warnedCardLen != uidLen {
                        warnedCardLen = uidLen
                        onStatusMessage?("偵測到 \(uidLen)-byte 卡片，請改刷 SITCON 7-byte 會眾名牌", true)
                    }
                }
            }
        }
    }
}

extension B1BleNfcReader: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let state = central.state
        Task { @MainActor [weak self] in
            guard let self else { return }
            if state == .poweredOn {
                if let autoId = self.pendingAutoConnectId {
                    self.pendingAutoConnectId = nil
                    self.connect(deviceId: autoId)
                } else if self.pendingStartScanAfterPowerOn {
                    self.startDiscovery()
                }
            } else {
                self.failPrintWaiters(B1BlePrintError.notConnected)
                self.stopPollingInternal()
                self.stopDiscovery()
                self.activePeripheral = nil
                self.txRxChar = nil
                self.connectedName = nil
                self.onStateChanged?()
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let localName = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name ?? ""
        let advServices = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let hasB1Service = advServices.contains(Self.serviceUUID)
        let hasB1Name = localName.uppercased().hasPrefix("B1")
        guard hasB1Service || hasB1Name else { return }
        let name = localName.isEmpty ? "NIIMBOT B1" : localName
        let rssiVal = RSSI.intValue
        let id = peripheral.identifier
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.peripheralsById[id] = peripheral
            let item = DiscoveredB1Device(id: id, name: name, rssi: rssiVal)
            if let idx = self.discovered.firstIndex(where: { $0.id == id }) {
                self.discovered[idx] = item
            } else {
                self.discovered.append(item)
                self.discovered.sort { $0.rssi > $1.rssi }
            }
            if self.pendingAutoConnectId == id {
                self.pendingAutoConnectId = nil
                self.connect(deviceId: id)
            }
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let id = peripheral.identifier
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard self.activePeripheral?.identifier == id else {
                central.cancelPeripheralConnection(peripheral)
                return
            }
            peripheral.discoverServices([Self.serviceUUID])
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let id = peripheral.identifier
        let msg = error?.localizedDescription ?? "連線失敗"
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            self.activePeripheral = nil
            self.txRxChar = nil
            self.connectedName = nil
            self.onStatusMessage?("無法連線 B1：\(msg)", true)
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        let id = peripheral.identifier
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard self.activePeripheral?.identifier == id else { return }
            self.failPrintWaiters(B1BlePrintError.notConnected)
            self.stopPollingInternal()
            self.activePeripheral = nil
            self.txRxChar = nil
            self.connectedName = nil
            self.onStateChanged?()
            // Unexpected disconnect while actively listening: attempt gentle delayed reconnect
            if !self.userInitiatedDisconnect && self.autoListenEnabled && self.shouldListenNow {
                Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: 3_000_000_000)
                    guard let self, !self.userInitiatedDisconnect,
                          self.autoListenEnabled, self.shouldListenNow,
                          self.activePeripheral == nil else { return }
                    self.connect(deviceId: id)
                }
            }
        }
    }
}

extension B1BleNfcReader: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let id = peripheral.identifier
        let targetService = error == nil ? peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) : nil
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            guard let svc = targetService else {
                self.onStatusMessage?("此藍牙裝置不是 NIIMBOT B1", true)
                self.disconnect(forget: false)
                return
            }
            peripheral.discoverCharacteristics(nil, for: svc)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let id = peripheral.identifier
        let name = peripheral.name ?? "NIIMBOT B1"
        let targetChar = error == nil ? service.characteristics?.first(where: {
            $0.properties.contains(.notify) && ($0.properties.contains(.writeWithoutResponse) || $0.properties.contains(.write))
        }) : nil
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            guard let ch = targetChar else {
                self.onStatusMessage?("找不到 B1 通訊特徵值", true)
                self.disconnect(forget: false)
                return
            }
            peripheral.setNotifyValue(true, for: ch)
            self.txRxChar = ch
            self.connectedName = name
            UserDefaults.standard.set(id.uuidString, forKey: Self.savedIdKey)
            UserDefaults.standard.set(name, forKey: Self.savedNameKey)
            self.onStateChanged?()
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        guard error == nil, characteristic.isNotifying else { return }
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            self.syncPollingState()
            self.onStateChanged?()
            self.onLinkReady?()
        }
    }

    nonisolated func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        let id = peripheral.identifier
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id, let w = self.readyWaiter else { return }
            self.readyWaiter = nil
            w.resume()
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        let msg = error?.localizedDescription
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id, let w = self.writeWaiter else { return }
            self.writeWaiter = nil
            if let msg { w.resume(throwing: B1BlePrintError.writeFailed(msg)) } else { w.resume() }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        guard error == nil, let data = characteristic.value, !data.isEmpty else { return }
        let bytes = Array(data)
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            // ESC/POS real-time status reply: a single byte notification (native replies start with 55 55).
            if bytes.count == 1, let w = self.statusWaiter {
                self.statusWaiter = nil
                w.resume(returning: bytes[0])
                return
            }
            self.rxBuffer.append(contentsOf: bytes)
            if self.rxBuffer.count > 256 {
                self.rxBuffer.removeFirst(self.rxBuffer.count - 128)
            }
            self.parseRxBuffer()
        }
    }
}
