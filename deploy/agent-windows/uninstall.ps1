[CmdletBinding()]
param(
    [string]$InstallDir = '',
    [switch]$PurgeData,
    [string]$TaskName = ''
)
# Uninstalls only files listed in install-manifest.txt. conf/data/logs are preserved
# unless -PurgeData is explicitly given. Never deletes arbitrary user files.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$HomeDir = Get-DemxAgentHome -InstallDir $InstallDir -ScriptRootPath $PSScriptRoot
$full = [System.IO.Path]::GetFullPath($HomeDir).TrimEnd('\')
if ($full.Length -le 3 -or $full -match '^[A-Za-z]:$') { throw ('Refusing to uninstall from a drive root: ' + $full) }
$forbidden = @($env:USERPROFILE, $env:SystemRoot, $env:ProgramFiles, $env:ProgramData)
foreach ($f in $forbidden) {
    if ($f -and ($full -ieq ([System.IO.Path]::GetFullPath($f).TrimEnd('\')))) { throw ('Refusing to uninstall from protected directory: ' + $full) }
}
$manifest = Join-Path $full 'install-manifest.txt'
if (-not (Test-Path -LiteralPath $manifest -PathType Leaf)) { throw ('Not a monitor agent install directory (install-manifest.txt missing): ' + $full) }

$taskFile = Join-Path (Join-Path $full 'run') 'task-name.txt'
if (-not $TaskName -and (Test-Path -LiteralPath $taskFile -PathType Leaf)) { $TaskName = ([System.IO.File]::ReadAllText($taskFile)).Trim() }
if (-not $TaskName) { $TaskName = 'DEMXAgent' }
try {
    $task = Get-ScheduledTask -TaskName $TaskName -ErrorAction Stop
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction Stop
    Write-Output ('Scheduled task removed: ' + $TaskName)
} catch { }

$stopScript = Join-Path $full 'bin\stop.ps1'
if (Test-Path -LiteralPath $stopScript -PathType Leaf) {
    & $stopScript -InstallDir $full | Out-Null
} else {
    Stop-DemxAgentProcess -HomeDir $full -TimeoutSeconds 20 | Out-Null
}

$removed = 0
foreach ($rel in [System.IO.File]::ReadAllLines($manifest)) {
    $r = $rel.Trim()
    if (-not $r) { continue }
    $target = [System.IO.Path]::GetFullPath((Join-Path $full $r))
    if (-not $target.StartsWith($full + '\', [System.StringComparison]::OrdinalIgnoreCase)) { throw ('Unsafe manifest path: ' + $r) }
    if (Test-Path -LiteralPath $target -PathType Leaf) { Remove-Item -LiteralPath $target -Force; $removed++ }
}
Remove-Item -LiteralPath $manifest -Force -ErrorAction SilentlyContinue
if ($PurgeData) {
    foreach ($sub in @('data', 'logs', 'run')) {
        $p = Join-Path $full $sub
        if (Test-Path -LiteralPath $p -PathType Container) { Remove-Item -LiteralPath $p -Recurse -Force -ErrorAction SilentlyContinue }
    }
    $c = Join-Path $full 'conf\agent.properties'
    if (Test-Path -LiteralPath $c) { Remove-Item -LiteralPath $c -Force }
    $ct = Join-Path $full 'conf\agent.properties.template'
    if (Test-Path -LiteralPath $ct) { Remove-Item -LiteralPath $ct -Force }
    Write-Output 'Purged conf/data/logs/run (-PurgeData)'
} else {
    Write-Output ('Preserved user data: ' + (Join-Path $full 'conf\agent.properties') + ', data, logs, run')
}
foreach ($sub in @('bin', 'lib', 'conf', 'data', 'logs', 'run')) {
    $p = Join-Path $full $sub
    if ((Test-Path -LiteralPath $p -PathType Container) -and -not (Get-ChildItem -LiteralPath $p -Force | Select-Object -First 1)) { Remove-Item -LiteralPath $p -Force }
}
if ((Test-Path -LiteralPath $full -PathType Container) -and -not (Get-ChildItem -LiteralPath $full -Force | Select-Object -First 1)) { Remove-Item -LiteralPath $full -Force }
Write-Output ('Monitor agent uninstalled from ' + $full + ' (' + $removed + ' installed files removed)')
