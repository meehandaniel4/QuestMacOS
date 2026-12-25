import Foundation

/// Prints to the terminal and keeps a copy for the report file.
final class Report {
    static let shared = Report()
    private var text = ""
    private let lock = NSLock()
    private(set) var failures = 0

    func line(_ s: String = "") {
        lock.lock(); defer { lock.unlock() }
        print(s); fflush(stdout)
        text += s + "\n"
    }
    func section(_ s: String) { line("\n== \(s) ==") }
    func check(_ ok: Bool, _ s: String) {
        if !ok { failures += 1 }
        line("[\(ok ? "PASS" : "FAIL")] \(s)")
    }
    func save() {
        let dir = URL(fileURLWithPath: FileManager.default.currentDirectoryPath).appendingPathComponent("reports")
        let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = "yyyyMMdd-HHmmss"
        let url = dir.appendingPathComponent("mac-\(f.string(from: Date())).txt")
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try text.write(to: url, atomically: true, encoding: .utf8)
            print("\nReport saved: \(url.path)")
        } catch { print("Could not save the report: \(error.localizedDescription)") }
    }
}

struct Samples {
    private(set) var values: [Double] = []
    mutating func add(_ v: Double) { values.append(v) }
    func percentile(_ p: Double) -> Double {
        guard !values.isEmpty else { return .nan }
        let s = values.sorted()
        return s[min(s.count - 1, Int(Double(s.count) * p))]
    }
    var summary: String {
        values.isEmpty ? "no samples" : String(format: "p50 %.1f / p95 %.1f ms", percentile(0.5), percentile(0.95))
    }
}
