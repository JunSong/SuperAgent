# Starts SuperAgent in the background and opens it in the browser.
#   superagent-start.ps1           start; refuses if already running
#   superagent-start.ps1 force     stop the running process first, then start
#   superagent-start.ps1 -NoBrowser
param([string]$Mode = '', [switch]$NoBrowser)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'superagent-common.ps1')

$running = Get-RunningPid
if ($running) {
    if ($Mode -ne 'force') {
        Write-Host "SuperAgent is already running (pid $running): http://127.0.0.1:$ServerPort"
        Write-Host "Use 'superagent-start.cmd force' to restart it."
        exit 1
    }
    if (-not (Stop-Server)) { exit 1 }
}

# --- Java 21+ ---
$java = $null
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
} else {
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd) { $java = $cmd.Source }
}
if (-not $java) {
    Write-Host 'Java not found. Install Java 21 or later, or set JAVA_HOME in config\superagent.env.'
    exit 1
}
$versionText = (& cmd.exe /c "`"$java`" -version 2>&1") -join ' '
$major = 0
if ($versionText -match 'version "(\d+)') { $major = [int]$Matches[1] }
if ($major -lt 21) {
    Write-Host "Java 21 or later is required, found: $versionText"
    exit 1
}

# --- ffmpeg (optional) ---
if (-not (Get-Command ffmpeg.exe -ErrorAction SilentlyContinue)) {
    Write-Host 'Note: ffmpeg not found. Transcription then only takes small files; install it or use the Models page.'
}

$javaOpts = if ($env:JAVA_OPTS) { $env:JAVA_OPTS } else { '-Xms512m -Xmx2g' }
# Quoted for paths with spaces; the config dir in forward slashes, so no backslash sits right before a quote.
$configDir = ($AppHome -replace '\\', '/') + '/config/'
$javaArgs = @($javaOpts -split '\s+' | Where-Object { $_ }) + @(
    '-XX:+HeapDumpOnOutOfMemoryError', "-XX:HeapDumpPath=`"$AppHome\logs`"",
    "-Dlogging.file.name=`"$AppHome\logs\superagent.log`"",
    '-jar', "`"$AppJar`"",
    "--spring.config.additional-location=optional:file:`"$configDir`"")

Write-Host "Starting SuperAgent (port $ServerPort, home $AppHome)..."
$proc = Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $AppHome -WindowStyle Hidden `
    -RedirectStandardOutput $ConsoleOut -RedirectStandardError $ConsoleErr -PassThru
Set-Content -Path $PidFile -Value $proc.Id

# Wait for the health endpoint so "started" means serving, not just launched.
$url = "http://127.0.0.1:$ServerPort"
$timeout = if ($env:START_TIMEOUT) { [int]$env:START_TIMEOUT } else { 180 }
for ($i = 0; $i -lt $timeout; $i++) {
    if ($proc.HasExited) {
        Remove-Item -Force -ErrorAction SilentlyContinue $PidFile
        Write-Host "SuperAgent exited during startup. Last log lines ($ConsoleOut):"
        Get-Content $ConsoleOut -Tail 30 -ErrorAction SilentlyContinue
        Get-Content $ConsoleErr -Tail 10 -ErrorAction SilentlyContinue
        exit 1
    }
    try {
        $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 "$url/actuator/health"
        if ($r.StatusCode -eq 200) {
            Write-Host "SuperAgent started (pid $($proc.Id)): $url"
            if (-not $NoBrowser) { Start-Process $url }
            exit 0
        }
    } catch { }
    Start-Sleep -Seconds 1
}
Write-Host "SuperAgent (pid $($proc.Id)) is still not healthy after ${timeout}s; see logs\console.out and logs\superagent.log"
exit 1
