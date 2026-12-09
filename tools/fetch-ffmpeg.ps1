<#
  Fetches the FFmpeg shared build that RawCam.Media compiles against.

  The DLLs are deliberately not committed (≈82 MB); the build expects them at
    desktop\native\ffmpeg\ffmpeg-n9.1-latest-win64-lgpl-shared-9.1\bin\*.dll
  which must match the FFmpeg.AutoGen package version in RawCam.Media.csproj.

  Usage: powershell -File tools\fetch-ffmpeg.ps1
#>
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$dest = Join-Path $root "desktop\native\ffmpeg"
$name = "ffmpeg-n9.1-latest-win64-lgpl-shared-9.1"
$bin = Join-Path $dest "$name\bin"

if (Test-Path (Join-Path $bin "avcodec-63.dll")) {
    Write-Output "FFmpeg already present: $bin"
    exit 0
}

$url = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/$name.zip"
$zip = Join-Path $dest "ffmpeg.zip"

New-Item -ItemType Directory -Force -Path $dest | Out-Null
Write-Output "downloading $url"
Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing

Write-Output "extracting"
Expand-Archive -Path $zip -DestinationPath $dest -Force
Remove-Item $zip -Force

$dlls = Get-ChildItem $bin -Filter *.dll -ErrorAction SilentlyContinue
if (-not $dlls) { throw "extraction failed — no DLLs in $bin" }

Write-Output "installed $($dlls.Count) DLLs:"
$dlls | ForEach-Object { "  $($_.Name)" }
