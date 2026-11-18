# AndroidPC + Steam Lite: build one Play-compatible signed AAB and release APK.
# This script NEVER uninstalls the application, never changes its applicationId,
# and refuses to produce a publishable artifact without explicit release signing.
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ArtifactZip
)

$ErrorActionPreference = "Stop"
$root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$keystoreProperties = Join-Path $root "keystore.properties"
$bundle = Join-Path $root "app\build\outputs\bundle\release\app-release.aab"
$apk = Join-Path $root "app\build\outputs\apk\release\app-release.apk"

$hasPropertiesFile = Test-Path -LiteralPath $keystoreProperties -PathType Leaf
$hasEnvironment = [bool](
    $env:KEYSTORE_FILE -and
    $env:KEYSTORE_PASSWORD -and
    $env:KEY_ALIAS -and
    $env:KEY_PASSWORD
)
if (-not $hasPropertiesFile -and -not $hasEnvironment) {
    throw "Falta la firma de carga: configura keystore.properties o las 4 variables KEYSTORE_*/KEY_*. Nunca se acepta la clave Debug para Release."
}

# La publicidad real necesita sus propios IDs. Las claves de prueba son
# válidas para QA, pero no generan ingresos y no son configuración de producción.
if (-not (Test-Path -LiteralPath (Join-Path $root "ads.properties")) -and
    -not ($env:ADMOB_APP_ID -and $env:ADMOB_APP_OPEN_UNIT)) {
    Write-Warning "No hay configuración AdMob propia: la compilación puede usar IDs de prueba. Revisa Ads/Data Safety antes de publicar."
}

$zipPath = (Resolve-Path -LiteralPath $ArtifactZip -ErrorAction Stop).Path
# Resolve JDK tools even when Android Studio's bundled JBR is not in PATH.
# A Java runtime alone is not sufficient: release signing needs jarsigner.exe.
function Find-JarSigner {
    $command = Get-Command "jarsigner.exe" -ErrorAction SilentlyContinue
    if ($command -and $command.Source -and
        (Test-Path -LiteralPath $command.Source -PathType Leaf)) {
        return $command.Source
    }

    $homes = @(
        $env:JAVA_HOME,
        $env:JDK_HOME,
        $env:STUDIO_JDK,
        $env:ANDROID_STUDIO_JDK,
        (Join-Path $env:ProgramFiles "Android\\Android Studio\\jbr"),
        (Join-Path $env:LOCALAPPDATA "Programs\\Android Studio\\jbr")
    )
    $java = Get-Command "java.exe" -ErrorAction SilentlyContinue
    if ($java -and $java.Source) {
        $homes += (Split-Path -Parent (Split-Path -Parent $java.Source))
    }
    $vendors = @(
        (Join-Path $env:ProgramFiles "Java"),
        (Join-Path $env:ProgramFiles "Eclipse Adoptium"),
        (Join-Path $env:ProgramFiles "Microsoft"),
        (Join-Path $env:ProgramFiles "Amazon Corretto"),
        (Join-Path $env:ProgramFiles "Zulu")
    )
    foreach ($vendor in $vendors) {
        if (Test-Path -LiteralPath $vendor -PathType Container) {
            $homes += @(Get-ChildItem -LiteralPath $vendor -Directory -ErrorAction SilentlyContinue |
                Sort-Object Name -Descending |
                ForEach-Object { $_.FullName })
        }
    }
    foreach ($jdkRootCandidate in $homes) {
        if (-not $jdkRootCandidate) { continue }
        $candidate = Join-Path $jdkRootCandidate "bin\\jarsigner.exe"
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    return $null
}
$jarsignerPath = Find-JarSigner
if (-not $jarsignerPath) {
    throw "No se encontro jarsigner.exe. Instala un JDK, o configura JAVA_HOME con la carpeta del JDK (no la carpeta bin)."
}
# If Java is not configured, let Gradle use the same JDK we found.
if (-not $env:JAVA_HOME -or
    -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME "bin\\java.exe") -PathType Leaf)) {
    $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $jarsignerPath)
    $env:PATH = (Join-Path $env:JAVA_HOME "bin") + ";" + $env:PATH
}
Write-Host "[JDK] jarsigner: $jarsignerPath"

# Reutiliza el verificador ARM64 existente sin generar un APK de depuración.
$installScript = Join-Path $PSScriptRoot "install-steam-lite-artifact.ps1"
# El script PowerShell lanza excepciones por sí mismo. No consultar un
# LASTEXITCODE heredado de comandos nativos anteriores (puede ser obsoleto).
& $installScript -ArtifactZip $zipPath

Push-Location $root
try {
    & ".\gradlew.bat" ":app:testDebugUnitTest" ":app:assembleRelease" ":app:bundleRelease" "--no-daemon"
    if ($LASTEXITCODE -ne 0) {
        throw "Falló Gradle. Ningún artefacto de esta ejecución está aprobado."
    }
} finally {
    Pop-Location
}

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (-not (Test-Path -LiteralPath $bundle -PathType Leaf)) {
    throw "No se produjo el AAB Release: $bundle"
}
if (-not (Test-Path -LiteralPath $apk -PathType Leaf)) {
    throw "No se produjo el APK Release: $apk"
}
$archive = [System.IO.Compression.ZipFile]::OpenRead($bundle)
try {
    $native = $archive.GetEntry("base/lib/arm64-v8a/libsteam_lite.so")
    if ($null -eq $native -or $native.Length -lt 1024) {
        throw "El AAB no contiene el motor Steam Lite ARM64."
    }
    $signatures = @($archive.Entries | Where-Object {
        $_.FullName -match '^META-INF/[^/]+\.(RSA|DSA|EC)$'
    })
    if ($signatures.Count -lt 1) {
        throw "El AAB no contiene firma JAR verificable. No subir a Google Play."
    }
} finally {
    $archive.Dispose()
}
& $jarsignerPath "-verify" $bundle
if ($LASTEXITCODE -ne 0) {
    throw "La verificación de firma del AAB falló. No subir a Google Play."
}

Write-Host "[OK] AndroidPC + Steam Lite: un mismo paquete com.harvey.androidpc"
Write-Host "[OK] Motor ARM64 integrado y AAB con firma."
Write-Host ("AAB SHA256: " + (Get-FileHash -LiteralPath $bundle -Algorithm SHA256).Hash)
Write-Host "AAB: $bundle"
Write-Host "APK: $apk"
Write-Host "IMPORTANTE: validar con pruebas de dispositivo y Play Console (Datos/Anuncios/16KB)."
Write-Host "La firma de carga local puede diferir de Play App Signing; no desinstales la versión instalada."
Write-Host "La solicitud a Valve sigue pendiente: una compilación firmada no es autorización contractual."
