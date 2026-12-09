# RawCam Wire Protocol v1

Status: **normative for v1** — every implementation MUST pass `tools/protocol-vectors/`.
This document is the single source of truth shared by the Android (`android/`) and
desktop (`desktop/`) implementations.

---

## 1. Design goals

| Goal | How |
| --- | --- |
| Lowest possible latency | One binary frame type for media, no per-frame allocation on the hot path, media never blocks behind control traffic (separate channels). |
| Works on every transport | The protocol is *transport agnostic*: a `Channel` is an ordered (or best-effort) byte/message pipe. USB, LAN, internet and relay all carry the same frames. |
| Survives hostile networks | Sequence numbers + explicit key-frame requests + independent media channel ⇒ a lost delta frame never stalls control traffic. |
| Secure by default | TLS 1.3 for stream transports, AES-256-GCM for datagram transports, HMAC session binding to the pairing secret. |
| Cheap to parse | Fixed 8-byte frame header, big-endian, length-prefixed payloads. Control payloads are UTF-8 JSON (rare, human-debuggable). |

---

## 2. Roles

```
┌──────────────┐   dials out (always)   ┌──────────────┐
│  Phone       │ ─────────────────────► │  PC (server) │
│  (camera)    │                        │  (viewer)    │
└──────────────┘                        └──────────────┘
```

The **PC always listens**; the **phone always connects**. This holds for every
transport and is what makes USB (`adb reverse`), LAN, and NAT-traversed internet
connections work with one code path.

* **PC** = *host*, `role = 0x01`
* **Phone** = *camera*, `role = 0x02`

---

## 3. Framing

All multi-byte integers are **big-endian**.

```
 offset  size  field
 ─────── ────  ────────────────────────────────
 0       4     payloadLength (uint32)          // bytes AFTER this header
 4       1     type       (FrameType)
 5       1     flags      (uint8)
 6       2     reserved   (uint16, MUST be 0)
 8       N     payload
```

`payloadLength` excludes the 8-byte header. A peer MUST close the connection if
`payloadLength > 16 MiB` (`MAX_PAYLOAD`) — this is a hard safety limit that also
bounds memory for a malicious peer.

Reserved for future use: `flags` bit 7 (`0x80`) marks *encrypted payload* (UDP
channel only, §8). Bits 0–6 are frame-type specific and documented per type.

### 3.1 Frame types

| Value | Name | Direction | Payload |
| --- | --- | --- | --- |
| `0x01` | `HELLO` | phone → PC | JSON, §4 |
| `0x02` | `WELCOME` | PC → phone | JSON, §4 |
| `0x03` | `AUTH` | phone → PC | JSON, §4.3 |
| `0x04` | `AUTH_OK` | PC → phone | JSON, §4.3 |
| `0x10` | `CONTROL` | both | JSON, §5 |
| `0x11` | `EVENT` | phone → PC | JSON, §6 |
| `0x20` | `STREAM_CONFIG` | phone → PC | binary, §7.1 |
| `0x21` | `VIDEO_FRAME` | phone → PC | binary, §7.2 |
| `0x22` | `VIDEO_COMMAND` | PC → phone | JSON, §5 |
| `0x30` | `AUDIO_CONFIG` | phone → PC | binary, §7.3 |
| `0x31` | `AUDIO_FRAME` | phone → PC | binary, §7.4 |
| `0x7E` | `PING` | both | 8 bytes, §9 |
| `0x7F` | `PONG` | both | 16 bytes, §9 |
| `0xF0` | `ERROR` | both | JSON, §10 |
| `0xFC` | `GOODBYE` | both | optional UTF-8 reason |

Media frames (`0x20`–`0x31`) MUST NOT be interleaved on the same channel as
control frames (§3.2).

### 3.2 Channels

A session has **two** logical channels over one transport:

* **control channel** — ordered, reliable, carries `HELLO … AUTH`, `CONTROL`,
  `EVENT`, `PING/PONG`, `ERROR`. Always the first socket opened.
* **media channel** — carries `STREAM_CONFIG`, `VIDEO_*`, `AUDIO_*`.

On a stream transport (TCP/USB) the media channel is a **second socket** opened
by the phone after `AUTH_OK`, so a large keyframe can never add control latency.

On a datagram transport (UDP) both share one socket and are distinguished by
`type`; ordering between them is not guaranteed (that is the point).

---

## 4. Handshake

### 4.1 `HELLO` (phone → PC)

```json
{
  "v": 1,
  "role": 2,
  "device": {
    "id": "8f2c…",            
    "name": "Galaxy S21",
    "manufacturer": "samsung",
    "model": "SM-G9980",
    "android": 35,
    "abi": "arm64-v8a"
  },
  "caps": {
    "codecs": ["h264", "hevc"],
    "maxWidth": 3840, "maxHeight": 2160, "maxFps": 60,
    "audio": true,
    "controls": ["zoom","focus","exposure","wb","lens","torch","iso","ev"]
  },
  "nonce": "<16 random bytes, base64>"
}
```

### 4.2 `WELCOME` (PC → phone)

```json
{
  "v": 1,
  "sessionId": "b31f…",
  "role": 1,
  "mtu": 65507,
  "clock": { "t0": 1712345678901234, "mono0": 8675309 },
  "mediaPort": 0,
  "requireAuth": true
}
```

`clock` is the host's wall clock (µs since epoch) and its monotonic clock (µs)
at the same instant, used for §9 clock synchronisation. `mediaPort: 0` means
"open the media channel as the second stream on this transport".

If `requireAuth` is `false` (host is in *open pairing* mode) the phone skips
§4.3. Open mode MUST time out after 120 s and MUST be shown in the UI.

### 4.3 `AUTH` / `AUTH_OK`

The phone proves knowledge of the **pairing secret** `S` (32 bytes, shown as a
QR code / 8×5 base32 grouping).

```
proof = HMAC-SHA256(key = S, msg = "rawcam-auth-v1" || clientNonce || serverNonce)
```

```json
// AUTH
{ "proof": "<base64>", "clientNonce": "<base64>", "token": "<optional stored device token>" }
// AUTH_OK
{ "ok": true, "deviceId": "…", "issuedAt": 1712345678, "token": "<opaque, 32B b64>" }
```

`token` lets a previously paired phone reconnect without the QR (host stores
`SHA-256(token)` only). A host MUST revoke tokens from the UI.

Failure ⇒ host replies `ERROR` `code=auth_failed` and closes.

---

## 5. `CONTROL` / `VIDEO_COMMAND`

A single JSON envelope with an `op` field. Request/response correlation uses
`id` (host and camera each pick their own monotonically increasing ids; a
response echoes the peer's `id`).

```json
{ "id": 7, "op": "set", "target": "camera", "params": { "zoom": 2.5 } }
{ "id": 7, "ok": true, "result": { "zoom": 2.5 } }
{ "id": 7, "ok": false, "error": { "code": "unsupported", "message": "…" } }
```

### 5.1 Operations

| `op` | Direction | Meaning |
| --- | --- | --- |
| `get` | PC → phone | read `target` (`camera`, `device`, `stream`, `capabilities`) |
| `set` | PC → phone | apply `params` |
| `list` | PC → phone | list available `target`s (cameras, resolutions) |
| `start` / `stop` | PC → phone | start/stop media streaming |
| `switch` | PC → phone | hot-swap to another camera id |
| `record` | PC → phone | start/stop on-device recording |
| `ping` | PC → phone | application level keep-alive with `t` |

### 5.2 Camera parameters

| Key | Type | Range / notes |
| --- | --- | --- |
| `cameraId` | string | from `list` |
| `width`,`height` | int | must exist in the camera's stream config map |
| `fps` | int | target frame rate (CBR rate is derived from it) |
| `zoom` | float | `1.0 … maxZoom`, optical+digital per device |
| `focusMode` | enum | `auto`, `continuous`, `manual` |
| `focusDistance` | float | dioptres, only when `focusMode=manual` |
| `exposureMode` | enum | `auto`, `manual`, `locked` |
| `exposureTime` | long | nanoseconds, `exposureMode=manual` |
| `iso` | int | sensor sensitivity |
| `exposureEv` | float | −3.0 … +3.0 in `auto` |
| `wbMode` | enum | `auto`, `manual` |
| `wbKelvin` | int | 2500 … 10000, `wbMode=manual` |
| `torch` | bool | |
| `lens` | string | logical/physical camera id |
| `nightMode` | bool | where supported |
| `stab` | enum | `auto`,`on`,`off` (OIS/EIS) |
| `bitrate` | int | bps, clamped by host policy |
| `keyframeInterval` | int | seconds |

Unknown keys MUST be rejected with `error.code = "unsupported"` (never silently
ignored) so the UI can grey out what a device cannot do.

---

## 6. `EVENT` (phone → PC)

Unsolicited telemetry, sent at ≥1 Hz while streaming:

```json
{
  "t": 1712345678901,
  "stream": { "fps": 29.97, "bitrate": 8412000, "frames": 4211, "dropped": 2 },
  "enc":   { "latencyMs": 7.2, "queueDepth": 1 },
  "device":{ "battery": 78, "charging": false, "tempC": 38.4, "thermal": "moderate" },
  "net":   { "rttMs": 3.1, "lossPct": 0.0, "retransmits": 0 }
}
```

---

## 7. Media payloads (binary)

### 7.1 `STREAM_CONFIG`

```
 u8   codec        // 1 = h264, 2 = hevc, 3 = av1, 4 = mjpeg
 u8   profile      // codec specific (h264: 66=baseline,77=main,100=high)
 u16  width
 u16  height
 u16  fps_num
 u16  fps_den
 u32  bitrate      // bps
 u8   rotation     // 0,90,180,270
 u8   colorRange   // 0 = limited, 1 = full
 u16  colorSpace   // 0 = bt709, 1 = bt601, 2 = bt2020
 u32  csdLength
 u8[] csd          // avcC/hvcC decoder config (SPS/PPS…)
```

`STREAM_CONFIG` is re-sent whenever the stream parameters change (resolution,
codec, camera switch). A receiver MUST reset its decoder on it.

### 7.2 `VIDEO_FRAME`

```
 u8   frameType    // 1 = IDR/key, 2 = delta, 3 = SPS/PPS-only
 u8   codec
 u16  reserved
 u32  sequence     // increments by 1 per frame
 u64  ptsUs        // capture timestamp, camera monotonic clock
 u32  durationUs
 u16  width
 u16  height
 u8[] annexB       // 00 00 00 01 … byte stream, exactly what the encoder emitted
```

Rules:

1. Every IDR MUST carry SPS/PPS either in `annexB` or be preceded by a
   `STREAM_CONFIG` carrying them. A receiver MUST cache SPS/PPS and inject them
   before any IDR that lacks them (both are needed for decoder robustness).
2. `sequence` gaps ⇒ packet loss. The receiver MUST send
   `{"op":"requestKeyframe"}` (`VIDEO_COMMAND`) — never wait for the next
   periodic IDR.
3. `ptsUs` is the *capture* time; it is what §9 latency is computed from.

### 7.3 `AUDIO_CONFIG`

```
 u8   codec        // 1 = pcm_s16le, 2 = opus
 u8   channels
 u16  reserved
 u32  sampleRate
 u32  bitrate      // 0 for PCM
```

### 7.4 `AUDIO_FRAME`

```
 u64  ptsUs
 u32  samples      // per channel
 u8[] payload      // codec specific
```

---

## 8. Datagram (UDP) channel

Used on LAN and over the internet when a stream transport is unavailable or too
slow. Frames are identical to §3 but the payload of media frames is encrypted:

```
nonce = mediaSalt (8B) || frameCounter (4B) || 0x00000000
ciphertext = AES-256-GCM(key = mediaKey, nonce, aad = header(8B), plaintext)
tag (16B) appended after ciphertext
```

`mediaKey` (32 B) and `mediaSalt` (8 B) are generated per session and delivered
over the authenticated TLS control channel. `frameCounter` MUST be strictly
increasing; a receiver MUST drop replayed/rewound counters.

Reliability model (best effort by design):

* Delta frames are **never** retransmitted. Loss ⇒ receiver asks for a keyframe
  (`VIDEO_COMMAND requestKeyframe`).
* IDR frames are sent **3×** spaced by 1 ms (`flags |= 0x01` on duplicates) so a
  single UDP loss does not freeze the picture.
* The receiver buffers at most **1 frame** (`targetLatencyMs`, default 0) — a
  webcam shows the newest frame, it does not reassemble history.

---

## 9. Timing, clock sync, latency

`PING` payload: `u64 clientMonoUs`. `PONG` payload: `u64 clientMonoUs`,
`u64 serverMonoUs` (echo + host's mono at reply).

With ≥4 exchanges the camera estimates `offset = serverMono − clientMono` and
`rtt`. Reported metrics:

| Metric | Definition |
| --- | --- |
| `rttMs` | round trip of `PING/PONG` |
| `encodeMs` | camera: encoder output time − capture time |
| `netMs` | `hostMono(recv) − (cameraMono(sent) + offset)` |
| `decodeMs` | host: decoder output − socket receive |
| `renderMs` | host: frame presented − decoder output |
| **`latencyMs`** | `hostMono(present) − (ptsUs + offset)` ← the headline number |

---

## 10. `ERROR`

```json
{ "code": "auth_failed", "message": "…", "fatal": true }
```

Codes: `bad_frame`, `unsupported_version`, `auth_failed`, `unsupported`,
`camera_in_use`, `permission_denied`, `thermal_throttling`, `stream_error`,
`busy`, `internal`.

Fatal errors close the session; non-fatal ones are surfaced in the UI and the
session continues.

---

## 11. Versioning & compatibility

* `v` in `HELLO`/`WELCOME` is the *major* protocol version. A host MUST accept
  the highest version it knows and reply with its own; if the phone's version is
  newer than the host's, the host replies `ERROR unsupported_version` with its
  version so the phone can tell the user to update the PC app.
* New frame types MUST be ignorable by older peers (they skip by
  `payloadLength`).
* New JSON fields MUST be additive; unknown fields are ignored on JSON, never on
  binary payloads.
