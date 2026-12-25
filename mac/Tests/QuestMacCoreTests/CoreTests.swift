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
            let hello: [String: Any] = ["v": 2, "id": s("idQ"), "name": "Quest", "known": true, "commit": hex(s("commit")).base64EncodedString()]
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
        _ = try h.reply(to: JSONSerialization.data(withJSONObject: ["v": 2, "id": "q", "name": "q", "known": false, "commit": Data(count: 32).base64EncodedString()] as [String: Any]))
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

    func testVersionTwoOnly() throws {
        let h = ServerHandshake(id: "m", name: "m") { _ in nil }
        let old = ["v": 1, "id": "q", "name": "q", "known": false, "commit": Data(count: 32).base64EncodedString()] as [String: Any]
        XCTAssertThrowsError(try h.reply(to: JSONSerialization.data(withJSONObject: old)))
    }

    private func roundTrip<T: Codable & Equatable>(_ value: T) throws -> T {
        try JSONDecoder().decode(T.self, from: JSONEncoder().encode(value))
    }

    func testNewMessagesRoundTrip() throws {
        let info = StreamInfo(stream: 1, width: 2560, height: 1440, fps: 60, name: "Center", firstFrame: 124, codec: "hevc")
        XCTAssertEqual(try roundTrip(info), info)
        let want = WantedMonitors(rev: 7, primary: 1, main: true, monitors: [WantedMonitor(id: 0, w: 1470, h: 956),
                                                                             WantedMonitor(id: 1, name: "Center", w: 1920, h: 1080, hidden: true)])
        XCTAssertEqual(try roundTrip(want), want)
        let report = MonitorsReport(rev: 7, max: 6, monitors: [MonitorState(id: 1, state: "adjusted", w: 1920, h: 1080, text: "Shown smaller")],
                                    main: MainState(available: true, on: false, w: 1470, h: 956))
        XCTAssertEqual(try roundTrip(report), report)
        let status = MacStatus(battery: nil, charging: false, power: true, lidClosed: false, thermal: 0, canSee: true, canControl: true, locked: false)
        XCTAssertEqual(try roundTrip(status), status)
        XCTAssertTrue(String(decoding: try JSONEncoder().encode(status), as: UTF8.self).contains("\"battery\":null"))
    }

    func testOutgoingBodies() throws {
        func json(_ d: Data) throws -> [String: Any] { try JSONSerialization.jsonObject(with: Data(d.dropFirst())) as! [String: Any] }
        let media = Outgoing.media(port: 5000, token: String(repeating: "a", count: 32))
        XCTAssertEqual(media.first, 22)
        XCTAssertEqual(try json(media)["udpPort"] as? Int, 5000)
        XCTAssertEqual(try json(media)["token"] as? String, String(repeating: "a", count: 32))
        let report = MonitorsReport(rev: 2, max: 3, monitors: [], main: MainState(available: false, on: false, w: 0, h: 0, text: "Lid closed"))
        XCTAssertEqual(Outgoing.monitors(report).first, 51)
        XCTAssertEqual(try roundTrip(JSONDecoder().decode(MonitorsReport.self, from: Data(Outgoing.monitors(report).dropFirst()))), report)
        XCTAssertEqual(Outgoing.active(nil), Data([53, 255]))
        XCTAssertEqual(Outgoing.active(3), Data([53, 3]))
        XCTAssertEqual(Outgoing.streamStart(StreamInfo(stream: 0, width: 8, height: 8, fps: 60, name: "Main", udpPort: 1)).first, 20)
        XCTAssertNil(try json(Outgoing.streamStart(StreamInfo(stream: 0, width: 8, height: 8, fps: 60, name: "Main", udpPort: 1)))["udpPort"])
        XCTAssertEqual(try Incoming(Outgoing.bye(reason: "user", text: "Disconnected on the Mac.")), .bye("user"))
        XCTAssertEqual(try Incoming(Outgoing.json(type: 99, Data("{}".utf8))), .other(99, Data("{}".utf8)))
    }

    func testMonitorsSampleFromContract() throws {
        let sample = #"{"rev":7,"primary":1,"main":false,"monitors":[{"id":1,"name":"Center","w":1920,"h":1080,"x":0,"y":0,"hidden":false}]}"#
        XCTAssertEqual(try Incoming(Data([50]) + Data(sample.utf8)),
                       .monitors(WantedMonitors(rev: 7, primary: 1, main: false, monitors: [WantedMonitor(id: 1, name: "Center", w: 1920, h: 1080)])))
        let state = #"{"rev":7,"max":6,"why":"","monitors":[{"id":1,"state":"on","w":1920,"h":1080,"text":""}],"main":{"available":true,"on":false,"w":1470,"h":956,"text":""}}"#
        let r = try JSONDecoder().decode(MonitorsReport.self, from: Data(state.utf8))
        XCTAssertEqual(r.monitors, [MonitorState(id: 1, state: "on", w: 1920, h: 1080)])
        XCTAssertEqual(r.main, MainState(available: true, on: false, w: 1470, h: 956))
    }

    func testMissingOptionalFieldsTakeDefaults() throws {
        let m = try JSONDecoder().decode(WantedMonitor.self, from: Data(#"{"id":2,"w":1280,"h":720}"#.utf8))
        XCTAssertEqual(m, WantedMonitor(id: 2, name: "Monitor", w: 1280, h: 720, x: 0, y: 0, hidden: false))
        let s = try JSONDecoder().decode(StreamInfo.self, from: Data(#"{"stream":1,"width":2560,"height":1440,"fps":60,"name":"Center"}"#.utf8))
        XCTAssertEqual(s.firstFrame, 1)
        XCTAssertEqual(s.codec, "hevc")
    }

    func testWantedMonitorsAreCleaned() throws {
        let long = String(repeating: "n", count: 60)
        let json = #"{"rev":1,"primary":1,"main":false,"monitors":[{"id":1,"name":"\#(long)","w":100000,"h":1081},{"id":1,"w":640,"h":480},{"id":40,"w":640,"h":480},{"id":2,"w":1921,"h":300}]}"#
        let m = try JSONDecoder().decode(WantedMonitors.self, from: Data(json.utf8))
        XCTAssertEqual(m.monitors.map(\.id), [1, 2])
        XCTAssertEqual(m.monitors[0].name.count, 40)
        XCTAssertEqual(m.monitors[0].w, 5120)
        XCTAssertEqual(m.monitors[0].h, 1080)
        XCTAssertEqual(m.monitors[1].w, 1920)
        XCTAssertEqual(m.monitors[1].h, 320)
        let many = WantedMonitors(rev: 1, primary: 0, main: true, monitors: (0...40).map { WantedMonitor(id: $0, w: 640, h: 480) })
        XCTAssertEqual(many.monitors.map(\.id), Array(0...31))
    }

    func testViewCountAndLevels() throws {
        XCTAssertEqual(try Incoming(Data([52, 2, 1, 2, 3, 3])), .view([1: 2, 3: 3]))
        XCTAssertEqual(try Incoming(Data([52, 1, 5, 9])), .view([5: 3]))
        XCTAssertThrowsError(try Incoming(Data([52, 3, 1, 2])))
    }

    func testCommandsAndBye() throws {
        let body = Data(#"{"cmd":"identify"}"#.utf8)
        XCTAssertEqual(try Incoming(Data([54]) + body), .command("identify", body))
        XCTAssertEqual(try Incoming(Data([54]) + Data("{}".utf8)), .other(54, Data("{}".utf8)))
        XCTAssertEqual(try Incoming(Data([42]) + Data(#"{"reason":"replaced","text":""}"#.utf8)), .bye("replaced"))
        XCTAssertEqual(try Incoming(Data([77, 1, 2])), .other(77, Data([1, 2])))
    }
}
