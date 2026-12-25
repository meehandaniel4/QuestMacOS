import CoreGraphics
import DisplayHostKit
import Foundation
import Network
import QuestMacCore

/// Accepts headsets, runs pairing, and streams to one headset at a time.
/// State lives on `queue`; callbacks to the interface arrive on the main queue.
final class Server: @unchecked Sendable {
    enum Status: Equatable { case starting, waiting, pairing(String), streaming(String), keeping, failed(String) }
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
    private var media: MediaLink?
    private let monitors = MonitorSet()
    private let input = InputInjector()
    private let watcher = MacStatusWatcher()
    private var watchdog, cursorTimer: DispatchSourceTimer?
    private var removal: DispatchWorkItem?
    private var cursorOn: Int??
    private var reportCount = 0
    private let lid = LidGuard()
    /// The lid calls block, so they get a queue of their own.
    private let lidQueue = DispatchQueue(label: "questmac.lid")
    private var activity: NSObjectProtocol?
    private let name = Host.current().localizedName ?? "Mac"
    /// A dropped connection usually comes back within seconds. After that every monitor goes away,
    /// so nobody is left with a Mac whose windows are on screens they can't see.
    private static let keepDisplays: TimeInterval = 5
    private static let quietAfterRestore: TimeInterval = 30
    /// Until then headsets are turned away, or one that reconnects by itself would undo Restore Displays.
    private var closedUntil = Date.distantPast
    private let cable = Cable()

    init(store: PairStore) { self.store = store }

    func start() {
        input.frame = { [monitors] in monitors.frame(of: $0) }
        monitors.onReport = { [weak self] r in self?.tell(Outgoing.monitors(r)) }
        monitors.onStream = { [weak self] i in self?.tell(Outgoing.streamStart(i)) }
        monitors.onStreamStop = { [weak self] s in self?.tell(Outgoing.streamStop(s)) }
        watcher.onChange = { [weak self] s in self?.tell(Outgoing.status(s)) }
        watcher.start()
        cable.start()
        // Undo what a crash may have left behind before anything new starts.
        DispatchQueue.global(qos: .userInitiated).async { [self] in
            LidGuard.clear()
            MonitorSet.endLeftoverMirroring()
            queue.async { [self] in listen() }
        }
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
                    self?.status(.failed(Problem.cannotListen.says("Can't accept connections: \(e.localizedDescription). Is another copy running?")))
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
        l.onMedia = { [weak self] l, token in
            guard let self else { l.connection.cancel(); return }
            self.links[ObjectIdentifier(l)] = nil
            guard let media = self.media, media.token == token else { l.connection.cancel(); return }
            log("Video goes over USB")
            media.use(l.connection)
        }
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
            self?.queue.async { if yes { l?.confirmPairing() } else { l?.goodbye("declined", Problem.pairingDeclined.says("Pairing was declined on the Mac.")) } }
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
        guard Date() >= closedUntil else {
            l.goodbye("user", "The Mac's displays were just restored. Choose Try again to connect.")
            return
        }
        // The newest connection wins: usually the same headset coming back.
        if let old = active { active = nil; old.goodbye("replaced", "Another headset connected to this Mac.") }
        media?.stop()
        media = nil
        input.releaseAll()
        active = l
        removal?.cancel()
        removal = nil
        log("Connected: \(l.peerName)")
        status(.streaming(l.peerName))
        if activity == nil {
            activity = ProcessInfo.processInfo.beginActivity(options: [.idleSystemSleepDisabled, .idleDisplaySleepDisabled, .userInitiated, .latencyCritical], reason: "Streaming to a headset")
        }
        do {
            let m = try MediaLink(keys: l.keys)
            media = m
            l.send(Outgoing.media(port: m.port, token: m.token))
            monitors.attach(m)
        } catch {
            log("No video link: \(error.localizedDescription)")
            l.send(Outgoing.notice(Problem.noVideoLink.says("The Mac couldn't open a video connection. Quit and reopen QuestMac on the Mac.")))
        }
        l.send(Outgoing.status(watcher.current))
        if !CGPreflightScreenCaptureAccess() {
            l.send(Outgoing.notice(Problem.screenRecording.says("The Mac can't share its screen yet. On the Mac, open System Settings > Privacy & Security > Screen & System Audio Recording, turn on QuestMac, then quit and reopen it.")))
        } else if !InputInjector.allowed {
            l.send(Outgoing.notice(Problem.accessibility.says("The Mac can't be controlled yet. On the Mac, open System Settings > Privacy & Security > Accessibility and turn on QuestMac.")))
        }
        followCursor(true)
        keepAwake(true)
    }

    /// Sends to the connected headset. From any thread.
    private func tell(_ d: Data) { queue.async { [weak self] in self?.active?.send(d) } }

    /// Tells the headset which monitor has the Mac's cursor.
    private func followCursor(_ on: Bool) {
        cursorTimer?.cancel()
        cursorTimer = nil
        cursorOn = nil
        guard on else { return }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.1, repeating: 0.1)
        t.setEventHandler { [weak self] in
            guard let self, let p = CGEvent(source: nil)?.location else { return }
            let now = self.monitors.monitor(at: p)
            guard self.cursorOn != .some(now) else { return }
            self.cursorOn = .some(now)
            self.active?.send(Outgoing.active(now))
        }
        t.resume()
        cursorTimer = t
    }

    /// Keeps the Mac running with its lid closed, for as long as there are monitors.
    private func keepAwake(_ on: Bool) {
        lidQueue.async { [weak self] in
            guard let self else { return }
            guard on else { self.lid.release(); return }
            if self.lid.hold() { return }
            log(Problem.maySleep.says("macOS refused to stay awake with the lid closed"))
            if !self.watcher.current.power {
                self.tell(Outgoing.notice(Problem.maySleep.says("This Mac may sleep with its lid closed. Keep it on power, or keep the lid open.")))
            }
        }
    }

    private func message(_ l: Link, _ m: Incoming) {
        guard active === l else { return }
        switch m {
        case let .monitors(w): monitors.want(w)
        case let .view(levels): monitors.view(levels)
        case let .stats(d): report(d)
        case let .bye(reason):
            // Said on purpose, "paused" (taken off) included, so nobody is looking at the monitors now.
            l.isFinal = true
            l.close(reason == "user" ? "Disconnected in the headset" : "The headset paused")
        case .command("retry", _): monitors.retry()
        case .command("restoreDisplays", _): disconnect()
        case let .other(70, d): headsetLog(d)
        default: input.handle(m)
        }
        #if DEBUG
        if case let .pointer(s, _, _, u, v) = m, let p = CGEvent(source: nil)?.location { log("pointer \(s) \(u),\(v) -> \(p) on \(monitors.frame(of: s) ?? .zero) allowed \(InputInjector.allowed)") }
        #endif
    }

    /// The headset's own log, so one file saved on the Mac has both. The first byte is 1 when it starts over.
    private func headsetLog(_ d: Data) {
        guard let first = d.first else { return }
        if first == 1 { LogFile.headset.startOver() }
        LogFile.headset.write(raw: Data(d.dropFirst()))
    }

    /// Once a second is too much for the log; every fifth is enough to see a trend.
    private func report(_ d: Data) {
        let stats = monitors.stats()
        reportCount += 1
        guard reportCount % 5 == 1 else { return }
        for (id, e) in stats.sorted(by: { $0.key < $1.key }) {
            log("Monitor \(id): \(e.frames) frames, \(e.bytes / 1000) KB, shown to encoded \(e.total.summary), dropped \(e.dropped), errors \(e.errors)")
        }
        log("Headset: \(String(decoding: d.prefix(1000), as: UTF8.self))")
    }

    private func closed(_ l: Link, _ why: String) {
        links[ObjectIdentifier(l)] = nil
        endPairing(l)
        guard active === l else { if active == nil, removal == nil { status(.waiting) }; return }
        log("Disconnected: \(why)")
        active = nil
        input.releaseAll()
        followCursor(false)
        monitors.detach()
        media?.stop()
        media = nil
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
        activity = nil
        if l.isFinal { removeMonitors(); return }
        status(.keeping)
        let r = DispatchWorkItem { [weak self] in self?.removeMonitors() }
        removal = r
        queue.asyncAfter(deadline: .now() + Self.keepDisplays, execute: r)
    }

    /// Removes every monitor and lets the Mac sleep normally again.
    private func removeMonitors(_ done: (() -> Void)? = nil) {
        removal?.cancel()
        removal = nil
        if active == nil { status(.waiting); keepAwake(false) }
        let finished = Finished()
        Task { [monitors] in
            await monitors.removeAll()
            finished.value = true
            await offMain { MonitorSet.endLeftoverMirroring() }
            done?()
        }
        queue.asyncAfter(deadline: .now() + 8) { [self] in
            // A headset that connected meanwhile has new monitors, which are wanted.
            guard !finished.value, active == nil else { return }
            log(Problem.displayLayout.says("Removing the monitors took too long, ending them by force"))
            monitors.killAll()
        }
    }

    private func checkLinks() {
        let now = Date()
        for l in links.values {
            if now.timeIntervalSince(l.lastHeard) > 4 { l.close(Problem.headsetSilent.says("The headset stopped responding")) }
            if l.state != .ready, now.timeIntervalSince(l.opened) > 120 { l.close("Pairing took too long") }
        }
    }

    /// Ends the session and puts the Mac's displays back right away.
    func disconnect() {
        queue.async { [self] in
            guard let l = active else { return }
            l.isFinal = true
            l.goodbye("user", "Disconnected on the Mac.")
        }
    }

    /// The way back to normal displays, whatever state things are in.
    func restore() {
        queue.async { [self] in
            closedUntil = Date().addingTimeInterval(Self.quietAfterRestore)
            if active != nil { disconnect(); return }
            removeMonitors { MonitorSet.endLeftoverMirroring() }
        }
    }

    /// Before the app quits. `done` runs on any thread.
    func shutdown(_ done: @escaping () -> Void) {
        queue.async { [self] in
            listener?.cancel()
            if let l = active { l.isFinal = true; l.goodbye("user", "QuestMac was closed on the Mac.") }
            removeMonitors { [self] in lidQueue.async { [self] in lid.release(); done() } }
        }
    }

    func forget(_ id: String) {
        store.remove(id: id)
        queue.async { [self] in
            for l in links.values where l.state == .ready && l.peerID == id {
                l.isFinal = true
                l.goodbye("forgotten", "This headset was removed on the Mac. Pair it again to use it.")
            }
        }
    }

    private func status(_ s: Status) { DispatchQueue.main.async { self.onStatus?(s) } }
}

/// Set once from one task and read from a timer.
private final class Finished: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    var value: Bool { get { lock.withLock { done } } set { lock.withLock { done = newValue } } }
}
