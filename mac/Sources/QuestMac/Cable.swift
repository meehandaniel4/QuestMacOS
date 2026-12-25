import Foundation

/// Lets a headset on a USB cable reach this app. Android's own `adb` forwards one port of the headset
/// to the Mac, so the headset can connect to itself and end up here. Does nothing without adb.
/// The connection is paired and encrypted exactly like one over Wi-Fi.
final class Cable: @unchecked Sendable {
    private let queue = DispatchQueue(label: "questmac.cable", qos: .utility)
    private var timer: DispatchSourceTimer?
    // Only touched on `queue`.
    private var ready: Set<String> = []

    func start() {
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now(), repeating: 5)
        t.setEventHandler { [weak self] in self?.check() }
        t.resume()
        timer = t
    }

    private static func adb() -> URL? {
        let home = FileManager.default.homeDirectoryForCurrentUser.path
        return ["\(home)/platform-tools/adb", "\(home)/Library/Android/sdk/platform-tools/adb", "/opt/homebrew/bin/adb", "/usr/local/bin/adb"]
            .first { FileManager.default.isExecutableFile(atPath: $0) }.map { URL(fileURLWithPath: $0) }
    }

    private func check() {
        guard let adb = Self.adb() else { return }
        let quests = Self.run(adb, ["devices", "-l"]).split(separator: "\n")
            .filter { $0.contains(" device ") && $0.contains("model:Quest") }
            .compactMap { $0.split(separator: " ").first.map(String.init) }
        for serial in quests {
            // Asked again each time: unplugging forgets it, and repeating it changes nothing.
            _ = Self.run(adb, ["-s", serial, "reverse", "tcp:47820", "tcp:47820"])
        }
        if Set(quests) != ready { ready = Set(quests); log(quests.isEmpty ? "No headset on USB" : "A headset is on USB") }
    }

    private static func run(_ tool: URL, _ args: [String]) -> String {
        let p = Process(), out = Pipe()
        p.executableURL = tool
        p.arguments = args
        p.standardOutput = out
        p.standardError = FileHandle.nullDevice
        p.standardInput = FileHandle.nullDevice
        guard (try? p.run()) != nil else { return "" }
        // The adb server it may start keeps running and could hold the pipe open, so don't wait for the end of it.
        p.waitUntilExit()
        return String(decoding: out.fileHandleForReading.availableData, as: UTF8.self)
    }
}
