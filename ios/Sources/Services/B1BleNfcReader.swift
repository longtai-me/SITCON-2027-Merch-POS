import Foundation
import CoreBluetooth
import AudioToolbox
import UIKit

struct DiscoveredB1Device: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
}

/// Reads 7-byte ISO 14443-A (NTAG213/215/216) attendee badge UIDs via NIIMBOT B1's built-in NFC coil over BLE.
/// Supports continuous auto-listen while on Checkout, auto-reconnect to the last used B1, and lift-off debounce
/// so a badge left on the printer after checkout never accidentally fills the next attendee's order.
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

    /// Lift-off debounce (same rule as Android `B1Protocol.BadgeDebouncer`): B1 answers "no card" for every poll
    /// while it is printing, so a single empty reply is not a lift-off. The held UID is released only after
    /// `liftOffEmptyPolls` consecutive empty replies AND `minHoldSeconds` since the card was last seen.
    private static let liftOffEmptyPolls = 3
    private static let minHoldSeconds: TimeInterval = 10
    private var holdUidUntilLiftOff: String?
    private var holdSeenAt: Date = .distantPast
    private var emptyStreak = 0
    /// Pause emitting while checkout already has a valid badge or is not on checkout tab.
    private var shouldListenNow = false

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

    /// Require the previously scanned card to be lifted off B1 before it can trigger again.
    func markBadgeConsumed(_ uid: String?) {
        guard let u = uid, !u.isEmpty else { return }
        holdUidUntilLiftOff = u.uppercased()
        holdSeenAt = Date()
        emptyStreak = 0
    }

    func clearLiftOffHold() {
        holdUidUntilLiftOff = nil
        emptyStreak = 0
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
        stopPollingInternal()
        stopDiscovery()
        pendingAutoConnectId = nil
        holdUidUntilLiftOff = nil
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
        activePeripheral = p
        p.delegate = self
        c.connect(p, options: nil)
        onStateChanged?()
    }

    private func syncPollingState() {
        let ready = (activePeripheral?.state == .connected && txRxChar != nil)
        let wantPoll = ready && autoListenEnabled && shouldListenNow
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
                let uidLen = Int(pkt[4])
                if uidLen == 0 {
                    // Empty poll: card lifted, OR B1 is busy printing (firmware answers "no card" then too)
                    if holdUidUntilLiftOff != nil {
                        emptyStreak += 1
                        if emptyStreak >= Self.liftOffEmptyPolls
                            && Date().timeIntervalSince(holdSeenAt) >= Self.minHoldSeconds {
                            holdUidUntilLiftOff = nil
                            emptyStreak = 0
                        }
                    }
                    continue
                }
                emptyStreak = 0
                if uidLen == 7 && dlen >= 8 {
                    let uidBytes = pkt[5..<12]
                    let hex = uidBytes.map { String(format: "%02X", $0) }.joined()
                    if hex == holdUidUntilLiftOff {
                        holdSeenAt = Date()
                        continue
                    }
                    holdUidUntilLiftOff = hex
                    holdSeenAt = Date()
                    let devName = connectedName ?? "B1"
                    playSuccessFeedback()
                    shouldListenNow = false
                    stopPollingInternal()
                    onStateChanged?()
                    onUIDScanned?(hex, devName)
                    return
                } else if uidLen != 7 && dlen >= 1 + uidLen {
                    let key = "NON7_\(uidLen)"
                    if holdUidUntilLiftOff == key {
                        holdSeenAt = Date()
                    } else {
                        holdUidUntilLiftOff = key
                        holdSeenAt = Date()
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
                self.stopPollingInternal()
                self.stopDiscovery()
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
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        guard error == nil, let data = characteristic.value, !data.isEmpty else { return }
        let bytes = Array(data)
        Task { @MainActor [weak self] in
            guard let self, self.activePeripheral?.identifier == id else { return }
            self.rxBuffer.append(contentsOf: bytes)
            if self.rxBuffer.count > 256 {
                self.rxBuffer.removeFirst(self.rxBuffer.count - 128)
            }
            self.parseRxBuffer()
        }
    }
}
