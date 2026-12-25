import CoreGraphics
import DisplayHostKit
import Foundation
import MacStream
import QuestMacCore
import ScreenCaptureKit

/// Makes the Mac's displays match what the headset wants, and streams each of them.
///
/// Every request only records what is wanted and wakes one worker. The worker compares that with
/// what exists and fixes the difference, so display changes never overlap and only the newest
/// request counts. Callbacks come from the worker, one at a time.
final class MonitorSet: @unchecked Sendable {
    var onReport: ((MonitorsReport) -> Void)?
    var onStream: ((StreamInfo) -> Void)?
    var onStreamStop: ((Int) -> Void)?

    /// One virtual display. Only the worker changes it, with the lock held.
    private struct Screen {
        let display: HostedDisplay
        /// The size that was asked for, to notice when it changes.
        var asked: Size
        /// The size it really has, in points.
        var points: Size
        var retina: Bool
        var text = ""
    }
    struct Size: Equatable { var width, height: Int }
    struct Attempt: Equatable { var points: Size; var retina: Bool }

    private struct Video {
        let generation: Int
        let link: MediaLink
        let source: Source
        let capture: Capture
        var plan: StreamPlan.Stream
    }
    /// What a video shows. If any of it changes the video starts over.
    private struct Source: Equatable { var display: CGDirectDisplayID; var points: Size; var retina: Bool }

    private static let mostMonitors = 6

    private let lock = NSLock()
    // Guarded by `lock`.
    private var wanted: WantedMonitors?
    private var levels: [Int: Int] = [:]
    private var link: MediaLink?
    private var screens: [Int: Screen] = [:]
    private var videos: [Int: Video] = [:]
    private var generations: [Int: Int] = [:]
    private var bounds: [CGDirectDisplayID: CGRect] = [:]
    private var builtin: CGDirectDisplayID?
    private var mainOn = false
    /// Different monitors are wanted than the running pass knows. Looking around doesn't count.
    private var newer = false
    private var dirty = false, working = false, boundsStale = true, checkPending = false, reportAgain = false
    /// Videos that ended by themselves, by generation.
    private var ended: [Int: (generation: Int, why: String)] = [:]
    private var idle: [CheckedContinuation<Void, Never>] = []
    private var max = MonitorSet.mostMonitors
    private var cause: String?
    /// Monitors that failed, with the size that failed. A new size or retry() tries again.
    private var failures: [Int: (asked: Size, text: String)] = [:]

    // Only the worker touches these.
    private var lastReport: MonitorsReport?
    private var mirroredTo: CGDirectDisplayID?
    private var mirrorRefused: CGDirectDisplayID?
    private var mainSize = Size(width: 0, height: 0)
    private var placed: [Arrangement.Place] = []
    private var recreated: [Int: Date] = [:]
    private var refused: Set<Int> = []
    private var mainText = ""

    /// Only touched on `timers`.
    private var restarts: [Int: [Date]] = [:]
    private let timers = DispatchQueue(label: "questmac.monitors")
    private var watch: DispatchSourceTimer?

    init() {
        CGDisplayRegisterReconfigurationCallback(displaysReconfigured, Unmanaged.passUnretained(self).toOpaque())
        let t = DispatchSource.makeTimerSource(queue: timers)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in self?.checkHelpers() }
        t.resume()
        watch = t
    }

    deinit {
        watch?.cancel()
        CGDisplayRemoveReconfigurationCallback(displaysReconfigured, Unmanaged.passUnretained(self).toOpaque())
    }

    // MARK: requests, from any thread

    /// Streams everything to this link, starting with new keyframes. The displays stay as they are.
    func attach(_ link: MediaLink) {
        link.onKeyframe = { [weak self] in self?.requestKeyframe($0) }
        lock.withLock { self.link = link; levels = [:]; reportAgain = true }
        wake()
    }

    /// Stops the video. Displays and mirroring stay, so windows keep their places.
    func detach() {
        lock.withLock { link = nil }
        wake()
    }

    func want(_ w: WantedMonitors) {
        lock.withLock { wanted = w; newer = true }
        wake()
    }

    func view(_ levels: [Int: Int]) {
        lock.withLock { self.levels = levels }
        wake()
    }

    /// Tries failed monitors again, and more monitors than worked before.
    func retry() {
        lock.withLock { failures = [:]; max = Self.mostMonitors; cause = nil }
        wake()
    }

    /// Removes every display and ends mirroring. Returns when it is done. Safe to call twice.
    func removeAll() async {
        lock.withLock {
            link = nil; levels = [:]; failures = [:]; max = Self.mostMonitors; cause = nil
            wanted = WantedMonitors(rev: 0, primary: 0, main: false, monitors: [])
            newer = true
        }
        await withCheckedContinuation { c in
            lock.withLock { idle.append(c) }
            wake()
        }
    }

    /// The last resort when removing them properly hangs: a virtual display can't outlive its helper process.
    func killAll() {
        let left = lock.withLock { screens.values.map(\.display) }
        for d in left where d.isRunning { kill(d.pid, SIGKILL) }
    }

    func requestKeyframe(_ stream: Int) { lock.withLock { videos[stream] }?.capture.encoder.requestKeyframe() }

    func stats() -> [Int: Encoder.Stats] { lock.withLock { videos }.mapValues { $0.capture.encoder.take() } }

    func displayID(_ monitor: Int) -> CGDirectDisplayID? {
        lock.withLock { monitor == 0 ? (mainOn ? builtin : nil) : screens[monitor]?.display.id }
    }

    /// Where a monitor is on the Mac's desktop, as of the last check.
    func frame(of monitor: Int) -> CGRect? {
        lock.withLock {
            guard let id = monitor == 0 ? (mainOn ? builtin : nil) : screens[monitor]?.display.id else { return nil }
            return bounds[id]
        }
    }

    /// The monitor under this point. The mirrored built-in screen shows the primary one, so it counts as that.
    func monitor(at p: CGPoint) -> Int? {
        lock.withLock {
            if let hit = screens.first(where: { bounds[$0.value.display.id]?.contains(p) ?? false }) { return hit.key }
            if mainOn, let builtin, bounds[builtin]?.contains(p) ?? false { return 0 }
            return nil
        }
    }

    /// Ends mirroring that a crash left behind. Only touches mirroring onto one of our own monitors,
    /// never one the person set up. Blocks: not on the main thread.
    static func endLeftoverMirroring() {
        guard let id = Arrangement.builtin() else { return }
        let master = CGDisplayMirrorsDisplay(id)
        guard master != kCGNullDirectDisplay, isOurs(master) else { return }
        log("Ending mirroring left over from last time")
        Arrangement.mirror(id, onto: nil)
    }

    private static func isOurs(_ id: CGDirectDisplayID) -> Bool {
        CGDisplayVendorNumber(id) == virtualVendor && (101...131).contains(CGDisplaySerialNumber(id))
    }
    /// Set by CVirtualDisplay.m.
    private static let virtualVendor: UInt32 = 0x514D

    // MARK: pure decisions

    /// Sizes to try for a monitor of this many points, best first.
    static func attempts(width: Int, height: Int) -> [Attempt] {
        func round(_ v: Int, _ step: Int) -> Int { Swift.max(step, (v + step / 2) / step * step) }
        var list: [Attempt] = []
        if DisplayPlan.retina(width: width, height: height) { list.append(.init(points: .init(width: width, height: height), retina: true)) }
        for step in [8, 16, 32] {
            let a = Attempt(points: .init(width: Swift.min(5120, round(width, step)), height: Swift.min(2880, round(height, step))), retina: false)
            if !list.contains(a) { list.append(a) }
        }
        return list
    }

    static func adjustedText(asked: Size, got: Size) -> String {
        asked == got ? "" : Problem.sizeRefused.says("This monitor runs at \(got.width) by \(got.height), the closest size the Mac accepts.")
    }

    /// The monitor that gets the menu bar: the wanted one, or the lowest that exists.
    static func primary(wanted: Int, existing: [Int]) -> Int? { existing.contains(wanted) ? wanted : existing.min() }

    // MARK: worker

    private func wake() {
        let start = lock.withLock { () -> Bool in
            dirty = true
            defer { working = true }
            return !working
        }
        if start { Task { await work() } }
    }

    private func work() async {
        while true {
            let more = lock.withLock { () -> Bool in
                if dirty { dirty = false; newer = false; return true }
                working = false
                return false
            }
            guard more else { break }
            await apply()
        }
        let waiting = lock.withLock { () -> [CheckedContinuation<Void, Never>] in
            // Woken again meanwhile: the next run answers.
            guard !working else { return [] }
            defer { idle = [] }
            return idle
        }
        waiting.forEach { $0.resume() }
    }

    /// Something newer is wanted, so finishing this pass would be wasted work.
    private var outdated: Bool { lock.withLock { newer } }

    private func apply() async {
        guard let want = lock.withLock({ wanted }) else { return }
        await dropDeadHelpers()
        let have = lock.withLock { screens.map { HaveMonitor(id: $0.key, width: $0.value.asked.width, height: $0.value.asked.height, name: $0.value.display.name) } }
        var plan = Reconcile(have: have, want: want, max: lock.withLock { max })
        refused = Set(plan.refused.map(\.id))
        let kept = have.count - plan.remove.count
        let mainFits = kept + 1 <= lock.withLock { max }
        mainText = want.main && !mainFits ? limitReason(max: lock.withLock { max }, cause: lock.withLock { cause }) : ""
        let wantMain = want.main && mainFits

        // End mirroring before its target goes away, so the built-in screen is never left without a picture.
        let leaving = Set(lock.withLock { plan.remove.compactMap { screens[$0]?.display.id } })
        if let to = mirroredTo, wantMain || leaving.contains(to) { await endMirroring() }

        for id in plan.remove {
            await stopVideo(id)
            guard let s = lock.withLock({ screens.removeValue(forKey: id) }) else { continue }
            _ = await offMain { s.display.close() }
            changedDisplays()
            log("Removed monitor \(id)")
        }
        // A size that failed is only tried again when it changes or the person asks.
        lock.withLock {
            failures = failures.filter { f in want.monitors.contains { $0.id == f.key && Size(width: $0.w, height: $0.h) == f.value.asked } }
            plan.create.removeAll { failures[$0.id] != nil }
        }
        report(want, wantMain: wantMain)

        for m in plan.resize {
            if outdated { return }
            await resize(m)
            report(want, wantMain: wantMain)
        }
        for m in plan.create {
            if outdated { return }
            await create(m)
            report(want, wantMain: wantMain)
        }
        if outdated { return }
        await arrange(want, wantMain: wantMain)
        await refreshBounds(wantMain: wantMain)
        report(want, wantMain: wantMain)
        await stream(want)
        report(want, wantMain: wantMain)
    }

    private func changedDisplays() { placed = []; lock.withLock { boundsStale = true } }

    // MARK: displays

    private func create(_ m: WantedMonitor) async {
        let asked = Size(width: m.w, height: m.h)
        do {
            let screen = try await offMain { () throws -> Screen in
                // The serial lets macOS remember where each monitor and its windows go.
                let d = try HostedDisplay(name: m.name, serial: UInt32(100 + m.id), maxWidth: 5120, maxHeight: 2880)
                do {
                    let got = try Self.fit(d, asked)
                    return Screen(display: d, asked: asked, points: got.points, retina: got.retina, text: Self.adjustedText(asked: asked, got: got.points))
                } catch { d.close(); throw error }
            }
            lock.withLock { screens[m.id] = screen }
            log("Monitor \(m.id): \(screen.points.width)x\(screen.points.height)\(screen.retina ? " Retina" : ""), display \(screen.display.id)")
        } catch {
            log("Monitor \(m.id) failed: \(error.localizedDescription)")
            lock.withLock {
                if screens.isEmpty {
                    failures[m.id] = (asked, Problem.monitorFailed.says("The Mac couldn't make this monitor. Try again, or restart the Mac if it keeps happening."))
                } else {
                    // The others work, so this is most likely this Mac's limit.
                    max = screens.count + (mainOn ? 1 : 0)
                    cause = Problem.monitorLimit.says("This Mac can't add more monitors than the \(max) it has now.")
                    refused.insert(m.id)
                }
            }
        }
        changedDisplays()
    }

    private func resize(_ m: WantedMonitor) async {
        guard var screen = lock.withLock({ screens[m.id] }) else { return }
        let asked = Size(width: m.w, height: m.h), display = screen.display
        screen.asked = asked
        if let got = try? await offMain({ try Self.fit(display, asked) }) {
            screen.points = got.points; screen.retina = got.retina
            screen.text = Self.adjustedText(asked: asked, got: got.points)
        } else if let mode = await offMain({ display.currentMode() }) {
            screen.points = Size(width: mode.width, height: mode.height); screen.retina = mode.isRetina
            screen.text = Problem.sizeRefused.says("The Mac didn't accept that size. This monitor stays at \(mode.width) by \(mode.height).")
        }
        let done = screen
        lock.withLock { screens[m.id] = done }
        changedDisplays()
    }

    /// Blocks. Switches to the best size the Mac takes.
    private static func fit(_ d: HostedDisplay, _ asked: Size) throws -> Attempt {
        var failure: Error = HostError(message: "No size to try")
        for a in attempts(width: asked.width, height: asked.height) {
            let scale = a.retina ? 2 : 1
            do {
                try d.resize(width: UInt32(a.points.width * scale), height: UInt32(a.points.height * scale), hiDPI: a.retina)
                return a
            } catch {
                failure = error
                log("\(a.points.width)x\(a.points.height)\(a.retina ? " Retina" : "") refused: \(error.localizedDescription)")
                guard d.isRunning else { break }
            }
        }
        throw failure
    }

    /// Displays whose helper process died are forgotten, and made again, at most every 10 s each.
    private func dropDeadHelpers() async {
        let dead = lock.withLock { screens.filter { !$0.value.display.isRunning } }
        for (id, screen) in dead {
            if let last = recreated[id], Date().timeIntervalSince(last) < 10 { continue }
            log("The helper of monitor \(id) stopped; making the monitor again")
            recreated[id] = Date()
            await stopVideo(id)
            if mirroredTo == screen.display.id { mirroredTo = nil }
            lock.withLock { screens[id] = nil }
            _ = await offMain { screen.display.close() }
            changedDisplays()
        }
    }

    // MARK: main screen and positions

    private func arrange(_ want: WantedMonitors, wantMain: Bool) async {
        let id = await offMain { LidGuard.isClosed() == true ? nil : Arrangement.builtin() }
        lock.withLock { builtin = id }
        let ids = lock.withLock { screens.mapValues { $0.display.id } }
        if let id {
            // While mirrored it has the size of the other monitor, so remember its own.
            if mirroredTo == nil {
                let own = CGDisplayCopyDisplayMode(id).map { Size(width: $0.width, height: $0.height) }
                if let own { mainSize = own }
            }
            let master = Self.primary(wanted: want.primary, existing: Array(ids.keys)).flatMap { ids[$0] }
            if !wantMain, let master {
                if mirroredTo != master, mirrorRefused != master {
                    let done = await offMain { Arrangement.mirror(id, onto: master) }
                    if done { mirroredTo = master; mirrorRefused = nil } else { mirrorRefused = master; log(Problem.displayLayout.says("macOS refused to hide the built-in screen")) }
                    changedDisplays()
                }
            } else if mirroredTo != nil { await endMirroring() }
        } else {
            // The lid is closed. Mirroring starts again when the screen comes back.
            mirroredTo = nil
            mirrorRefused = nil
        }

        var places: [Arrangement.Place] = []
        for m in want.monitors {
            guard let d = m.id == 0 ? (wantMain ? id : nil) : ids[m.id] else { continue }
            places.append(.init(id: d, x: Int32(clamping: m.x), y: Int32(clamping: m.y)))
        }
        if places != placed, !places.isEmpty {
            let list = places
            if await offMain({ Arrangement.place(list) }) == false { log(Problem.displayLayout.says("macOS refused the monitor positions")) }
            lock.withLock { boundsStale = true }
            placed = places
        }
    }

    private func endMirroring() async {
        guard mirroredTo != nil else { return }
        mirroredTo = nil
        mirrorRefused = nil
        if let id = await offMain({ Arrangement.builtin() }), await offMain({ Arrangement.mirror(id, onto: nil) }) == false {
            log(Problem.displayLayout.says("macOS refused to bring back the built-in screen"))
        }
        changedDisplays()
    }

    private func refreshBounds(wantMain: Bool) async {
        let id = lock.withLock { builtin }
        guard lock.withLock({ boundsStale || mainOn != (wantMain && id != nil) }) else { return }
        // After mirroring ends, the built-in screen takes a moment to come back.
        let found = await offMain { () -> [CGDirectDisplayID: CGRect] in
            var b = Arrangement.bounds() ?? [:]
            if wantMain, let id { waitUntil(5, poll: 0.25) { b = Arrangement.bounds() ?? b; return b[id] != nil } }
            return b
        }
        lock.withLock {
            bounds = found
            boundsStale = false
            mainOn = wantMain && id.map { found[$0] != nil } ?? false
        }
        if let id, wantMain, let b = found[id] { mainSize = Size(width: Int(b.width), height: Int(b.height)) }
    }

    // MARK: video

    private func stream(_ want: WantedMonitors) async {
        let (link, levels, screens, builtin, mainOn, failures) = lock.withLock { (self.link, self.levels, self.screens, self.builtin, self.mainOn, self.failures) }
        var sources: [Int: Source] = [:], names: [Int: String] = [:]
        if link != nil, CGPreflightScreenCaptureAccess() {
            for m in want.monitors where !m.hidden && failures[m.id] == nil {
                names[m.id] = m.name
                if m.id == 0 { if mainOn, let builtin { sources[0] = Source(display: builtin, points: mainSize, retina: true) } }
                else if let s = screens[m.id], s.display.isRunning { sources[m.id] = Source(display: s.display.id, points: s.points, retina: s.retina) }
            }
        }
        let asks = sources.keys.sorted().map { id in
            StreamPlan.Ask(id: id, width: sources[id]!.points.width, height: sources[id]!.points.height, retina: sources[id]!.retina, level: levels[id] ?? 2)
        }
        let plans = StreamPlan.plan(asks)
        let showing = Set(plans.map(\.id))
        for id in lock.withLock({ Array(videos.keys) }) where !showing.contains(id) { await stopVideo(id) }
        guard let link else { return }

        for p in plans {
            // Looking around changes only rates, which is quick. A newer request can wait for that, not for a restart.
            let old = lock.withLock { videos[p.id] }
            let trouble = lock.withLock { ended[p.id] }
            let alive = old != nil && trouble?.generation != old?.generation
            if alive, let old, old.link === link, old.source == sources[p.id], old.plan.width == p.width, old.plan.height == p.height {
                if old.plan != p {
                    if old.plan.fps != p.fps { await old.capture.setRate(fps: p.fps) }
                    old.capture.encoder.setRate(fps: p.fps, bitrate: p.bitrate)
                    lock.withLock { videos[p.id]?.plan = p }
                }
                continue
            }
            if outdated { return }
            if old != nil, !alive { await stopVideo(p.id, quietly: true) }
            await startVideo(p, sources[p.id]!, name: names[p.id] ?? "Monitor", link)
        }
    }

    private func startVideo(_ p: StreamPlan.Stream, _ source: Source, name: String, _ link: MediaLink) async {
        let id = p.id
        let old = lock.withLock { videos[id] }
        let generation = lock.withLock { () -> Int in let g = (generations[id] ?? 0) + 1; generations[id] = g; ended[id] = nil; return g }
        do {
            let target = try await Self.captureTarget(source.display)
            // From here the old video's frames are dropped, because `generations` moved on.
            let encoder = try Encoder(width: p.width, height: p.height, fps: p.fps, bitrate: p.bitrate) { [weak self] f in
                guard let self else { return }
                self.lock.withLock { if self.generations[id] == generation { link.send(f, stream: id) } }
            }
            encoder.onError = { [weak self] why in self?.videoEnded(id, generation, why) }
            let capture: Capture
            do { capture = try Capture(display: target, encoder: encoder, width: p.width, height: p.height, fps: p.fps) } catch { encoder.stop(); throw error }
            capture.onStop = { [weak self] why in self?.videoEnded(id, generation, why) }
            lock.withLock {
                ended[id] = nil
                videos[id] = Video(generation: generation, link: link, source: source, capture: capture, plan: p)
            }
            // Announced before the first picture leaves, with the number that picture gets.
            onStream?(StreamInfo(stream: id, width: p.width, height: p.height, fps: p.fps, name: name, firstFrame: link.nextFrame(id)))
            try await capture.start()
            await old?.capture.stop()
        } catch {
            await old?.capture.stop()
            // The old video has ended, so it must not look alive to the next pass.
            let lost = lock.withLock { () -> Bool in
                guard let v = videos[id], v.generation != generation else { return false }
                videos[id] = nil
                return true
            }
            if lost { onStreamStop?(id) }
            videoEnded(id, generation, error.localizedDescription)
        }
    }

    /// macOS offers a new display for capture a moment after it appears.
    private static func captureTarget(_ id: CGDirectDisplayID) async throws -> SCDisplay {
        for _ in 0..<10 {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
            if let d = content.displays.first(where: { $0.displayID == id }) { return d }
            try await Task.sleep(for: .milliseconds(300))
        }
        throw HostError(message: "macOS isn't offering this monitor for capture")
    }

    /// `quietly` when a new video follows at once, so the headset keeps the last picture.
    private func stopVideo(_ id: Int, quietly: Bool = false) async {
        let old = lock.withLock { () -> Video? in
            generations[id] = (generations[id] ?? 0) + 1
            ended[id] = nil
            return videos.removeValue(forKey: id)
        }
        guard let old else { return }
        await old.capture.stop()
        if !quietly { old.link.forget(id); onStreamStop?(id) }
    }

    /// A capture or encoder ended by itself. Any thread.
    private func videoEnded(_ id: Int, _ generation: Int, _ why: String) {
        let mine = lock.withLock { () -> Bool in
            guard generations[id] == generation, ended[id] == nil else { return false }
            ended[id] = (generation, why)
            return true
        }
        guard mine else { return }
        log("The video of monitor \(id) ended: \(why)")
        timers.asyncAfter(deadline: .now() + 1) { [weak self] in self?.restart(id, why) }
    }

    private func restart(_ id: Int, _ why: String) {
        let now = Date()
        let recent = (restarts[id] ?? []).filter { now.timeIntervalSince($0) < 60 } + [now]
        restarts[id] = recent
        if recent.count > 5 {
            restarts[id] = nil
            lock.withLock {
                let asked = wanted?.monitors.first { $0.id == id }.map { Size(width: $0.w, height: $0.h) }
                if let asked { failures[id] = (asked, Problem.captureStopped.says("macOS stopped sharing this monitor: \(why)")) }
            }
        }
        wake()
    }

    // MARK: report

    private func report(_ want: WantedMonitors, wantMain: Bool) {
        let r = lock.withLock { () -> MonitorsReport in
            let states = want.monitors.filter { $0.id != 0 }.map { m -> MonitorState in
                if let f = failures[m.id] { return .init(id: m.id, state: "failed", w: m.w, h: m.h, text: f.text) }
                if let s = screens[m.id], s.asked == Size(width: m.w, height: m.h) {
                    return .init(id: m.id, state: s.text.isEmpty ? "on" : "adjusted", w: s.points.width, h: s.points.height, text: s.text)
                }
                if refused.contains(m.id) { return .init(id: m.id, state: "failed", w: m.w, h: m.h, text: limitReason(max: max, cause: cause)) }
                return .init(id: m.id, state: "starting", w: m.w, h: m.h)
            }
            let available = builtin != nil
            let text = !available ? Problem.lidClosed.says("Open the MacBook's lid to use its own screen as a monitor.") : (failures[0]?.text ?? mainText)
            let full = screens.count + (mainOn ? 1 : 0) >= max
            return MonitorsReport(rev: want.rev, max: max, why: full ? limitReason(max: max, cause: cause) : "", monitors: states,
                                  main: .init(available: available, on: mainOn, w: mainSize.width, h: mainSize.height, text: text))
        }
        let again = lock.withLock { () -> Bool in defer { reportAgain = false }; return reportAgain }
        guard again || r != lastReport else { return }
        lastReport = r
        onReport?(r)
    }

    // MARK: watching the Mac

    /// Several calls arrive for one change, so look once, half a second later.
    fileprivate func displaysChanged() {
        let first = lock.withLock { () -> Bool in defer { checkPending = true }; return !checkPending }
        guard first else { return }
        timers.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self else { return }
            self.lock.withLock { self.checkPending = false; self.boundsStale = true }
            self.wake()
        }
    }

    private func checkHelpers() {
        if lock.withLock({ screens.values.contains { !$0.display.isRunning } }) { wake() }
    }
}

/// A C callback can't capture anything, so the object comes in through `info`.
private func displaysReconfigured(_ display: CGDirectDisplayID, _ flags: CGDisplayChangeSummaryFlags, _ info: UnsafeMutableRawPointer?) {
    guard let info, !flags.contains(.beginConfigurationFlag) else { return }
    Unmanaged<MonitorSet>.fromOpaque(info).takeUnretainedValue().displaysChanged()
}
