# Builds the small Windows x64 probe included only in local QA APKs.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
$install = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$install) { throw 'Visual Studio Build Tools (MSVC x64) and Windows SDK are required.' }
$vcvars = Join-Path $install 'VC\Auxiliary\Build\vcvars64.bat'
$source = Join-Path $PSScriptRoot 'qa\dxvk-smoke.cpp'
$asset = Join-Path $root 'app\src\qa\assets'
$work = Join-Path $root 'build\dxvk-smoke'
New-Item -ItemType Directory -Force -Path $asset, $work | Out-Null
$exe = Join-Path $asset 'androidpc-dxvk-smoke.exe'
$command = Join-Path $work 'compile.cmd'
$object = Join-Path $work 'dxvk-smoke.obj'
@"
@echo off
call "$vcvars"
if errorlevel 1 exit /b 1
cl /nologo /std:c++17 /W4 /O2 /MT /Fo"$object" /Fe"$exe" "$source" /link d3d11.lib user32.lib
exit /b %errorlevel%
"@ | Set-Content -LiteralPath $command -Encoding ascii
& $command
if ($LASTEXITCODE -ne 0) { throw "MSVC failed (exit $LASTEXITCODE)." }
Get-FileHash -LiteralPath $exe -Algorithm SHA256
