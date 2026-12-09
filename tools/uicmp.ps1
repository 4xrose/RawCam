<#
  Dumps the visible text of an Android app's view hierarchy.

  This is the authoritative check on this emulator, where screenshots of MuMu's
  per-app virtual displays are often stale.

  Usage: powershell -File tools\uicmp.ps1 [-Pkg com.rawcam] [-Device 127.0.0.1:7555]
#>
param(
    [string]$Device = "127.0.0.1:7555",
    [string]$Pkg = "com.rawcam"
)

$ErrorActionPreference = "Continue"
$adb = "C:\platform-tools\adb.exe"

& $adb -s $Device shell "rm -f /sdcard/uicmp.xml" 2>&1 | Out-Null
& $adb -s $Device shell "uiautomator dump /sdcard/uicmp.xml" 2>&1 | Out-Null
$xml = (& $adb -s $Device shell "cat /sdcard/uicmp.xml" 2>&1) -join ""

if ($xml -notmatch 'hierarchy') { Write-Warning "uiautomator dump failed"; exit 1 }

$texts = [regex]::Matches($xml, 'text="([^"]*)"') |
    ForEach-Object { $_.Groups[1].Value } |
    Where-Object { $_ -ne "" }

$descs = [regex]::Matches($xml, 'content-desc="([^"]*)"') |
    ForEach-Object { $_.Groups[1].Value } |
    Where-Object { $_ -ne "" }

Write-Output "--- text ---"
$texts | ForEach-Object { "  $_" }
if ($descs) {
    Write-Output "--- content-desc ---"
    $descs | ForEach-Object { "  $_" }
}
Write-Output "--- nodes: $([regex]::Matches($xml, '<node').Count) ---"
