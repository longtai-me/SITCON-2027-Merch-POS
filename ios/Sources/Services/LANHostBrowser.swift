import Darwin
import Foundation

struct DiscoveredPOSHost: Identifiable, Equatable {
    var id: String { "\(name)|\(urlString)" }
    let name: String
    let ip: String
    let port: Int
    let isTLS: Bool
    let version: String

    var urlString: String {
        "\(isTLS ? "https" : "http")://\(ip):\(port)"
    }
}

@MainActor
final class LANHostBrowser: NSObject, ObservableObject {
    @Published private(set) var hosts: [DiscoveredPOSHost] = []
    @Published private(set) var isSearching = false

    private let browser = NetServiceBrowser()
    private var resolvingServices: [NetService] = []

    override init() {
        super.init()
        browser.delegate = self
    }

    func start() {
        stop()
        hosts = []
        isSearching = true
        browser.searchForServices(ofType: "_sitconpos._tcp.", inDomain: "local.")
    }

    func stop() {
        browser.stop()
        for svc in resolvingServices {
            svc.stop()
        }
        resolvingServices.removeAll()
        isSearching = false
    }

    nonisolated fileprivate static func extractIPv4(from addresses: [Data]) -> String? {
        for data in addresses {
            let ip: String? = data.withUnsafeBytes { rawBuf in
                guard let base = rawBuf.baseAddress else { return nil }
                let sa = base.assumingMemoryBound(to: sockaddr.self)
                if sa.pointee.sa_family == UInt8(AF_INET) {
                    var sin = base.assumingMemoryBound(to: sockaddr_in.self).pointee
                    var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                    if inet_ntop(AF_INET, &sin.sin_addr, &buf, socklen_t(INET_ADDRSTRLEN)) != nil {
                        return String(cString: buf)
                    }
                }
                return nil
            }
            if let ip, !ip.isEmpty, ip != "127.0.0.1" {
                return ip
            }
        }
        return nil
    }
}

extension LANHostBrowser: NetServiceBrowserDelegate {
    nonisolated func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        Task { @MainActor in
            service.delegate = self
            self.resolvingServices.append(service)
            service.resolve(withTimeout: 5.0)
        }
    }

    nonisolated func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        let name = service.name
        Task { @MainActor in
            self.hosts.removeAll { $0.name == name }
        }
    }

    nonisolated func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        Task { @MainActor in
            self.isSearching = false
        }
    }
}

extension LANHostBrowser: NetServiceDelegate {
    nonisolated func netServiceDidResolveAddress(_ sender: NetService) {
        let name = sender.name
        let port = sender.port > 0 ? sender.port : POSAPIClient.defaultPort
        let ip = sender.addresses.flatMap { LANHostBrowser.extractIPv4(from: $0) }
        var isTLS = true
        var ver = ""
        if let txtData = sender.txtRecordData() {
            let dict = NetService.dictionary(fromTXTRecord: txtData)
            if let tlsBytes = dict["tls"], let s = String(data: tlsBytes, encoding: .utf8) {
                isTLS = (s != "0")
            }
            if let verBytes = dict["ver"], let s = String(data: verBytes, encoding: .utf8) {
                ver = s
            }
        }
        Task { @MainActor in
            guard let ip else { return }
            let item = DiscoveredPOSHost(name: name, ip: ip, port: port, isTLS: isTLS, version: ver)
            if let idx = self.hosts.firstIndex(where: { $0.name == name }) {
                self.hosts[idx] = item
            } else {
                self.hosts.append(item)
            }
        }
    }
}
