# Dedicated local Java pair only. The driver records its wall-clock start in the first window.
param(
    [Parameter(Mandatory=$true)][int[]]$Processes,
    [Parameter(Mandatory=$true)][string]$Driver,
    [Parameter(Mandatory=$true)][string]$Output
)
$ErrorActionPreference = 'Stop'
if ((Test-Path -LiteralPath $Output) -or $Processes.Count -ne 2) { throw "Need two JVMs and a new output file" }
$driverInfo = Get-Content -LiteralPath $Driver -Raw | ConvertFrom-Json
$started = [DateTimeOffset]::Parse($driverInfo.startUtc)
$instances = Get-Process -Id $Processes
if ($instances.Where({$_.ProcessName -ne 'java'}).Count) { throw "Only Java processes supported" }
$offset = [DateTimeOffset]::UtcNow.Subtract($started).TotalSeconds
for ($minute = [math]::Ceiling($offset/60); $minute -le $driverInfo.seconds/60; $minute++) {
    $delay = $started.AddMinutes($minute).Subtract([DateTimeOffset]::UtcNow).TotalMilliseconds
    if ($delay -gt 0) { Start-Sleep -Milliseconds ([int]$delay) }
    $pair = foreach ($instance in $instances) {
        $instance.Refresh()
        if ($instance.HasExited) { throw "A measured JVM exited" }
        [ordered]@{
            cpuSeconds = [math]::Round($instance.TotalProcessorTime.TotalSeconds, 4)
            residentMiB = [math]::Round($instance.WorkingSet64/1MB, 2)
            privateMiB = [math]::Round($instance.PrivateMemorySize64/1MB, 2)
        }
    }
    $row = [ordered]@{
        minute=$minute
        elapsed=[math]::Round([DateTimeOffset]::UtcNow.Subtract($started).TotalSeconds, 3)
        jvms=$pair
    }
    $row | ConvertTo-Json -Depth 4 -Compress | Add-Content -LiteralPath $Output -Encoding utf8
}
