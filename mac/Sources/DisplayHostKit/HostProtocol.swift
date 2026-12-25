import Foundation

/// Line protocol between the app and the child process that owns one display.
/// The child exits when stdin closes, so a crashed parent never strands a display.
public enum HostCommand: Equatable {
    case apply(width: UInt32, height: UInt32, refresh: Double, hiDPI: Bool)
    case quit

    public var line: String {
        switch self {
        case let .apply(w, h, r, hi): return "apply \(w) \(h) \(r) \(hi ? 1 : 0)"
        case .quit: return "quit"
        }
    }

    public init?(line: String) {
        let p = line.split(separator: " ")
        if p.count == 1, p[0] == "quit" { self = .quit; return }
        guard p.count == 5, p[0] == "apply",
              let w = UInt32(p[1]), let h = UInt32(p[2]), let r = Double(p[3]),
              w > 0, h > 0, r > 0, p[4] == "0" || p[4] == "1" else { return nil }
        self = .apply(width: w, height: h, refresh: r, hiDPI: p[4] == "1")
    }
}

public enum HostReply: Equatable {
    case ready(displayID: UInt32)
    case applied(Bool)
    case failed(String)

    public var line: String {
        switch self {
        case let .ready(id): return "ready \(id)"
        case let .applied(ok): return "applied \(ok ? 1 : 0)"
        case let .failed(why): return "failed \(why.replacingOccurrences(of: "\n", with: " "))"
        }
    }

    public init?(line: String) {
        let p = line.split(separator: " ", maxSplits: 1).map(String.init)
        guard p.count == 2 else { return nil }
        switch p[0] {
        case "ready": guard let id = UInt32(p[1]) else { return nil }; self = .ready(displayID: id)
        case "applied": self = .applied(p[1] == "1")
        case "failed": self = .failed(p[1])
        default: return nil
        }
    }
}
