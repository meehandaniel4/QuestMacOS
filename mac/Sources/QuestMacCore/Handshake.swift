import CryptoKit
import Foundation

public struct ProtocolError: LocalizedError {
    public let message: String
    public init(_ message: String) { self.message = message }
    public var errorDescription: String? { message }
}

extension Data {
    mutating func appendBE<T: FixedWidthInteger>(_ v: T) { Swift.withUnsafeBytes(of: v.bigEndian) { append(contentsOf: $0) } }
}

/// Keys and pairing code for one connection. See protocol/PROTOCOL.md.
public struct SessionKeys {
    public let paired: Bool
    public let tcpQ2M, tcpM2Q, udpQ2M, udpM2Q: SymmetricKey
    public let pairSecret: Data
    public let code: String

    public init(idQ: String, idM: String, pubQ: Data, pubM: Data, nonceQ: Data, nonceM: Data, shared: SharedSecret, secret: Data?) {
        func lp(_ s: String) -> Data { var d = Data(); d.appendBE(UInt16(truncatingIfNeeded: s.utf8.count)); d.append(Data(s.utf8)); return d }
        paired = secret != nil
        let input = Data("questmac-v1".utf8) + lp(idQ) + lp(idM) + pubQ + pubM + nonceQ + nonceM + Data([secret == nil ? 0 : 1])
        let salt = Data(SHA256.hash(data: input))
        let ikm = SymmetricKey(data: shared.withUnsafeBytes { Data($0) } + (secret ?? Data()))
        func key(_ info: String) -> SymmetricKey {
            HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: salt, info: Data("questmac \(info)".utf8), outputByteCount: 32)
        }
        tcpQ2M = key("tcp q2m"); tcpM2Q = key("tcp m2q"); udpQ2M = key("udp q2m"); udpM2Q = key("udp m2q")
        pairSecret = key("pair").withUnsafeBytes { Data($0) }
        let n = SHA256.hash(data: Data("questmac-sas".utf8) + salt).prefix(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        code = String(format: "%06d", n % 1_000_000)
    }

    public static func commit(pubQ: Data, nonceQ: Data) -> Data {
        Data(SHA256.hash(data: Data("questmac-commit".utf8) + pubQ + nonceQ))
    }
}

/// The Mac's side: reply(to:) for the hello, then finish(_:) for the headset's key.
public final class ServerHandshake {
    private struct Hello: Codable { let v: Int; let id, name: String; let known: Bool; let commit: Data }
    private struct Reply: Codable { let v: Int; let id, name: String; let known: Bool; let pub, nonce: Data }
    private struct Finish: Codable { let pub, nonce: Data }

    private let id, name: String
    private let secret: (String) -> Data?
    private let key: P256.KeyAgreement.PrivateKey
    private let nonce: Data
    private var hello: Hello?

    public init(id: String, name: String, key: P256.KeyAgreement.PrivateKey = .init(),
                nonce: Data = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }, secret: @escaping (String) -> Data?) {
        self.id = id; self.name = name; self.key = key; self.nonce = nonce; self.secret = secret
    }

    public var peerID: String { hello?.id ?? "" }
    public var peerName: String { hello?.name ?? "" }
    private var known: Bool { hello.map { $0.known && secret($0.id) != nil } ?? false }

    public func reply(to data: Data) throws -> Data {
        let h = try JSONDecoder().decode(Hello.self, from: data)
        guard h.v == 2 else { throw ProtocolError("The headset app is a different version. Update both apps.") }
        guard (1...128).contains(h.id.utf8.count), h.name.utf8.count <= 128, h.commit.count == 32 else { throw ProtocolError("Bad hello") }
        hello = h
        return try JSONEncoder().encode(Reply(v: 2, id: id, name: name, known: known, pub: key.publicKey.x963Representation, nonce: nonce))
    }

    public func finish(_ data: Data) throws -> SessionKeys {
        guard let hello else { throw ProtocolError("Out of order") }
        let f = try JSONDecoder().decode(Finish.self, from: data)
        guard f.nonce.count == 32, SessionKeys.commit(pubQ: f.pub, nonceQ: f.nonce) == hello.commit else { throw ProtocolError("The headset's key doesn't match") }
        // CryptoKit rejects points off the curve.
        let shared = try key.sharedSecretFromKeyAgreement(with: P256.KeyAgreement.PublicKey(x963Representation: f.pub))
        return SessionKeys(idQ: hello.id, idM: id, pubQ: f.pub, pubM: key.publicKey.x963Representation, nonceQ: f.nonce, nonceM: nonce,
                           shared: shared, secret: known ? secret(hello.id) : nil)
    }
}

/// AES-256-GCM with a counter nonce. The caller must never reuse a counter for sealing.
public struct SealKey {
    private let key: SymmetricKey
    public init(_ key: SymmetricKey) { self.key = key }

    private func nonce(_ counter: UInt64) -> AES.GCM.Nonce {
        var d = Data(count: 4); d.appendBE(counter)
        return try! AES.GCM.Nonce(data: d) // always 12 bytes
    }
    public func seal(_ counter: UInt64, _ plain: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: key, nonce: nonce(counter))
        return box.ciphertext + box.tag
    }
    public func open(_ counter: UInt64, _ data: Data) throws -> Data {
        guard data.count >= 16 else { throw ProtocolError("Short message") }
        return try AES.GCM.open(.init(nonce: nonce(counter), ciphertext: data.dropLast(16), tag: data.suffix(16)), using: key)
    }
}
