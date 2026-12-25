import Darwin
import Foundation
import MacStream
import QuestMacCore

/// Sends one session's video over UDP and answers resend requests.
/// UDP counters for one connection. A key must never be used twice with the same counter,
/// so these outlive any single VideoSender. Only one sender at a time may use them.
final class UDPCounters: @unchecked Sendable {
    fileprivate var sent: UInt64 = 0
    fileprivate var lastHello: UInt64?
}

/// State belongs to `queue`.
final class VideoSender: @unchecked Sendable {
    let port: Int
    private let fd: Int32
    private let sealer, opener: SealKey
    private let queue = DispatchQueue(label: "questmac.udp", qos: .userInteractive)
    private let onKeyframe: () -> Void
    private var source: DispatchSourceRead?
    private var timer: DispatchSourceTimer?
    private var peer: Data?
    private let counters: UDPCounters
    private var packetizer: Packetizer
    private var stopped = false

    init(stream: Int, keys: SessionKeys, counters: UDPCounters, onKeyframe: @escaping () -> Void) throws {
        self.onKeyframe = onKeyframe
        self.counters = counters
        packetizer = Packetizer(stream: stream)
        sealer = SealKey(keys.udpM2Q)
        opener = SealKey(keys.udpQ2M)
        let fd = socket(AF_INET6, SOCK_DGRAM, 0)
        self.fd = fd
        guard fd >= 0 else { throw ProtocolError("Could not open a video socket") }
        var off: Int32 = 0, size: Int32 = 4 << 20, service = NET_SERVICE_TYPE_VI
        let len = socklen_t(MemoryLayout<Int32>.size)
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &off, len) // accept IPv4 too
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &size, len)
        setsockopt(fd, SOL_SOCKET, SO_NET_SERVICE_TYPE, &service, len)
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)
        var a = sockaddr_in6()
        a.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
        a.sin6_family = sa_family_t(AF_INET6)
        a.sin6_addr = in6addr_any
        var alen = socklen_t(MemoryLayout<sockaddr_in6>.size)
        let ok = withUnsafeMutablePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, alen) == 0 && getsockname(fd, $0, &alen) == 0 } }
        port = Int(UInt16(bigEndian: a.sin6_port))
        guard ok else { Darwin.close(fd); throw ProtocolError("Could not open a video port") }

        let s = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        s.setEventHandler { [weak self] in self?.receive() }
        s.setCancelHandler { Darwin.close(fd) }
        s.resume()
        source = s
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.02, repeating: 0.02)
        t.setEventHandler { [weak self] in guard let self, self.packetizer.frame > 0 else { return }; self.transmit(self.packetizer.latest) }
        t.resume()
        timer = t
    }

    func send(_ f: EncodedFrame) {
        queue.async { [self] in
            guard !stopped else { return }
            burst(packetizer.split(f.data, key: f.isKey, isRepeat: f.isRepeat, shownUs: UInt64(max(0, f.shown) * 1_000_000)))
        }
    }

    func stop() {
        queue.sync { stopped = true; timer?.cancel(); source?.cancel() }
    }

    /// Spread big frames out a little so Wi-Fi buffers don't overflow (about 600 Mbps).
    private func burst(_ packets: [Data]) {
        for (i, p) in packets.enumerated() {
            if i > 0 && i % 16 == 0 { usleep(250) }
            transmit(p)
        }
    }

    private func transmit(_ plain: Data) {
        guard !stopped, let peer, let body = try? sealer.seal(counters.sent, plain) else { return }
        var d = Data(withUnsafeBytes(of: counters.sent.bigEndian) { Data($0) })
        counters.sent += 1
        d.append(body)
        d.withUnsafeBytes { b in
            peer.withUnsafeBytes { p in
                _ = sendto(fd, b.baseAddress, b.count, 0, p.baseAddress!.assumingMemoryBound(to: sockaddr.self), socklen_t(p.count))
            }
        }
    }

    private func receive() {
        var buf = [UInt8](repeating: 0, count: 2048)
        while !stopped {
            var from = sockaddr_storage(), len = socklen_t(MemoryLayout<sockaddr_storage>.size)
            let n = withUnsafeMutablePointer(to: &from) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buf, buf.count, 0, $0, &len) } }
            guard n >= 0 else { return }
            guard n > 24 else { continue }
            let count = buf[0..<8].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
            guard let plain = try? opener.open(count, Data(buf[8..<n])), let request = try? VideoRequest(plain) else { continue }
            switch request {
            case .hello:
                // A recorded hello must not be able to redirect the video.
                guard counters.lastHello.map({ count > $0 }) ?? true else { continue }
                counters.lastHello = count
                let address = withUnsafeBytes(of: &from) { Data($0.prefix(Int(len))) }
                if address != peer { peer = address; onKeyframe() }
            case let .resend(_, frame, indexes): burst(packetizer.packets(frame: frame, indexes: indexes))
            case .keyframe: onKeyframe()
            }
        }
    }
}
