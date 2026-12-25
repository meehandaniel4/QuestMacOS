#!/usr/bin/env python3
"""Independent implementation of the key schedule. Both apps test against its output.
The private keys here are fixed test values and are used nowhere else."""
import hashlib, json, pathlib, struct
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

sha = lambda b: hashlib.sha256(b).digest()
lp = lambda s: struct.pack(">H", len(s.encode())) + s.encode()
priv = lambda n: ec.derive_private_key(int.from_bytes(sha(n), "big") >> 1, ec.SECP256R1())
pub = lambda k: k.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)

q, m = priv(b"quest test key"), priv(b"mac test key")
nq, nm = sha(b"quest nonce"), sha(b"mac nonce")
id_q, id_m, secret = "quest-é1", "mac-1", sha(b"pairing secret")
out = {"idQ": id_q, "idM": id_m, "secret": secret.hex(), "nonceQ": nq.hex(), "nonceM": nm.hex(),
       "privQ": q.private_numbers().private_value.to_bytes(32, "big").hex(),
       "privM": m.private_numbers().private_value.to_bytes(32, "big").hex(),
       "pubQ": pub(q).hex(), "pubM": pub(m).hex(), "commit": sha(b"questmac-commit" + pub(q) + nq).hex()}
for paired in (0, 1):
    salt = sha(b"questmac-v1" + lp(id_q) + lp(id_m) + pub(q) + pub(m) + nq + nm + bytes([paired]))
    ikm = q.exchange(ec.ECDH(), m.public_key()) + (secret if paired else b"")
    key = lambda info: HKDF(hashes.SHA256(), 32, salt, info.encode()).derive(ikm)
    r = {k: key(f"questmac {v}").hex() for k, v in
         dict(tcpQ2M="tcp q2m", tcpM2Q="tcp m2q", udpQ2M="udp q2m", udpM2Q="udp m2q", pair="pair").items()}
    r["code"] = f"{struct.unpack('>I', sha(b'questmac-sas' + salt)[:4])[0] % 1_000_000:06d}"
    r["sealed7"] = AESGCM(bytes.fromhex(r["tcpQ2M"])).encrypt(bytes(4) + struct.pack(">Q", 7), b"hello", None).hex()
    out["paired" if paired else "unpaired"] = r
pathlib.Path(__file__).with_name("vectors.json").write_text(json.dumps(out, indent=1, ensure_ascii=False) + "\n")
