<#
  Builds the DirectShow base classes into a static library.

  The base classes are vendored (Microsoft, MIT-ish sample license) under
  desktop/native/directshow-baseclasses because writing a DirectShow source
  filter without them means ~1500 lines of COM boilerplate.

  Usage: powershell -File tools\build-baseclasses.ps1
#>
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$src = Join-Path $root "desktop\native\directshow-baseclasses"
$obj = Join-Path $root "desktop\native\obj\baseclasses"
$out = Join-Path $root "desktop\native\lib"
$vcvars = "C:\Program Files\Microsoft Visual Studio\18\Professional\VC\Auxiliary\Build\vcvars64.bat"

if (-not (Test-Path $vcvars)) { throw "vcvars64.bat not found at $vcvars" }
New-Item -ItemType Directory -Force -Path $obj, $out | Out-Null

$cpp = Get-ChildItem $src -Filter *.cpp | ForEach-Object { $_.FullName }
Write-Output "compiling $($cpp.Count) base class sources..."

$defines = "/DWIN32 /D_WINDOWS /DUNICODE /D_UNICODE /D_WIN32_WINNT=0x0601 /DNDEBUG"
$includes = "/I`"$src`""
$flags = "/nologo /c /EHsc /W3 /MD /O2 /Zc:__cplusplus $defines $includes"

# One cl invocation for all sources keeps vcvars overhead to a single spawn.
$fileList = $cpp -join ' '
$cmd = "call `"$vcvars`" >nul && cd /d `"$obj`" && cl $flags $fileList"
Write-Output "cl $($cpp.Count) files..."
$result = cmd /c $cmd 2>&1 | Out-String
Write-Output ($result -split "`n" | Select-Object -Last 12)

$objs = Get-ChildItem $obj -Filter *.obj
if ($objs.Count -lt $cpp.Count) {
    throw "only $($objs.Count)/$($cpp.Count) objects produced - see output above"
}

$libPath = Join-Path $out "baseclasses.lib"
if (Test-Path $libPath) { Remove-Item $libPath -Force }
$libCmd = "call `"$vcvars`" >nul && lib /nologo /OUT:`"$libPath`" `"$obj\*.obj`""
cmd /c $libCmd 2>&1 | Out-String | Write-Output

if (-not (Test-Path $libPath)) { throw "lib failed" }
Write-Output "OK -> $libPath ($([math]::Round((Get-Item $libPath).Length/1KB)) KB)"
