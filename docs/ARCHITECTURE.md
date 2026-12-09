# Architecture

RawCam is two programs and one protocol.

```
┌────────────────────────── Android (Kotlin) ──────────────────────────┐
│                                                                      │
│  UI (Compose) ──► StreamEngine ──► StreamClient                      │
│                       │                │                             │
│                       │                ├── control socket ───────────┼──┐
│                       │                └── media socket ─────────────┼──┤
│                       ▼                                              │  │
│                 CameraStream                                         │  │
│                   Camera2 ──► encoder input Surface (zero copy)      │  │
│                       │                                              │  │
│                   MediaCodec ──► bounded queue ──► sender thread ─────┼──┤
│                   (drain thread)                                     │  │
└──────────────────────────────────────────────────────────────────────┘  │
                                                                          │
                        RawCam wire protocol (docs/PROTOCOL.md)           │
                                                                          │
┌──────────────────────────── Windows (.NET) ────────────────────────────┘
│                                                                        │
│  HostSession ──► accept ──► handshake ──► CameraPeer                   │
│                                            │                          │
│                        control loop ◄──────┤                          │
│                        media loop   ───────┼──► RawCam.Media          │
│                                            │      H264Decoder         │
│                                            │        └► swscale → BGRA │
│                                            ▼                          │
│                                     UI / recorder / virtual camera     │
└────────────────────────────────────────────────────────────────────────┘
```

## Why these choices

### The phone always dials out

Every transport — USB, LAN, internet — is expressed as *the phone connects to the
PC*. Nothing ever requires the PC to reach the phone.

* **USB** is `adb reverse tcp:7420 tcp:7420`: adb listens on the device's loopback
  and forwards to the PC. No driver, no vendor cable protocol, works on any phone
  with USB debugging — the same trick scrcpy and DroidCam use.
* **LAN** is a plain TCP connect to the PC's address.
* **Internet** (planned) is the phone and PC each dialing a rendezvous service, so
  neither needs a public address.

One code path, three transports. Transport-specific logic lives *below* the session,
never in it.

### Two channels, not one

A 400 KB keyframe must never add latency to a `set zoom` command or a keep-alive.
Control and media are separate sockets opened in sequence during the handshake, so
the kernel's TCP scheduling of one cannot stall the other.

### Zero-copy capture

```
Camera2 ──(Surface)──► MediaCodec input surface ──► encoder ──► Annex-B
```

The camera writes directly into the encoder's input surface. No YUV frame is ever
allocated, copied or converted on the CPU. This is the single most important
performance decision in the phone app and it is why encode costs ~5–15 ms rather
than the 30–60 ms a buffer-based pipeline would pay.

### Drop rather than buffer

The encoder drains onto its own thread and hands serialized frames to a bounded
queue (capacity 6). If the network falls behind:

* a **delta** frame that cannot be enqueued is dropped;
* a **keyframe** makes room by discarding the oldest delta.

A webcam must show the newest frame. A growing queue is invisible latency — this is
why RawCam reports `dropped` and `queue` in the HUD instead of hiding them.

### Timestamps come from the shutter

Latency is only meaningful if it starts at capture, not at send. The camera's
`onCaptureStarted` gives a sensor-clock timestamp; anchoring it to
`SystemClock.elapsedRealtime()` at shutter time maps it onto the phone's monotonic
clock with sub-millisecond error. That value travels in every `VIDEO_FRAME` as
`ptsUs`.

The host then solves for the offset with a three-timestamp exchange and reports
`latency = hostPresent − (ptsUs + offset)`.

### Protocol discipline

`docs/PROTOCOL.md` is normative. The two implementations are structurally separate
(`android/.../proto` and `desktop/src/RawCam.Core/Protocol`) so neither can silently
depend on the other's internals. Fixed-width big-endian headers, JSON only where
messages are rare and human-readable (control), binary everywhere on the hot path.

## Module responsibilities

| Module | Owns | Must not own |
| --- | --- | --- |
| `android/.../proto` | frame layout, reader/writer | any networking policy |
| `android/.../stream/StreamClient` | handshake, channels, clock | camera or encoder |
| `android/.../stream/CameraStream` | capture, encode, queueing | UI, session lifecycle |
| `android/.../stream/StreamEngine` | orchestration, control plane | pixel work |
| `desktop/.../RawCam.Core` | protocol, host session, peer state | decoding, UI |
| `desktop/.../RawCam.Media` | decode, colour conversion | networking |
| `desktop/.../RawCam.Cli` | wiring, measurement, reporting | reusable logic |

The dependency direction is strictly downward: UI → engine → session → protocol.

## Threading model

**Phone** — four threads per session: main (UI), camera callbacks (HandlerThread),
encoder drain (dedicated thread), sender (dedicated thread). The bounded queue is
the only shared structure and it is thread-safe by construction.

**PC** — one accept loop, one task per connection, one task per media loop, plus a
timer for stats. Decoding happens on the media loop thread, which keeps ordering
implicit and removes a frame queue on the receive side.

## The virtual camera

The phone's picture has to reach applications that only understand "a webcam".
RawCam provides that itself rather than asking users to install a third-party
virtual camera:

```
RawCam.exe ──BGRA──► shared memory ──► RawCamVirtualCamera.dll ──YUY2──► OBS / Zoom / Discord / Chrome
                          ▲                    (DirectShow source filter)
                     named mutex + double buffer, owned by the filter's consumers
```

* **Feeder** (`VirtualCameraFeeder`) writes decoded frames into a named shared
  memory block: a 64-byte header (size, stride, sequence, state) followed by two
  frame buffers. The header is written last, so a reader that sees a new sequence
  always sees a complete frame.
* **Filter** (`desktop/native/vcam`) is a DirectShow source built on Microsoft's
  vendored base classes. It scales and letterboxes rather than refusing a
  mismatched format, because hosts routinely ask for 640×480 while the phone
  streams 1280×720. When RawCam is not running it still delivers frames — a black
  "no signal" picture — so consumers never see the stream stall.
* **No elevation**: registration writes to `HKCU\Software\Classes`, and the app
  ships the DLL beside itself, so enabling the camera is one click.

Two details are easy to get wrong and were load-bearing:

1. The pin must implement `IKsPropertySet` and answer `PIN_CATEGORY_CAPTURE`.
   Hosts (ffmpeg included) skip any capture pin that cannot say what category it
   belongs to, and report it as "could not find output pin".
2. The pin must expose `IAMStreamConfig`. `GetStreamCaps`/`GetFormat` are how a
   host learns the resolution and frame rate.

## Security posture

* **Transport is encrypted.** The host mints a self-signed certificate on first
  run (kept in `%LOCALAPPDATA%\RawCam`) and every accepted socket — control *and*
  media — is wrapped in TLS 1.3 before a single protocol byte is exchanged. The
  pairing proof therefore travels inside the tunnel rather than alongside it.
* **The phone pins the certificate.** It records the SHA-256 fingerprint of the
  first certificate it sees for an address and refuses any other from then on,
  the same model SSH host keys use. The fingerprint is shown in the desktop UI so
  two people can compare it without a QR code. This is trust-on-first-use: the
  first connection is unverified, every later one is. QR pairing will make even
  that first hop explicit.
* **Pairing secret.** When configured, the phone proves knowledge of it with
  `HMAC-SHA256(secret, "rawcam-auth-v1" ‖ clientNonce ‖ serverNonce)` and the
  host compares in constant time. The host stores only an opaque token, never the
  secret.
* **Bounded memory.** `MAX_PAYLOAD` of 16 MB is checked before allocating, so a
  hostile peer cannot make the host reserve memory it announced but never sends.
* **Camera access is user-initiated.** Nothing streams until the user taps
  CONNECT, and the phone shows a persistent foreground notification while the
  camera is in use.

### One thing that was genuinely hard

Schannel refused to complete a TLS 1.3 handshake with a certificate whose private
key had been loaded with `X509KeyStorageFlags.EphemeralKeySet`, failing with
*"the platform does not support ephemeral keys"*. The identity is now stored in
the user's key container (`UserKeySet`), which costs a key in the profile but
works on both TLS 1.2 and 1.3. Worth remembering: the failure surfaces on the
**client** as *"the remote party has closed the transport stream"*, which points
at the wrong end of the connection.
