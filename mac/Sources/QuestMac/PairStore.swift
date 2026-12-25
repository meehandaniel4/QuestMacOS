import Foundation

/// Paired headsets and this Mac's identity, in a file only this user can read.
final class PairStore {
    struct Headset: Codable { var id, name: String; var secret: Data; var paired: Date }
    private struct File: Codable { var macID = UUID().uuidString; var headsets: [Headset] = [] }

    private let url: URL
    private var file: File
    private let lock = NSLock()

    init(directory: URL? = nil) {
        let dir = directory ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("QuestMac")
        url = dir.appendingPathComponent("pairing.json")
        if let d = try? Data(contentsOf: url), let f = try? JSONDecoder().decode(File.self, from: d) { file = f } else { file = File(); save() }
    }

    var macID: String { lock.lock(); defer { lock.unlock() }; return file.macID }
    var headsets: [Headset] { lock.lock(); defer { lock.unlock() }; return file.headsets }
    func secret(for id: String) -> Data? { headsets.first { $0.id == id }?.secret }

    func add(_ h: Headset) { lock.lock(); defer { lock.unlock() }; file.headsets.removeAll { $0.id == h.id }; file.headsets.append(h); save() }
    func remove(id: String) { lock.lock(); defer { lock.unlock() }; file.headsets.removeAll { $0.id == id }; save() }

    private func save() {
        do {
            try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            try JSONEncoder().encode(file).write(to: url, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        } catch { log("Could not save pairing: \(error.localizedDescription)") }
    }
}
