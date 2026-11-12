# Herramientas portables; no instala ni modifica el SDK global.
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\build\audio16\tools'))
New-Item -ItemType Directory -Force $root | Out-Null

function Get-VerifiedFile([string]$Name, [string]$Url, [string]$Hash) {
    $path = Join-Path $root $Name
    if (!(Test-Path -LiteralPath $path)) {
        & curl.exe --fail --location --silent --show-error --output $path $Url
        if ($LASTEXITCODE -ne 0) { throw "Descarga fallida: $Name" }
    }
    if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Hash) {
        throw "SHA256 incorrecto: $Name (eliminar la descarga incompleta y reintentar)"
    }
    return $path
}

$ndk = Get-VerifiedFile 'android-ndk-r28c-windows.zip' 'https://dl.google.com/android/repository/android-ndk-r28c-windows.zip' '6bec98ac2354d8a919760889a1a41d020132e5e8cfa1b1fe51610a72c36a466b'
if (!(Test-Path (Join-Path $root 'android-ndk-r28c/source.properties'))) {
    & tar.exe -xf $ndk -C $root
    if ($LASTEXITCODE -ne 0) { throw 'Extracción del NDK fallida' }
}
$python = Get-VerifiedFile 'python.zip' 'https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip' '4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3'
$pythonDir = Join-Path $root 'python'
New-Item -ItemType Directory -Force $pythonDir | Out-Null
& tar.exe -xf $python -C $pythonDir
if ($LASTEXITCODE -ne 0) { throw 'Extracción de Python fallida' }

$msysDir = Join-Path $root 'msys'
New-Item -ItemType Directory -Force $msysDir | Out-Null
$packages = @(
    @('make.pkg.tar.zst', 'make-4.4.1-3-x86_64.pkg.tar.zst', 'af0bdba17f06fe037f0194069adaa31a8fe45f1a11381501896aea1fae37bd5d'),
    @('m4.pkg.tar.zst', 'm4-1.4.21-1-x86_64.pkg.tar.zst', 'b561e8871c7599502d9fae7196ee965b3fed3d7af09154eb8d2f5e4d9e5e5106')
)
foreach ($package in $packages) {
    $archive = Get-VerifiedFile $package[0] "https://repo.msys2.org/msys/x86_64/$($package[1])" $package[2]
    & tar.exe -xf $archive -C $msysDir
    if ($LASTEXITCODE -ne 0) { throw "Extracción fallida: $($package[0])" }
}
$pkgconf = Get-VerifiedFile 'pkgconf-x64.msi' 'https://github.com/pkgconf/pkgconf/releases/download/pkgconf-3.0.10/pkgconf-x64-3.0.10.msi' '28cc9e44473a3ef277260f3dac20f58e2a667760393bd47dc309b6426e9bd727'
$pkgconfDir = Join-Path $root 'pkgconf'
if (!(Test-Path (Join-Path $pkgconfDir 'PFiles64/pkgconf-3.0.10/pkgconf.exe'))) {
    # /a extrae el MSI; no registra una instalación en el sistema.
    $process = Start-Process msiexec.exe -WindowStyle Hidden -Wait -PassThru -ArgumentList @(
        '/a', "`"$pkgconf`"", '/qn', "TARGETDIR=`"$pkgconfDir`""
    )
    if ($process.ExitCode -ne 0) { throw "Extracción de pkgconf: $($process.ExitCode)" }
}
Write-Output 'Herramientas listas en build/audio16/tools. Ejecutar build.sh desde Git Bash.'
