import AppKit
import DisplayHostKit
import CVirtualDisplay
import Foundation
import IOKit.pwr_mgt
import MacStream
import ScreenCaptureKit
import VideoToolbox

let out = Report.shared

struct Size { var w: UInt32, h: UInt32 }
/// Default arc: 16:9 in the middle, two ultrawides at the sides.
let arc = [Size(w: 2560, h: 1440), Size(w: 3440, h: 1440), Size(w: 3440, h: 1440)]

/// Runs blocking display work away from the main thread.
func offMain<T>(_ work: @escaping () throws -> T) async throws -> T {
    try await withCheckedThrowingContinuation { c in
        DispatchQueue.global(qos: .userInitiated).async { c.resume(with: Result(catching: work)) }
    }
}

func openDisplay(_ i: Int, _ s: Size, hiDPI: Bool = false) throws -> HostedDisplay {
    let d = try HostedDisplay(name: "Quest Monitor \(i + 1)", serial: UInt32(100 + i), maxWidth: max(s.w, 5120), maxHeight: max(s.h, 2880))
    do { try d.resize(width: s.w, height: s.h, hiDPI: hiDPI) } catch { d.close(); throw error }
    return d
}

func probeInfo() {
    out.section("System")
    out.line("Model \(SystemInfo.sysctl("hw.model")), \(SystemInfo.sysctl("machdep.cpu.brand_string")), \(ProcessInfo.processInfo.physicalMemory >> 30) GB")
    out.line("macOS \(ProcessInfo.processInfo.operatingSystemVersionString)")
    out.line("On power: \(SystemInfo.onPower), lid closed: \(SystemInfo.lidClosed.map(String.init) ?? "no lid"), thermal: \(SystemInfo.thermal)")
    for id in activeDisplays() {
        let b = CGDisplayBounds(id)
        out.line("Display \(id): \(Int(b.width))x\(Int(b.height)) pt\(CGDisplayIsBuiltin(id) != 0 ? ", built-in" : "")\(CGDisplayIsMain(id) != 0 ? ", main" : "")")
    }
    let missing = QMVirtualDisplay.missingAPI()
    out.check(missing == nil, "Private virtual display API \(missing.map { "is missing \($0)" } ?? "is present")")
    for s in arc + [Size(w: 3840, h: 2160), Size(w: 5120, h: 2880)] {
        var results: [String] = []
        for low in [true, false] {
            var session: VTCompressionSession?
            let status = Encoder.make(width: Int32(s.w), height: Int32(s.h), lowLatency: low, out: &session)
            if let session { VTCompressionSessionInvalidate(session) }
            results.append("\(low ? "low-latency" : "standard") \(status == noErr ? "yes" : "no (\(status))")")
        }
        out.line("Hardware HEVC \(s.w)x\(s.h): \(results.joined(separator: ", "))")
    }
}

/// How many virtual displays does this Mac allow?
func probeDisplays(max limit: Int) {
    out.section("How many virtual displays")
    var open: [HostedDisplay] = []
    for i in 0..<limit {
        do {
            let d = try openDisplay(i, Size(w: 1920, h: 1080))
            open.append(d)
            out.line("Display \(i + 1) active (id \(d.id))")
        } catch { out.line("Stopped at display \(i + 1): \(error.localizedDescription)"); break }
    }
    let together = open.filter(\.isActive).count
        out.check(together == open.count, "\(together) of \(open.count) active at the same time")
        out.check(open.count >= 3, "\(open.count) virtual displays at once\(open.count == limit ? " (test limit, real maximum may be higher)" : "")")
    let removed = open.allSatisfy { $0.close() }
    out.check(removed, "All virtual displays removed cleanly (active now: \(activeDisplays()))")
}

/// Live resize, Retina, removal after resize, and cleanup after a crash.
func probeResize() {
    out.section("Changing resolution live")
    do {
        let d = try openDisplay(0, Size(w: 1920, h: 1080))
        let id = d.id
        for (s, hi) in [(Size(w: 2560, h: 1440), false), (Size(w: 3440, h: 1440), false), (Size(w: 1080, h: 1920), false),
                        (Size(w: 1234, h: 778), false), (Size(w: 2560, h: 1440), true), (Size(w: 3840, h: 2160), true)] {
            do {
                let t = try d.resize(width: s.w, height: s.h, hiDPI: hi)
                out.check(d.isActive && d.id == id, String(format: "%dx%d%@ in %.0f ms, %d repeats, now %@", s.w, s.h, hi ? " Retina" : "", t * 1000, d.repeats,
                                                          d.currentMode().map(String.init(describing:)) ?? "unknown"))
            } catch { out.check(false, "\(s.w)x\(s.h)\(hi ? " Retina" : ""): \(error.localizedDescription)") }
        }
        out.check(d.close(), "Display removed after its resolution was changed (active now: \(activeDisplays()))")
        let c = try openDisplay(1, Size(w: 1920, h: 1080))
        out.check(c.crash(), "Display disappears when its helper is killed (active now: \(activeDisplays()))")
    } catch { out.check(false, error.localizedDescription) }
}

@MainActor
func startCaptures(_ displays: [HostedDisplay], sizes: [Size], fps: Int) async throws -> [Capture] {
    let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
    var captures: [Capture] = []
    do {
        for (d, s) in zip(displays, sizes) {
            guard let sc = content.displays.first(where: { $0.displayID == d.id }) else { throw HostError(message: "ScreenCaptureKit can't see display \(d.id)") }
            // 0.1 bit per pixel keeps text clean without swamping Wi-Fi.
            let encoder = try Encoder(width: Int(s.w), height: Int(s.h), fps: fps, bitrate: Int(Double(Int(s.w) * Int(s.h) * fps) * 0.1))
            let c = try Capture(display: sc, encoder: encoder, width: Int(s.w), height: Int(s.h), fps: fps)
            captures.append(c)
            try await c.start()
        }
    } catch {
        for c in captures { await c.stop() }
        throw error
    }
    return captures
}

func screenPermission() -> Bool {
    if CGPreflightScreenCaptureAccess() { return true }
    CGRequestScreenCaptureAccess()
    out.check(false, "No screen recording permission. Open System Settings > Privacy & Security > Screen & System Audio Recording, allow your terminal app, quit and reopen it, then run this again.")
    return false
}

@MainActor
func probeCapture(seconds: Double) async {
    out.section("Capture and encode, scrolling text on every display")
    guard screenPermission() else { return }
    for (count, fps) in [(1, 60), (2, 60), (3, 60), (3, 30)] {
        var displays: [HostedDisplay] = [], windows: [ScrollWindow] = []
        do {
            for i in 0..<count { displays.append(try await offMain { try openDisplay(i, arc[i]) }) }
            try await Task.sleep(for: .seconds(1))
            windows = displays.map { ScrollWindow.open(on: $0.id) }
            let captures = try await startCaptures(displays, sizes: arc, fps: fps)
            try await Task.sleep(for: .seconds(1))
            for c in captures { _ = c.take(); _ = c.encoder.take() }
            let start = Date()
            try await Task.sleep(for: .seconds(seconds))
            let elapsed = Date().timeIntervalSince(start)
            out.line("-- \(count) display(s), \(fps) fps target")
            var worst = Double.infinity
            for c in captures {
                let cap = c.take(), enc = c.encoder.take()
                let rate = Double(enc.frames) / elapsed
                worst = min(worst, rate)
                out.line(String(format: "   %dx%d: %.1f fps, shown-to-encoded %@ (capture %@, encode %@), %.1f Mbps, dropped %d, errors %d%@%@",
                                c.width, c.height, rate, enc.total.summary, cap.delay.summary, enc.latency.summary, Double(enc.bytes) * 8 / elapsed / 1e6,
                                enc.dropped, enc.errors, c.encoder.lowLatency ? "" : ", standard encoder", cap.error.map { ", STOPPED: \($0)" } ?? ""))
                await c.stop()
            }
            out.check(worst >= Double(fps) * 0.9, String(format: "Slowest display reached %.1f of %d fps (thermal %@)", worst, fps, SystemInfo.thermal))
        } catch { out.check(false, "\(count) display(s) at \(fps) fps: \(error.localizedDescription)") }
        windows.forEach { $0.close() }
        let finished = displays
        _ = try? await offMain { finished.forEach { $0.close() } }
        try? await Task.sleep(for: .seconds(1))
    }
}

/// Runs while you close the lid. Everything is judged from wall-clock gaps, because clocks pause in sleep.
@MainActor
func probeLid(seconds: Double) async {
    out.section("Lid-closed session")
    guard screenPermission() else { return }
    out.line("Sleep override active: \(SystemInfo.sleepDisabled), on power: \(SystemInfo.onPower)")
    let assertions = SystemInfo.holdAwake()
    defer { assertions.forEach { IOPMAssertionRelease($0) } }
    do {
        let d = try await offMain { try openDisplay(0, arc[0]) }
        try await Task.sleep(for: .seconds(1))
        let w = ScrollWindow.open(on: d.id)
        let captures = try await startCaptures([d], sizes: [arc[0]], fps: 60)
        out.line("Close the lid within 10 seconds, wait about \(Int(seconds)) seconds, then open it.")
        let start = Date()
        var last = start, closed = 0.0, frames = 0, longestGap = 0.0, lostDisplay = false, wasClosed = false
        while Date().timeIntervalSince(start) < seconds + 25 {
            try await Task.sleep(for: .milliseconds(500))
            let now = Date(), gap = now.timeIntervalSince(last), n = captures[0].encoder.take().frames
            last = now
            let isClosed = SystemInfo.lidClosed ?? false
            if isClosed || wasClosed { longestGap = max(longestGap, gap) }
            if isClosed {
                closed += gap; frames += n
                if try await !offMain({ d.isActive }) { lostDisplay = true }
            }
            if isClosed != wasClosed { out.line(String(format: "%5.1fs lid %@, displays %@", now.timeIntervalSince(start), isClosed ? "closed" : "open", "\(activeDisplays())")) }
            if wasClosed && !isClosed { break }
            wasClosed = isClosed
        }
        let cap = captures[0].take()
        for c in captures { await c.stop() }
        w.close()
        _ = try await offMain { d.close() }
        guard closed > 5 else { out.check(false, "The lid was closed for only \(Int(closed)) s, so there is no result. Run it again."); return }
        out.check(longestGap < 3, String(format: "Mac stayed awake (longest pause %.1f s)", longestGap))
        out.check(!lostDisplay, "Virtual display stayed active")
        out.check(cap.error == nil && Double(frames) / closed > 30, String(format: "%.1f fps captured and encoded over %.0f s with the lid closed%@", Double(frames) / closed, closed, cap.error.map { ", stopped: \($0)" } ?? ""))
    } catch { out.check(false, error.localizedDescription) }
}

/// Active display ids as text, read by a fresh process.
func activeText() -> String {
    Arrangement.bounds().map { $0.keys.sorted().map { String($0) }.joined(separator: ", ") } ?? "unknown"
}

/// Places one virtual display left of another, then reads both back from a fresh process.
func probeArrange() {
    out.section("Arranging displays")
    do {
        let a = try openDisplay(0, Size(w: 1920, h: 1080))
        let b = try openDisplay(1, Size(w: 1920, h: 1080))
        defer { a.close(); b.close() }
        let placed = Arrangement.place([Arrangement.Place(id: a.id, x: 0, y: 0), Arrangement.Place(id: b.id, x: -1920, y: 0)])
        out.check(placed, "Arrangement request accepted")
        guard let frames = Arrangement.bounds(), let fa = frames[a.id], let fb = frames[b.id] else {
            out.check(false, "Could not read the displays back")
            return
        }
        out.line("Display \(a.id): \(fa)")
        out.line("Display \(b.id): \(fb)")
        out.check(!fa.intersects(fb) && fb.midX < fa.midX, "Second display is left of the first, not overlapping")
    } catch { out.check(false, error.localizedDescription) }
}

/// Mirrors the built-in screen onto a virtual display, then stops. Undone here even when a step fails.
func probeMirror() {
    out.section("Mirroring the built-in screen")
    guard let builtin = Arrangement.builtin() else {
        out.line("No built-in screen on this Mac, so mirroring is skipped.")
        return
    }
    do {
        let d = try openDisplay(0, Size(w: 1920, h: 1080))
        defer { d.close() }
        var mirrored = false
        defer { if mirrored { Arrangement.mirror(builtin, onto: nil) } }
        out.line("Active before: \(activeText())")
        mirrored = Arrangement.mirror(builtin, onto: d.id)
        out.check(mirrored, "Built-in screen mirrored onto the virtual display")
        out.line("Active while mirrored: \(activeText())")
        let stopped = Arrangement.mirror(builtin, onto: nil)
        if stopped { mirrored = false }
        out.check(stopped, "Mirroring stopped")
        out.line("Active after: \(activeText())")
        out.check(Arrangement.bounds()?[builtin] != nil, "Built-in screen is active again")
    } catch { out.check(false, error.localizedDescription) }
}

/// Holds the Mac awake for a closed-lid test. The lines show the time and lid state each second;
/// a jump in the timestamps means the Mac slept.
@MainActor
func probeLidGuard(seconds: Double) async {
    out.section("Holding the Mac awake with the lid closed")
    let clock = DateFormatter()
    clock.dateFormat = "HH:mm:ss"
    let hold = LidGuard()
    // Blocking calls, so they run off the main thread.
    let started = (try? await offMain { hold.hold() }) ?? false
    out.check(started, "Hold \(started ? "started" : "was refused, or its helper did not answer")")
    guard started else { return }
    out.line("Close the lid now, wait 20 seconds, open it.")
    let start = Date()
    var last = start, longest = 0.0
    while Date().timeIntervalSince(start) < seconds {
        try? await Task.sleep(for: .seconds(1))
        let now = Date()
        longest = max(longest, now.timeIntervalSince(last))
        last = now
        let lid = LidGuard.isClosed().map { $0 ? "closed" : "open" } ?? "no lid"
        out.line("\(clock.string(from: now))  lid \(lid), still running")
    }
    // Always released, even when the lid was never closed.
    _ = try? await offMain { hold.release() }
    out.check(longest < 3, String(format: "Mac stayed awake (longest pause %.1f s)", longest))
}
