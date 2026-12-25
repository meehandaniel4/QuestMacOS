import Foundation
import Network
import QuestMacCore

/// One headset's TCP connection: handshake, pairing, then sealed messages.
/// Everything runs on `queue`.
final class Link: @unchecked Sendable {
    enum State { case hello, key, pairing, ready, handedOver, closed }

    let connection: NWConnection
    private(set) var state = State.hello
    private(set) var keys: SessionKeys!
    private(set) var lastHeard = Date()
    let opened = Date()
    /// Closing on purpose for good, so the monitors go away at once instead of waiting for a reconnect.
    var isFinal = false
    var onPairing: ((Link) -> Void)?
    var onReady: ((Link) -> Void)?
    var onMessage: ((Link, Incoming) -> Void)?
    var onClose: ((Link, String) -> Void)?
    /// This connection carries video for the session with this token. It no longer belongs to the link.
    var onMedia: ((Link, String) -> Void)?

    private let handshake: ServerHandshake
    private let store: PairStore
    private let queue: DispatchQueue
    private var sent: UInt64 = 0, received: UInt64 = 0
    private var iConfirmed = false, peerConfirmed = false

    init(_ connection: NWConnection, name: String, store: PairStore, queue: DispatchQueue) {
        self.connection = connection; self.store = store; self.queue = queue
        handshake = ServerHandshake(id: store.macID, name: name) { store.secret(for: $0) }
    }

    var peerID: String { handshake.peerID }
    var peerName: String { handshake.peerName.isEmpty ? "Headset" : handshake.peerName }

    func start() {
        connection.stateUpdateHandler = { [weak self] s in
            switch s {
            case let .failed(e): self?.close(e.localizedDescription)
            case .cancelled: self?.close("closed")
            default: break
            }
        }
        connection.start(queue: queue)
        readFrame()
    }

    private func readFrame() {
        connection.receive(minimumIncompleteLength: 4, maximumLength: 4) { [weak self] d, _, _, _ in
            guard let self, self.state != .closed, self.state != .handedOver else { return }
            guard let d, d.count == 4 else { self.close("The headset disconnected"); return }
            let n = d.reduce(0) { $0 << 8 | Int($1) }
            // Before pairing, a stranger may only send small messages.
            guard n > 0, n <= (self.state == .ready ? 1 << 20 : 4096) else { self.close("Bad message length"); return }
            self.connection.receive(minimumIncompleteLength: n, maximumLength: n) { [weak self] d, _, _, _ in
                guard let self, self.state != .closed else { return }
                guard let d, d.count == n else { self.close("The headset disconnected"); return }
                do { try self.handle(d); if self.state != .handedOver { self.readFrame() } } catch { self.close(error.localizedDescription) }
            }
        }
    }

    private func handle(_ d: Data) throws {
        lastHeard = Date()
        switch state {
        case .hello:
            if let j = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any], j["t"] as? String == "media" {
                state = .handedOver
                connection.stateUpdateHandler = nil
                onMedia?(self, j["token"] as? String ?? "")
                return
            }
            write(try handshake.reply(to: d))
            state = .key
        case .key:
            keys = try handshake.finish(d)
            if keys.paired { state = .ready; onReady?(self) } else { state = .pairing; onPairing?(self) }
        case .pairing, .ready:
            let plain = try SealKey(keys.tcpQ2M).open(received, d)
            received += 1
            let m = try Incoming(plain)
            switch m {
            case let .ping(t): send(Outgoing.pong(t, clock: hostClockUs()))
            case .pairConfirmed: peerConfirmed = true; finishPairing()
            default: if state == .ready { onMessage?(self, m) }
            }
        case .handedOver, .closed: break
        }
    }

    /// The person said the codes match.
    func confirmPairing() {
        guard state == .pairing, !iConfirmed else { return }
        iConfirmed = true
        send(Outgoing.pairConfirmed)
        finishPairing()
    }

    private func finishPairing() {
        guard state == .pairing, iConfirmed, peerConfirmed else { return }
        store.add(.init(id: peerID, name: peerName, secret: keys.pairSecret, paired: Date()))
        state = .ready
        onReady?(self)
    }

    func send(_ plain: Data) {
        guard state == .pairing || state == .ready, let sealed = try? SealKey(keys.tcpM2Q).seal(sent, plain) else { return }
        sent += 1
        write(sealed)
    }

    private func write(_ body: Data, done: (() -> Void)? = nil) {
        var d = Data(withUnsafeBytes(of: UInt32(body.count).bigEndian) { Data($0) })
        d.append(body)
        connection.send(content: d, completion: .contentProcessed { _ in done?() })
    }

    /// Says why, then closes, so the headset doesn't reconnect by itself.
    func goodbye(_ reason: String, _ text: String) {
        guard state == .pairing || state == .ready, let sealed = try? SealKey(keys.tcpM2Q).seal(sent, Outgoing.bye(reason: reason, text: text)) else { close(text); return }
        sent += 1
        write(sealed) { [weak self] in self?.close(text) }
        // The network may be gone.
        queue.asyncAfter(deadline: .now() + 0.3) { [weak self] in self?.close(text) }
    }

    func close(_ why: String) {
        guard state != .closed, state != .handedOver else { return }
        state = .closed
        connection.cancel()
        onClose?(self, why)
    }
}

/// Same clock as CACurrentMediaTime, in microseconds.
func hostClockUs() -> UInt64 { clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1000 }
