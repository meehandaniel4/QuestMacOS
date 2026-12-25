import CryptoKit
import XCTest
@testable import QuestMacCore

private func hex(_ s: String) -> Data {
    var d = Data(), i = s.startIndex
    while i < s.endIndex { let j = s.index(i, offsetBy: 2); d.append(UInt8(s[i..<j], radix: 16)!); i = j }
    return d
}
private func hex(_ k: SymmetricKey) -> String { k.withUnsafeBytes { $0.map { String(format: "%02x", $0) }.joined() } }

final class CoreTests: XCTestCase {
    private func vectors() throws -> [String: Any] {
        let url = URL(fileURLWithPath: #filePath).appendingPathComponent("../../../../protocol/vectors.json").standardizedFileURL
        return try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
    }

    func testMatchesVectors() throws {
        let v = try vectors()
        func s(_ k: String) -> String { v[k] as! String }
        for paired in [false, true] {
            let e = v[paired ? "paired" : "unpaired"] as! [String: String]
            let h = ServerHandshake(id: s("idM"), name: "Mac", key: try .init(rawRepresentation: hex(s("privM"))), nonce: hex(s("nonceM"))) { _ in paired ? hex(s("secret")) : nil }
            let hello: [String: Any] = ["v": 1, "id": s("idQ"), "name": "Quest", "known": true, "commit": hex(s("commit")).base64EncodedString()]
            let reply = try JSONSerialization.jsonObject(with: h.reply(to: JSONSerialization.data(withJSONObject: hello))) as! [String: Any]
            XCTAssertEqual(reply["known"] as? Bool, paired)
            XCTAssertEqual(reply["pub"] as? String, hex(s("pubM")).base64EncodedString())
            let k = try h.finish(JSONSerialization.data(withJSONObject: ["pub": hex(s("pubQ")).base64EncodedString(), "nonce": hex(s("nonceQ")).base64EncodedString()]))
            XCTAssertEqual(k.paired, paired)
            XCTAssertEqual(k.code, e["code"])
            XCTAssertEqual(hex(k.tcpQ2M), e["tcpQ2M"]); XCTAssertEqual(hex(k.tcpM2Q), e["tcpM2Q"])
            XCTAssertEqual(hex(k.udpQ2M), e["udpQ2M"]); XCTAssertEqual(hex(k.udpM2Q), e["udpM2Q"])
            XCTAssertEqual(k.pairSecret, hex(e["pair"]!))
            XCTAssertEqual(try SealKey(k.tcpQ2M).seal(7, Data("hello".utf8)), hex(e["sealed7"]!))
            XCTAssertEqual(try SealKey(k.tcpQ2M).open(7, hex(e["sealed7"]!)), Data("hello".utf8))
            XCTAssertThrowsError(try SealKey(k.tcpQ2M).open(8, hex(e["sealed7"]!)))
        }
    }

    func testRejectsKeyThatWasNotCommitted() throws {
        let v = try vectors()
        let h = ServerHandshake(id: "m", name: "m") { _ in nil }
        _ = try h.reply(to: JSONSerialization.data(withJSONObject: ["v": 1, "id": "q", "name": "q", "known": false, "commit": Data(count: 32).base64EncodedString()] as [String: Any]))
        XCTAssertThrowsError(try h.finish(JSONSerialization.data(withJSONObject: ["pub": hex(v["pubQ"] as! String).base64EncodedString(), "nonce": Data(count: 32).base64EncodedString()])))
    }

    func testPacketizerRoundTripAndHistory() {
        var p = Packetizer(stream: 2)
        let data = Data((0..<5000).map { UInt8(truncatingIfNeeded: $0 &* 31) })
        let packets = p.split(data, key: true, shownUs: 99)
        XCTAssertEqual(packets.count, 5)
        XCTAssertEqual(packets.reduce(Data()) { $0 + $1.dropFirst(19) }, data)
        XCTAssertEqual(p.packets(frame: 1, indexes: [3, 99]), [packets[3]])
        XCTAssertEqual(p.packets(frame: 1, indexes: []), packets)
        for _ in 0..<50 { _ = p.split(Data([1]), key: false, shownUs: 0) }
        XCTAssertTrue(p.packets(frame: 1, indexes: []).isEmpty)
        XCTAssertEqual(p.latest, Data([2, 2, 0, 0, 0, 51]))
    }

    func testParsersSurviveGarbage() {
        var g = SystemRandomNumberGenerator()
        for _ in 0..<20_000 {
            let d = Data((0..<Int.random(in: 0..<24, using: &g)).map { _ in UInt8.random(in: 0...255, using: &g) })
            _ = try? Incoming(d); _ = try? VideoRequest(d)
        }
        XCTAssertThrowsError(try Incoming(Data([30, 0, 9, 0]) + Data(count: 8)))
        XCTAssertThrowsError(try Incoming(Data([31]) + Data([0x7f, 0xc0, 0, 0, 0, 0, 0, 0]))) // NaN
        // Slices don't start at index 0.
        XCTAssertEqual(try Incoming(Data([9, 9, 33, 0x3f, 0x80, 0, 0, 0, 0, 0, 0]).dropFirst(2)), .mouseMove(dx: 1, dy: 0))
    }
}
