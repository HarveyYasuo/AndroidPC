# AndroidPC / Steam memory benchmark for Windows PowerShell 5.1+
# Captures the complete visible process group (RSS is NOT unique memory).
# No root, credentials, Steam account data, or modifications to Android needed.
[CmdletBinding()]
param(
    [ValidateSet("debug", "benchmark")]
    [string]$Tag = "benchmark",

    [ValidateRange(10, 3600)]
    [int]$Seconds = 180,

    [ValidateRange(1, 60)]
    [int]$IntervalSeconds = 2,

    [string]$Adb = "C:\platform-tools\adb.exe",

    [string]$OutputDirectory = (Join-Path $PSScriptRoot "..\benchmarks\steam")
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path -LiteralPath $Adb -PathType Leaf)) {
    throw "No se encontro adb.exe en: $Adb. Usa -Adb 'ruta\adb.exe'."
}
$state = @(& $Adb get-state 2>&1)
if ($LASTEXITCODE -ne 0 -or ($state -join "").Trim() -ne "device") {
    throw "ADB no tiene un dispositivo autorizado. Ejecuta adb devices."
}

New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$base = Join-Path $OutputDirectory ("{0}-{1}" -f $Tag, $stamp)
$details = New-Object 'System.Collections.Generic.List[object]'
$summary = New-Object 'System.Collections.Generic.List[object]'
$watch = [System.Diagnostics.Stopwatch]::StartNew()

Write-Host "Muestreo Steam/$Tag durante $Seconds segundos cada $IntervalSeconds s."
Write-Host "Ahora inicia Steam desde AndroidPC. No minimices/cambies de app durante la prueba."
Write-Host "RSS incluye paginas compartidas: las sumas son indicadores, NO RAM total del grupo."
while ($watch.Elapsed.TotalSeconds -lt $Seconds) {
    $now = (Get-Date).ToString("o")
    $elapsed = [math]::Round($watch.Elapsed.TotalSeconds, 1)
    $psLines = @(& $Adb shell ps -A -o PID,PPID,RSS,NAME 2>&1)
    $found = @()
    if ($LASTEXITCODE -eq 0) {
        foreach ($line in $psLines) {
            $s = [string]$line
            if ($s -match '^\s*(\d+)\s+(\d+)\s+(\d+)\s+(\S+)\s*$') {
                $pidValue = [int]$Matches[1]
                $parentPidValue = [int]$Matches[2]
                $rssValue = [long]$Matches[3]
                $name = $Matches[4]
                if ($name -eq "com.harvey.androidpc.debug" -or
                    $name -like "steam*" -or $name -like "wine*" -or
                    $name -eq "box64" -or $name -eq "libproot.so" -or
                    $name -eq "proot" -or $name -eq "Xvfb") {
                    $item = [pscustomobject]@{
                        Timestamp = $now
                        Seconds = $elapsed
                        Pid = $pidValue
                        ParentPid = $parentPidValue
                        RssKiB = $rssValue
                        Name = $name
                    }
                    $details.Add($item)
                    $found += $item
                }
            }
        }
    } else {
        Write-Warning "ADB ps fallo en t=$elapsed s (se registrara muestra vacia)."
    }
    $memLines = @(& $Adb shell cat /proc/meminfo 2>&1)
    $available = 0L
    $swapFree = 0L
    foreach ($line in $memLines) {
        if ($line -match '^MemAvailable:\s*(\d+)') { $available = [long]$Matches[1] }
        if ($line -match '^SwapFree:\s*(\d+)') { $swapFree = [long]$Matches[1] }
    }
    $app = @($found | Where-Object { $_.Name -eq "com.harvey.androidpc.debug" })
    $helpers = @($found | Where-Object { $_.Name -eq "steamwebhelper.exe" })
    $steam = @($found | Where-Object { $_.Name -match '^(?i:steam)' })
    $rssApp = [long](($app | Measure-Object -Property RssKiB -Sum).Sum)
    $rssHelpers = [long](($helpers | Measure-Object -Property RssKiB -Sum).Sum)
    $rssGroup = [long](($found | Measure-Object -Property RssKiB -Sum).Sum)
    $summary.Add([pscustomobject]@{
        Timestamp = $now
        Seconds = $elapsed
        AppPresent = ($app.Count -gt 0)
        SteamProcessCount = $steam.Count
        SteamWebHelperCount = $helpers.Count
        AppRssKiB = $rssApp
        SteamWebHelpersRssKiB = $rssHelpers
        GroupRssKiB_SharedIncluded = $rssGroup
        MemAvailableKiB = $available
        SwapFreeKiB = $swapFree
    })
    Write-Host ("t={0,6:N1}s  app={1}  helpers={2}  RSS(grupo)={3,7:N0} KiB  disponible={4,7:N0} KiB" -f $elapsed, ($app.Count -gt 0), $helpers.Count, $rssGroup, $available)
    Start-Sleep -Seconds $IntervalSeconds
}
$watch.Stop()

$detailsPath = "$base-processes.csv"
$summaryPath = "$base-summary.csv"
$exitPath = "$base-exit-info.txt"
$details | Export-Csv -Path $detailsPath -NoTypeInformation -Encoding UTF8
$summary | Export-Csv -Path $summaryPath -NoTypeInformation -Encoding UTF8
& $Adb shell dumpsys activity exit-info com.harvey.androidpc.debug | Out-File -FilePath $exitPath -Encoding utf8

Write-Host ""
Write-Host "Archivos guardados:"
Write-Host "  $summaryPath"
Write-Host "  $detailsPath"
Write-Host "  $exitPath"
Write-Host "Compara Debug y Benchmark por recuento de helpers, cierres LOW_MEMORY y RSS."
Write-Host "Para RAM real compartida del conjunto se necesita un analisis PSS por proceso."
) {
                    $item = [pscustomobject]@{
                        Timestamp = $now
                        Seconds = $elapsed
                        Pid = $pidValue
                        ParentPid = $parentPidValue
                        RssKiB = $rssValue
                        Name = $name
                    }
                    $details.Add($item)
                    $found += $item
                }
            }
        }
    } else {
        Write-Warning "ADB ps fallo en t=$elapsed s (se registrara muestra vacia)."
    }
    $memLines = @(& $Adb shell cat /proc/meminfo 2>&1)
    $available = 0L
    $swapFree = 0L
    foreach ($line in $memLines) {
        if ($line -match '^MemAvailable:\s*(\d+)') { $available = [long]$Matches[1] }
        if ($line -match '^SwapFree:\s*(\d+)') { $swapFree = [long]$Matches[1] }
    }
    $app = @($found | Where-Object { $_.Name -eq "com.harvey.androidpc.debug" })
    $helpers = @($found | Where-Object { $_.Name -eq "steamwebhelper.exe" })
    $steam = @($found | Where-Object { $_.Name -match '^(?i:steam)' })
    $rssApp = [long](($app | Measure-Object -Property RssKiB -Sum).Sum)
    $rssHelpers = [long](($helpers | Measure-Object -Property RssKiB -Sum).Sum)
    $rssGroup = [long](($found | Measure-Object -Property RssKiB -Sum).Sum)
    $summary.Add([pscustomobject]@{
        Timestamp = $now
        Seconds = $elapsed
        AppPresent = ($app.Count -gt 0)
        SteamProcessCount = $steam.Count
        SteamWebHelperCount = $helpers.Count
        AppRssKiB = $rssApp
        SteamWebHelpersRssKiB = $rssHelpers
        GroupRssKiB_SharedIncluded = $rssGroup
        MemAvailableKiB = $available
        SwapFreeKiB = $swapFree
    })
    Write-Host ("t={0,6:N1}s  app={1}  helpers={2}  RSS(grupo)={3,7:N0} KiB  disponible={4,7:N0} KiB" -f $elapsed, ($app.Count -gt 0), $helpers.Count, $rssGroup, $available)
    Start-Sleep -Seconds $IntervalSeconds
}
$watch.Stop()

$detailsPath = "$base-processes.csv"
$summaryPath = "$base-summary.csv"
$exitPath = "$base-exit-info.txt"
$details | Export-Csv -Path $detailsPath -NoTypeInformation -Encoding UTF8
$summary | Export-Csv -Path $summaryPath -NoTypeInformation -Encoding UTF8
& $Adb shell dumpsys activity exit-info com.harvey.androidpc.debug | Out-File -FilePath $exitPath -Encoding utf8

Write-Host ""
Write-Host "Archivos guardados:"
Write-Host "  $summaryPath"
Write-Host "  $detailsPath"
Write-Host "  $exitPath"
Write-Host "Compara Debug y Benchmark por recuento de helpers, cierres LOW_MEMORY y RSS."
Write-Host "Para RAM real compartida del conjunto se necesita un analisis PSS por proceso."
