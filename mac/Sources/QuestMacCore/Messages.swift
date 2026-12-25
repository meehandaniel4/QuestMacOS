import Foundation

/// Reads big-endian values and fails instead of crashing on short input.
struct Reader {
    private var d: Data
    init(_ d: Data) { self.d = d }
    var remaining: Int { d.count }
    mutating func int<T: FixedWidthInteger>() throws -> T {
        let n = MemoryLayout<T>.size
        guard d.count >= n else { throw ProtocolError("Short message") }
        defer { d = d.dropFirst(n) }
        return d.prefix(n).reduce(T(0)) { ($0 << 8) | T(truncatingIfNeeded: $1) }
    }
    mutating func byte() throws -> UInt8 {
        guard let b = d.first else { throw ProtocolError("Short message") }
        d = d.dropFirst()
        return b
    }
    mutating func float() throws -> Float {
        let f = Float(bitPattern: try int())
        guard f.isFinite else { throw ProtocolError("Bad number") }
        return f
    }
    var rest: Data { Data(d) }
}

public struct StreamInfo: Codable, Equatable {
    public var stream, width, height, fps: Int
    public var name: String
    public var udpPort: Int
    public init(stream: Int, width: Int, height: Int, fps: Int, name: String, udpPort: Int) {
        self.stream = stream; self.width = width; self.height = height; self.fps = fps; self.name = name; self.udpPort = udpPort
    }
}

/// Messages the headset sends over TCP.
public enum Incoming: Equatable {
    public enum PointerKind: UInt8 { case move, down, up }
    case ping(UInt64)
    case pairConfirmed
    case pointer(stream: Int, kind: PointerKind, button: Int, u: Float, v: Float)
    case scroll(dx: Float, dy: Float)
    case key(code: UInt16, down: Bool, isRepeat: Bool)
    case mouseMove(dx: Float, dy: Float)
    case mouseButton(Int, down: Bool)
    case stats(Data)
    case unknown(UInt8)

    public init(_ data: Data) throws {
        var r = Reader(data)
        let type = try r.byte()
        func button(_ b: UInt8) throws -> Int { guard b < 3 else { throw ProtocolError("Bad button") }; return Int(b) }
        switch type {
        case 1: self = .ping(try r.int())
        case 10: self = .pairConfirmed
        case 30:
            let s = try r.byte()
            guard let k = PointerKind(rawValue: try r.byte()) else { throw ProtocolError("Bad pointer message") }
            self = .pointer(stream: Int(s), kind: k, button: try button(r.byte()), u: min(1, max(0, try r.float())), v: min(1, max(0, try r.float())))
        case 31: self = .scroll(dx: try r.float(), dy: try r.float())
        case 32: let c: UInt16 = try r.int(); let s = try r.byte(); self = .key(code: c, down: s != 0, isRepeat: s == 2)
        case 33: self = .mouseMove(dx: try r.float(), dy: try r.float())
        case 34: self = .mouseButton(try button(r.byte()), down: try r.byte() != 0)
        case 40: self = .stats(r.rest)
        default: self = .unknown(type)
        }
    }
}

/// Messages the Mac sends over TCP.
public enum Outgoing {
    public static func pong(_ echo: UInt64, clock: UInt64) -> Data { var d = Data([2]); d.appendBE(echo); d.appendBE(clock); return d }
    public static let pairConfirmed = Data([10])
    public static func streamStart(_ info: StreamInfo) -> Data { Data([20]) + (try! JSONEncoder().encode(info)) }
    public static func streamStop(_ stream: Int) -> Data { Data([21, UInt8(stream)]) }
    /// Sent before closing on purpose, so the headset doesn't reconnect.
    public static func bye(reason: String, text: String) -> Data { Data([42]) + (try! JSONEncoder().encode(["reason": reason, "text": text])) }
    public static func notice(_ text: String) -> Data { Data([41]) + (try! JSONEncoder().encode(["text": text])) }
}

/// Requests the headset sends over UDP.
public enum VideoRequest: Equatable {
    case hello
    case resend(stream: Int, frame: UInt32, indexes: [Int])
    case keyframe(stream: Int)

    public init(_ data: Data) throws {
        var r = Reader(data)
        switch try r.byte() {
        case 3: self = .hello
        case 4:
            let s = try r.byte(); let f: UInt32 = try r.int()
            var i: [Int] = []
            while r.remaining >= 2 { let x: UInt16 = try r.int(); i.append(Int(x)) }
            self = .resend(stream: Int(s), frame: f, indexes: i)
        case 5: self = .keyframe(stream: Int(try r.byte()))
        default: throw ProtocolError("Unknown request")
        }
    }
}

/// Splits frames into packets and remembers recent ones for resending.
public struct Packetizer {
    public static let payload = 1150 // fits a 1280-byte MTU with all headers
    public let stream: Int
    public private(set) var frame: UInt32 = 0
    private var history: [UInt32: [Data]] = [:]
    private let keep: UInt32 = 40

    public init(stream: Int) { self.stream = stream }

    public mutating func split(_ data: Data, key: Bool, isRepeat: Bool = false, shownUs: UInt64) -> [Data] {
        frame += 1
        let count = max(1, (data.count + Self.payload - 1) / Self.payload)
        guard count <= Int(UInt16.max) else { frame -= 1; return [] }
        let base = data.startIndex
        let packets = (0..<count).map { i -> Data in
            var p = Data(capacity: 19 + Self.payload)
            p.append(contentsOf: [1, UInt8(stream)])
            p.appendBE(frame); p.appendBE(UInt16(i)); p.appendBE(UInt16(count))
            p.append((key ? 1 : 0) | (isRepeat ? 2 : 0)); p.appendBE(shownUs)
            p.append(data[(base + i * Self.payload)..<min(data.endIndex, base + (i + 1) * Self.payload)])
            return p
        }
        history[frame] = packets
        if frame > keep { history[frame - keep] = nil }
        return packets
    }

    public func packets(frame: UInt32, indexes: [Int]) -> [Data] {
        guard let all = history[frame] else { return [] }
        return indexes.isEmpty ? all : indexes.filter(all.indices.contains).map { all[$0] }
    }

    /// Tells the headset about frames it may have missed entirely.
    public var latest: Data { var d = Data([2, UInt8(stream)]); d.appendBE(frame); return d }
}
