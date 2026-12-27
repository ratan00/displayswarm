# Builds the DisplaySwarm display driver and its control tool into .\out.
# Needs the MSVC build tools, the Windows SDK, and the driver kit: the unpacked
# NuGet package Microsoft.Windows.WDK.x64, with $env:WDK_DIR pointing at it.
param([string]$Wdk = $env:WDK_DIR, [string]$Sdk = '10.0.26100.0')
$ErrorActionPreference = 'Stop'
if (-not $Wdk -or -not (Test-Path "$Wdk\c\Include")) { throw 'set WDK_DIR to the unpacked Microsoft.Windows.WDK.x64 package' }
$vs = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -products * -latest -property installationPath
$msvc = (Get-ChildItem "$vs\VC\Tools\MSVC" | Sort-Object Name -Descending | Select-Object -First 1).FullName
$kit = "${env:ProgramFiles(x86)}\Windows Kits\10"
$bin = "$msvc\bin\Hostx64\x64"
$out = Join-Path $PSScriptRoot 'out'
New-Item -ItemType Directory -Force "$out\obj" | Out-Null

$env:INCLUDE = @("$msvc\include", "$kit\Include\$Sdk\ucrt", "$kit\Include\$Sdk\shared", "$kit\Include\$Sdk\um", "$kit\Include\$Sdk\winrt") -join ';'
$env:LIB = @("$msvc\lib\x64", "$kit\Lib\$Sdk\ucrt\x64", "$kit\Lib\$Sdk\um\x64") -join ';'
$env:PATH = "$bin;$kit\bin\$Sdk\x64;$env:PATH"
$common = '/nologo', '/std:c++17', '/EHsc', '/O2', '/MT', '/W4', '/WX', '/guard:cf', '/DUNICODE', '/D_UNICODE', '/DWIN32_LEAN_AND_MEAN', '/D_WIN32_WINNT=0x0A00', '/DWINVER=0x0A00'

& cl.exe @common '/c' "/Fo$out\obj\driver.obj" '/D_WIN64' '/D_AMD64_' '/DUMDF_DRIVER' '/DUMDF_USING_NTSTATUS' `
    '/DUMDF_VERSION_MAJOR=2' '/DUMDF_VERSION_MINOR=25' '/DIDDCX_VERSION_MAJOR=1' '/DIDDCX_VERSION_MINOR=4' `
    "/external:I$Wdk\c\Include\wdf\umdf\2.25" "/external:I$Wdk\c\Include\$Sdk\um\iddcx\1.4" `
    "/external:I$Wdk\c\Include\$Sdk\um" "/external:I$Wdk\c\Include\$Sdk\shared" '/external:W0' "$PSScriptRoot\driver.cpp"
if ($LASTEXITCODE) { throw 'the driver did not compile' }
& link.exe /nologo /DLL /guard:cf /DYNAMICBASE /NXCOMPAT /OPT:REF /OPT:ICF /SUBSYSTEM:WINDOWS /INCLUDE:FxDriverEntryUm `
    "/OUT:$out\displayswarm-idd.dll" "/IMPLIB:$out\obj\driver.lib" "$out\obj\driver.obj" `
    "$Wdk\c\Lib\wdf\umdf\x64\2.25\WdfDriverStubUm.lib" "$Wdk\c\Lib\$Sdk\um\x64\iddcx\1.4\iddcxstub.lib" `
    ntdll.lib kernel32.lib advapi32.lib avrt.lib d3d11.lib dxgi.lib
if ($LASTEXITCODE) { throw 'the driver did not link' }
& cl.exe @common "/Fo$out\obj\ctl.obj" "/Fe$out\displayswarm-idd-ctl.exe" "$PSScriptRoot\ctl.cpp" /link setupapi.lib newdev.lib kernel32.lib
if ($LASTEXITCODE) { throw 'the control tool did not build' }
Copy-Item "$PSScriptRoot\displayswarm-idd.inf", "$PSScriptRoot\install.ps1" $out
$verif = Get-ChildItem "$Wdk\c" -Recurse -Filter infverif.exe | Where-Object FullName -match '\\x64\\' | Select-Object -First 1
if ($verif) {
    & $verif.FullName /v "$out\displayswarm-idd.inf"
    if ($LASTEXITCODE) { throw 'the INF did not pass infverif' }
}
Get-ChildItem $out -File | Select-Object Name, Length
