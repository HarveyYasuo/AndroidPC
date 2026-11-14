# Compare the most recent Debug and Benchmark CSV sampling runs.
# Requires Windows PowerShell 5.1+. RSS is shared-page-inclusive.
[CmdletBinding()]
param(
    [string]$OutputDirectory = (Join-Path $PSScriptRoot "..\benchmarks\steam"),
    [ValidateSet("debug", "benchmark", "cefsoftware")]
    [string]$BaselineTag = "debug",
    [ValidateSet("debug", "benchmark", "cefsoftware")]
    [string]$CandidateTag = "benchmark"
)

$ErrorActionPreference = "Stop"

function Get-LatestSummary([string]$tag) {
    $file = Get-ChildItem -LiteralPath $OutputDirectory -Filter "$tag-*-summary.csv" -File |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($null -eq $file) {
        throw "No hay medicion '$tag' en $OutputDirectory. Ejecuta measure-steam-memory.ps1 primero."
    }
    $rows = @(Import-Csv -LiteralPath $file.FullName)
    if ($rows.Count -eq 0) { throw "CSV vacio: $($file.FullName)" }
    return [pscustomobject]@{ File = $file.Name; Rows = $rows }
}

function Get-Metrics($record, [string]$tag) {
    $rows = @($record.Rows)
    $appMissing = @($rows | Where-Object { $_.AppPresent -eq 'False' }).Count
    $peakHelpers = 0L
    $maxRss = 0L
    $minAvail = [long]::MaxValue
    $minSwap = [long]::MaxValue
    foreach ($row in $rows) {
        $peakHelpers = [math]::Max($peakHelpers, [long]$row.SteamWebHelperCount)
        $maxRss = [math]::Max($maxRss, [long]$row.GroupRssKiB_SharedIncluded)
        $available = [long]$row.MemAvailableKiB
        $swapFree = [long]$row.SwapFreeKiB
        # On-device MemAvailable=0 can be genuine; keep it if swap is valid.
        # Ignore all-zero placeholders from failed /proc/meminfo samples.
        if ($row.AppPresent -eq 'True' -and $swapFree -gt 0) {
            $minAvail = [math]::Min($minAvail, $available)
            $minSwap = [math]::Min($minSwap, $swapFree)
        }
    }
    if ($minAvail -eq [long]::MaxValue) { $minAvail = 0L }
    if ($minSwap -eq [long]::MaxValue) { $minSwap = 0L }
    return [pscustomobject]@{
        Mode = $tag
        Samples = $rows.Count
        AppAbsentSamples = $appMissing
        PeakWebHelpers = [int]$peakHelpers
        PeakGroupRssMiB_Shared = [math]::Round(([double]$maxRss / 1024), 1)
        LowestMemAvailableMiB = [math]::Round(([double]$minAvail / 1024), 1)
        LowestSwapFreeMiB = [math]::Round(([double]$minSwap / 1024), 1)
        File = $record.File
    }
}

if ($BaselineTag -eq $CandidateTag) {
    throw "Selecciona dos etiquetas distintas para comparar."
}
$baseline = Get-LatestSummary $BaselineTag
$candidate = Get-LatestSummary $CandidateTag
$rows = @(
    (Get-Metrics $baseline $BaselineTag)
    (Get-Metrics $candidate $CandidateTag)
)
$rows | Format-Table -AutoSize
Write-Host "Importante: PeakGroupRssMiB_Shared cuenta paginas compartidas varias veces."
Write-Host "Los datos no prueban mejoras causales si hubo cambios de estado de Steam,"
Write-Host "descargas/actualizaciones, temperatura, resolucion o apps abiertas."
Write-Host "Consulta los archivos *-exit-info.txt para confirmar LOW_MEMORY."
