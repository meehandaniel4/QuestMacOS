# QuestMac protocol, version 1

All numbers are big-endian. `lp(s)` is a 2-byte length followed by UTF-8 text.

## Finding the Mac
The Mac advertises `_questmac._tcp` with Bonjour. The headset opens one TCP connection for control and input, and uses UDP for video.

## TCP frames
`u32 length | payload`, at most 1 MiB. The first three payloads are JSON in the clear:

1. Quest: `{v, id, name, known, commit}`, where `commit = SHA256("questmac-commit" | pubQ | nonceQ)`
2. Mac: `{v, id, name, known, pub, nonce}`
3. Quest: `{pub, nonce}`. The Mac checks it against `commit`.

Public keys are fresh P-256 points (65 bytes, uncompressed) and nonces are 32 bytes, all base64. `known` means "I have a pairing secret for you". The session is *paired* only if both say so.

    salt = SHA256("questmac-v1" | lp(idQ) | lp(idM) | pubQ | pubM | nonceQ | nonceM | u8 paired)
    ikm  = ECDH | pairing secret (only when paired)
    key  = HKDF-SHA256(ikm, salt, info, 32 bytes)

| info | use |
|---|---|
| `questmac tcp q2m`, `questmac tcp m2q` | TCP, one key per direction |
| `questmac udp q2m`, `questmac udp m2q` | UDP, one key per direction |
| `questmac pair` | the pairing secret to store, once both sides confirm |

**Pairing code:** first 4 bytes of `SHA256("questmac-sas" | salt)` as a number, modulo 1,000,000, padded to 6 digits. The person checks that both screens show the same code and confirms on both. The commitment stops someone in the middle from searching for keys that produce a matching code.

After that every TCP payload is AES-256-GCM. The nonce is 4 zero bytes and a u64 counter from 0, never sent.

## TCP messages: `u8 type | body`

| Type | Direction | Body |
|---|---|---|
| 1 ping | Q→M | u64 sender's clock, µs |
| 2 pong | M→Q | u64 echoed value, u64 Mac clock, µs |
| 10 pair confirmed | both | empty |
| 20 stream start | M→Q | JSON `{stream, width, height, fps, name, udpPort}` |
| 21 stream stop | M→Q | u8 stream |
| 30 pointer | Q→M | u8 stream, u8 kind (0 move, 1 down, 2 up), u8 button (0 left, 1 right, 2 middle), f32 u, f32 v |
| 31 scroll | Q→M | f32 dx, f32 dy, in points; the content follows the numbers |
| 32 key | Q→M | u16 Mac key code, u8 state (0 up, 1 down, 2 repeat) |
| 33 mouse move | Q→M | f32 dx, f32 dy, in points |
| 34 mouse button | Q→M | u8 button, u8 down |
| 40 stats | Q→M | JSON |
| 41 notice | M→Q | JSON `{text}` to show the person |
| 42 bye | M→Q | JSON `{reason, text}`, sent before closing on purpose. The headset doesn't reconnect by itself. |

The headset pings every second. Either side gives up after 4 silent seconds.

## UDP datagrams: `u64 counter | AES-256-GCM(plaintext)`
The counter gives the nonce and is never reused, even for a resent packet or a restarted stream. Plaintext:

| First byte | Direction | Rest |
|---|---|---|
| 1 video | M→Q | u8 stream, u32 frame, u16 index, u16 count, u8 flags (1 = keyframe, 2 = repeat of a still image, not a delay measurement), u64 time shown on the Mac in µs, data |
| 2 latest | M→Q | u8 stream, u32 newest frame number |
| 3 hello | Q→M | empty; tells the Mac where to send |
| 4 resend | Q→M | u8 stream, u32 frame, then u16 indexes; none means the whole frame |
| 5 keyframe | Q→M | u8 stream |

Video is HEVC Annex B. Keyframes carry VPS, SPS and PPS. Frame numbers start at 1 and go up by one.
