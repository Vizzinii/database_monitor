# Monitor Agent Windows common helpers. Dot-source this file from other scripts.
# NOTE: keep all *.ps1 ASCII-only so Windows PowerShell 5.1 (ANSI default) reads them correctly.

function Get-DemxAgentHome {
    param([string]$InstallDir = '', [string]$ScriptRootPath = '')
    if ($InstallDir -and $InstallDir.Trim().Length -gt 0) {
        return [System.IO.Path]::GetFullPath($InstallDir)
    }
    if ($env:DEMX_AGENT_HOME -and $env:DEMX_AGENT_HOME.Trim().Length -gt 0) {
        return [System.IO.Path]::GetFullPath($env:DEMX_AGENT_HOME)
    }
    if ($ScriptRootPath -and $ScriptRootPath.Trim().Length -gt 0) {
        return [System.IO.Path]::GetFullPath((Split-Path -Parent $ScriptRootPath))
    }
    return [System.IO.Path]::GetFullPath((Get-Location).Path)
}

function Test-DemxAdmin {
    $id = [System.Security.Principal.WindowsIdentity]::GetCurrent()
    $pr = New-Object System.Security.Principal.WindowsPrincipal($id)
    return $pr.IsInRole([System.Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Write-DemxUtf8File {
    param([string]$Path, [string]$Text)
    $enc = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $Text, $enc)
}

# Minimal Java .properties reader (key=value, #/! comments), always UTF-8.
function Read-DemxProperties {
    param([string]$Path)
    $result = @{}
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $result }
    $lines = [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)
    foreach ($line in $lines) {
        $t = $line.Trim()
        if ($t.Length -eq 0 -or $t.StartsWith('#') -or $t.StartsWith('!')) { continue }
        $i = $t.IndexOf('=')
        if ($i -lt 1) { continue }
        $result[$t.Substring(0, $i).Trim()] = $t.Substring($i + 1).Trim()
    }
    return $result
}

# Java resolution order: -JavaHome param > DEMX_JAVA_HOME > conf java.home > JAVA_HOME > PATH.
function Find-DemxJava {
    param([hashtable]$Props = @{}, [string]$JavaHome = '')
    $cands = New-Object System.Collections.ArrayList
    if ($JavaHome) { [void]$cands.Add($JavaHome) }
    if ($env:DEMX_JAVA_HOME) { [void]$cands.Add($env:DEMX_JAVA_HOME) }
    if ($Props -and $Props.ContainsKey('java.home') -and $Props['java.home']) { [void]$cands.Add([string]$Props['java.home']) }
    if ($env:JAVA_HOME) { [void]$cands.Add($env:JAVA_HOME) }
    foreach ($c in $cands) {
        $p = ([string]$c).Trim().Trim('"')
        if (-not $p) { continue }
        if (Test-Path -LiteralPath $p -PathType Leaf) {
            if ($p -match 'java(\.exe)?$') { return [System.IO.Path]::GetFullPath($p) }
        }
        $exe = Join-Path $p 'bin\java.exe'
        if (Test-Path -LiteralPath $exe -PathType Leaf) { return [System.IO.Path]::GetFullPath($exe) }
        $exe2 = Join-Path $p 'java.exe'
        if (Test-Path -LiteralPath $exe2 -PathType Leaf) { return [System.IO.Path]::GetFullPath($exe2) }
    }
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

function Get-DemxJavaVersionText {
    param([string]$JavaExe)
    $prev = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $out = (& $JavaExe -version 2>&1 | Out-String)
    } finally {
        $ErrorActionPreference = $prev
    }
    return $out
}

function Assert-DemxJava17 {
    param([string]$JavaExe)
    if (-not $JavaExe) { throw 'JDK 17 not found. Set JAVA_HOME, DEMX_JAVA_HOME, conf java.home, or install with -JavaHome.' }
    $text = Get-DemxJavaVersionText -JavaExe $JavaExe
    if ($text -match 'version "(\d+)') {
        $major = [int]$Matches[1]
        if ($major -lt 17) { throw ('JDK 17+ required (found major ' + $major + '): ' + $JavaExe) }
    } else {
        throw ('Unable to parse java -version output: ' + $text)
    }
    return $text.Trim()
}

function Get-DemxAgentPid {
    param([string]$HomeDir)
    $pf = Join-Path (Join-Path $HomeDir 'run') 'agent.pid'
    if (-not (Test-Path -LiteralPath $pf -PathType Leaf)) { return 0 }
    $text = ''
    try { $text = [System.IO.File]::ReadAllText($pf).Trim() } catch { return 0 }
    $n = 0
    if ([int]::TryParse($text, [ref]$n)) { return $n }
    return 0
}

function Test-DemxAgentRunning {
    param([string]$HomeDir)
    $agentPid = Get-DemxAgentPid -HomeDir $HomeDir
    if ($agentPid -le 0) { return $false }
    $proc = Get-Process -Id $agentPid -ErrorAction SilentlyContinue
    if (-not $proc) { return $false }
    try {
        $cim = Get-CimInstance -ClassName Win32_Process -Filter ('ProcessId = ' + $agentPid) -ErrorAction Stop
        if ($cim -and $cim.CommandLine) {
            return ($cim.CommandLine -match 'com\.southgrid\.demx\.agent\.AgentMain')
        }
    } catch { }
    return ($proc.ProcessName -match '^java')
}

function Stop-DemxAgentProcess {
    param([string]$HomeDir, [int]$TimeoutSeconds = 20)
    $runDir = Join-Path $HomeDir 'run'
    $agentPid = Get-DemxAgentPid -HomeDir $HomeDir
    if ($agentPid -le 0) { return $false }
    if (-not (Test-DemxAgentRunning -HomeDir $HomeDir)) {
        Remove-Item -LiteralPath (Join-Path $runDir 'agent.pid') -Force -ErrorAction SilentlyContinue
        return $false
    }
    if (-not (Test-Path -LiteralPath $runDir)) { New-Item -ItemType Directory -Force -Path $runDir | Out-Null }
    Write-DemxUtf8File -Path (Join-Path $runDir 'stop.requested') -Text ((Get-Date).ToString('o'))
    try { Stop-Process -Id $agentPid -Force -ErrorAction Stop } catch { }
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Process -Id $agentPid -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 200
    }
    if (Get-Process -Id $agentPid -ErrorAction SilentlyContinue) {
        throw ('Monitor agent (pid ' + $agentPid + ') did not stop within ' + $TimeoutSeconds + ' seconds')
    }
    Remove-Item -LiteralPath (Join-Path $runDir 'agent.pid') -Force -ErrorAction SilentlyContinue
    return $true
}
