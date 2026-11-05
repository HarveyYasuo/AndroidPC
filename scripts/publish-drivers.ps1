# Publica los binarios de dist\drivers en la release del repo de drivers.
# Uso:  powershell -ExecutionPolicy Bypass -File scripts\publish-drivers.ps1
#       powershell -ExecutionPolicy Bypass -File scripts\publish-drivers.ps1 -Recreate
param(
    [string]$Repo = "HarveyYasuo/AndroidPC-drivers",
    [string]$Tag = "drivers-v1",
    [string]$Title = "Drivers v1 (runtime + motores)",
    [string]$Dir = "dist\drivers",
    [switch]$Recreate
)
$ErrorActionPreference = "Continue"
$gh = "C:\Program Files\GitHub CLI\gh.exe"
if (-not (Test-Path $gh)) { throw "GitHub CLI no encontrado en $gh" }
if (-not (Test-Path $Dir)) { throw "No existe $Dir" }

# 1) Borrar borradores huérfanos de intentos anteriores.
$releasesJson = & $gh api "repos/$Repo/releases" 2>$null
if ($releasesJson) {
    $releases = $releasesJson | ConvertFrom-Json
    foreach ($r in $releases) {
        if ($r.draft) {
            Write-Host "borrando borrador $($r.id) ($($r.tag_name))"
            & $gh api "repos/$Repo/releases/$($r.id)" -X DELETE 2>&1 | Out-Null
        }
    }
}

# 2) Crear o recrear la release.
& $gh release view $Tag --repo $Repo 2>&1 | Out-Null
$exists = ($LASTEXITCODE -eq 0)
if ($exists -and $Recreate) {
    Write-Host "borrando release $Tag"
    & $gh release delete $Tag --repo $Repo --yes 2>&1 | Out-Null
    $exists = $false
}
if (-not $exists) {
    Write-Host "creando release $Tag"
    & $gh release create $Tag --repo $Repo --target main --title $Title --notes-file (Join-Path $Dir "RELEASE_NOTES.md") 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "No se pudo crear la release $Tag" }
}

# 3) Subir cada artefacto con reintentos (el 500 de GitHub es transitorio).
$files = Get-ChildItem $Dir -File | Where-Object { $_.Extension -in ".tzst", ".gz", ".zst" } | Sort-Object Name
foreach ($f in $files) {
    $ok = $false
    for ($i = 1; $i -le 4 -and -not $ok; $i++) {
        & $gh release upload $Tag $f.FullName --repo $Repo --clobber 2>&1 | Out-Null
        $ok = ($LASTEXITCODE -eq 0)
        if (-not $ok) {
            Write-Host "  fallo $($f.Name) (intento $i), reintentando..."
            Start-Sleep -Seconds 5
        }
    }
    if ($ok) { Write-Host "OK    $($f.Name)  $($f.Length) B" } else { Write-Host "FALLO $($f.Name)" }
}

# 4) Resumen final.
$json = & $gh release view $Tag --repo $Repo --json assets 2>$null
if ($json) {
    $assets = ($json | ConvertFrom-Json).assets
    Write-Host ""
    Write-Host "Assets publicados: $($assets.Count)"
    foreach ($a in $assets) { Write-Host ("  {0}  {1} B  {2}" -f $a.name, $a.size, $a.state) }
}
