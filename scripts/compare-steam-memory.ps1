# Compare the most recent Debug and Benchmark CSV sampling runs.
# Requires Windows PowerShell 5.1+. RSS is shared-page-inclusive.
[CmdletBinding()]
param(
    [string]$OutputDirectory = (Join-Path $PSScriptRoot "..\benchmarks\steam")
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
    $peakHelpers = ($rows | Measure-Object -Property SteamWebHelperCount -Maximum).Maximum
    $maxRss = ($rows | Measure-Object -Property GroupRssKiB_SharedIncluded -Maximum).Maximum
    $minAvail = ($rows | Where-Object { [long]$_.MemAvailableKiB -gt 0 } |
        Measure-Object -Property MemAvailableKiB -Minimum).Minimum
    $minSwap = ($rows | Where-Object { [long]$_.SwapFreeKiB -gt 0 } |
        Measure-Object -Property SwapFreeKiB -Minimum).Minimum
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

$debug = Get-LatestSummary "debug"
$benchmark = Get-LatestSummary "benchmark"
$rows = @(
    (Get-Metrics $debug "debug")
    (Get-Metrics $benchmark "benchmark")
)
$rows | Format-Table -AutoSize
Write-Host "Importante: PeakGroupRssMiB_Shared cuenta paginas compartidas varias veces."
Write-Host "Los datos no prueban mejoras causales si hubo cambios de estado de Steam,"
Write-Host "descargas/actualizaciones, temperatura, resolucion o apps abiertas."
Write-Host "Consulta los archivos *-exit-info.txt para confirmar LOW_MEMORY."
