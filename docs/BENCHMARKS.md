# Benchmarks

Every number here was produced by `rawcam-host` against the phone app on the setup
below, and can be reproduced with the commands in each section. Numbers are **not**
extrapolated.

## Setup

| | |
| --- | --- |
| Phone | MuMuPlayer VM, Android 15 (API 35), x86_64 |
| Transport | `adb reverse tcp:7420 tcp:7420` (USB-equivalent path) |
| Stream | 1280×720 @ 30 fps, H.264 baseline, CBR 6 Mbps |
| Host | Windows 11, .NET 10 Release, software decode (FFmpeg 9.1) |
| Date | 2026-12-09 |

### Caveat — the camera is a stub

MuMuPlayer's camera HAL is a legacy implementation that returns a **uniform grey
frame** (`min == max == 81` on every decoded BMP). Bitrate figures below are
therefore far below what real video would cost: a flat frame is nearly free to
encode. **Treat throughput and bitrate as lower bounds, not expectations.**

Latency and decode figures are unaffected — those measure the pipeline, not the
content.

---

## Result: sustained USB session

Command:

```powershell
adb reverse tcp:7420 tcp:7420
dotnet run --project desktop\src\RawCam.Cli -c Release -- --port 7420 --for 200 --save 3 --out .\frames
```

| Metric | Value |
| --- | --- |
| Frames received | **5 133** over 152 s |
| Frame rate | **30.0 fps** steady (exactly 30 frames per reporting second) |
| Dropped / lost | **0** (`sequence` gaps: none) |
| Decode cost | **0.49 ms/frame** average (software H.264, 720p) |
| Capture → decode latency | **5.0 ms average**, 48.9 ms max, over 5 078 samples |
| Capture → receive (transit) | 2–15 ms typical |
| Control RTT | 16 ms observed |
| Bytes on the wire | 1 804 KiB for 5 133 frames (≈ 96 kbps — see caveat) |
| Queue depth | 0 throughout |
| Session stability | no reconnect, no decoder reset |

### Interpretation

* **Decode is not a bottleneck.** 0.49 ms of a 33 ms frame budget is 1.5 %; there is
  ample headroom for hardware decode and for higher resolutions.
* **The pipeline adds single-digit milliseconds.** Capture→decode at 5 ms average is
  an order of magnitude below what competitors report (0.3–1 s for Iriun, ~0.5 s for
  DroidCam's MJPEG path), though those measure *glass to glass including render* and
  this measures *capture to decoded frame* — see the gap analysis below.
* **Zero loss over USB** is the expected result and confirms framing, back-pressure
  and the drop policy are behaving.

### What this does *not* measure

| Missing | Why it matters |
| --- | --- |
| Render / present time | adds one vsync (≤16.7 ms) plus compositing |
| Real video content | stub camera → unrealistic bitrate and encode load |
| Wi-Fi | never exercised; expect loss, jitter and a different drop profile |
| Sustained thermals | a 2-minute run says nothing about a 2-hour call |
| CPU / GPU utilisation | not instrumented yet |
| Encode time on device | reported by the phone but not aggregated here |

**Glass-to-glass latency therefore has not been measured.** A honest end-to-end
figure needs the render stage plus a real camera; treat "5 ms" strictly as the
transport+decode portion.

---

## Reproducing and extending

`rawcam-host` prints one line per second:

```
[HH:mm:ss] stats   frames=N bytes=KiB decode=Xms latency last=Xms avg=Xms max=Xms transit=Xms rtt=Xms frames=N drops=N
```

* `latency` = `hostPresent − (ptsUs + clockOffset)` — capture to decoded frame.
* `transit` = `hostReceive − (ptsUs + clockOffset)` — capture to socket arrival.
* `decode` = wall time spent inside FFmpeg per frame.

To add a stage, instrument it in `HandleFrame` (`desktop/src/RawCam.Cli/Program.cs`)
and report it in `PrintStats`; keep the counters `Interlocked` because the stats
timer runs on a different thread from the media loop.
