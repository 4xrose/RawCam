<#
  Best-effort screenshot of the display hosting RawCam.

  Notes on this environment: MuMuPlayer runs headless (no host window is visible),
  so its per-app virtual displays do not always composite. Captures can therefore be
  stale. Use tools\uicmp.ps1 for an authoritative view of what the app renders.

  Usage: powershell -File tools\shot.ps1 [-Out <path>] [-Width 440] [-Pkg com.rawcam]
#>
param(
    [string]$Device = "127.0.0.1:7555",
    [string]$Out = "$env:TEMP\rawcam_shot.jpg",
    [int]$Width = 440,
    [string]$Pkg = "com.rawcam"
)

$ErrorActionPreference = "Continue"
$adb = "C:\platform-tools\adb.exe"
$ff = "C:\Users\Lunarose\AppData\Local\Microsoft\WinGet\Packages\Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe\ffmpeg-9.1-full_build\bin\ffmpeg.exe"

function Invoke-Adb([string[]]$AdbArgs) {
    (& $adb -s $Device @AdbArgs 2>&1 | Out-String)
}

# 1. Logical display currently hosting the package.
$acts = Invoke-Adb @("shell", "dumpsys", "activity", "activities")
$displayId = $null
$current = $null
foreach ($line in ($acts -split "`n")) {
    if ($line -match 'Display #(\d+)') { $current = $Matches[1] }
    if ($line -match ([regex]::Escape($Pkg) + '/\.') -and $current) { $displayId = $current; break }
}
if (-not $displayId) { Write-Warning "$Pkg is not in the activity stack"; exit 1 }

# 2. The matching SurfaceFlinger display uses the same numbering.
$sf = Invoke-Adb @("shell", "dumpsys", "SurfaceFlinger", "--display-id")
$m = [regex]::Match($sf, "Display (\d+) \(HWC display $displayId\)")
if (-not $m.Success) {
    Write-Warning "display $displayId has no SurfaceFlinger surface (window not compositing)"
    exit 1
}
$longId = $m.Groups[1].Value

# 3. Capture.
$remote = "/sdcard/.rawcam_shot.png"
Invoke-Adb @("shell", "rm", "-f", $remote) | Out-Null
Invoke-Adb @("shell", "screencap", "-p", "-d", $longId, $remote) | Out-Null
$tmp = "$env:TEMP\rawcam_shot_raw.png"
if (Test-Path $tmp) { Remove-Item $tmp -Force }
Invoke-Adb @("pull", $remote, $tmp) | Out-Null
if (-not (Test-Path $tmp)) { Write-Warning "capture failed"; exit 1 }

& $ff -y -v error -i $tmp -vf "scale=${Width}:-1" -q:v 3 $Out
Write-Output "display=$displayId sfId=$longId bytes=$((Get-Item $tmp).Length) -> $Out"
