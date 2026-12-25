import CoreGraphics
import Foundation

public struct ModeInfo: Equatable, CustomStringConvertible {
    public let width, height, pixelWidth, pixelHeight: Int
    public let refresh: Double
    public var isRetina: Bool { pixelWidth > width }
    public var description: String { "\(width)x\(height) pt / \(pixelWidth)x\(pixelHeight) px @\(Int(refresh))" }

    public init(width: Int, height: Int, pixelWidth: Int, pixelHeight: Int, refresh: Double) {
        self.width = width; self.height = height
        self.pixelWidth = pixelWidth; self.pixelHeight = pixelHeight; self.refresh = refresh
    }
    init(_ m: CGDisplayMode) {
        self.init(width: m.width, height: m.height, pixelWidth: m.pixelWidth, pixelHeight: m.pixelHeight, refresh: m.refreshRate)
    }

    var line: String { "\(width) \(height) \(pixelWidth) \(pixelHeight) \(refresh)" }
    init?(line: Substring) {
        let p = line.split(separator: " ")
        guard p.count == 5, let w = Int(p[0]), let h = Int(p[1]), let pw = Int(p[2]), let ph = Int(p[3]), let r = Double(p[4]) else { return nil }
        self.init(width: w, height: h, pixelWidth: pw, pixelHeight: ph, refresh: r)
    }
}

public struct ModeState: Equatable {
    public var current: ModeInfo?
    public var isActive = false
    public var mirrors: UInt32 = 0
    public var available: [ModeInfo] = []

    var text: String { (["active \(isActive ? 1 : 0)", "mirrors \(mirrors)", "current \(current?.line ?? "none")"] + available.map { "mode \($0.line)" }).joined(separator: "\n") }
    init() {}
    init(text: String) {
        for l in text.split(separator: "\n") {
            if l == "active 1" { isActive = true }
            if l.hasPrefix("mirrors ") { mirrors = UInt32(l.dropFirst(8)) ?? 0 }
            if l.hasPrefix("current ") { current = ModeInfo(line: l.dropFirst(8)) }
            if l.hasPrefix("mode "), let m = ModeInfo(line: l.dropFirst(5)) { available.append(m) }
        }
    }
}

/// Reads and sets display modes from a new process each time. A process that has already
/// asked CoreGraphics about displays may never see the modes of one created later.
public enum ModeTool {
    public static let argument = "--display-modes"

    /// Arguments after `--display-modes`: id [pixelWidth pixelHeight retina]
    public static func run(_ args: [String]) -> Never {
        guard let id = args.first.flatMap(UInt32.init) else { exit(2) }
        let options = [kCGDisplayShowDuplicateLowResolutionModes: true] as CFDictionary
        let modes = (CGDisplayCopyAllDisplayModes(id, options) as? [CGDisplayMode]) ?? []
        if args.count == 4, let w = Int(args[1]), let h = Int(args[2]) {
            guard let mode = modes.first(where: { $0.pixelWidth == w && $0.pixelHeight == h && ($0.pixelWidth > $0.width) == (args[3] == "1") }) else { exit(3) }
            // Session scope: a plain CGDisplaySetDisplayMode is undone when this process exits.
            var config: CGDisplayConfigRef?
            guard CGBeginDisplayConfiguration(&config) == .success else { exit(4) }
            guard CGConfigureDisplayWithDisplayMode(config, id, mode, nil) == .success else { CGCancelDisplayConfiguration(config); exit(4) }
            exit(CGCompleteDisplayConfiguration(config, .forSession) == .success ? 0 : 4)
        }
        var s = ModeState()
        // Not CGDisplayIsActive: it can't be trusted for a display that is gone.
        s.isActive = activeDisplays().contains(id)
        s.mirrors = CGDisplayMirrorsDisplay(id)
        s.current = CGDisplayCopyDisplayMode(id).map(ModeInfo.init)
        s.available = modes.map(ModeInfo.init)
        print(s.text)
        exit(0)
    }

    static func read(_ id: UInt32, executable: URL) -> ModeState {
        ModeState(text: launch(["\(id)"], executable).output)
    }

    static func set(_ id: UInt32, width: UInt32, height: UInt32, retina: Bool, executable: URL) -> Int32 {
        launch(["\(id)", "\(width)", "\(height)", retina ? "1" : "0"], executable).status
    }

    private static func launch(_ args: [String], _ executable: URL) -> (status: Int32, output: String) {
        let p = Process(), pipe = Pipe()
        p.executableURL = executable
        p.arguments = [argument] + args
        p.standardOutput = pipe
        do { try p.run() } catch { return (-1, "") }
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return (p.terminationStatus, String(decoding: data, as: UTF8.self))
    }
}
