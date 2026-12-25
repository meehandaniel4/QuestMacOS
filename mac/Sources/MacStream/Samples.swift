import Foundation

public struct Samples {
    public private(set) var values: [Double] = []
    public init() {}
    public mutating func add(_ v: Double) { values.append(v) }
    public func percentile(_ p: Double) -> Double {
        guard !values.isEmpty else { return .nan }
        let s = values.sorted()
        return s[min(s.count - 1, Int(Double(s.count) * p))]
    }
    public var summary: String {
        values.isEmpty ? "no samples" : String(format: "p50 %.1f / p95 %.1f ms", percentile(0.5), percentile(0.95))
    }
}
