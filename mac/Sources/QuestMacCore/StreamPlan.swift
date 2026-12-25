/// Decides video sizes and rates. Sizes depend only on the desktop and how many monitors
/// there are, so looking around never restarts a video. Rates can change at any time.
public enum StreamPlan {
    public struct Ask: Equatable {
        public var id, width, height: Int
        public var retina: Bool
        public var level: Int
        public init(id: Int, width: Int, height: Int, retina: Bool, level: Int) {
            self.id = id; self.width = width; self.height = height; self.retina = retina; self.level = level
        }
    }
    public struct Stream: Equatable {
        public var id, width, height, fps, bitrate: Int
        public init(id: Int, width: Int, height: Int, fps: Int, bitrate: Int) {
            self.id = id; self.width = width; self.height = height; self.fps = fps; self.bitrate = bitrate
        }
    }
    static let steps: [Double] = [2, 1.5, 4.0 / 3, 1, 0.75, 0.5]

    public static func size(width: Int, height: Int, retina: Bool, count: Int) -> (width: Int, height: Int) {
        let limit = count <= 4 ? 3_700_000.0 : 2_800_000.0
        let scale = steps.first { (retina || $0 <= 1) && Double(width * height) * $0 * $0 <= limit } ?? 0.5
        func fit(_ v: Int) -> Int { max(64, Int((Double(v) * scale / 8).rounded()) * 8) }
        return (fit(width), fit(height))
    }

    public static func plan(_ asks: [Ask], maxFPS: Int = 60, totalBitrate: Int = 60_000_000) -> [Stream] {
        var out = asks.filter { $0.level > 0 }.map { a -> Stream in
            let s = size(width: a.width, height: a.height, retina: a.retina, count: asks.count)
            let fps = min(maxFPS, a.level == 3 || asks.count == 1 ? 60 : a.level == 2 ? 30 : 10)
            return Stream(id: a.id, width: s.width, height: s.height, fps: fps, bitrate: min(40_000_000, max(4_000_000, Int(Double(s.width * s.height * fps) * 0.135))))
        }
        // Scale every rate down together when the sum is over the cap; no stream drops below 2 Mbps.
        let sum = out.reduce(0) { $0 + $1.bitrate }
        if sum > totalBitrate { for i in out.indices { out[i].bitrate = max(2_000_000, out[i].bitrate * totalBitrate / sum) } }
        return out
    }
}

/// Pixels for a desktop of this many points. Retina only where it stays affordable.
public enum DisplayPlan {
    public static func retina(width: Int, height: Int) -> Bool { width * height * 4 <= 3840 * 2160 && width * 2 <= 5120 && height * 2 <= 2880 }
}
