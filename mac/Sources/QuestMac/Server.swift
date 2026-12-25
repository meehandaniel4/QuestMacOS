import CoreGraphics
import Foundation
import Network
import QuestMacCore

/// Accepts headsets, runs pairing, and streams to one headset at a time.
/// State lives on `queue`; callbacks to the interface arrive on the main queue.
final class Server: @unchecked Sendable {
    enum Status: Equatable { case starting, waiting, pairing(String), streaming(String), failed(String) }
    struct Pairing { let name, code: String; let answer: (Bool) -> Void }

    var onStatus: ((Status) -> Void)?
    /// Nil when the pending request went away.
    var onPairing: ((Pairing?) -> Void)?

    let store: PairStore
    private let queue = DispatchQueue(label: "questmac.net", qos: .userInteractive)
    private var listener: NWListener?
    private var links: [ObjectIdentifier: Link] = [:]
    private var active: Link?
    private var pairing: Link?
    private var sender: VideoSender?
    private let monitor = Monitor()
    private let input = InputInjector()
    private var watchdog: DispatchSourceTimer?
    private var removal: DispatchWorkItem?
    private var chain: Task<Void, Never>?
    private var activity: NSObjectProtocol?
    private let name = Host.current().localizedName ?? "Mac"
    private static let grace = 30.0

    init(store: PairStore) { self.store = store }

    func start() {
        queue.async { [self] in listen() }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in self?.checkLinks() }
        t.resume()
        watchdog = t
    }

    private func listen() {
        do {
            let tcp = NWProtocolTCP.Options()
            tcp.noDelay = true
            let p = NWParameters(tls: nil, tcp: tcp)
            p.allowLocalEndpointReuse = true
            // A fixed port lets a headset connect by address if Bonjour is blocked.
            let l = try NWListener(using: p, on: 47820)
            // The random id lets a paired headset recognize this Mac.
            l.service = .init(name: name, type: "_questmac._tcp", txtRecord: NWTXTRecord(["id": store.macID]))
            l.newConnectionHandler = { [weak self] c in self?.accept(c) }
            l.stateUpdateHandler = { [weak self] s in
                switch s {
                case .ready: log("Listening on \(l.port.map(String.init(describing:)) ?? "?")"); self?.status(.waiting)
                case let .failed(e):
                    log("Listener failed: \(e)")
                    self?.status(.failed("Can't accept connections: \(e.localizedDescription). Is another copy running?"))
                    l.cancel()
                    self?.queue.asyncAfter(deadline: .now() + 5) { self?.listen() }
                default: break
                }
            }
            l.start(queue: queue)
            listener = l
        } catch { status(.failed(error.localizedDescription)) }
    }

    private func accept(_ c: NWConnection) {
        guard links.count < 8 else { c.cancel(); return }
        let l = Link(c, name: name, store: store, queue: queue)
        links[ObjectIdentifier(l)] = l
        l.onPairing = { [weak self] in self?.askToPair($0) }
        l.onReady = { [weak self] in self?.begin($0) }
        l.onMessage = { [weak self] in self?.message($0, $1) }
        l.onClose = { [weak self] in self?.closed($0, $1) }
        l.start()
    }

    private func askToPair(_ l: Link) {
        guard pairing == nil else { l.close("Another headset is already pairing"); return }
        pairing = l
        log("Pairing request from \(l.peerName)")
        #if DEBUG
        // Test builds only: lets the automated test pair without a person.
        if ProcessInfo.processInfo.environment["QUESTMAC_TEST_AUTOPAIR"] == "1" { l.confirmPairing(); return }
        #endif
        status(.pairing(l.peerName))
        let p = Pairing(name: l.peerName, code: l.keys.code) { [weak self, weak l] yes in
            self?.queue.async { if yes { l?.confirmPairing() } else { l?.close("Pairing was declined on the Mac") } }
        }
        DispatchQueue.main.async { self.onPairing?(p) }
    }

    private func endPairing(_ l: Link) {
        guard pairing === l else { return }
        pairing = nil
        DispatchQueue.main.async { self.onPairing?(nil) }
    }

    private func begin(_ l: Link) {
        endPairing(l)
        // The newest connection wins: usually the same headset coming back.
        if let old = active { active = nil; old.close("Replaced by a new connection") }
        input.releaseAll()
        active = l
        removal?.cancel()
        log("Connected: \(l.peerName)")
        status(.streaming(l.peerName))
        if activity == nil {
            activity = ProcessInfo.processInfo.beginActivity(options: [.idleSystemSleepDisabled, .idleDisplaySleepDisabled, .userInitiated, .latencyCritical], reason: "Streaming to a headset")
        }
        stream(to: l)
    }

    /// Display work is slow and must not overlap, so it runs as a chain of tasks.
    private func enqueue(_ work: @escaping () async -> Void) {
        let before = chain
        chain = Task { await before?.value; await work() }
    }

    private func stream(to l: Link, attempt: Int = 1) {
        guard CGPreflightScreenCaptureAccess() else {
            l.send(Outgoing.notice("The Mac can't share its screen yet. On the Mac, open System Settings > Privacy & Security > Screen & System Audio Recording, turn on QuestMac, then quit and reopen it."))
            return
        }
        sender?.stop()
        sender = nil
        do {
            let s = try VideoSender(stream: 0, keys: l.keys, counters: l.udp) { [weak self] in self?.monitor.requestKeyframe() }
            sender = s
            enqueue { [weak self] in
                guard let self else { return }
                do {
                    try await self.monitor.start(onFrame: { s.send($0) }, onStop: { [weak self] why in
                        self?.queue.async { self?.captureEnded(l, why, attempt) }
                    })
                    self.queue.async {
                        guard self.active === l else { return }
                        self.input.displayID = self.monitor.displayID
                        l.send(Outgoing.streamStart(.init(stream: 0, width: self.monitor.streamWidth, height: self.monitor.streamHeight, fps: Monitor.fps, name: "Main", udpPort: s.port)))
                        // After the start message, which clears earlier notices.
                        if !InputInjector.allowed {
                            l.send(Outgoing.notice("The Mac can't be controlled yet. On the Mac, open System Settings > Privacy & Security > Accessibility and turn on QuestMac."))
                        }
                    }
                } catch {
                    self.queue.async { self.captureEnded(l, error.localizedDescription, attempt) }
                }
            }
        } catch { l.send(Outgoing.notice(error.localizedDescription)) }
    }

    private func captureEnded(_ l: Link, _ why: String, _ attempt: Int) {
        guard active === l else { return }
        log("Capture ended: \(why)")
        guard attempt < 5 else { l.send(Outgoing.notice("The Mac can't show this monitor: \(why)")); return }
        l.send(Outgoing.notice("The Mac's monitor stopped. Restarting it."))
        queue.asyncAfter(deadline: .now() + 1) { [weak self] in
            guard let self, self.active === l else { return }
            self.stream(to: l, attempt: attempt + 1)
        }
    }

    private func message(_ l: Link, _ m: Incoming) {
        guard active === l else { return }
        if case let .stats(d) = m { report(d); return }
        input.handle(m)
        #if DEBUG
        if case let .pointer(_, _, _, u, v) = m, let p = CGEvent(source: nil)?.location { log("pointer \(u),\(v) -> \(p) on \(CGDisplayBounds(monitor.displayID)) allowed \(InputInjector.allowed)") }
        #endif
    }

    private func report(_ d: Data) {
        guard let e = monitor.stats() else { return }
        log("Mac: \(e.frames) frames, shown to encoded \(e.total.summary), dropped \(e.dropped), errors \(e.errors). Headset: \(String(decoding: d.prefix(500), as: UTF8.self))")
    }

    private func closed(_ l: Link, _ why: String) {
        links[ObjectIdentifier(l)] = nil
        endPairing(l)
        guard active === l else { if active == nil { status(.waiting) }; return }
        log("Disconnected: \(why)")
        active = nil
        input.releaseAll()
        sender?.stop()
        sender = nil
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
        activity = nil
        status(.waiting)
        enqueue { [weak self] in await self?.monitor.pause() }
        let r = DispatchWorkItem { [weak self] in self?.enqueue { await self?.monitor.remove() } }
        removal = r
        queue.asyncAfter(deadline: .now() + Self.grace, execute: r)
    }

    private func checkLinks() {
        let now = Date()
        for l in links.values {
            if now.timeIntervalSince(l.lastHeard) > 4 { l.close("The headset stopped responding") }
            if l.state != .ready, now.timeIntervalSince(l.opened) > 120 { l.close("Pairing took too long") }
        }
    }

    /// Ends the session and puts the Mac's displays back right away.
    func disconnect() {
        queue.async { [self] in
            // Without this the headset would reconnect by itself.
            active?.send(Outgoing.bye(reason: "user", text: "Disconnected on the Mac."))
            active?.close("Disconnected on the Mac")
            removal?.cancel()
            enqueue { [weak self] in await self?.monitor.remove() }
        }
    }

    func forget(_ id: String) {
        store.remove(id: id)
        queue.async { [self] in links.values.filter { $0.peerID == id }.forEach { $0.close("This headset was forgotten on the Mac") } }
    }

    private func status(_ s: Status) { DispatchQueue.main.async { self.onStatus?(s) } }
}
