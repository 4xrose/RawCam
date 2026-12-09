# Roadmap

Ordered by dependency: nothing later is started before earlier work is actually
working and measured. Status of each item is tracked in `STATUS.md`.

## 1. Foundation — **done**

- [x] Repository, toolchain, build for both targets
- [x] Normative wire protocol (`PROTOCOL.md`)
- [x] Phone: Camera2 → MediaCodec → socket, bounded queue, drop policy
- [x] PC: host session, two channels, FFmpeg decode, latency instrumentation
- [x] End-to-end over `adb reverse` with measured numbers

## 2. Desktop client — **next**

- [ ] Avalonia shell: connection screen, live preview, stats HUD
- [ ] Preview surface: `WriteableBitmap` first (1080p30 fits comfortably), then
      D3D11 zero-copy if profiling justifies it
- [ ] QR code + pairing secret display, copyable connection string
- [ ] Camera controls driven from the desktop (`set` / `list` / `switch`)
- [ ] Session persistence (remembered phones, one-click reconnect)

*Why now:* the CLI proves the pipe, but the product is an app. Everything after
this needs a surface to attach to.

## 3. Transport beyond USB

- [ ] LAN: advertise on the local subnet, mDNS `_rawcam._tcp`, connect by address
- [ ] Socket tuning pass: `TCP_NODELAY` verified both sides, send-buffer sizing
- [ ] Reconnection: resume a session without restarting the camera
- [ ] UDP media channel (spec §8) — best-effort deltas + redundant IDR, chosen
      automatically when loss exceeds a threshold

## 4. Security hardening

- [ ] TLS 1.3 on the control and media channels with the pairing secret as trust root
- [ ] QR pairing flow end to end (currently the HMAC path exists but is untested)
- [ ] Device tokens: remember / revoke from the desktop UI

## 5. Virtual camera and OBS

- [ ] DirectShow source filter (Windows 10+) — the "own virtual webcam" requirement
- [ ] Media Foundation virtual camera for Windows 11+
- [ ] Verify against Windows Camera, Chrome `getUserMedia`, Discord, Zoom, Meet
- [ ] OBS: Media Source over local RTSP as the zero-install path, plus a native
      source plugin if the RTSP path proves insufficient

## 6. Virtual audio device — **explicit requirement, no VB-Cable**

- [ ] Kernel/UMDF capture endpoint built with the WDK (present on this machine)
- [ ] Install/uninstall with elevation, documented signing story
      (test-signing for development, EV + attestation for release)
- [ ] Phone mic → PCM/Opus → PC endpoint, with lip-sync offset applied to audio

## 7. Production features

- [ ] Multiple simultaneous phones, hot camera switching
- [ ] On-device recording, PC-side recording, synchronized capture
- [ ] Camera presets, per-app profiles
- [ ] Adaptive bitrate driven by the telemetry the phone already sends
- [ ] Thermal/battery-aware degradation ladder (bitrate → fps → resolution)

## 8. Remote access across different networks

- [ ] Rendezvous service, STUN, hole punching
- [ ] TURN-style relay fallback with bandwidth accounting
- [ ] End-to-end encryption independent of the relay

## 9. Quality bar

- [ ] Protocol conformance vectors shared by both implementations
- [ ] Unit tests for framing, handshake, clock sync, drop policy
- [ ] Automated E2E: host + emulator in CI, assert fps/loss/latency bounds
- [ ] Soak test: 2-hour session, assert no leaks, no reconnects, bounded memory
- [ ] Real-device validation (the emulator camera is a stub — see STATUS §1)

---

### Deliberately out of scope for now

iOS and macOS (explicitly excluded), Linux (later), effects/filters layer,
cloud accounts, social features. Each is a large surface area that would dilute the
core promise: *connect the phone, get a camera*.
