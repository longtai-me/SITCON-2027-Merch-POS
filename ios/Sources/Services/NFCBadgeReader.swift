import Foundation
#if canImport(CoreNFC)
@preconcurrency import CoreNFC
#endif

@MainActor
final class NFCBadgeReader: NSObject, ObservableObject {
    @Published private(set) var isScanning = false
    @Published var lastError: String?

    private var onUIDScanned: ((String) -> Void)?
    private var onScanError: ((String) -> Void)?
    private var onScanCancel: (() -> Void)?

    #if canImport(CoreNFC)
    private var session: NFCTagReaderSession?
    #endif

    static var isAvailable: Bool {
        #if canImport(CoreNFC)
        return NFCTagReaderSession.readingAvailable
        #else
        return false
        #endif
    }

    func startScanning(
        prompt: String = "請將 SITCON 會眾 NTAG 名牌靠近 iPhone 頂端感應",
        onResult: @escaping (String) -> Void,
        onError: @escaping (String) -> Void,
        onCancel: (() -> Void)? = nil
    ) {
        lastError = nil
        #if canImport(CoreNFC)
        guard NFCTagReaderSession.readingAvailable else {
            let msg = "此裝置不支援 NFC 感應（可使用手動輸入名牌 UID）"
            lastError = msg
            onError(msg)
            return
        }
        onUIDScanned = onResult
        onScanError = onError
        onScanCancel = onCancel
        let newSession = NFCTagReaderSession(pollingOption: [.iso14443], delegate: self, queue: nil)
        guard let newSession else {
            let msg = "無法啟動 NFC 感應（若使用免費個人 Apple ID 簽章，請改用手動輸入或於 NB55 端感應）"
            lastError = msg
            onError(msg)
            return
        }
        newSession.alertMessage = prompt
        session = newSession
        isScanning = true
        newSession.begin()
        #else
        let msg = "此環境不支援 CoreNFC"
        lastError = msg
        onError(msg)
        #endif
    }
}

#if canImport(CoreNFC)
extension NFCBadgeReader: NFCTagReaderSessionDelegate {
    nonisolated func tagReaderSessionDidBecomeActive(_ session: NFCTagReaderSession) {}

    nonisolated func tagReaderSession(_ session: NFCTagReaderSession, didInvalidateWithError error: Error) {
        Task { @MainActor in
            self.isScanning = false
            self.session = nil
            let errCallback = self.onScanError
            let cancelCallback = self.onScanCancel
            self.onUIDScanned = nil
            self.onScanError = nil
            self.onScanCancel = nil

            if let nfcErr = error as? NFCReaderError,
               nfcErr.code == .readerSessionInvalidationErrorUserCanceled ||
               nfcErr.code == .readerSessionInvalidationErrorFirstNDEFTagRead {
                cancelCallback?()
                return
            }
            let msg = "NFC 感應失敗（若為免費個人帳號簽章不支援 NFC 權限，請改手動輸入）：\(error.localizedDescription)"
            self.lastError = msg
            errCallback?(msg)
        }
    }

    nonisolated func tagReaderSession(_ session: NFCTagReaderSession, didDetect tags: [NFCTag]) {
        guard let firstTag = tags.first else { return }
        session.connect(to: firstTag) { error in
            if let error {
                session.invalidate(errorMessage: "感應連線失敗：\(error.localizedDescription)")
                return
            }
            let uidData: Data?
            switch firstTag {
            case .miFare(let mifareTag):
                uidData = mifareTag.identifier
            case .iso7816(let isoTag):
                uidData = isoTag.identifier
            default:
                uidData = nil
            }
            guard let data = uidData, data.count == 7 else {
                session.invalidate(errorMessage: "非 SITCON 7-byte NTAG 名牌，請確認卡片類型")
                return
            }
            let hex = data.map { String(format: "%02X", $0) }.joined()
            session.alertMessage = "已讀取名牌：\(hex)"
            Task { @MainActor in
                let resultCallback = self.onUIDScanned
                self.isScanning = false
                self.session = nil
                self.onUIDScanned = nil
                self.onScanError = nil
                self.onScanCancel = nil
                session.invalidate()
                resultCallback?(hex)
            }
        }
    }
}
#endif
