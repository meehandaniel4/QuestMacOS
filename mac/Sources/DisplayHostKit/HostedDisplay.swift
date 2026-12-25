import CoreGraphics
import Darwin
import Foundation

public struct HostError: LocalizedError {
    public let message: String
    public init(message: String) { self.message = message }
    public var errorDescription: String? { message }
}

public struct ModeInfo: Equatable, CustomStringConvertible {
    public let width, height, pixelWidth, pixelHeight: Int
    public let refresh: Double
    public var isRetina: Bool { pixelWidth > width }
    public var description: String { "\(width)x\(height) pt / \(pixelWidth)x\(pixelHeight) px @\(Int(refresh))" }
}

/// One virtual display living in its own child process. `close()` always works,
/// even after mode changes, because ending the process ends the display.
public final class HostedDisplay {
    public let id: CGDirectDisplayID
    public let name: String
    private let process: Process
    private let input: FileHandle
    private let replies: LineReader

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
        input = inPipe.fileHandleForWriting
        replies = reader
    }

    deinit { close() }

    public var pid: Int32 { process.processIdentifier }

    /// Offers a new pixel size and waits until macOS reports it. Returns the time taken.
    @discardableResult
    public func resize(width: UInt32, height: UInt32, refresh: Double = 60, hiDPI: Bool) throws -> TimeInterval {
        let start = Date()
        try input.write(contentsOf: Data((HostCommand.apply(width: width, height: height, refresh: refresh, hiDPI: hiDPI).line + "\n").utf8))
        guard case .applied(true)? = replies.next(timeout: 10).flatMap(HostReply.init(line:)) else {
            throw HostError(message: "macOS rejected \(width)x\(height)")
        }
        // The desktop reconfigures after applySettings returns.
        guard waitUntil(5, { self.modes().contains { $0.pixelWidth == Int(width) && $0.pixelHeight == Int(height) } }) else {
            throw HostError(message: "\(width)x\(height) never appeared in the mode list: \(modes())")
        }
        let wanted = CGDisplayCopyAllDisplayModes(id, Self.allModes).flatMap { $0 as? [CGDisplayMode] }?
            .filter { $0.pixelWidth == Int(width) && $0.pixelHeight == Int(height) }
            .first { ($0.pixelWidth > $0.width) == hiDPI }
        guard let wanted else { throw HostError(message: "No \(hiDPI ? "Retina" : "1x") variant of \(width)x\(height): \(modes())") }
        if currentMode() != Self.info(wanted) {
            let err = CGDisplaySetDisplayMode(id, wanted, nil)
            guard err == .success else { throw HostError(message: "Mode switch failed (\(err.rawValue))") }
        }
        guard waitUntil(5, { self.currentMode() == Self.info(wanted) }) else {
            throw HostError(message: "Mode switch did not take effect; now \(currentMode().map(String.init(describing:)) ?? "unknown")")
        }
        return Date().timeIntervalSince(start)
    }

    public func currentMode() -> ModeInfo? { CGDisplayCopyDisplayMode(id).map(Self.info) }

    public func modes() -> [ModeInfo] {
        ((CGDisplayCopyAllDisplayModes(id, Self.allModes) as? [CGDisplayMode]) ?? []).map(Self.info)
    }

    public var isActive: Bool { activeDisplays().contains(id) }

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

    private static let allModes = [kCGDisplayShowDuplicateLowResolutionModes: true] as CFDictionary
    private static func info(_ m: CGDisplayMode) -> ModeInfo {
        ModeInfo(width: m.width, height: m.height, pixelWidth: m.pixelWidth, pixelHeight: m.pixelHeight, refresh: m.refreshRate)
    }
}

public func activeDisplays() -> [CGDirectDisplayID] {
    var ids = [CGDirectDisplayID](repeating: 0, count: 32), n: UInt32 = 0
    guard CGGetActiveDisplayList(32, &ids, &n) == .success else { return [] }
    return Array(ids.prefix(Int(n)))
}

@discardableResult
public func waitUntil(_ timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
    let end = Date().addingTimeInterval(timeout)
    while !condition() {
        if Date() > end { return false }
        usleep(10_000)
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
