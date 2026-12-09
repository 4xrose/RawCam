# Status

Honest inventory of what RawCam does today. Nothing here is aspirational: if it is
not listed as **Working**, assume it is not.

Last verified: **2026-12-09**, on MuMuPlayer (Android 15 / API 35, x86_64) over
`adb reverse`, desktop build `net10.0` Release.

---

## Working — verified end to end

| Capability | Evidence |
| --- | --- |
| Phone ↔ PC handshake (HELLO / WELCOME / media attach) | host logs `connected` + `media channel open` |
| Two-channel session (control + media on separate sockets) | control pings answered while media flows |
| Camera2 → MediaCodec input-surface pipeline (zero copy) | 30 fps sustained, no CPU-side frame copies |
| H.264 encoding, 1280×720 @ 30, CBR 6 Mbps, baseline profile | `video 1280x720 @ 30fps H264 profile=66` |
| SPS/PPS delivered as `STREAM_CONFIG` and re-sent on change | two configs observed (18 B then 28 B) |
| Annex-B access units decoded by FFmpeg 9.1 | 5133 frames decoded, 0 decoder errors |
| Colour conversion to BGRA | BMP output verified (1280×720×3 + 54 B header) |
| Capture→decode latency measurement across two clocks | avg **5.0 ms**, max 48.9 ms over 5078 samples |
| Frame loss detection (`sequence` gaps) | `drops=0` across a 2.5-minute session |
| Bounded send queue with drop-oldest-delta policy | `queue=0`, `dropped=0` under normal load |
| **Desktop client (Avalonia)**: connection header, live preview, side panel, stats bar | in-process window snapshot, see below |
| **Desktop preview rendering** (decode → WriteableBitmap → letterboxed) | `--snapshot` PNG is 1280×720 and pixel-identical to the decoded frames |
| Desktop → phone camera controls (`set` zoom/exposure/fps/resolution, `switch`) | slider/combo bindings send `RequestAsync` on the control channel |
| **Wi-Fi / LAN transport** | verified with `adb reverse --remove-all`: two established TCP connections `192.168.0.47:7420`, phone LIVE at 29.9 fps, desktop snapshot written, 7.0 ms latency, 0 drops |
| **Virtual camera (DirectShow source filter)** | `ffmpeg -f dshow -i "video=RawCam Virtual Camera"` negotiates YUY2 1280×720 @ 30 and returns the **phone's picture** (avg 80, non-black) while a session is live, and a clean black frame when it is not |
| Virtual camera self-installation from the desktop app | filter registers itself into `HKCU\Software\Classes` via `DllRegisterServer`, so no elevation; `RawCamVirtualCamera.dll` is copied next to `RawCam.exe` |
| Windows lists the device as a capture device | `ffmpeg -f dshow -list_devices` reports `RawCam Virtual Camera` with its CLSID |
| **Transport encryption (TLS 1.3)** | phone and host complete a TLS 1.3 / AES-256 handshake; the phone pins the host certificate (`pinned 127.0.0.1 -> ECB20B1C…`) and the session then streams normally |
| Encrypted session still streams end to end | phone LIVE at 30 fps, virtual camera returns the phone's picture (max 80) through the tunnel |
| Android 10+ target (`minSdk = 29`) | compiles against API 35, no API-30+ symbols without guards |
| Foreground service + notification channel | declared, service starts |
| Runtime permission flow (camera / mic / notifications) | grants verified via `pm grant` |
| Phone UI: connection screen and live HUD | `uiautomator` dump confirms full hierarchy |
| Phone camera controls: zoom (crop region), torch, focus mode, exposure compensation, ISO, manual exposure, fps, bitrate, camera switch, resolution switch | implemented against `CameraCharacteristics`; see *Untested* |

### Verifying the desktop UI on this machine

Screen capture (`CopyFromScreen`, `BitBlt`, `PrintWindow`) consistently returns the
harness window's pixels regardless of window z-order or minimisation, so desktop
screenshots cannot be trusted here. The app therefore snapshots **itself**:

```powershell
RawCam.exe --snapshot .\frame.png --after 60
```

writes two files once the stream has been running for 60 frames:

* `frame.png` — the preview surface only (1280×720 BGRA), proving the decode path;
* `frame.png.window.png` — the whole window via `RenderTargetBitmap`, proving the
  chrome, layout and live stats without involving the desktop compositor.

Both were captured and inspected on 2026-12-09 while a phone was streaming.

---

## Working — implemented but only smoke-tested

| Capability | Notes |
| --- | --- |
| Pairing / HMAC auth (`--pair`) | code path exists on both sides; **not exercised end to end** |
| `get` / `list` / `switch` control operations | phone answers them; no desktop UI drives them yet |
| Temperature / battery telemetry | reads `/sys/class/power_supply/battery/temp`; returns NaN where unavailable |

---

## Not started

* Virtual **audio** device (own driver, no VB-Cable) — see roadmap §6
* QR pairing UI and mDNS discovery (TLS and manual addressing are in place)
* Internet transport (STUN/TURN/relay), adaptive bitrate, UDP media channel
* Multiple simultaneous phones, local recording, audio streaming, camera presets
* Unit / integration test suite
* Virtual camera verification against OBS, Zoom, Discord and Chrome — only ffmpeg
  has been used so far

---

## Known limitations

### 1. The test camera is a stub — image content is not validated

MuMuPlayer exposes a legacy HAL (`device@3.3/legacy/0`) whose frames are a **uniform
grey**. Every decoded BMP has `min == max == 81`.

That proves the pipeline moves and decodes frames, but it does **not** prove colour
fidelity, sharpness or motion handling. Those need a real device or an emulator with
a real camera implementation. Until then, treat image quality as **unverified**.

### 2. Latency readings can drift negative

The host estimates the phone's clock offset from `PING`/`PONG`. The current
implementation keeps the **minimum-RTT sample** of the last 32 exchanges, which is
the right estimator, but with an RTT of ~16 ms through `adb reverse` the residual
one-way asymmetry is several milliseconds. Observed readings range from about
−10 ms to +49 ms around a true value in the low single digits.

Treat `latency` as accurate to roughly ±RTT/2 until either the RTT drops (LAN) or a
better estimator (media-frame-based offset fitting) is implemented.

### 3. Screenshots of both UIs need special handling here

* **Phone:** MuMuPlayer runs headless and its per-app virtual displays return stale
  frames to `screencap`. UI verification uses `tools\uicmp.ps1` (`uiautomator dump`),
  which reports the real view hierarchy. `tools\shot.ps1` is best-effort only.
* **Desktop:** `CopyFromScreen`, `BitBlt` and `PrintWindow` all return the harness
  window's pixels regardless of z-order. Use `RawCam.exe --snapshot` instead, which
  renders from inside the process (see above).

### 4. Debug APK is ~54 MB

`material-icons-extended` and debug symbols dominate. Release + R8 will shrink this
substantially; not yet measured.

### 5. Discovery is manual

Both transports work, but connecting over Wi-Fi means typing the PC's address into
the phone. There is no mDNS discovery and no QR code yet, so "open the app and it
finds your computer" is not true today. The host address is also not remembered
between launches.

### 6. Test coverage is protocol-deep, not system-wide

22 desktop tests (xUnit) and 12 Android tests (JUnit) cover framing, both binary
header layouts, Annex-B parsing, the pairing HMAC — asserted against a vector
computed independently in Python — and the host handshake over a loopback socket.
There is **no CI**, no soak test and no automated end-to-end run: every streaming
number in `BENCHMARKS.md` was produced by hand.

### 7. An unexplained process exit — open

Twice the desktop app has disappeared with **no** managed exception, no
`PROCESS EXIT` marker, no .NET Runtime event and no WER report — the signature of
a native fault or an external kill. Instrumentation is in place for the next
occurrence:

* `%LOCALAPPDATA%\RawCam\heartbeat.txt` is rewritten every 2 s. A heartbeat that
  stops without a `PROCESS EXIT` line in `crash.log` means termination rather
  than shutdown.
* `crash.log` records START, unhandled exceptions and unobserved tasks.
* `StreamEngine` logs deferral, restart, stop and fatal reasons to logcat under
  the `RawCam` tag.

It did **not** reproduce during ~5 minutes of targeted testing: 70 s of streaming
with no consumer, then 8 consecutive virtual-camera captures while streaming,
then an idle-then-capture cycle — all with the app alive and the heartbeat
advancing. Real but rare, and currently undiagnosed rather than fixed.
