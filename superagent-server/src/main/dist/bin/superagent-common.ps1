# Shared by superagent-start.ps1 / superagent-stop.ps1. Dot-sourced, not run.
# Kept to ASCII: Windows PowerShell 5.1 reads a script without a BOM in the system code page.

$AppHome = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$AppJar = Join-Path $AppHome 'libs\superagent.jar'
$PidFile = Join-Path $AppHome 'logs\superagent.pid'
$ConsoleOut = Join-Path $AppHome 'logs\console.out'
$ConsoleErr = Join-Path $AppHome 'logs\console.err'

# Relative paths in the config (./data/...) resolve against the install dir, wherever the script is run from.
Set-Location $AppHome
New-Item -ItemType Directory -Force -Path (Join-Path $AppHome 'logs'), (Join-Path $AppHome 'data') | Out-Null

# config\superagent.env: KEY=value lines, as for the Linux scripts. Values already set in the environment win.
$EnvFile = Join-Path $AppHome 'config\superagent.env'
if (Test-Path $EnvFile) {
    foreach ($line in Get-Content -Encoding UTF8 $EnvFile) {
        $t = $line.Trim()
        if ($t -eq '' -or $t.StartsWith('#') -or -not $t.Contains('=')) { continue }
        $key = $t.Substring(0, $t.IndexOf('=')).Trim()
        $value = $t.Substring($t.IndexOf('=') + 1).Trim()
        if ($value.Length -ge 2 -and (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        if (-not [Environment]::GetEnvironmentVariable($key, 'Process')) {
            [Environment]::SetEnvironmentVariable($key, $value, 'Process')
        }
    }
}

$ServerPort = if ($env:SERVER_PORT) { $env:SERVER_PORT } else { '18080' }
$env:SERVER_PORT = $ServerPort

# The embedded Worker: the one in libs\ unless config\superagent.env names another.
if (-not $env:SUPERAGENT_WORKER_BINARY) { $env:SUPERAGENT_WORKER_BINARY = Join-Path $AppHome 'libs\superagent-worker.jar' }

# PID of the running server, or $null. Trusts the pid file only while that process is still our jar.
function Get-RunningPid {
    if (Test-Path $PidFile) {
        $id = (Get-Content $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
        if ($id) {
            $p = Get-CimInstance Win32_Process -Filter "ProcessId = $id" -ErrorAction SilentlyContinue
            if ($p -and $p.CommandLine -and $p.CommandLine.Contains($AppJar)) { return [int]$id }
        }
    }
    $p = Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -and $_.CommandLine.Contains($AppJar) } | Select-Object -First 1
    if ($p) { return [int]$p.ProcessId }
    return $null
}

function Stop-Server {
    $id = Get-RunningPid
    if (-not $id) {
        Write-Host 'SuperAgent is not running.'
        Remove-Item -Force -ErrorAction SilentlyContinue $PidFile
        return $true
    }
    # Windows has no TERM for a background JVM: the process is ended. Tasks running at that moment are picked up
    # again after the next start, so stop it while no task is running when you can.
    Write-Host "Stopping SuperAgent (pid $id)..."
    Stop-Process -Id $id -Force -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 30 -and (Get-Process -Id $id -ErrorAction SilentlyContinue); $i++) { Start-Sleep -Seconds 1 }
    if (Get-Process -Id $id -ErrorAction SilentlyContinue) {
        Write-Host "Failed to stop pid $id."
        return $false
    }
    Remove-Item -Force -ErrorAction SilentlyContinue $PidFile
    Write-Host 'SuperAgent stopped.'
    return $true
}
