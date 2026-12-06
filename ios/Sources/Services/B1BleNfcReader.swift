import Foundation
import CoreBluetooth

struct DiscoveredB1Device: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
}

/// Reads 7-byte ISO 14443-A (NTAG213/215/216) attendee badge UIDs via NIIMBOT B1's built-in NFC coil over BLE.
/// Uses CoreBluetooth (works on free Personal Apple IDs on both iPhone and iPad — no paid CoreNFC entitlement needed).
@MainActor
final class B1BleNfcReader: NSObject {
    nonisolated static let serviceUUID = CBUUID(string: "E7810A71-73AE-499D-8C15-FAA9AEF0C3F2")
    private static let pollPacket = Data([0x55, 0x55, 0x1A, 0x01, 0x55, 0x4E, 0xAA, 0xAA])
    private static let savedIdKey = "b1_ble_nfc_uuid"
    private static let savedNameKey = "b1_ble_nfc_name"

    private var central: CBCentralManager!
    private var peripheralsById: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var txRxChar: CBCharacteristic?
    private var rxBuffer = Data()
    private var pollTimer: Timer?
    private var pollDeadline: Date?
    private var pendingAutoConnectId: UUID?
    private var pendingStartScanAfterPowerOn = false
    private var pendingStartPollAfterConnect = false

    private(set) var isScanningDevices = false
    private(set) var isPollingBadge = false
    private(set) var connectedName: String?
    private(set) var discovered: [DiscoveredB1Device] = []

    var onStateChanged: (() -> Void)?
    var onUIDScanned: ((String, String) -> Void)?
    var onStatusMessage: ((String, Bool) -> Void)?

    var savedDeviceName: String? {
        UserDefaults.standard.string(forKey: Self.savedNameKey)
    }

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main)
    }

    func startDiscovery() {
        discovered = []
        peripheralsById.removeAll()
        if let p = activePeripheral, p.state == .connected {
            peripheralsById[p.identifier] = p
        }
        guard central.state == .poweredOn else {
            pendingStartScanAfterPowerOn = true
            if central.state == .unauthorized {
                onStatusMessage?("請至 iOS「設定 → 隱私權 → 藍牙」允許本 App 使用藍牙", true)
            } else if central.state == .poweredOff {
                onStatusMessage?("請先開啟藍牙", true)
            }
            onStateChanged?()
            return
        }
        pendingStartScanAfterPowerOn = false
        isScanningDevices = true
        // NOTE: NIIMBOT B1 BLE advertisement only includes Flags + Local Name ("B1-..."),
        // NOT the 128-bit GATT service UUID, so we scan with withServices: nil and filter by name/UUID.
        central.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        onStateChanged?()
    }

    func stopDiscovery() {
        if isScanningDevices {
            central.stopScan()
            isScanningDevices = false
            onStateChanged?()
        }
    }

    func connect(deviceId: UUID, autoPoll: Bool = true) {
        stopDiscovery()
        pendingStartPollAfterConnect = autoPoll
        if let existing = activePeripheral, existing.identifier == deviceId, existing.state == .connected, txRxChar != nil {
            if autoPoll { startPollingBadge() }
            return
        }
        if let existing = activePeripheral {
            central.cancelPeripheralConnection(existing)
            activePeripheral = nil
            txRxChar = nil
            connectedName = nil
        }
        if let p = peripheralsById[deviceId] {
            connectPeripheral(p)
            return
        }
        let retrieved = central.retrievePeripherals(withIdentifiers: [deviceId])
        if let p = retrieved.first {
            peripheralsById[p.identifier] = p
            connectPeripheral(p)
        } else {
            pendingAutoConnectId = deviceId
            startDiscovery()
        }
    }

    /// Tries to reconnect to the last used B1 and start polling; returns false if no saved B1 exists.
    @discardableResult
    func quickPollOrReconnect() -> Bool {
        if isPollingBadge {
            stopPollingBadge()
            return true
        }
        if let p = activePeripheral, p.state == .connected, txRxChar != nil {
            startPollingBadge()
            return true
        }
        guard let savedStr = UserDefaults.standard.string(forKey: Self.savedIdKey),
              let savedId = UUID(uuidString: savedStr) else {
            return false
        }
        guard central.state == .poweredOn else {
            pendingAutoConnectId = savedId
            pendingStartPollAfterConnect = true
            if central.state == .unauthorized {
                onStatusMessage?("請允許本 App 使用藍牙以連線 B1", true)
            } else if central.state == .poweredOff {
                onStatusMessage?("請先開啟藍牙", true)
            }
            return true
        }
        connect(deviceId: savedId, autoPoll: true)
        return true
    }

    func disconnect(forget: Bool = false) {
        stopPollingBadge()
        stopDiscovery()
        pendingAutoConnectId = nil
        pendingStartPollAfterConnect = false
        if let p = activePeripheral {
            central.cancelPeripheralConnection(p)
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

    func startPollingBadge(timeoutSeconds: TimeInterval = 15) {
        guard let p = activePeripheral, p.state == .connected, txRxChar != nil else {
            onStatusMessage?("尚未連線 B1 感應器", true)
            return
        }
        stopPollingBadge()
        rxBuffer.removeAll()
        isPollingBadge = true
        pollDeadline = Date().addingTimeInterval(timeoutSeconds)
        onStateChanged?()
        sendPollOnce()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.onPollTick()
            }
        }
    }

    func stopPollingBadge() {
        pollTimer?.invalidate()
        pollTimer = nil
        pollDeadline = nil
        if isPollingBadge {
            isPollingBadge = false
            onStateChanged?()
        }
    }

    private func connectPeripheral(_ p: CBPeripheral) {
        activePeripheral = p
        p.delegate = self
        central.connect(p, options: nil)
        onStateChanged?()
    }

    private func onPollTick() {
        guard isPollingBadge else { return }
        if let dl = pollDeadline, Date() > dl {
            stopPollingBadge()
            onStatusMessage?("B1 感應逾時，請再按一次「B1 感應」並將名牌貼近感應區", false)
            return
        }
        sendPollOnce()
    }

    private func sendPollOnce() {
        guard let p = activePeripheral, p.state == .connected, let ch = txRxChar else {
            stopPollingBadge()
            return
        }
        let writeType: CBCharacteristicWriteType = ch.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
        p.writeValue(Self.pollPacket, for: ch, type: writeType)
    }

    private func parseRxBuffer() {
        while true {
            guard let headRange = rxBuffer.range(of: Data([0x55, 0x55])) else {
                if rxBuffer.count > 1 { rxBuffer = rxBuffer.suffix(1) }
                return
            }
            if headRange.lowerBound > rxBuffer.startIndex {
                rxBuffer.removeSubrange(rxBuffer.startIndex..<headRange.lowerBound)
            }
            guard rxBuffer.count >= 7 else { return }
            let cmd = rxBuffer[2]
            let dlen = Int(rxBuffer[3])
            let total = 2 + 1 + 1 + dlen + 1 + 2
            guard rxBuffer.count >= total else { return }
            let pkt = rxBuffer.prefix(total)
            if pkt[total - 2] != 0xAA || pkt[total - 1] != 0xAA {
                rxBuffer.removeFirst(2)
                continue
            }
            rxBuffer.removeFirst(total)

            // Verify XOR checksum over cmd, dlen, payload
            var cs: UInt8 = cmd ^ UInt8(dlen)
            for i in 0..<dlen { cs ^= pkt[4 + i] }
            guard cs == pkt[4 + dlen] else { continue }

            if cmd == 0x1B && dlen >= 2 {
                let uidLen = Int(pkt[4])
                if uidLen == 7 && dlen >= 8 {
                    let uidBytes = pkt[5..<12]
                    let hex = uidBytes.map { String(format: "%02X", $0) }.joined()
                    let devName = connectedName ?? "B1"
                    stopPollingBadge()
                    onUIDScanned?(hex, devName)
                    return
                } else if uidLen > 0 && uidLen != 7 && dlen >= 1 + uidLen {
                    stopPollingBadge()
                    onStatusMessage?("偵測到 \(uidLen)-byte 卡片，請改刷 SITCON 7-byte 會眾名牌", true)
                    return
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
                    self.connect(deviceId: autoId, autoPoll: self.pendingStartPollAfterConnect)
                } else if self.pendingStartScanAfterPowerOn {
                    self.startDiscovery()
                }
            } else {
                self.stopPollingBadge()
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
                self.connect(deviceId: id, autoPoll: self.pendingStartPollAfterConnect)
            }
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let name = peripheral.name ?? "NIIMBOT B1"
        let id = peripheral.identifier
        Task { @MainActor [weak self] in
            guard let self else { return }
            UserDefaults.standard.set(id.uuidString, forKey: Self.savedIdKey)
            UserDefaults.standard.set(name, forKey: Self.savedNameKey)
            self.connectedName = name
            peripheral.discoverServices([Self.serviceUUID])
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let msg = error?.localizedDescription ?? "連線失敗"
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.activePeripheral = nil
            self.txRxChar = nil
            self.connectedName = nil
            self.pendingStartPollAfterConnect = false
            self.onStatusMessage?("無法連線 B1：\(msg)", true)
            self.onStateChanged?()
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.stopPollingBadge()
            if self.activePeripheral?.identifier == peripheral.identifier {
                self.activePeripheral = nil
                self.txRxChar = nil
                self.connectedName = nil
            }
            self.onStateChanged?()
        }
    }
}

extension B1BleNfcReader: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let services = peripheral.services else { return }
        for svc in services where svc.uuid == Self.serviceUUID {
            peripheral.discoverCharacteristics(nil, for: svc)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil, let chars = service.characteristics else { return }
        if let ch = chars.first(where: {
            $0.properties.contains(.notify) && ($0.properties.contains(.writeWithoutResponse) || $0.properties.contains(.write))
        }) {
            peripheral.setNotifyValue(true, for: ch)
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.txRxChar = ch
                self.connectedName = peripheral.name ?? self.connectedName ?? "NIIMBOT B1"
                self.onStateChanged?()
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.isNotifying else { return }
        Task { @MainActor [weak self] in
            guard let self else { return }
            if self.pendingStartPollAfterConnect {
                self.pendingStartPollAfterConnect = false
                self.startPollingBadge()
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, let data = characteristic.value, !data.isEmpty else { return }
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.rxBuffer.append(data)
            self.parseRxBuffer()
        }
    }
}
