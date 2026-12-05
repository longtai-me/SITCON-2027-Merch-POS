import CryptoKit
import Foundation
import Security

struct TLSUntrustedCertInfo: Equatable {
    let host: String
    let fingerprint: String
    let isMismatch: Bool
    let expectedFingerprint: String?
}

final class TLSClientDelegate: NSObject, URLSessionDelegate, URLSessionTaskDelegate {
    private let lock = NSLock()
    private var pinnedHost: String = ""
    private var pinnedFingerprint: String = ""
    private var _lastUntrustedByHost: [String: (info: TLSUntrustedCertInfo, recordedAt: Date)] = [:]

    func configurePin(host: String, fingerprint: String) {
        lock.lock()
        defer { lock.unlock() }
        pinnedHost = host.lowercased()
        pinnedFingerprint = Self.normalizeFingerprint(fingerprint)
        _lastUntrustedByHost.removeAll()
    }

    func lastUntrusted(forHost host: String) -> TLSUntrustedCertInfo? {
        lock.lock()
        defer { lock.unlock() }
        let key = host.lowercased()
        guard let entry = _lastUntrustedByHost[key] else { return nil }
        if Date().timeIntervalSince(entry.recordedAt) > 5.0 {
            _lastUntrustedByHost.removeValue(forKey: key)
            return nil
        }
        return entry.info
    }

    static func normalizeFingerprint(_ raw: String) -> String {
        let hexOnly = raw.uppercased().filter { $0.isHexDigit }
        guard hexOnly.count == 64 else { return "" }
        var pairs: [String] = []
        pairs.reserveCapacity(32)
        var idx = hexOnly.startIndex
        while idx < hexOnly.endIndex {
            let next = hexOnly.index(idx, offsetBy: 2)
            pairs.append(String(hexOnly[idx..<next]))
            idx = next
        }
        return pairs.joined(separator: ":")
    }

    static func sha256ColonHex(for certificate: SecCertificate) -> String {
        let der = SecCertificateCopyData(certificate) as Data
        let digest = SHA256.hash(data: der)
        return digest.map { String(format: "%02X", $0) }.joined(separator: ":")
    }

    func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust else {
            completionHandler(.performDefaultHandling, nil)
            return
        }

        let host = challenge.protectionSpace.host.lowercased()
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let leaf = chain.first else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }

        let actualFP = Self.sha256ColonHex(for: leaf)

        lock.lock()
        let expectedHost = pinnedHost
        let expectedFP = pinnedFingerprint
        lock.unlock()

        if !expectedFP.isEmpty && (expectedHost.isEmpty || expectedHost == host) {
            if actualFP == expectedFP {
                lock.lock()
                _lastUntrustedByHost.removeValue(forKey: host)
                lock.unlock()
                completionHandler(.useCredential, URLCredential(trust: trust))
            } else {
                lock.lock()
                _lastUntrustedByHost[host] = (
                    TLSUntrustedCertInfo(
                        host: host,
                        fingerprint: actualFP,
                        isMismatch: true,
                        expectedFingerprint: expectedFP
                    ),
                    Date()
                )
                lock.unlock()
                completionHandler(.cancelAuthenticationChallenge, nil)
            }
            return
        }

        // Strict TOFU: never silently fall back to system CA when no pinned fingerprint is configured.
        // Record untrusted leaf cert fingerprint for explicit user confirmation UI.
        lock.lock()
        _lastUntrustedByHost[host] = (
            TLSUntrustedCertInfo(
                host: host,
                fingerprint: actualFP,
                isMismatch: false,
                expectedFingerprint: nil
            ),
            Date()
        )
        lock.unlock()
        completionHandler(.cancelAuthenticationChallenge, nil)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        // Reject automatic HTTP redirects to prevent leaking Session/PIN cookies cross-host or to cleartext HTTP
        completionHandler(nil)
    }
}
