import CoreGraphics
import Darwin
import Foundation

public struct HostError: LocalizedError {
    public let message: String
    public init(message: String) { self.message = message }
    public var errorDescription: String? { message }
}

/// One virtual display living in its own child process. `close()` always works,
/// even after mode changes, because ending the process ends the display.
///
/// Calls block. In an app with a user interface, never make them on the main thread:
/// macOS seems to need it to finish adding a display.
public final class HostedDisplay {
    public let id: CGDirectDisplayID
    public let name: String
    private let process: Process
    private let executable: URL
    private let input: FileHandle
    private let replies: LineReader
    /// How often the last resize had to repeat its request before macOS activated the display.
    public private(set) var repeats = 0

    public init(name: String, serial: UInt32, maxWidth: UInt32, maxHeight: UInt32,
                executable: URL = Bundle.main.executableURL!) throws {
        signal(SIGPIPE, SIG_IGN) // a dead child must surface as an error, not kill us
        let p = Process(), inPipe = Pipe(), outPipe = Pipe()
        p.executableURL = executable
        p.arguments = [HostChild.argument, name, "\(serial)", "\(maxWidth)", "\(maxHeight)"]
        p.standardInput = inPipe
        p.standardOutput = outPipe
        try p.run()
        let reader = LineReader(outPipe.fileHandleForReading)
        switch reader.next(timeout: 10).flatMap(HostReply.init(line:)) {
        case let .ready(id): self.id = id
        case let .failed(why): throw HostError(message: why)
        default: p.terminate(); throw HostError(message: "The display helper did not answer")
        }
        self.name = name
        process = p
        self.executable = executable
        input = inPipe.fileHandleForWriting
        replies = reader
    }

    deinit { close() }

    public var isRunning: Bool { process.isRunning }
    public var pid: Int32 { process.processIdentifier }

    /// Switches to a new size in pixels and waits until macOS reports it. Returns the time taken.
    /// Retina sizes must be even: half as many points, two pixels each.
    @discardableResult
    public func resize(width: UInt32, height: UInt32, refresh: Double = 60, hiDPI: Bool) throws -> TimeInterval {
        let start = Date()
        // For Retina, macOS takes the size in points and adds the 2x variant itself.
        let scale: UInt32 = hiDPI ? 2 : 1
        guard width % scale == 0, height % scale == 0 else { throw HostError(message: "Retina sizes must be even, not \(width)x\(height)") }
        let request = HostCommand.apply(width: width / scale, height: height / scale, refresh: refresh, hiDPI: hiDPI)
        try send(request)
        // The desktop reconfigures after applySettings returns.
        func matches(_ m: ModeInfo?) -> Bool {
            guard let m else { return false }
            return m.pixelWidth == Int(width) && m.pixelHeight == Int(height) && m.isRetina == hiDPI
        }
        // macOS may still be rearranging displays, so a refused switch is retried.
        var state = ModeState(), status: Int32?, sent = Date()
        repeats = 0
        guard try waitUntil(10, poll: 0.05, {
            if Date().timeIntervalSince(sent) > 3 { try self.send(request); sent = Date(); self.repeats += 1 }
            state = self.modes()
            if matches(state.current) && state.isActive { return true }
            if !matches(state.current), state.available.contains(where: matches) {
                status = ModeTool.set(self.id, width: width, height: height, retina: hiDPI, executable: self.executable)
            }
            return false
        }) else {
            throw HostError(message: "\(width)x\(height)\(hiDPI ? " Retina" : "") did not take effect (last switch \(status.map(String.init) ?? "not tried")). \(diagnosis(state))")
        }
        return Date().timeIntervalSince(start)
    }

    private func send(_ command: HostCommand) throws {
        try input.write(contentsOf: Data((command.line + "\n").utf8))
        guard case .applied(true)? = replies.next(timeout: 10).flatMap(HostReply.init(line:)) else {
            throw HostError(message: "macOS rejected the request \"\(command.line)\"")
        }
    }

    public func modes() -> ModeState { ModeTool.read(id, executable: executable) }
    public func currentMode() -> ModeInfo? { modes().current }

    private func diagnosis(_ s: ModeState) -> String {
        "[id \(id), helper running \(process.isRunning), active \(s.isActive), mirrors \(s.mirrors), active seen by app \(activeDisplays().contains(id)), online \(CGDisplayIsOnline(id) != 0), "
            + "size \(CGDisplayPixelsWide(id))x\(CGDisplayPixelsHigh(id)), current \(s.current.map(String.init(describing:)) ?? "none"), "
            + "modes \(s.available)]"
    }

    /// Asked from a fresh process, because this one's view can be out of date.
    public var isActive: Bool { modes().isActive }

    /// Ends the child and waits for the desktop to drop the display.
    @discardableResult
    public func close() -> Bool {
        if process.isRunning {
            try? input.close()
            if !waitUntil(2, { !self.process.isRunning }) { kill(pid, SIGKILL) }
        }
        return waitUntil(5) { !self.isActive }
    }

    /// Simulates a helper crash.
    public func crash() -> Bool {
        kill(pid, SIGKILL)
        return waitUntil(5) { !self.isActive }
    }
}

public func activeDisplays() -> [CGDirectDisplayID] {
    var ids = [CGDirectDisplayID](repeating: 0, count: 32), n: UInt32 = 0
    guard CGGetActiveDisplayList(32, &ids, &n) == .success else { return [] }
    return Array(ids.prefix(Int(n)))
}

@discardableResult
public func waitUntil(_ timeout: TimeInterval, poll: TimeInterval = 0.02, _ condition: () throws -> Bool) rethrows -> Bool {
    let end = Date().addingTimeInterval(timeout)
    while try !condition() {
        if Date() > end { return false }
        Thread.sleep(forTimeInterval: poll)
    }
    return true
}

/// Reads lines from a pipe with a timeout.
final class LineReader {
    private var lines: [String] = []
    private let cond = NSCondition()

    init(_ handle: FileHandle) {
        Thread.detachNewThread { [weak self] in
            var buf = Data()
            while true {
                let chunk = handle.availableData
                guard !chunk.isEmpty, let self else { return }
                buf.append(chunk)
                while let nl = buf.firstIndex(of: 10) {
                    let line = String(decoding: buf[buf.startIndex..<nl], as: UTF8.self)
                    buf = Data(buf[buf.index(after: nl)...])
                    self.cond.lock(); self.lines.append(line); self.cond.signal(); self.cond.unlock()
                }
            }
        }
    }

    func next(timeout: TimeInterval) -> String? {
        cond.lock(); defer { cond.unlock() }
        let end = Date().addingTimeInterval(timeout)
        while lines.isEmpty { if !cond.wait(until: end) { return nil } }
        return lines.removeFirst()
    }
}
