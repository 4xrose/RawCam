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
| Android 10+ target (`minSdk = 29`) | compiles against API 35, no API-30+ symbols without guards |
| Foreground service + notification channel | declared, service starts |
| Runtime permission flow (camera / mic / notifications) | grants verified via `pm grant` |
| Phone UI: connection screen and live HUD | `uiautomator` dump confirms full hierarchy |
| Phone camera controls: zoom (crop region), torch, focus mode, exposure compensation, ISO, manual exposure, fps, bitrate, camera switch, resolution switch | implemented against `CameraCharacteristics`; see *Untested* |

---

## Working — implemented but only smoke-tested

| Capability | Notes |
| --- | --- |
| Pairing / HMAC auth (`--pair`) | code path exists on both sides; **not exercised end to end** |
| `get` / `list` / `switch` control operations | phone answers them; no desktop UI drives them yet |
| Temperature / battery telemetry | reads `/sys/class/power_supply/battery/temp`; returns NaN where unavailable |

---

## Not started

* Desktop graphical client (Avalonia) — CLI only today
* Virtual camera (DirectShow / Media Foundation) and OBS integration
* Virtual audio device (own driver, no VB-Cable)
* Wi-Fi / LAN discovery and QR pairing UI
* Internet transport (STUN/TURN/relay), adaptive bitrate, UDP media channel
* Multiple simultaneous phones, local recording, audio streaming, camera presets
* Unit / integration test suite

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
implementation keeps the **minimum-RTT sample** of the last 32 exchanges, which bounds
the error to roughly the one-way delay, but a residual offset of ±8 ms remains. Early
runs (single-sample offset) produced readings from −10 ms to +48 ms; the min-RTT
version is in place but has not been re-benchmarked yet.

### 3. Screenshots of the phone UI are unreliable here

MuMuPlayer runs headless (no host window is visible) and its per-app virtual displays
return stale frames to `screencap`. UI verification therefore uses
`tools\uicmp.ps1` (`uiautomator dump`), which reports the real view hierarchy.
`tools\shot.ps1` is best-effort only.

### 4. Debug APK is ~54 MB

`material-icons-extended` and debug symbols dominate. Release + R8 will shrink this
substantially; not yet measured.

### 5. Only USB transport is exercised

`adb reverse` is the only transport tested. The Wi-Fi path uses identical socket code
but has never been run, so it is untested, not "supported".

### 6. No automated tests yet

There is no CI and no test suite. `docs/PROTOCOL.md` defines conformance vectors that
do not exist yet.
