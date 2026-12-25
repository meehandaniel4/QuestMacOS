import AppKit
import DisplayHostKit
import Foundation
import os

private let logger = Logger(subsystem: "dev.questmac.mac", category: "app")

/// Goes to Console.app and the log file. Never log keys, codes, typed keys or screen content.
func log(_ s: String) {
    logger.notice("\(s, privacy: .public)")
    LogFile.mac.write(s)
    #if DEBUG
    FileHandle.standardError.write(Data((s + "\n").utf8))
    #endif
}

/// A log that starts over when it gets big, keeping one older file.
final class LogFile: @unchecked Sendable {
    static let folder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/QuestMac", isDirectory: true)
    static let mac = LogFile("mac.log")
    /// What the headset sent about itself.
    static let headset = LogFile("headset.log")

    private let url, old: URL
    private let queue = DispatchQueue(label: "questmac.log")
    private var handle: FileHandle?
    private var size: UInt64 = 0
    private static let limit: UInt64 = 2 << 20
    private let stamp: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss.SSS"
        return f
    }()

    private init(_ name: String) {
        url = Self.folder.appendingPathComponent(name)
        old = Self.folder.appendingPathComponent("older-" + name)
    }

    func write(_ line: String) {
        let now = Date()
        queue.async { self.append(Data("\(self.stamp.string(from: now)) \(line)\n".utf8)) }
    }

    /// Text that already has times in it.
    func write(raw: Data) { queue.async { self.append(raw) } }

    func startOver() {
        queue.async {
            try? self.handle?.close()
            self.handle = nil
            try? FileManager.default.removeItem(at: self.url)
            try? FileManager.default.removeItem(at: self.old)
        }
    }

    /// The older file and the present one.
    func contents() -> Data {
        queue.sync { ((try? Data(contentsOf: old)) ?? Data()) + ((try? Data(contentsOf: url)) ?? Data()) }
    }

    private func append(_ d: Data) {
        if handle != nil, size > Self.limit {
            try? handle?.close()
            handle = nil
            try? FileManager.default.removeItem(at: old)
            try? FileManager.default.moveItem(at: url, to: old)
        }
        if handle == nil {
            let files = FileManager.default
            try? files.createDirectory(at: Self.folder, withIntermediateDirectories: true)
            if !files.fileExists(atPath: url.path) { files.createFile(atPath: url.path, contents: nil, attributes: [.posixPermissions: 0o600]) }
            handle = try? FileHandle(forWritingTo: url)
            size = (try? handle?.seekToEnd()) ?? 0
        }
        // A full disk must not stop the app.
        guard (try? handle?.write(contentsOf: d)) != nil else { return }
        size += UInt64(d.count)
    }
}

/// One text file with everything needed to find a problem, from both devices.
enum LogExport {
    /// Writes it to Downloads. Blocks: not on the main thread.
    static func save() throws -> URL {
        let time = DateFormatter()
        time.locale = Locale(identifier: "en_US_POSIX")
        time.dateFormat = "yyyy-MM-dd-HHmmss"
        let folder = try FileManager.default.url(for: .downloadsDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let url = folder.appendingPathComponent("QuestMac-logs-\(time.string(from: Date())).txt")
        var d = Data((summary() + "\n\n===== MAC =====\n").utf8)
        d += LogFile.mac.contents()
        let headset = LogFile.headset.contents()
        d += Data("\n===== HEADSET =====\n".utf8)
        d += headset.isEmpty ? Data("The headset hasn't sent its log yet. It does so each time it connects.\n".utf8) : headset
        try d.write(to: url, options: .atomic)
        return url
    }

    private static func summary() -> String {
        let info = Bundle.main.infoDictionary
        let displays = (Arrangement.bounds() ?? [:]).sorted { $0.key < $1.key }.map { "\($0.key): \(Int($0.value.width))x\(Int($0.value.height)) at \(Int($0.value.minX)),\(Int($0.value.minY))" }
        return """
        QuestMac \(info?["CFBundleShortVersionString"] as? String ?? "development build")
        \(sysctl("hw.model")), \(sysctl("machdep.cpu.brand_string")), \(ProcessInfo.processInfo.physicalMemory >> 30) GB, macOS \(ProcessInfo.processInfo.operatingSystemVersionString)
        Screen recording allowed: \(CGPreflightScreenCaptureAccess()), accessibility allowed: \(AXIsProcessTrusted())
        Lid closed: \(LidGuard.isClosed().map(String.init(describing:)) ?? "no lid"), heat level \(ProcessInfo.processInfo.thermalState.rawValue)
        Displays: \(displays.joined(separator: "; "))
        """
    }

    private static func sysctl(_ name: String) -> String {
        var n = 0
        guard sysctlbyname(name, nil, &n, nil, 0) == 0, n > 0 else { return "?" }
        var b = [CChar](repeating: 0, count: n)
        guard sysctlbyname(name, &b, &n, nil, 0) == 0 else { return "?" }
        return String(cString: b)
    }
}
