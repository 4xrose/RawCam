# RawCam

**Everyone knows raw is better.**

RawCam turns a phone into a professional wireless and wired camera for a PC — with
the latency, reliability and control that a webcam should have had all along.

```
Camera2 ─► MediaCodec (zero-copy surface) ─► RawCam wire protocol ─► PC
                                                      │
                                     decode ─► preview ─► virtual camera ─► OBS / Discord / Zoom
```

| | |
| --- | --- |
| **Phone** | Android 10+ (API 29), Kotlin, Camera2 + MediaCodec |
| **Desktop** | Windows, .NET 10, Avalonia, FFmpeg 9.1 |
| **Wire protocol** | `docs/PROTOCOL.md` — one spec, two implementations |
| **Default port** | `7420` (not 5555 — that is adbd's own listener) |

---

## Status

RawCam is under active development. **What is proven to work today** is documented
honestly in [`docs/STATUS.md`](docs/STATUS.md) — including what has *not* been
tested and what is a known limitation of the test environment. Read that before
trusting any claim here.

The short version: the phone→PC pipeline streams end to end over USB with measured
numbers in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md).

---

## Repository layout

```
android/          Android client (Gradle, one :app module)
  app/src/main/java/com/rawcam/
    proto/        wire protocol — byte-for-byte the twin of desktop/src/RawCam.Core/Protocol
    stream/       session, camera, encoder, engine
    ui/           Compose screens and the design system
    service/      foreground service that owns the camera while streaming
desktop/
  RawCam.slnx
  src/RawCam.Core/    protocol + host session (no native dependencies)
  src/RawCam.Media/   FFmpeg decode and colour conversion
  src/RawCam.Cli/     rawcam-host — headless host, used for benchmarks
  native/ffmpeg/      vendored FFmpeg 9.1 shared build (fetched, not committed)
docs/             protocol, architecture, status, roadmap, benchmarks
tools/            adb helpers used during development
```

---

## Building

### Prerequisites

* **Android:** JDK 17+ (tested on 21), Android SDK with platform 35. Put the JDK
  path in your *user* Gradle properties so it stays out of the repository:
  `%USERPROFILE%\.gradle\gradle.properties` → `org.gradle.java.home=C:\path\to\jdk-21`
* **Desktop:** .NET 10 SDK, and the FFmpeg shared build:

  ```powershell
  powershell -File tools\fetch-ffmpeg.ps1
  ```

### Android

```powershell
.\android\gradlew.bat -p android assembleDebug
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

### Desktop

```powershell
dotnet build desktop\RawCam.slnx -c Release
```

### Virtual camera (optional, Windows)

The DirectShow filter needs the Microsoft DirectShow base classes and MSVC:

```powershell
# one-time: vendor the base classes and the FFmpeg shared build
powershell -File tools\fetch-ffmpeg.ps1

# build the base-class static library, then the filter
powershell -File tools\build-baseclasses.ps1
powershell -File tools\build-vcam.ps1
```

The filter lands in `desktop/native/bin/` and is copied next to `RawCam.exe` by
the normal `dotnet build`, so the app can install it itself from the side panel.
`tools/build-vcam.ps1` also produces `probe.exe`, a diagnostic that prints the
pins and media types the filter exposes — useful whenever a host application
says it cannot find the device.

---

## Running the first stream

The phone always dials out and the PC always listens, which is what makes USB, LAN
and (later) NAT-traversed internet connections share one code path.

```powershell
# 1. Tell adb to tunnel the phone's loopback port to the PC.
adb reverse tcp:7420 tcp:7420

# 2. Start the host.
dotnet run --project desktop\src\RawCam.Cli -c Release -- --port 7420 --save 3 --out .\frames

# 3. Open RawCam on the phone, leave the transport on USB, tap CONNECT.
```

`--save N` writes the first N decoded frames as BMP so you can verify real pixels
arrived rather than trusting a counter.

For a device on the same Wi-Fi, choose **Wi-Fi** on the phone and enter the PC's
LAN address instead of running `adb reverse`.

---

## Design principles

* **The newest frame wins.** A webcam shows the present, not a reassembly of the
  past. The sender drops stale deltas rather than queueing latency.
* **Control never waits behind video.** Separate sockets for control and media.
* **Measure, don't guess.** Latency is computed from the camera's own shutter
  timestamp against a synchronised host clock — see `docs/PROTOCOL.md` §9.
* **One protocol, two implementations, one spec.** `docs/PROTOCOL.md` is normative
  and both sides are tested against it.
* **Privacy is structural.** Pairing is an HMAC over a QR-delivered secret; the
  camera only ever streams after the user taps CONNECT.

---

## Documentation

| Document | Contents |
| --- | --- |
| [`docs/PROTOCOL.md`](docs/PROTOCOL.md) | normative wire protocol |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | how the pieces fit, and why |
| [`docs/STATUS.md`](docs/STATUS.md) | honest per-feature status and known limitations |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | what comes next, in order |
| [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md) | measured numbers and how to reproduce them |

## License

MIT — see [LICENSE](LICENSE).
