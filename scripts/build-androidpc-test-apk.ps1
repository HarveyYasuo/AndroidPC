# AndroidPC + Steam Lite: fast APK-only device-test builds.
# No bundleRelease, no AAB, no jarsigner, no Google Play upload.
# PowerShell 5.1+; by default uses package com.harvey.androidpc and a locally configured release key.
[CmdletBinding()]
param(
    [ValidateSet("Qa", "Release", "Benchmark", "Debug")]
    [string]$Variant = "Qa",

    # First build: supply the validated Rust ARM64 artifact ZIP.
    # Later builds: omit and reuse the already-imported library.
    [string]$ArtifactZip,

    # Tests are deliberately opt-in during quick device iterations.
    [switch]$RunTests,

    # Keep the Gradle daemon warm by default; opt out if troubleshooting.
    [switch]$NoDaemon
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$jniLibrary = Join-Path $root "app\src\main\jniLibs\arm64-v8a\libsteam_lite.so"
$variantLower = $Variant.ToLowerInvariant()
$apk = Join-Path $root "app\build\outputs\apk\$variantLower\app-$variantLower.apk"
$keystoreProps = Join-Path $root "keystore.properties"

if ($Variant -in @("Qa", "Release")) {
    $hasKeystore = (Test-Path -LiteralPath $keystoreProps -PathType Leaf) -or [bool](
        $env:KEYSTORE_FILE -and $env:KEYSTORE_PASSWORD -and
        $env:KEY_ALIAS -and $env:KEY_PASSWORD
    )
    if (-not $hasKeystore) {
        throw "Qa/Release exigen una clave de firma local valida (keystore.properties). Para pruebas con paquete separado usa -Variant Debug."
    }
}

if ($ArtifactZip) {
    $zipPath = (Resolve-Path -LiteralPath $ArtifactZip -ErrorAction Stop).Path
    & (Join-Path $PSScriptRoot "install-steam-lite-artifact.ps1") -ArtifactZip $zipPath
    if (-not (Test-Path -LiteralPath $jniLibrary -PathType Leaf)) {
        throw "La importación de Steam Lite no generó libsteam_lite.so."
    }
} elseif (-not (Test-Path -LiteralPath $jniLibrary -PathType Leaf)) {
    throw "Falta libsteam_lite.so. Indica -ArtifactZip con el ZIP ARM64 verificado."
}

function Assert-Arm64Elf([System.IO.Stream]$Stream, [string]$Label) {
    $reader = [System.IO.BinaryReader]::new($Stream)
    try {
        $header = $reader.ReadBytes(20)
        if ($header.Length -ne 20 -or
        $header[0] -ne 127 -or $header[1] -ne 69 -or
        $header[2] -ne 76 -or $header[3] -ne 70 -or
        $header[4] -ne 2 -or $header[5] -ne 1 -or
        [System.BitConverter]::ToUInt16($header, 18) -ne 183) {
            throw "$Label no contiene ELF AArch64 válido."
        }
    } finally {
        $reader.Dispose()
    }
}

# Keep existing Gradle outputs so an incremental build can reuse them.
Assert-Arm64Elf ([System.IO.File]::OpenRead($jniLibrary)) "El motor Steam Lite"

Push-Location $root
try {
    $tasks = @()
    if ($RunTests) { $tasks += ":app:testDebugUnitTest" }
    $tasks += ":app:assemble$Variant"
    Write-Host "[APK] Variante $Variant; sin AAB. Qa omite minificacion R8 y conserva applicationId."
    if ($NoDaemon) { $tasks += "--no-daemon" }
    & ".\gradlew.bat" @tasks
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle falló. No se generó un APK de pruebas válido."
    }
} finally {
    Pop-Location
}

if (-not (Test-Path -LiteralPath $apk -PathType Leaf)) {
    throw "El APK esperado no existe: $apk"
}

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::OpenRead($apk)
try {
    foreach ($library in @("libsteam_lite.so", "libandroidpc_gpu_probe.so")) {
        $entry = $archive.GetEntry("lib/arm64-v8a/$library")
        if ($null -eq $entry -or $entry.Length -lt 1024) {
            throw "APK inválido: falta $library en arm64-v8a."
        }
        Assert-Arm64Elf ($entry.Open()) $library
    }
    if ($archive.Entries | Where-Object { $_.FullName -match '^lib/(?!arm64-v8a/)[^/]+/[^/]+\.so$' }) {
        throw "APK inválido: contiene bibliotecas de una ABI diferente de arm64-v8a."
    }
} finally {
    $archive.Dispose()
}

Write-Host "[OK] APK de AndroidPC + Steam Lite verificado, SIN crear AAB."
Write-Host "APK: $apk"
Write-Host ("APK SHA256: " + (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash)
if ($Variant -in @("Qa", "Release")) {
    Write-Host "El APK tiene applicationId com.harvey.androidpc; instalar con: adb install -r `"$apk`""
    Write-Host "ADVERTENCIA: Play App Signing puede usar una firma distinta a tu clave de carga."
    Write-Host "Si Android rechaza la actualizacion por firma, NO desinstales ni borres datos."
} else {
    Write-Host "Esta variante usa com.harvey.androidpc.debug y NO reemplaza los datos de la app Play."
    Write-Host "Instalación: adb install -r `"$apk`""
}
Write-Host "APK exclusivamente para pruebas de dispositivo; no es evidencia de autorización Valve."
