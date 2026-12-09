<#
  Publishes a GitHub release for RawCam with the built artifacts.

  Credentials come from git's own credential store (the same ones `git push`
  uses), so nothing secret is kept in this repository.

  Usage:
    powershell -File tools\publish-release.ps1 -Version v0.1.0-alpha -Prerelease
#>
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [switch]$Prerelease,
    [string]$Repo = "4xrose/RawCam"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$assets = Join-Path $root "artifacts"

$files = @(
    (Join-Path $assets "RawCam-win-x64-$Version.zip"),
    (Join-Path $assets "RawCam-$Version.apk"),
    (Join-Path $assets "SHA256SUMS.txt")
)
foreach ($f in $files) {
    if (-not (Test-Path $f)) { throw "missing artifact: $f" }
}

# ---- credentials ------------------------------------------------------------
$cred = "protocol=https`nhost=github.com`n`n" | git credential fill 2>$null
$user = ($cred | Where-Object { $_ -like 'username=*' }) -replace '^username=', ''
$token = ($cred | Where-Object { $_ -like 'password=*' }) -replace '^password=', ''
if (-not $token) { throw "no stored GitHub credential for github.com" }
Write-Output "authenticating as $user"

$api = "https://api.github.com"
$headers = @{
    Authorization  = "Bearer $token"
    "User-Agent"   = "rawcam-release"
    "Accept"       = "application/vnd.github+json"
    "X-GitHub-Api-Version" = "2022-11-28"
}

# ---- release notes ---------------------------------------------------------
$bodyText = @'
RawCam turns a phone into a camera for a PC. This is an **alpha**: the core
pipeline works and is measured, and the gaps are listed honestly below.

## What is verified in this build

| | |
| --- | --- |
| Transport | USB (`adb reverse`) **and** Wi-Fi/LAN — both tested end to end |
| Rate | steady 30 fps, **0 dropped frames** across a 2.5-minute session |
| Decode | 0.49 ms/frame (software H.264, 1280x720) |
| Capture → decode latency | **5.0 ms average**, 48.9 ms max over 5 078 samples |
| Android | minSdk 29 (Android 10), release APK **1.83 MB** (R8) |
| Virtual camera | DirectShow filter built from scratch in this repo, self-installs without elevation; `ffmpeg -f dshow` negotiates YUY2 1280x720 @ 30 and returns the phone's picture |

## Install

* **Windows** — unzip and run `RawCam.exe`. Self-contained, nothing else to install.
* **Android** — install `RawCam.apk` (Android 10+).

Then either run `adb reverse tcp:7420 tcp:7420` and choose **USB**, or put both
devices on the same network and choose **Wi-Fi**. Full steps are in `README.txt`
inside the zip.

The **virtual camera** is enabled with one button in the right-hand panel: it
installs into `HKCU` (no admin prompt) and then `RawCam Virtual Camera` shows up
as a normal webcam in OBS, Zoom, Discord and Chrome.

## Known limitations — read `docs/STATUS.md` for the full list

* **Image quality is unverified.** The test environment's camera returns a
  uniform grey frame, so the pipeline is proven to move and decode real pixels,
  but a real scene has not been seen end to end. A physical phone is needed.
* The virtual camera has only been verified against **ffmpeg**; other hosts
  query pin capabilities differently and are untested.
* Wi-Fi needs the PC's address typed by hand — no discovery, not remembered.
* Video and control travel in **cleartext** on the local network. Pairing codes
  exist; TLS does not yet.
* No virtual audio device — the phone's microphone is not forwarded.
* One unexplained process exit was observed during testing with no event-log
  trace; crash logging has been added so a recurrence leaves evidence.

## Layout

`docs/PROTOCOL.md` is the normative wire protocol (two implementations, one
spec). `docs/ARCHITECTURE.md` explains the choices, `docs/BENCHMARKS.md` shows
how the numbers above were produced, and `docs/ROADMAP.md` is what comes next.
'@

# ---- create or find the release -------------------------------------------
$existing = $null
try {
    $existing = Invoke-RestMethod -Uri "$api/repos/$Repo/releases/tags/$Version" -Headers $headers -Method Get
}
catch {
    #404 simply means the tag has not been released yet.
    $existing = $null
}
if ($existing) {
    $releaseId = $existing.id
    Write-Output "release $Version already exists (id=$releaseId), replacing assets"
    foreach ($asset in $existing.assets) {
        Invoke-RestMethod -Uri "$api/repos/$Repo/releases/assets/$($asset.id)" -Headers $headers -Method Delete | Out-Null
    }
}
else {
    $payload = @{
        tag_name         = $Version
        name             = "RawCam $Version"
        body             = $bodyText
        prerelease       = [bool]$Prerelease
        draft            = $false
        target_commitish = "main"
    } | ConvertTo-Json -Depth 5

    $release = Invoke-RestMethod -Uri "$api/repos/$Repo/releases" -Headers $headers -Method Post -Body $payload -ContentType "application/json"
    $releaseId = $release.id
    Write-Output "created release $Version (id=$releaseId)"
}

# ---- upload ----------------------------------------------------------------
$uploadBase = "https://uploads.github.com/repos/$Repo/releases/$releaseId/assets"
foreach ($f in $files) {
    $name = Split-Path $f -Leaf
    Write-Output "uploading $name ($([math]::Round((Get-Item $f).Length/1MB,2)) MB)..."
    $url = "$uploadBase`?name=$([uri]::EscapeDataString($name))"
    $r = Invoke-RestMethod -Uri $url -Headers $headers -Method Post -InFile $f -ContentType "application/octet-stream"
    Write-Output "  -> $($r.browser_download_url)"
}

Write-Output "done: https://github.com/$Repo/releases/tag/$Version"
