[CmdletBinding()]
param([string]$InstallDir = '')
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$HomeDir = Get-DemxAgentHome -InstallDir $InstallDir -ScriptRootPath $PSScriptRoot
if (Test-DemxAgentRunning -HomeDir $HomeDir) {
    $agentPid = Get-DemxAgentPid -HomeDir $HomeDir
    Write-Output ('Monitor agent RUNNING (pid ' + $agentPid + '); home=' + $HomeDir)
    $taskFile = Join-Path (Join-Path $HomeDir 'run') 'task-name.txt'
    if (Test-Path -LiteralPath $taskFile -PathType Leaf) {
        $tn = ([System.IO.File]::ReadAllText($taskFile)).Trim()
        try {
            $task = Get-ScheduledTask -TaskName $tn -ErrorAction Stop
            Write-Output ('ScheduledTask: ' + $tn + ' state=' + $task.State)
        } catch { }
    }
    exit 0
}
Write-Output ('Monitor agent NOT RUNNING; home=' + $HomeDir)
exit 1
