[CmdletBinding()]
param(
    [string]$InstallDir = '',
    [int]$TimeoutSeconds = 20
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$HomeDir = Get-DemxAgentHome -InstallDir $InstallDir -ScriptRootPath $PSScriptRoot
$agentPid = Get-DemxAgentPid -HomeDir $HomeDir
if ($agentPid -le 0) {
    Write-Output ('Monitor agent not running (no pid file); home=' + $HomeDir)
    exit 0
}
if (-not (Test-DemxAgentRunning -HomeDir $HomeDir)) {
    Remove-Item -LiteralPath (Join-Path (Join-Path $HomeDir 'run') 'agent.pid') -Force -ErrorAction SilentlyContinue
    Write-Output ('Monitor agent not running (stale pid ' + $agentPid + ' removed); home=' + $HomeDir)
    exit 0
}
$stopped = Stop-DemxAgentProcess -HomeDir $HomeDir -TimeoutSeconds $TimeoutSeconds
if ($stopped) { Write-Output ('Monitor agent stopped (pid ' + $agentPid + '); home=' + $HomeDir) }
else { Write-Output ('Monitor agent not running; home=' + $HomeDir) }
exit 0
