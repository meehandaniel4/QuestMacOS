import Darwin
import Foundation
import MacStream
import Network
import QuestMacCore
import Security

/// The Mac's end of one connection's UDP link: one socket and one counter for every monitor and
/// for sound.
///
/// Never create a second MediaLink for the same keys. The counter starts at 0 with each one, and
/// a key must never seal two packets with the same counter.
///
/// State belongs to `queue`.
final class MediaLink: @unchecked Sendable {
    let port: Int
    /// Proves that a later connection belongs to this one.
    let token: String

    /// A monitor needs a fresh keyframe. Called on the link's queue.
    var onKeyframe: ((Int) -> Void)? { get { callbacks.withLock { _onKeyframe } } set { callbacks.withLock { _onKeyframe = newValue } } }
    /// Packets of type 7 and up, without the type byte. Called on the link's queue.
    var onPacket: ((UInt8, Data) -> Void)? { get { callbacks.withLock { _onPacket } } set { callbacks.withLock { _onPacket = newValue } } }

    private let callbacks = NSLock()
    private var _onKeyframe: ((Int) -> Void)?
    private var _onPacket: ((UInt8, Data) -> Void)?
    private let fd: Int32
    private let sealer, opener: SealKey
    private let queue = DispatchQueue(label: "questmac.media", qos: .userInteractive)
    private var source: DispatchSourceRead?
    private var timer: DispatchSourceTimer?
    /// Where the headset listens: a UDP address, or the TCP connection that came over USB.
    private enum Path { case udp(Data), cable(NWConnection) }
    private var peer: Path?
    /// Bytes handed to the USB connection that it hasn't taken yet.
    private var pending = 0
    private var onCable: Bool { if case .cable = peer { return true } else { return false } }
    /// Only transmit() advances it.
    private var counter: UInt64 = 0
    private var lastHello: UInt64?
    private var streams: [Int: Packetizer] = [:]
    /// Last frame number of streams that were forgotten. Numbers keep rising for the whole connection.
    private var retired: [Int: UInt32] = [:]
    private var waiting = FairQueue()
    private var sending = false
    private var stopped = false

    init(keys: SessionKeys) throws {
        sealer = SealKey(keys.udpM2Q)
        opener = SealKey(keys.udpQ2M)
        var random = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, random.count, &random) == errSecSuccess else { throw ProtocolError("Could not make a random token") }
        token = random.map { String(format: "%02x", $0) }.joined()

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
        t.setEventHandler { [weak self] in
            // Over USB nothing gets lost, so there is nothing to announce.
            guard let self, !self.onCable else { return }
            for p in self.streams.values where p.frame > 0 { self.transmit(p.latest) }
        }
        t.resume()
        timer = t
    }

    deinit { timer?.cancel(); source?.cancel() }

    /// The number this monitor's next frame will get. Never call it from the link's own callbacks.
    func nextFrame(_ stream: Int) -> Int { queue.sync { Int(streams[stream]?.frame ?? retired[stream] ?? 0) + 1 } }

    func send(_ f: EncodedFrame, stream: Int) {
        queue.async { [self] in
            guard !stopped, (0...255).contains(stream) else { return }
            var p = streams[stream] ?? Packetizer(stream: stream, frame: retired[stream] ?? 0)
            streams[stream] = nil // one owner while it changes, so its history isn't copied
            let packets = p.split(f.data, key: f.isKey, isRepeat: f.isRepeat, shownUs: UInt64(max(0, f.shown) * 1_000_000))
            streams[stream] = p
            if !waiting.add(packets, key: f.isKey, stream: stream) { onKeyframe?(stream) }
            pump()
        }
    }

    /// Sends one ready packet at once, ahead of any video. For sound.
    func send(raw: Data) { queue.async { [self] in transmit(raw) } }

    /// Drops a monitor's memory. Its frame numbers continue if it comes back.
    func forget(_ stream: Int) {
        queue.async { [self] in
            guard let p = streams.removeValue(forKey: stream) else { return }
            retired[stream] = p.frame
            waiting.clear(stream)
        }
    }

    /// After this returns no callback runs.
    func stop() {
        onKeyframe = nil
        onPacket = nil
        queue.sync {
            stopped = true; timer?.cancel(); source?.cancel()
            if case let .cable(c) = peer { c.cancel() }
            peer = nil
        }
    }

    /// Video goes over this connection from now on. Each packet follows its length; nothing else changes.
    func use(_ c: NWConnection) {
        queue.async { [self] in
            guard !stopped else { c.cancel(); return }
            read(c)
        }
    }

    private func read(_ c: NWConnection) {
        c.receive(minimumIncompleteLength: 4, maximumLength: 4) { [weak self] d, _, _, _ in
            guard let self, let d, d.count == 4 else { self?.lost(c); return }
            let n = d.reduce(0) { $0 << 8 | Int($1) }
            guard n > 24, n <= 2048 else { self.lost(c); return }
            c.receive(minimumIncompleteLength: n, maximumLength: n) { [weak self] d, _, _, _ in
                guard let self, let d, d.count == n else { self?.lost(c); return }
                self.queue.async { self.packet([UInt8](d), .cable(c)) }
                self.read(c)
            }
        }
    }

    /// The cable was pulled. The headset comes back over Wi-Fi with a new session.
    private func lost(_ c: NWConnection) {
        c.cancel()
        queue.async { [self] in if case let .cable(now) = peer, now === c { peer = nil } }
    }

    /// Sends 16 packets, waits a little so Wi-Fi buffers don't overflow (about 600 Mbps), and goes
    /// on in a new turn of the queue, so requests and sound get in between.
    private func pump() {
        guard !sending, !waiting.isEmpty else { return }
        sending = true
        queue.async { [self] in
            sending = false
            // USB takes what it can. Waiting here keeps old pictures from piling up in its buffers.
            guard !stopped, !onCable || pending < 128 << 10 else { return }
            waiting.next().forEach(transmit)
            if !waiting.isEmpty { if !onCable { usleep(250) }; pump() }
        }
    }

    private func transmit(_ plain: Data) {
        guard !stopped, let peer else { return }
        let n = counter
        counter += 1 // before sealing: a number is used up even if something fails
        guard let body = try? sealer.seal(n, plain) else { return }
        var d = Data(withUnsafeBytes(of: n.bigEndian) { Data($0) })
        d.append(body)
        guard case let .udp(address) = peer else {
            guard case let .cable(c) = peer else { return }
            let framed = Data(withUnsafeBytes(of: UInt32(d.count).bigEndian) { Data($0) }) + d
            pending += framed.count
            c.send(content: framed, completion: .contentProcessed { [weak self] _ in
                self?.queue.async { [weak self] in self?.pending -= framed.count; self?.pump() }
            })
            return
        }
        for _ in 0..<5 {
            let sent = d.withUnsafeBytes { b in
                address.withUnsafeBytes { p in
                    sendto(fd, b.baseAddress, b.count, 0, p.baseAddress!.assumingMemoryBound(to: sockaddr.self), socklen_t(p.count))
                }
            }
            // The same sealed bytes may go out again; only a new message needs a new number.
            guard sent < 0, errno == EWOULDBLOCK || errno == ENOBUFS else { return }
            usleep(1000)
        }
    }

    private func receive() {
        var buf = [UInt8](repeating: 0, count: 2048)
        while !stopped {
            var from = sockaddr_storage(), len = socklen_t(MemoryLayout<sockaddr_storage>.size)
            let n = withUnsafeMutablePointer(to: &from) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buf, buf.count, 0, $0, &len) } }
            guard n >= 0 else { return }
            packet(Array(buf[0..<n]), .udp(withUnsafeBytes(of: &from) { Data($0.prefix(Int(len))) }))
        }
    }

    private func packet(_ buf: [UInt8], _ path: Path) {
        guard !stopped, buf.count > 24 else { return }
        let count = buf[0..<8].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        guard let plain = try? opener.open(count, Data(buf[8...])), let type = plain.first else { return }
        if type >= 7 { onPacket?(type, Data(plain.dropFirst())); return }
        guard let request = try? VideoRequest(plain) else { return }
        switch request {
        case .hello:
            // A recorded hello must not be able to redirect the video.
            guard lastHello.map({ count > $0 }) ?? true else { return }
            lastHello = count
            switch (path, peer) {
            case let (.udp(new), .udp(old)?) where new == old: return
            case let (.cable(new), .cable(old)?) where new === old: return
            default: break
            }
            peer = path
            pending = 0
            for s in streams.keys.sorted() { onKeyframe?(s) }
            pump()
        case let .resend(stream, frame, indexes):
            guard let p = streams[stream] else { return }
            waiting.addFirst(p.packets(frame: frame, indexes: indexes), stream: stream)
            pump()
        case let .keyframe(stream): onKeyframe?(stream)
        }
    }
}
