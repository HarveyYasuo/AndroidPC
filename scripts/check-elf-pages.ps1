# Verifica la compatibilidad con páginas de 16 KB de librerías .so (ELF64 arm64).
# Requisito de Google Play: cada segmento PT_LOAD debe tener p_align >= 0x4000 y
# p_offset ≡ p_vaddr (mod 0x4000).
#
# Uso:  powershell -ExecutionPolicy Bypass -File scripts\check-elf-pages.ps1
#         (sin argumentos: revisa todos los .so de app\src\main\jniLibs\)
#       powershell -ExecutionPolicy Bypass -File scripts\check-elf-pages.ps1 -Paths a.so,b.so
param([string[]]$Paths)

$PAGE = 0x4000
$exit = 0
if (-not $Paths -or $Paths.Count -eq 0) {
    $root = Join-Path $PSScriptRoot "..\app\src\main\jniLibs"
    $Paths = @(Get-ChildItem -Path $root -Recurse -Filter *.so -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
}
if ($Paths.Count -eq 0) { Write-Output "No se encontraron .so"; exit 1 }
foreach ($p in $Paths) {
    try {
    if (-not (Test-Path $p)) { Write-Output "$p  ->  NO EXISTE"; $exit = 1; continue }
    $b = [System.IO.File]::ReadAllBytes($p)
    if ($b.Length -lt 64 -or $b[0] -ne 0x7F -or $b[1] -ne 0x45) { Write-Output "$p  ->  NO ES ELF"; $exit = 1; continue }
    if ($b[4] -ne 2) { Write-Output "$p  ->  ELF32 (no es arm64 ELF64)"; $exit = 1; continue }
    $phoff = [BitConverter]::ToUInt64($b, 32)
    $phentsize = [BitConverter]::ToUInt16($b, 54)
    $phnum = [BitConverter]::ToUInt16($b, 56)
    $loads = @()
    for ($i = 0; $i -lt $phnum; $i++) {
        $o = [int]$phoff + $i * $phentsize
        if ([BitConverter]::ToUInt32($b, $o) -ne 1) { continue }   # PT_LOAD
        $offset = [BitConverter]::ToUInt64($b, $o + 8)
        $vaddr = [BitConverter]::ToUInt64($b, $o + 16)
        $align = [BitConverter]::ToUInt64($b, $o + 48)
        $ok = ($align -ge $PAGE) -and ((($offset -band ($PAGE - 1))) -eq (($vaddr -band ($PAGE - 1))))
        $loads += [pscustomobject]@{ i = $i; align = $align; off = $offset; vaddr = $vaddr; ok = $ok }
    }
    $bad = @($loads | Where-Object { -not $_.ok })
    Write-Output ("{0}  ->  {1} PT_LOAD, {2} incorrectos" -f (Split-Path $p -Leaf), $loads.Count, $bad.Count)
    foreach ($l in $loads) {
        $tag = if ($l.ok) { "OK" } else { "<<< NO 16KB" }
        Write-Output ("      LOAD{0}  p_align=0x{1:X}  offset=0x{2:X}  vaddr=0x{3:X}  {4}" -f $l.i, $l.align, $l.off, $l.vaddr, $tag)
    }
    if ($bad.Count -gt 0) { $exit = 1 }
    } catch {
        Write-Output ("{0}  ->  ERROR al leer: {1}" -f (Split-Path $p -Leaf), $_.Exception.Message)
        $exit = 1
    }
}
exit $exit
