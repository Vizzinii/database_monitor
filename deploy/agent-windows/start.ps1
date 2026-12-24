[CmdletBinding()]
param(
    [string]$InstallDir = '',
    [string]$JavaHome = '',
    [switch]$TaskMode,
    [switch]$Foreground
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')

$HomeDir = Get-DemxAgentHome -InstallDir $InstallDir -ScriptRootPath $PSScriptRoot
$conf = Join-Path $HomeDir 'conf\agent.properties'
if (-not (Test-Path -LiteralPath $conf -PathType Leaf)) { throw ('Missing config: ' + $conf + ' (run install.ps1 first)') }
$props = Read-DemxProperties -Path $conf
if (-not $props.ContainsKey('agent.key') -or -not $props['agent.key']) { throw ('config missing agent.key: ' + $conf) }

$runDir = Join-Path $HomeDir 'run'
$logDir = Join-Path $HomeDir 'logs'
$dataDir = Join-Path $HomeDir 'data'
foreach ($d in @($runDir, $logDir, $dataDir)) { New-Item -ItemType Directory -Force -Path $d | Out-Null }

if (Test-DemxAgentRunning -HomeDir $HomeDir) {
    Write-Output ('Monitor agent already running (pid ' + (Get-DemxAgentPid -HomeDir $HomeDir) + ')')
    exit 0
}
Remove-Item -LiteralPath (Join-Path $runDir 'agent.pid') -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath (Join-Path $runDir 'stop.requested') -Force -ErrorAction SilentlyContinue

$java = Find-DemxJava -Props $props -JavaHome $JavaHome
$ver = Assert-DemxJava17 -JavaExe $java

# Rotate stdout/stderr logs (UTF-8 bytes written by the JVM; keep last 20 archive pairs).
$log = Join-Path $logDir 'agent.log'
$errLog = Join-Path $logDir 'agent-error.log'
if ((Test-Path -LiteralPath $log -PathType Leaf) -and ((Get-Item -LiteralPath $log).Length -gt 0)) {
    $archive = Join-Path $logDir 'archive'
    New-Item -ItemType Directory -Force -Path $archive | Out-Null
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    Move-Item -LiteralPath $log -Destination (Join-Path $archive ('agent-' + $stamp + '.log')) -Force
    if (Test-Path -LiteralPath $errLog -PathType Leaf) {
        Move-Item -LiteralPath $errLog -Destination (Join-Path $archive ('agent-error-' + $stamp + '.log')) -Force
    }
    Get-ChildItem -LiteralPath $archive -Filter 'agent-*.log' | Sort-Object LastWriteTime -Descending | Select-Object -Skip 20 | Remove-Item -Force -ErrorAction SilentlyContinue
}

# Why a launcher: Start-Process -RedirectStandardOutput from this script would make the JVM inherit
# any stdout pipe the caller gave start.ps1 (e.g. '| Out-String'), blocking the caller until the agent exits.
# The launcher is started WITHOUT redirection (no inherited pipe), and it redirects the JVM to files.
$argLine = @(
    '-Xms64m', '-Xmx128m', '-XX:MaxMetaspaceSize=96m', '-XX:ReservedCodeCacheSize=32m', '-XX:+UseSerialGC',
    '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-Duser.timezone=Asia/Shanghai',
    # R4.3：带空格的安装路径必须整体加引号（否则 Start-Process 拼出的命令行会在空格处截断 -D/-cp）。
    ('-Ddemx.agent.home="' + $HomeDir + '"'),
    '-cp', ('"' + (Join-Path $HomeDir 'demx-agent.jar') + ';' + (Join-Path $HomeDir 'lib\*') + '"'),
    'com.southgrid.demx.agent.AgentMain'
) -join ' '
$spec = [ordered]@{ java = $java; argLine = $argLine; home = $HomeDir; log = $log; errLog = $errLog; pidFile = (Join-Path $runDir 'agent.pid') }
$specPath = Join-Path $runDir 'launch-spec.json'
$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($specPath, ($spec | ConvertTo-Json), $utf8)

$launcherPath = Join-Path $runDir 'agent-launcher.ps1'
$launcher = @'
param([string]$Spec)
$ErrorActionPreference = 'Stop'
$s = Get-Content -LiteralPath $Spec -Raw -Encoding UTF8 | ConvertFrom-Json
$p = Start-Process -FilePath $s.java -ArgumentList $s.argLine -WorkingDirectory $s.home -RedirectStandardOutput $s.log -RedirectStandardError $s.errLog -WindowStyle Hidden -PassThru
$tmpPid = $s.pidFile + '.tmp'
[System.IO.File]::WriteAllText($tmpPid, [string]$p.Id)
Move-Item -LiteralPath $tmpPid -Destination $s.pidFile -Force
try { $p.WaitForExit() } catch { }
exit 0
'@
[System.IO.File]::WriteAllText($launcherPath, $launcher, $utf8)

$psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
if (-not (Test-Path -LiteralPath $psExe -PathType Leaf)) { $psExe = (Get-Command powershell.exe).Source }
$wrapper = Start-Process -FilePath $psExe -ArgumentList @('-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', ('"' + $launcherPath + '"'), '-Spec', ('"' + $specPath + '"')) -WorkingDirectory $HomeDir -WindowStyle Hidden -PassThru

$agentPid = 0
$deadline = (Get-Date).AddSeconds(15)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Milliseconds 250
    $candidate = Get-DemxAgentPid -HomeDir $HomeDir
    if ($candidate -gt 0 -and (Get-Process -Id $candidate -ErrorAction SilentlyContinue)) { $agentPid = $candidate; break }
    if ($wrapper.HasExited) { break }
}
if ($agentPid -le 0) {
    Write-Output 'Monitor agent failed to start within 15s; see log below'
    if (Test-Path -LiteralPath $log -PathType Leaf) { Get-Content -LiteralPath $log -Tail 40 -Encoding UTF8 | Write-Output }
    if (Test-Path -LiteralPath $errLog -PathType Leaf) { Get-Content -LiteralPath $errLog -Tail 20 -Encoding UTF8 | Write-Output }
    exit 1
}
Start-Sleep -Milliseconds 800
if (-not (Get-Process -Id $agentPid -ErrorAction SilentlyContinue)) {
    Write-Output ('Monitor agent exited during startup (pid ' + $agentPid + '); see ' + $log + ' / ' + $errLog)
    if (Test-Path -LiteralPath $log -PathType Leaf) { Get-Content -LiteralPath $log -Tail 40 -Encoding UTF8 | Write-Output }
    if (Test-Path -LiteralPath $errLog -PathType Leaf) { Get-Content -LiteralPath $errLog -Tail 20 -Encoding UTF8 | Write-Output }
    exit 1
}
Write-Output ('Monitor agent started (pid ' + $agentPid + '); log: ' + $log)
Write-Output ('Java: ' + $java)

if ($Foreground -or $TaskMode) {
    Wait-Process -Id $agentPid -ErrorAction SilentlyContinue
    $stopFile = Join-Path $runDir 'stop.requested'
    $wasStopped = Test-Path -LiteralPath $stopFile
    if ($wasStopped) { Remove-Item -LiteralPath $stopFile -Force -ErrorAction SilentlyContinue }
    $stillPid = Get-DemxAgentPid -HomeDir $HomeDir
    if ($stillPid -eq $agentPid) { Remove-Item -LiteralPath (Join-Path $runDir 'agent.pid') -Force -ErrorAction SilentlyContinue }
    if ($wasStopped) { exit 0 }
    exit 1
}
exit 0
