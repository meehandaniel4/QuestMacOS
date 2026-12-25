# QuestMac protocol, version 2

All numbers are big-endian. `lp(s)` is a 2-byte length followed by UTF-8 text. JSON is UTF-8.

Both sides ignore unknown message types and unknown JSON fields. A missing optional field takes the default shown in its table. Rows marked **planned** are reserved for later work: a version 2 Mac accepts them and ignores them until they are built.

## Finding the Mac
The Mac advertises `_questmac._tcp` with Bonjour. The headset opens one TCP connection for control and input, and uses UDP for video. Port 47820 is the fallback when Bonjour is blocked.

## TCP frames
`u32 length | payload`, at most 1 MiB. The first three payloads are JSON in the clear:

1. Quest: `{v, id, name, known, commit}`, where `commit = SHA256("questmac-commit" | pubQ | nonceQ)`
2. Mac: `{v, id, name, known, pub, nonce}`
3. Quest: `{pub, nonce}`. The Mac checks it against `commit`.

`v` is 2 in both hellos. A Mac that sees another version refuses the connection and says so.

Public keys are fresh P-256 points (65 bytes, uncompressed) and nonces are 32 bytes, all base64. `known` means "I have a pairing secret for you". The session is *paired* only if both say so.

    salt = SHA256("questmac-v1" | lp(idQ) | lp(idM) | pubQ | pubM | nonceQ | nonceM | u8 paired)
    ikm  = ECDH | pairing secret (only when paired)
    key  = HKDF-SHA256(ikm, salt, info, 32 bytes)

The key derivation does not depend on `v`.

| info | use |
|---|---|
| `questmac tcp q2m`, `questmac tcp m2q` | TCP, one key per direction |
| `questmac udp q2m`, `questmac udp m2q` | UDP, one key per direction |
| `questmac pair` | the pairing secret to store, once both sides confirm |

**Pairing code:** first 4 bytes of `SHA256("questmac-sas" | salt)` as a number, modulo 1,000,000, padded to 6 digits. The person checks that both screens show the same code and confirms on both. The commitment stops someone in the middle from searching for keys that produce a matching code.

After that every TCP payload is AES-256-GCM. The nonce is 4 zero bytes and a u64 counter from 0, never sent.

## One counter per direction
Each connection has one UDP socket on each side, open for as long as the TCP connection is. Each direction has one counter, starting at 0 when the connection starts and never reset. Every monitor, audio, microphone and request uses it.

AES-GCM must never see the same key and counter twice. Version 1 started a new sender at counter 0 whenever the video restarted, which reused nonces. Restarting a monitor, resending a frame or starting a new video keeps the socket, the counter and the monitor's frame numbers, so the counter never goes back.

## TCP messages: `u8 type | body`

| Type | Direction | Body |
|---|---|---|
| 1 ping | Q→M | u64 sender's clock, µs |
| 2 pong | M→Q | u64 echoed value, u64 Mac clock, µs |
| 10 pair confirmed | both | empty |
| 20 stream start | M→Q | JSON, see Streams |
| 21 stream stop | M→Q | u8 stream |
| 22 media | M→Q | JSON `{"udpPort":Int,"token":"32 hex characters"}`. The first message after the connection is ready. |
| 30 pointer | Q→M | u8 stream, u8 kind (0 move, 1 down, 2 up), u8 button (0 left, 1 right, 2 middle), f32 u, f32 v |
| 31 scroll | Q→M | f32 dx, f32 dy, in points; the content follows the numbers |
| 32 key | Q→M | u16 Mac key code, u8 state (0 up, 1 down, 2 repeat) |
| 33 mouse move | Q→M | f32 dx, f32 dy, in points |
| 34 mouse button | Q→M | u8 button, u8 down |
| 40 stats | Q→M | JSON, once a second. Totals of the fields in version 1; **planned**: per-monitor `streams` with fps, delays and losses, `battery`, `thermal`, `path` |
| 41 notice | M→Q | JSON `{text}` to show the person |
| 42 bye | both | JSON `{"reason":"user"\|"replaced"\|"forgotten"\|"paused","text":String}`, sent before closing on purpose. The other side doesn't reconnect by itself. |
| 50 monitors | Q→M | JSON, see Monitors |
| 51 monitor state | M→Q | JSON, see Monitors |
| 52 view | Q→M | u8 count, then count × (u8 id, u8 level). Level 0 not visible, 1 far out of view, 2 in view, 3 looked at. |
| 53 active | M→Q | u8 id of the monitor under the Mac cursor, 255 if none. Sent when it changes. |
| 54 command | both | JSON `{"cmd":String, ...}`. Built: `retry`, `restoreDisplays`. **Planned**: `identify`, `findCursor`, `sendWindow` with `"to":id`, `loginItem` with `"on":Bool`. From the Mac, `layout` with `"id"`. |
| 60 settings | both | **planned**, JSON |
| 61 layouts | both | **planned**, JSON |
| 62 clipboard | both | **planned**, u8 kind (0 text, 1 PNG), u32 id, u32 total bytes, u32 offset, bytes (at most 262144) |
| 63 audio state | M→Q | **planned**, JSON `{"on":Bool,"rate":48000,"channels":2,"text":String}` |
| 65 Mac status | M→Q | JSON, see Mac status |
| 66 text | Q→M | **planned**, UTF-8 text to type into the active app, at most 4096 bytes |
| 67 dictation | Q→M | **planned**, u8 1 start, 0 stop |
| 68 dictation state | M→Q | **planned**, JSON `{"on":Bool,"partial":String,"text":String}`; a non-empty `text` is a problem to show |
| 69 action | M→Q | **planned**, JSON `{"action":String}` |
| 70 log | Q→M | u8 1 if the text starts over, else 0, then UTF-8 log lines, at most 65536 bytes. The Mac keeps them so one saved file has both devices' logs. |

The headset pings every second. Either side gives up after 4 silent seconds.

## Streams

Monitor id 0 is the MacBook's own screen. Ids 1 to 31 are virtual monitors. **The stream number is the monitor id.**

### 20 stream start (M→Q)
`{"stream":1,"width":2560,"height":1440,"fps":60,"name":"Center","firstFrame":124,"codec":"hevc"}`

- `width`, `height`: size of the video picture, both multiples of 8. Not the desktop size.
- `firstFrame`: the number of the first frame of this video. Frame numbers of one stream keep rising for the whole connection, across restarts. The headset ignores lower numbers. The first frame is a keyframe.
- Sent again for the same stream when the size or codec changes. The old picture stays visible until the new video's first frame is decoded.
- `codec` is optional and defaults to `hevc`. `h264` is **planned**.
- There is no port here. The port comes in message 22.

### 50 monitors (Q→M)
```json
{"rev":7,"primary":1,"main":false,
 "monitors":[{"id":1,"name":"Center","w":1920,"h":1080,"x":0,"y":0,"hidden":false}]}
```
- `rev` rises by 1 with each send on a connection, starting at 1.
- `w`, `h` are Mac points: multiples of 8, 480 to 5120 wide and 320 to 2880 high. `name` is at most 40 characters and defaults to "Monitor". `x`, `y` default to 0.
- `x`, `y` are the desktop position. The primary monitor is at 0,0 and gets the menu bar.
- `main` is "Main Screen: On". When on, the list also has an entry with `id` 0; its `w`, `h` are ignored.
- `hidden` monitors keep their display and windows but have no video.
- This is the complete wanted state. The Mac compares it with what exists and makes the difference. There are no add or remove commands.
- Sent after `media`, and 150 ms after the last change. Never during a drag.
- An empty list is legal and means no virtual monitors.
- The Mac drops ids outside 0 to 31, and repeats of an id after the first.

### 51 monitor state (M→Q)
```json
{"rev":7,"max":6,"why":"","monitors":[
  {"id":1,"state":"on","w":1920,"h":1080,"text":""}],
 "main":{"available":true,"on":false,"w":1470,"h":956,"text":""}}
```
- `rev`: the newest `monitors` message that was fully or partly applied.
- `state`: `starting`, `on`, `adjusted` (works, but at `w`, `h` instead of what was asked; `text` says so), `failed` (`text` says why).
- `max`: how many monitors may exist now, counting id 0 if on. `why`: a sentence for the disabled Add Monitor button; empty while more fit.
- `main.available` is false when the lid is closed or the built-in screen is missing; `text` explains.
- Sent whenever anything in it changes.

### Mac status (65, M→Q)
`{"battery":0.82,"charging":true,"power":true,"lidClosed":false,"thermal":0,"canSee":true,"canControl":true,"locked":false}`

- `battery` is `null` on a Mac without one.
- `thermal` is 0 to 3, the system's thermal state.
- `canSee` and `canControl` are the Screen Recording and Accessibility permissions.
- Sent after `media`, on change, and at most once every 5 seconds.
- **Planned**: `"login":"on"|"off"|"approval"`.

## UDP datagrams: `u64 counter | AES-256-GCM(plaintext)`
The counter gives the nonce. See "One counter per direction" above. Plaintext:

| First byte | Direction | Rest |
|---|---|---|
| 1 video | M→Q | u8 stream, u32 frame, u16 index, u16 count, u8 flags (1 = keyframe, 2 = repeat of a still image, not a delay measurement), u64 time shown on the Mac in µs, data |
| 2 latest | M→Q | u8 stream, u32 newest frame number. Sent every 20 ms for each stream that has video. |
| 3 hello | Q→M | empty; tells the Mac where to send |
| 4 resend | Q→M | u8 stream, u32 frame, then u16 indexes; none means the whole frame |
| 5 keyframe | Q→M | u8 stream |
| 6 audio | M→Q | **planned**: u32 number, u64 capturedUs, 960 bytes of s16le 48 kHz stereo (5 ms) |
| 7 microphone | Q→M | **planned**: u32 number, 640 bytes of s16le 16 kHz mono (20 ms) |

Video is HEVC Annex B. Keyframes carry VPS, SPS and PPS. Frame numbers of a stream start at `firstFrame` from message 20 and go up by one. The video header is 19 bytes.

## Media over TCP for USB
A second TCP connection to the same port, 47820. The first frame is unsealed: `{"t":"media","token":"<token from message 22>"}`. After that every frame is one datagram exactly as above, prefixed by a `u32 length`. The keys and counters are the same as for UDP. The headset sends no `resend` and the Mac no `latest`, because TCP loses nothing. The Mac sends media only through the path the newest valid `hello` came from.
