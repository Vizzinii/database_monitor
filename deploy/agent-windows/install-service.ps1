[CmdletBinding()]
param(
    [string]$InstallDir = '',
    [string]$TaskName = 'DEMXAgent',
    [switch]$Start,
    [int]$RestartCount = 3
)
# Registers a Windows Task Scheduler task (the no-external-wrapper service equivalent).
# Elevated (administrator): task runs as SYSTEM at system startup (highest privileges).
# Non-elevated: task runs as the current user at logon (limited privileges, interactive token).
# Rationale: Java.exe is not a SCM service binary and no NSSM/WinSW wrapper is bundled (see ADR-008).
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$HomeDir = Get-DemxAgentHome -InstallDir $InstallDir -ScriptRootPath $PSScriptRoot
$startScript = Join-Path $HomeDir 'bin\start.ps1'
$jar = Join-Path $HomeDir 'demx-agent.jar'
$conf = Join-Path $HomeDir 'conf\agent.properties'
foreach ($f in @($startScript, $jar, $conf)) { if (-not (Test-Path -LiteralPath $f -PathType Leaf)) { throw ('Not an installed monitor agent (missing ' + $f + ')') } }

$isAdmin = Test-DemxAdmin
$me = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
$psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
if (-not (Test-Path -LiteralPath $psExe -PathType Leaf)) { $psExe = (Get-Command powershell.exe).Source }
$arg = '-NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File "' + $startScript + '" -InstallDir "' + $HomeDir + '" -TaskMode'
$action = New-ScheduledTaskAction -Execute $psExe -Argument $arg -WorkingDirectory $HomeDir
if ($isAdmin) {
    $trigger = New-ScheduledTaskTrigger -AtStartup
    $principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
    $mode = 'AtStartup (SYSTEM, elevated scheduled task)'
} else {
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $me
    $principal = New-ScheduledTaskPrincipal -UserId $me -LogonType Interactive -RunLevel Limited
    $mode = 'AtLogOn (current user, limited; non-admin mode)'
}
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew -RestartCount $RestartCount -RestartInterval (New-TimeSpan -Minutes 1)
Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Principal $principal -Settings $settings -Description 'Monitor Agent (outbound only)' -Force | Out-Null
$runDir = Join-Path $HomeDir 'run'
if (-not (Test-Path -LiteralPath $runDir)) { New-Item -ItemType Directory -Force -Path $runDir | Out-Null }
Write-DemxUtf8File -Path (Join-Path $runDir 'task-name.txt') -Text $TaskName
Write-Output ('Scheduled task registered: ' + $TaskName + ' [' + $mode + ']')
if ($Start) {
    Start-ScheduledTask -TaskName $TaskName
    Write-Output ('Start-ScheduledTask requested: ' + $TaskName)
}
