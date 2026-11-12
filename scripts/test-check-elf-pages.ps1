# Casos de regresión del verificador: incluye la excepción RELRO-sufijo
# documentada por Android, no solo ELF con finales alineados.
$ErrorActionPreference = 'Stop'
$fixtureDir = Join-Path $PSScriptRoot '..\build\elf-page-tests'
New-Item -ItemType Directory -Force $fixtureDir | Out-Null
$checker = Join-Path $PSScriptRoot 'check-elf-pages.ps1'
$shell = (Get-Process -Id $PID).Path

function Write-Fixture([string]$Name, [uint64]$LoadEnd, [uint64]$RelroEnd, [uint64]$Align = 0x4000) {
    $bytes = New-Object byte[] 176
    $bytes[0] = 0x7f; $bytes[1] = 0x45; $bytes[2] = 0x4c; $bytes[3] = 0x46
    $bytes[4] = 2; $bytes[5] = 1
    [BitConverter]::GetBytes([uint16]183).CopyTo($bytes, 18)
    [BitConverter]::GetBytes([uint64]64).CopyTo($bytes, 32)
    [BitConverter]::GetBytes([uint16]56).CopyTo($bytes, 54)
    [BitConverter]::GetBytes([uint16]2).CopyTo($bytes, 56)
    # LOAD RW y GNU_RELRO con direcciones iniciales 0: solo interesan headers.
    [BitConverter]::GetBytes([uint32]1).CopyTo($bytes, 64)
    [BitConverter]::GetBytes([uint32]6).CopyTo($bytes, 68)
    [BitConverter]::GetBytes($LoadEnd).CopyTo($bytes, 104)
    [BitConverter]::GetBytes($Align).CopyTo($bytes, 112)
    [BitConverter]::GetBytes([uint32]0x6474e552).CopyTo($bytes, 120)
    [BitConverter]::GetBytes($RelroEnd).CopyTo($bytes, 160)
    [BitConverter]::GetBytes([uint64]1).CopyTo($bytes, 168)
    $path = Join-Path $fixtureDir "$Name.so"
    [IO.File]::WriteAllBytes($path, $bytes)
    return $path
}

$cases = @(
    @{ Name = 'aligned-relro'; Path = (Write-Fixture 'aligned-relro' 0x5000 0x4000); Expected = 0 },
    @{ Name = 'relro-suffix'; Path = (Write-Fixture 'relro-suffix' 0x3000 0x3000); Expected = 0 },
    @{ Name = 'writable-tail'; Path = (Write-Fixture 'writable-tail' 0x3060 0x3000); Expected = 1 },
    @{ Name = 'unaligned-load'; Path = (Write-Fixture 'unaligned-load' 0x4000 0x4000 0x1000); Expected = 1 }
)
$truncated = Join-Path $fixtureDir 'truncated.so'
[IO.File]::WriteAllBytes($truncated, [byte[]](0x7f, 0x45, 0x4c, 0x46))
$cases += @{ Name = 'truncated'; Path = $truncated; Expected = 1 }
foreach ($case in $cases) {
    & $shell -NoProfile -ExecutionPolicy Bypass -File $checker -Paths $case.Path *> (Join-Path $fixtureDir "$($case.Name).log")
    if ($LASTEXITCODE -ne $case.Expected) { throw "Fallo: $($case.Name), esperado $($case.Expected), recibido $LASTEXITCODE" }
    Write-Output "PASS $($case.Name)"
}
