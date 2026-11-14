# Prepare and verify Steam Lite ARM64 library from a GitHub Actions artifact ZIP.
# PowerShell 5.1+; no Rust toolchain needed.
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ArtifactZip,

    [switch]$BuildDebug
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$destination = Join-Path $root "app\src\main\jniLibs\arm64-v8a\libsteam_lite.so"
$apkPath = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"

function Test-Arm64Elf([string]$path) {
    $bytes = [System.IO.File]::ReadAllBytes($path)
    if ($bytes.Length -lt 20 -or
        $bytes[0] -ne 127 -or $bytes[1] -ne 69 -or
        $bytes[2] -ne 76 -or $bytes[3] -ne 70) {
        throw "El fichero no es ELF: $path"
    }
    if ($bytes[4] -ne 2 -or $bytes[5] -ne 1 -or
        [System.BitConverter]::ToUInt16($bytes, 18) -ne 183) {
        throw "La biblioteca no es ELF de 64 bits little-endian para AArch64."
    }
}

function Test-ApkContainsLibrary([string]$path) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "No existe el APK: $path"
    }
    $archive = [System.IO.Compression.ZipFile]::OpenRead($path)
    try {
        $entry = $archive.GetEntry("lib/arm64-v8a/libsteam_lite.so")
        if ($null -eq $entry -or $entry.Length -le 0) {
            throw "APK SIN Rust: lib/arm64-v8a/libsteam_lite.so no está empaquetada."
        }
        Write-Host "[OK] APK contiene lib/arm64-v8a/libsteam_lite.so ($($entry.Length) bytes)."
    } finally {
        $archive.Dispose()
    }
}

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$zipPath = (Resolve-Path -LiteralPath $ArtifactZip -ErrorAction Stop).Path
$zip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
try {
    $entries = @($zip.Entries | Where-Object { $_.Name -eq "libsteam_lite.so" -and $_.Length -gt 0 })
    if ($entries.Count -ne 1) {
        throw "El archivo ZIP debe contener exactamente un libsteam_lite.so; encontrados: $($entries.Count)"
    }
    $targetDir = Split-Path -Path $destination -Parent
    New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
    $source = $entries[0].Open()
    try {
        $output = [System.IO.File]::Create($destination)
        try { $source.CopyTo($output) } finally { $output.Dispose() }
    } finally { $source.Dispose() }
} finally { $zip.Dispose() }

Test-Arm64Elf $destination
Write-Host "[OK] Biblioteca ELF AArch64: $destination"
Write-Host "SHA256: $((Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash)"

if ($BuildDebug) {
    $gradlew = Join-Path $root "gradlew.bat"
    Write-Host "[Steam Lite] Compilando APK Debug con la biblioteca incluida..."
    Push-Location $root
    try {
        & $gradlew :app:assembleDebug
        if ($LASTEXITCODE -ne 0) { throw "Falló Gradle. No instales el APK anterior." }
    } finally { Pop-Location }
    Test-ApkContainsLibrary $apkPath
    Write-Host "[OK] APK listo. Actualiza con adb install -r; nunca desinstales para corregir una firma."
} else {
    Write-Host "Ahora ejecuta: .\gradlew.bat :app:assembleDebug"
    Write-Host "Para verificar el APK, ejecuta este mismo script con -BuildDebug."
}
