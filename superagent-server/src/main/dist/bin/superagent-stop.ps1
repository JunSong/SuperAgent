# Stops SuperAgent.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'superagent-common.ps1')
if (Stop-Server) { exit 0 } else { exit 1 }
