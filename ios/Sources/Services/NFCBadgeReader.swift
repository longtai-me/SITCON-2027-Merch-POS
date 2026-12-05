import Foundation
#if canImport(CoreNFC)
import CoreNFC
#endif

@MainActor
final class NFCBadgeReader: NSObject, ObservableObject {
    @Published private(set) var isScanning = false
    @Published var lastError: String?

    private var onUIDScanned: ((String) -> Void)?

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

    func startScanning(prompt: String = "請將 SITCON 會眾 NTAG 名牌靠近 iPhone 頂端感應", onResult: @escaping (String) -> Void) {
        lastError = nil
        #if canImport(CoreNFC)
        guard NFCTagReaderSession.readingAvailable else {
            lastError = "此裝置不支援 NFC 感應（可使用手動輸入名牌 UID）"
            return
        }
        onUIDScanned = onResult
        let newSession = NFCTagReaderSession(pollingOption: [.iso14443], delegate: self, queue: nil)
        newSession?.alertMessage = prompt
        session = newSession
        isScanning = true
        newSession?.begin()
        #else
        lastError = "此環境不支援 CoreNFC"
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
            if let nfcErr = error as? NFCReaderError,
               nfcErr.code == .readerSessionInvalidationErrorUserCanceled ||
               nfcErr.code == .readerSessionInvalidationErrorFirstNDEFTagRead {
                return
            }
            self.lastError = "NFC 讀取中止：\(error.localizedDescription)"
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
            guard let data = uidData, !data.isEmpty else {
                session.invalidate(errorMessage: "無法讀取名牌 UID，請確認為 NTAG 名牌")
                return
            }
            let hex = data.map { String(format: "%02X", $0) }.joined()
            session.alertMessage = "已讀取名牌：\(hex)"
            session.invalidate()
            Task { @MainActor in
                self.isScanning = false
                self.session = nil
                self.onUIDScanned?(hex)
                self.onUIDScanned = nil
            }
        }
    }
}
#endif
