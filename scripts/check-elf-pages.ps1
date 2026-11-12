# Verifica PT_LOAD y GNU_RELRO para páginas de 16 KB (ELF64 arm64).
# Incluye módulos cargados desde assets: Play puede no enumerarlos como jniLibs.
# No comprueba suposiciones de PAGE_SIZE del código ni sustituye pruebas en 16 KB.
#
# Uso:  powershell -ExecutionPolicy Bypass -File scripts\check-elf-pages.ps1
#         (sin argumentos: revisa jniLibs y assets/pulseaudio/modules)
#       powershell -ExecutionPolicy Bypass -File scripts\check-elf-pages.ps1 -Paths a.so,b.so
param([string[]]$Paths)

$PAGE = 0x4000
$exit = 0
if (-not $Paths -or $Paths.Count -eq 0) {
    $root = Join-Path $PSScriptRoot "..\app\src\main\jniLibs"
    $Paths = @(Get-ChildItem -Path $root -Recurse -Filter *.so -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
    $modules = Join-Path $PSScriptRoot "..\app\src\main\assets\pulseaudio\modules"
    $Paths += @(Get-ChildItem -Path $modules -Filter *.so -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
}
if ($Paths.Count -eq 0) { Write-Output "No se encontraron .so"; exit 1 }
foreach ($p in $Paths) {
    try {
    if (-not (Test-Path $p)) { Write-Output "$p  ->  NO EXISTE"; $exit = 1; continue }
    $b = [System.IO.File]::ReadAllBytes($p)
    if ($b.Length -lt 64 -or $b[0] -ne 0x7F -or $b[1] -ne 0x45 -or $b[2] -ne 0x4C -or $b[3] -ne 0x46) { Write-Output "$p  ->  NO ES ELF"; $exit = 1; continue }
    if ($b[4] -ne 2 -or $b[5] -ne 1 -or [BitConverter]::ToUInt16($b, 18) -ne 183) { Write-Output "$p  ->  NO ES ELF64 ARM64 LITTLE-ENDIAN"; $exit = 1; continue }
    $phoff = [BitConverter]::ToUInt64($b, 32)
    $phentsize = [BitConverter]::ToUInt16($b, 54)
    $phnum = [BitConverter]::ToUInt16($b, 56)
    if ($phentsize -lt 56 -or $phoff -gt $b.Length -or $phnum -gt [math]::Floor(($b.Length - $phoff) / $phentsize)) { throw "Tabla de program headers truncada" }
    $loads = @()
    $relros = @()
    for ($i = 0; $i -lt $phnum; $i++) {
        $o = [int]$phoff + $i * $phentsize
        $type = [BitConverter]::ToUInt32($b, $o)
        if ($type -notin @(1, 0x6474e552)) { continue }   # PT_LOAD / PT_GNU_RELRO
        $offset = [BitConverter]::ToUInt64($b, $o + 8)
        $vaddr = [BitConverter]::ToUInt64($b, $o + 16)
        $align = [BitConverter]::ToUInt64($b, $o + 48)
        $memsz = [BitConverter]::ToUInt64($b, $o + 40)
        $flags = [BitConverter]::ToUInt32($b, $o + 4)
        if ($type -eq 0x6474e552) {
            $relros += [pscustomobject]@{ vaddr = $vaddr; end = $vaddr + $memsz }
            continue
        }
        $ok = ($align -ge $PAGE) -and ((($offset -band ($PAGE - 1))) -eq (($vaddr -band ($PAGE - 1))))
        $loads += [pscustomobject]@{ i = $i; align = $align; off = $offset; vaddr = $vaddr; end = $vaddr + $memsz; flags = $flags; ok = $ok }
    }
    $bad = @($loads | Where-Object { -not $_.ok })
    Write-Output ("{0}  ->  {1} PT_LOAD, {2} incorrectos" -f (Split-Path $p -Leaf), $loads.Count, $bad.Count)
    foreach ($l in $loads) {
        $tag = if ($l.ok) { "OK" } else { "<<< NO 16KB" }
        Write-Output ("      LOAD{0}  p_align=0x{1:X}  offset=0x{2:X}  vaddr=0x{3:X}  {4}" -f $l.i, $l.align, $l.off, $l.vaddr, $tag)
    }
    if ($loads.Count -eq 0 -or $bad.Count -gt 0) { $exit = 1 }
    foreach ($relro in $relros) {
        # Un RELRO que ocupa el resto de su LOAD también es válido aunque su
        # final no sea múltiplo de 16 KB (criterio de Android Developers).
        $shared = @($loads | Where-Object {
            ($_.flags -band 2) -ne 0 -and $_.vaddr -le $relro.vaddr -and $_.end -gt $relro.end
        })
        $ok = ($relro.end % $PAGE -eq 0) -or $shared.Count -eq 0
        $tag = if ($ok) { "OK" } else { "<<< NO 16KB: comparte pagina con datos escribibles" }
        Write-Output ("      RELRO vaddr=0x{0:X} end=0x{1:X}  {2}" -f $relro.vaddr, $relro.end, $tag)
        if (-not $ok) { $exit = 1 }
    }
    } catch {
        Write-Output ("{0}  ->  ERROR al leer: {1}" -f (Split-Path $p -Leaf), $_.Exception.Message)
        $exit = 1
    }
}
exit $exit
