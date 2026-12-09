<#
  Builds the RawCam virtual camera DirectShow filter.

  Prerequisites: tools\build-baseclasses.ps1 must have produced
  desktop/native/lib/baseclasses.lib first.

  Usage: powershell -File tools\build-vcam.ps1
#>
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$bc   = Join-Path $root "desktop\native\directshow-baseclasses"
$vcam = Join-Path $root "desktop\native\vcam"
$obj  = Join-Path $root "desktop\native\obj\vcam"
$lib  = Join-Path $root "desktop\native\lib\baseclasses.lib"
$out  = Join-Path $root "desktop\native\bin"
$vcvars = "C:\Program Files\Microsoft Visual Studio\18\Professional\VC\Auxiliary\Build\vcvars64.bat"

if (-not (Test-Path $lib)) { throw "baseclasses.lib missing - run tools\build-baseclasses.ps1 first" }
New-Item -ItemType Directory -Force -Path $obj, $out | Out-Null

$defines = "/DWIN32 /D_WINDOWS /DUNICODE /D_UNICODE /D_WIN32_WINNT=0x0601 /DNDEBUG"
$includes = "/I`"$bc`" /I`"$vcam`""
$source = Join-Path $vcam "RawCamVirtualCamera.cpp"
$defFile = Join-Path $vcam "RawCamVirtualCamera.def"

Write-Output "compiling filter..."
$cmd = "call `"$vcvars`" >nul && cd /d `"$obj`" && " +
       "cl /nologo /c /EHsc /W3 /MD /O2 $defines $includes `"$source`""
$compile = cmd /c $cmd 2>&1 | Out-String
Write-Output ($compile -split "`n" | Where-Object { $_ -match "error|warning" } | Select-Object -First 25)
if ($compile -match "\berror\b") { throw "compile failed" }

$objFile = Join-Path $obj "RawCamVirtualCamera.obj"
if (-not (Test-Path $objFile)) { throw "object file not produced" }

$dll = Join-Path $out "RawCamVirtualCamera.dll"
$libs = "strmiids.lib quartz.lib ole32.lib oleaut32.lib uuid.lib advapi32.lib " +
        "user32.lib gdi32.lib winmm.lib shell32.lib vfw32.lib"

Write-Output "linking..."
$linkCmd = "call `"$vcvars`" >nul && link /nologo /DLL /INCREMENTAL:NO " +
           "/OUT:`"$dll`" `"$objFile`" `"$lib`" $libs " +
           "/DEF:`"$defFile`""
$link = cmd /c $linkCmd 2>&1 | Out-String
Write-Output ($link -split "`n" | Where-Object { $_ -match "error|warning LNK" } | Select-Object -First 25)

if (-not (Test-Path $dll)) { throw "link failed" }
Write-Output "OK -> $dll ($([math]::Round((Get-Item $dll).Length/1KB)) KB)"
