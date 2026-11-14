# Steam Lite phase 0: host tests + optional Android ARM64 .so packaging.
# Windows PowerShell 5.1+; run from any working directory.
[CmdletBinding()]
param(
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$crate = Join-Path $root "native\steam-lite"
$jniOutput = Join-Path $root "app\src\main\jniLibs"

if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
    throw "Falta cargo/Rust. Instala Rust mediante rustup.rs y abre otra terminal."
}
if (-not (Get-Command rustup -ErrorAction SilentlyContinue)) {
    throw "Falta rustup. Comprueba tu instalación de Rust."
}
$targets = @(& rustup target list --installed)
if ($LASTEXITCODE -ne 0 -or -not ($targets -contains "aarch64-linux-android")) {
    throw "Falta el target ARM64. Ejecuta: rustup target add aarch64-linux-android"
}
& cargo ndk --version *> $null
if ($LASTEXITCODE -ne 0) {
    throw "Falta cargo-ndk. Ejecuta: cargo install cargo-ndk"
}

Push-Location $crate
try {
    if (-not $SkipTests) {
        Write-Host "[Steam Lite] Ejecutando pruebas Rust de host..."
        & cargo test
        if ($LASTEXITCODE -ne 0) { throw "Fallaron las pruebas Rust; no se empaquetara el motor." }
    }

    Write-Host "[Steam Lite] Compilando ARM64 para Android API 26..."
    & cargo ndk -t arm64-v8a -p 26 -o $jniOutput build --release
    if ($LASTEXITCODE -ne 0) {
        throw "Fallo la compilación ARM64. Comprueba ANDROID_NDK_HOME y el Android NDK."
    }

    $library = Join-Path $jniOutput "arm64-v8a\libsteam_lite.so"
    if (-not (Test-Path -LiteralPath $library -PathType Leaf)) {
        throw "cargo-ndk termino sin encontrar $library"
    }
    $info = Get-Item -LiteralPath $library
    Write-Host "[Steam Lite] OK: $($info.FullName) ($($info.Length) bytes)"
    Write-Host "Ahora compila el APK: .\gradlew.bat :app:assembleDebug"
} finally {
    Pop-Location
}
