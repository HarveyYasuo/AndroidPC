param(
    [string]$ArchivePath,
    [string]$WineArchivePath
)

$ErrorActionPreference = 'Stop'
$tag = 'DD-Turnip-v0.8.0'
$archiveHash = '61a9eae797a55dd124c4f1bb73af3d8299804abe89be8471fb97b7f9c5196f1f'
$libraryHash = '99c4b55875239d520d8762c2587bb9704aba6c0e3c8b3969050a03024d1c325e'
$release = "https://github.com/Droid-Deck/Drivers-CI/releases/download/$tag"
if (-not $ArchivePath) {
    $ArchivePath = Join-Path ([IO.Path]::GetTempPath()) "$tag.zip"
    if (-not (Test-Path -LiteralPath $ArchivePath -PathType Leaf)) {
        Invoke-WebRequest -Uri "$release/$tag.zip" -OutFile $ArchivePath -TimeoutSec 60
    }
}
if ((Get-FileHash -LiteralPath $ArchivePath -Algorithm SHA256).Hash -ne $archiveHash) {
    throw "El ZIP de Turnip no coincide con la huella validada: $ArchivePath"
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$repo = Split-Path -Parent $PSScriptRoot
$assetDirectoryName = if ($WineArchivePath) { 'firebaseGpuAssetsWithWine' } else { 'firebaseGpuAssets' }
$assetsDir = Join-Path $repo "app/build/$assetDirectoryName"
$driverDir = Join-Path $assetsDir 'firebase-gpu'
New-Item -ItemType Directory -Path $driverDir -Force | Out-Null
$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $ArchivePath).Path)
try {
    $library = Join-Path $driverDir 'libvulkan_freedreno.so'
    $entry = $zip.GetEntry('linux/libvulkan_freedreno.so')
    [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $library, $true)
    if ((Get-FileHash -LiteralPath $library -Algorithm SHA256).Hash -ne $libraryHash) {
        throw 'La biblioteca Linux de Turnip no coincide con la huella validada.'
    }
    foreach ($entry in $zip.Entries) {
        $name = $entry.FullName
        if ($name -eq 'NOTICE' -or ($name -match '^LICENSES/[a-zA-Z0-9_./-]+$' -and
            -not $name.Contains('..') -and $entry.Name)) {
            $dest = Join-Path $driverDir $name
            New-Item -ItemType Directory -Path (Split-Path -Parent $dest) -Force | Out-Null
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dest, $true)
        }
    }
    "$release/$tag-source.tar.xz" | Set-Content -LiteralPath (Join-Path $driverDir 'source.txt') -Encoding ascii
} finally {
    $zip.Dispose()
}

# Turnip links libxcb-keysyms directly. Mesa from Ubuntu Noble does not require it.
$xcbPackage = 'libxcb-keysyms1_0.4.0-1build4_arm64.deb'
$xcbSource = 'https://ports.ubuntu.com/ubuntu-ports/pool/main/x/xcb-util-keysyms'
$stagingDir = Join-Path $repo 'app/build/firebaseGpuDeps'
New-Item -ItemType Directory -Path $stagingDir -Force | Out-Null
$xcbArchive = Join-Path $stagingDir $xcbPackage
if (-not (Test-Path -LiteralPath $xcbArchive -PathType Leaf)) {
    Invoke-WebRequest -Uri "$xcbSource/$xcbPackage" -OutFile $xcbArchive -TimeoutSec 30
}
if ((Get-FileHash -LiteralPath $xcbArchive -Algorithm SHA256).Hash -ne
    '77ab9d4bf1c7c84e2e29e5c20de7e44dac023a0c3f6c042f7ef486126f3469c3') {
    throw 'El paquete ARM64 de XCB no coincide con la huella validada.'
}
tar.exe -xf $xcbArchive -C $stagingDir data.tar.zst
if ($LASTEXITCODE -ne 0) { throw 'Error al extraer el paquete ARM64 de XCB.' }
$xcbLibrary = './usr/lib/aarch64-linux-gnu/libxcb-keysyms.so.1.0.0'
$xcbCopyright = './usr/share/doc/libxcb-keysyms1/copyright'
tar.exe -xf (Join-Path $stagingDir 'data.tar.zst') -C $stagingDir $xcbLibrary $xcbCopyright
if ($LASTEXITCODE -ne 0) { throw 'Error al extraer la biblioteca y licencia de XCB.' }
Copy-Item -LiteralPath (Join-Path $stagingDir $xcbLibrary) -Destination (Join-Path $driverDir 'libxcb-keysyms.so.1') -Force
Copy-Item -LiteralPath (Join-Path $stagingDir $xcbCopyright) -Destination (Join-Path $driverDir 'xcb-keysyms-copyright.txt') -Force
"$xcbSource/xcb-util-keysyms_0.4.0-1build4.dsc" | Add-Content -LiteralPath (Join-Path $driverDir 'source.txt') -Encoding ascii

# Same Ubuntu Base archive used by RuntimeKitCatalog. Only the test APK carries it.
$rootfsName = 'ubuntu-base-24.04.4-base-arm64.tar.gz'
$rootfsUrl = "https://github.com/HarveyYasuo/ubuntu_base_24_04_4_arm64/releases/download/RootFS/$rootfsName"
$rootfs = Join-Path $stagingDir $rootfsName
if (-not (Test-Path -LiteralPath $rootfs -PathType Leaf)) {
    $download = New-TemporaryFile
    try {
        Invoke-WebRequest -Uri $rootfsUrl -OutFile $download.FullName -TimeoutSec 120
        Move-Item -LiteralPath $download.FullName -Destination $rootfs
    } finally {
        if (Test-Path -LiteralPath $download.FullName) { Remove-Item -LiteralPath $download.FullName }
    }
}
if ((Get-Item -LiteralPath $rootfs).Length -ne 29870567 -or
    (Get-FileHash -LiteralPath $rootfs -Algorithm SHA256).Hash -ne
    '04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2') {
    throw "El RootFS no coincide con el catálogo de AndroidPC: $rootfs"
}
# AAPT treats .gz assets as precompressed and unpacks them. Keep the original bytes.
Copy-Item -LiteralPath $rootfs -Destination (Join-Path $driverDir 'rootfs.bin') -Force
$rootfsUrl | Add-Content -LiteralPath (Join-Path $driverDir 'source.txt') -Encoding ascii

# Isolated graphics tests can use the same DXVK archive without downloading it on the device.
$dxvkName = 'dxvk-3.0.2.tar.gz'
$dxvkUrl = "https://github.com/HarveyYasuo/AndroidPC-drivers/releases/download/drivers-v1/$dxvkName"
$dxvk = Join-Path $stagingDir $dxvkName
if (-not (Test-Path -LiteralPath $dxvk -PathType Leaf)) {
    $download = New-TemporaryFile
    try {
        Invoke-WebRequest -Uri $dxvkUrl -OutFile $download.FullName -TimeoutSec 120
        Move-Item -LiteralPath $download.FullName -Destination $dxvk
    } finally {
        if (Test-Path -LiteralPath $download.FullName) { Remove-Item -LiteralPath $download.FullName }
    }
}
if ((Get-Item -LiteralPath $dxvk).Length -ne 17999049 -or
    (Get-FileHash -LiteralPath $dxvk -Algorithm SHA256).Hash -ne
    '9c538924110a7cdef871ca36dee218c0774124374ffdeb38af4b76be55bdf7c2') {
    throw "DXVK no coincide con el catálogo de AndroidPC: $dxvk"
}
Copy-Item -LiteralPath $dxvk -Destination (Join-Path $driverDir 'dxvk.bin') -Force
$dxvkUrl | Add-Content -LiteralPath (Join-Path $driverDir 'source.txt') -Encoding ascii

if ($WineArchivePath) {
    $wine = Get-Item -LiteralPath $WineArchivePath
    if ($wine.Length -ne 450948474 -or
        (Get-FileHash -LiteralPath $wine.FullName -Algorithm SHA256).Hash -ne
        'b34f23a86254636db72385ab12846f30cbf329f95a802b145a0fba1ec3de8ff7') {
        throw "El archivo de Wine no coincide con el catálogo de AndroidPC: $WineArchivePath"
    }
    $wineDestination = Join-Path $driverDir 'wine-android.bin'
    if ($wine.FullName -ne $wineDestination) {
        Copy-Item -LiteralPath $wine.FullName -Destination $wineDestination -Force
    }
    'https://github.com/HarveyYasuo/wine10_parcheado/releases/download/Wine10_10Parchado/wine10-android-35-p3.tgz' |
        Add-Content -LiteralPath (Join-Path $driverDir 'source.txt') -Encoding ascii
}
$assetsDir
