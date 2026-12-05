import Darwin
import Foundation

struct DiscoveredPOSHost: Identifiable, Equatable {
    var id: String { "\(ip):\(port)" }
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

    private var browser = NetServiceBrowser()
    private var resolvingServices: [NetService] = []
    private var fastScanTask: Task<Void, Never>?

    override init() {
        super.init()
        browser.delegate = self
    }

    func start(preferredURL: String = "") {
        stop()
        hosts = []
        isSearching = true

        // 1. Recreate NetServiceBrowser so rescanning never hits -72003
        browser.delegate = nil
        browser = NetServiceBrowser()
        browser.delegate = self
        browser.searchForServices(ofType: "_sitconpos._tcp.", inDomain: "local.")

        // 2. Run ultra-fast parallel TCP port probe (last-known IP + gateway + /24 subnet in ~0.35s)
        let preferredHostPort = Self.parseHostPort(preferredURL)
        fastScanTask = Task.detached(priority: .userInitiated) { [weak self] in
            guard let self else { return }

            let localIP = Self.localWiFiIPv4()
            let defaultPort = preferredHostPort?.port ?? POSAPIClient.defaultPort

            // Phase A (<50ms): probe last-known IP + subnet gateway (.1) + Android hotspot default (192.168.43.1)
            var priorityTargets: [(String, Int)] = []
            if let pref = preferredHostPort {
                priorityTargets.append((pref.ip, pref.port))
            }
            if let local = localIP {
                let prefix = Self.subnetPrefix(local)
                let gw = "\(prefix).1"
                if !priorityTargets.contains(where: { $0.0 == gw && $0.1 == defaultPort }) {
                    priorityTargets.append((gw, defaultPort))
                }
            }
            if !priorityTargets.contains(where: { $0.0 == "192.168.43.1" && $0.1 == defaultPort }) {
                priorityTargets.append(("192.168.43.1", defaultPort))
            }

            let quickHits = Self.probeTCPBatch(targets: priorityTargets, timeoutMs: 220)
            for hit in quickHits {
                if Task.isCancelled { return }
                let isTLS = Self.probeIsTLS(ip: hit.0, port: hit.1)
                await self.upsertDiscoveredHost(
                    DiscoveredPOSHost(
                        name: "NB55 主機 (\(hit.0))",
                        ip: hit.0,
                        port: hit.1,
                        isTLS: isTLS,
                        version: ""
                    ),
                    preferExistingMetadata: true
                )
            }

            // Phase B (~350ms): fast parallel /24 subnet scan on port 8081 (works even when mDNS is blocked!)
            if let local = localIP {
                let prefix = Self.subnetPrefix(local)
                let scannedSet = Set(priorityTargets.map { $0.0 } + [local])
                var allTargets: [(String, Int)] = []
                allTargets.reserveCapacity(254)
                for lastOctet in 1...254 {
                    let ip = "\(prefix).\(lastOctet)"
                    if !scannedSet.contains(ip) {
                        allTargets.append((ip, defaultPort))
                    }
                }

                // Scan in batches of 64 non-blocking sockets using poll() -> ~350ms for entire /24
                let batchSize = 64
                var idx = 0
                while idx < allTargets.count && !Task.isCancelled {
                    let end = min(idx + batchSize, allTargets.count)
                    let slice = Array(allTargets[idx..<end])
                    let hits = Self.probeTCPBatch(targets: slice, timeoutMs: 260)
                    for hit in hits {
                        if Task.isCancelled { return }
                        let isTLS = Self.probeIsTLS(ip: hit.0, port: hit.1)
                        await self.upsertDiscoveredHost(
                            DiscoveredPOSHost(
                                name: "NB55 主機 (\(hit.0))",
                                ip: hit.0,
                                port: hit.1,
                                isTLS: isTLS,
                                version: ""
                            ),
                            preferExistingMetadata: true
                        )
                    }
                    idx = end
                }
            }

            // Keep Bonjour running briefly in case NB55 is on a custom port, then stop spinner
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            if !Task.isCancelled {
                await MainActor.run {
                    self.isSearching = false
                }
            }
        }
    }

    func stop() {
        fastScanTask?.cancel()
        fastScanTask = nil
        browser.stop()
        for svc in resolvingServices {
            svc.stop()
        }
        resolvingServices.removeAll()
        isSearching = false
    }

    private func upsertDiscoveredHost(_ item: DiscoveredPOSHost, preferExistingMetadata: Bool) {
        if let idx = hosts.firstIndex(where: { $0.ip == item.ip && $0.port == item.port }) {
            if preferExistingMetadata {
                // Keep richer Bonjour name/version if already resolved
                if !hosts[idx].version.isEmpty || !hosts[idx].name.hasPrefix("NB55 主機") {
                    return
                }
            }
            hosts[idx] = item
        } else {
            hosts.append(item)
        }
    }

    // MARK: - Low-Level Fast Non-Blocking TCP & TLS Probe

    nonisolated private static func parseHostPort(_ raw: String) -> (ip: String, port: Int)? {
        let normalized = POSAPIClient.normalizeBaseURLString(raw)
        guard let comps = URLComponents(string: normalized), let host = comps.host else { return nil }
        // Only treat literal IPv4 addresses as direct TCP probe targets
        var sinAddr = in_addr()
        guard host.withCString({ inet_pton(AF_INET, $0, &sinAddr) }) == 1 else { return nil }
        return (host, comps.port ?? POSAPIClient.defaultPort)
    }

    nonisolated private static func localWiFiIPv4() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        var fallbackIP: String?
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let current = ptr {
            let flags = Int32(current.pointee.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isRunning = (flags & IFF_RUNNING) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            if isUp && isRunning && !isLoopback,
               let addr = current.pointee.ifa_addr,
               addr.pointee.sa_family == UInt8(AF_INET) {
                var sin = addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
                var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                if inet_ntop(AF_INET, &sin.sin_addr, &buf, socklen_t(INET_ADDRSTRLEN)) != nil {
                    let ip = String(cString: buf)
                    let ifName = String(cString: current.pointee.ifa_name)
                    if ifName == "en0" {
                        return ip
                    }
                    if ifName.hasPrefix("en") || ifName.hasPrefix("bridge") {
                        fallbackIP = ip
                    }
                }
            }
            ptr = current.pointee.ifa_next
        }
        return fallbackIP
    }

    nonisolated private static func subnetPrefix(_ ip: String) -> String {
        let parts = ip.split(separator: ".")
        guard parts.count == 4 else { return "192.168.1" }
        return "\(parts[0]).\(parts[1]).\(parts[2])"
    }

    /// Probes up to ~64 (IP, port) pairs simultaneously using non-blocking sockets + poll().
    nonisolated private static func probeTCPBatch(targets: [(String, Int)], timeoutMs: Int32) -> [(String, Int)] {
        struct PendingSock {
            let fd: Int32
            let ip: String
            let port: Int
        }

        var pending: [PendingSock] = []
        pending.reserveCapacity(targets.count)
        var immediateHits: [(String, Int)] = []

        for (ip, port) in targets {
            guard port >= 1 && port <= 65535 else { continue }
            let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
            guard fd >= 0 else { continue }

            // Set non-blocking
            let flags = fcntl(fd, F_GETFL, 0)
            _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)
            var noSigPipe: Int32 = 1
            setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))

            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = in_port_t(UInt16(port).bigEndian)
            guard ip.withCString({ inet_pton(AF_INET, $0, &addr.sin_addr) }) == 1 else {
                Darwin.close(fd)
                continue
            }

            let rc = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    Darwin.connect(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            if rc == 0 {
                immediateHits.append((ip, port))
                Darwin.close(fd)
            } else if errno == EINPROGRESS {
                pending.append(PendingSock(fd: fd, ip: ip, port: port))
            } else {
                Darwin.close(fd)
            }
        }

        defer {
            for p in pending {
                Darwin.close(p.fd)
            }
        }

        if pending.isEmpty {
            return immediateHits
        }

        var hits = immediateHits
        var remaining = pending
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000.0)

        while !remaining.isEmpty {
            let remMs = Int32(max(0, deadline.timeIntervalSinceNow * 1000.0))
            if remMs <= 0 { break }

            var pfds = remaining.map { pollfd(fd: $0.fd, events: Int16(POLLOUT), revents: 0) }
            let ready = pfds.withUnsafeMutableBufferPointer { buf -> Int32 in
                Darwin.poll(buf.baseAddress, nfds_t(buf.count), remMs)
            }
            if ready < 0 && errno == EINTR { continue }
            if ready <= 0 { break }

            var nextRemaining: [PendingSock] = []
            nextRemaining.reserveCapacity(remaining.count)
            for i in 0..<pfds.count {
                let rev = pfds[i].revents
                if rev == 0 {
                    nextRemaining.append(remaining[i])
                    continue
                }
                if (rev & Int16(POLLOUT)) != 0 && (rev & Int16(POLLERR | POLLHUP | POLLNVAL)) == 0 {
                    var soErr: Int32 = 0
                    var len = socklen_t(MemoryLayout<Int32>.size)
                    if getsockopt(pfds[i].fd, SOL_SOCKET, SO_ERROR, &soErr, &len) == 0 && soErr == 0 {
                        hits.append((remaining[i].ip, remaining[i].port))
                    }
                }
                // Close finished socket immediately and exclude from remaining
                Darwin.close(remaining[i].fd)
            }
            remaining = nextRemaining
            pending = nextRemaining
        }
        return hits
    }

    /// Sends a tiny plain HTTP probe; if server closes immediately or replies non-HTTP (TLS), treat as HTTPS.
    nonisolated private static func probeIsTLS(ip: String, port: Int) -> Bool {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return true }
        defer { Darwin.close(fd) }

        var tv = timeval(tv_sec: 0, tv_usec: 300_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        var noSigPipe: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(UInt16(port).bigEndian)
        guard ip.withCString({ inet_pton(AF_INET, $0, &addr.sin_addr) }) == 1 else { return true }

        let rc = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.connect(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard rc == 0 else { return true }

        let req = "HEAD / HTTP/1.1\r\nHost: \(ip):\(port)\r\n\r\n"
        _ = req.withCString { Darwin.send(fd, $0, strlen($0), 0) }

        var buf = [UInt8](repeating: 0, count: 8)
        let n = Darwin.recv(fd, &buf, buf.count, 0)
        if n >= 4, let prefix = String(bytes: buf.prefix(4), encoding: .ascii), prefix == "HTTP" {
            return false // Plain HTTP responded with "HTTP/1.1 ..."
        }
        return true // TLS server rejected plain HTTP or sent TLS alert -> HTTPS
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
            service.resolve(withTimeout: 3.0)
        }
    }

    nonisolated func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        let name = service.name
        Task { @MainActor in
            self.hosts.removeAll { $0.name == name }
        }
    }

    nonisolated func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {}
}

extension LANHostBrowser: NetServiceDelegate {
    nonisolated func netServiceDidResolveAddress(_ sender: NetService) {
        let name = sender.name
        let port = sender.port > 0 ? sender.port : POSAPIClient.defaultPort
        let ip = sender.addresses.flatMap { LANHostBrowser.extractIPv4(from: $0) }
        let isTLS = true
        var ver = ""
        if let txtData = sender.txtRecordData() {
            let dict = NetService.dictionary(fromTXTRecord: txtData)
            if let verBytes = dict["ver"], let s = String(data: verBytes, encoding: .utf8) {
                ver = s
            }
        }
        Task { @MainActor in
            guard let ip else { return }
            let item = DiscoveredPOSHost(name: name, ip: ip, port: port, isTLS: isTLS, version: ver)
            self.upsertDiscoveredHost(item, preferExistingMetadata: false)
        }
    }
}
