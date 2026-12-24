[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$ServerUrl,
    [Parameter(Mandatory = $true)][string]$EnrollKey,
    [string]$InstallDir = '',
    [switch]$Service,
    [switch]$Start,
    [string]$TaskName = 'DEMXAgent',
    [string]$JavaHome = '',
    [switch]$Force
)
# Monitor Agent Windows offline installer.
# Example: powershell -ExecutionPolicy Bypass -File install.ps1 -ServerUrl https://host:port -EnrollKey <key> -InstallDir D:\demx-agent
$ErrorActionPreference = 'Stop'
# install.ps1 sits at the package root; helper scripts live in bin\ inside the package.
# When run directly from deploy\agent-windows in the repository they are flat beside this file.
$common = Join-Path (Join-Path $PSScriptRoot 'bin') 'common.ps1'
if (-not (Test-Path -LiteralPath $common -PathType Leaf)) { $common = Join-Path $PSScriptRoot 'common.ps1' }
. $common

if ($EnrollKey -notmatch '^[A-Za-z0-9_-]{8,128}$') { throw 'enroll-key must be 8-128 chars of A-Z a-z 0-9 _ -' }
if ($ServerUrl.Length -gt 300 -or $ServerUrl -notmatch '^https?://[A-Za-z0-9_.:/~-]+$') { throw 'server-url must be http(s)://host[:port][/path] with no spaces, quotes, & or |' }
$ServerUrl = $ServerUrl.TrimEnd('/')
if ($JavaHome) {
    $javaExe = Join-Path $JavaHome 'bin\java.exe'
    if (-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) { throw ('JavaHome has no bin\java.exe: ' + $JavaHome) }
    $JavaHome = [System.IO.Path]::GetFullPath($JavaHome)
}

$isAdmin = Test-DemxAdmin
if (-not $InstallDir) {
    if ($isAdmin) { $InstallDir = Join-Path $env:ProgramData 'demx-agent' }
    else { $InstallDir = Join-Path $env:LOCALAPPDATA 'demx-agent' }
}
$dest = [System.IO.Path]::GetFullPath($InstallDir)
$src = [System.IO.Path]::GetFullPath($PSScriptRoot)
if ($dest.Length -le 3 -or $dest -match '^[A-Za-z]:$') { throw ('InstallDir cannot be a drive root: ' + $dest) }
$required = @('demx-agent.jar', 'lib\DmJdbcDriver.jar', 'conf\agent.properties.template', 'bin\common.ps1', 'bin\start.ps1')
foreach ($r in $required) { if (-not (Test-Path -LiteralPath (Join-Path $src $r) -PathType Leaf)) { throw ('Offline package incomplete: missing ' + $r + ' under ' + $src) } }

$sameDir = ($dest.TrimEnd('\').ToLowerInvariant() -eq $src.TrimEnd('\').ToLowerInvariant())
foreach ($d in @('bin', 'conf', 'data', 'logs', 'run', 'lib')) { New-Item -ItemType Directory -Force -Path (Join-Path $dest $d) | Out-Null }
$installedRel = New-Object System.Collections.Generic.List[string]
if (-not $sameDir) {
    Copy-Item -LiteralPath (Join-Path $src 'demx-agent.jar') -Destination (Join-Path $dest 'demx-agent.jar') -Force
    $installedRel.Add('demx-agent.jar')
    foreach ($f in Get-ChildItem -LiteralPath (Join-Path $src 'lib') -File) {
        Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $dest ('lib\' + $f.Name)) -Force
        $installedRel.Add('lib\' + $f.Name)
    }
    foreach ($f in Get-ChildItem -LiteralPath (Join-Path $src 'bin') -Filter '*.ps1' -File) {
        Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $dest ('bin\' + $f.Name)) -Force
        $installedRel.Add('bin\' + $f.Name)
    }
    foreach ($name in @('README-Windows.md', 'THIRD_PARTY_NOTICES.txt')) {
        $p = Join-Path $src $name
        if (Test-Path -LiteralPath $p -PathType Leaf) { Copy-Item -LiteralPath $p -Destination (Join-Path $dest $name) -Force; $installedRel.Add($name) }
    }
    Copy-Item -LiteralPath (Join-Path $src 'conf\agent.properties.template') -Destination (Join-Path $dest 'conf\agent.properties.template') -Force
    $installedRel.Add('conf\agent.properties.template')
} else {
    # Package was extracted directly into the install directory: keep files in place.
    $installedRel.Add('demx-agent.jar')
    foreach ($f in Get-ChildItem -LiteralPath (Join-Path $src 'lib') -File) { $installedRel.Add('lib\' + $f.Name) }
    foreach ($f in Get-ChildItem -LiteralPath (Join-Path $src 'bin') -Filter '*.ps1' -File) { $installedRel.Add('bin\' + $f.Name) }
    foreach ($name in @('README-Windows.md', 'THIRD_PARTY_NOTICES.txt')) { if (Test-Path -LiteralPath (Join-Path $src $name) -PathType Leaf) { $installedRel.Add($name) } }
    $installedRel.Add('conf\agent.properties.template')
}

$template = Join-Path $dest 'conf\agent.properties.template'
$confDir = Join-Path $dest 'conf'
$confFile = Join-Path $confDir 'agent.properties'
$dataDir = Join-Path $dest 'data'
if (-not (Test-Path -LiteralPath $confFile -PathType Leaf)) {
    $bytes = New-Object byte[] 16
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    $agentKey = (($bytes | ForEach-Object { $_.ToString('x2') }) -join '')
    $lines = [System.IO.File]::ReadAllLines($template, [System.Text.Encoding]::UTF8)
    $out = New-Object System.Collections.Generic.List[string]
    foreach ($line in $lines) {
        $l = $line.Replace('__ENROLL_KEY__', $EnrollKey).Replace('__AGENT_KEY__', $agentKey)
        if ($l -match '^server\.url=') { $l = 'server.url=' + $ServerUrl }
        if ($JavaHome -and $l -match '^#\s*java\.home=') { $l = 'java.home=' + ($JavaHome.Replace('\', '/')) }
        $out.Add($l)
    }
    if ($JavaHome -and -not ($out | Where-Object { $_ -match '^java\.home=' })) { $out.Add('java.home=' + ($JavaHome.Replace('\', '/'))) }
    $enc = New-Object System.Text.UTF8Encoding($false)
    $tmp = Join-Path $confDir '.agent.properties.tmp'
    [System.IO.File]::WriteAllText($tmp, (($out -join "`n") + "`n"), $enc)
    Move-Item -LiteralPath $tmp -Destination $confFile -Force
    Write-Output ('Created ' + $confFile + ' (agent.key generated locally, UTF-8, ACL tightened)')
} else {
    Write-Output ('Kept existing ' + $confFile + ' (agent.key unchanged; server.url not modified)')
}

# ACL: remove inheritance; grant only installing user + SYSTEM (+ Administrators when elevated).
$me = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
$grants = @('*S-1-5-18:F', ($me + ':F'))
if ($isAdmin) { $grants += '*S-1-5-32-544:F' }
foreach ($target in @($confDir, $confFile, $template, $dataDir)) {
    if (-not (Test-Path -LiteralPath $target)) { continue }
    # R4.3：data\ 含明文 spool/state/command-state，Java 的 setPosixFilePermissions 在 Windows 无效，
    # 必须与 conf 一样移除继承并只授予 SYSTEM/安装用户（目录递归 /T）。
    $isDir = (Test-Path -LiteralPath $target -PathType Container)
    if ($isDir) { & icacls.exe $target /inheritance:r /grant:r @grants /T /C | Out-Null }
    else { & icacls.exe $target /inheritance:r /grant:r @grants | Out-Null }
    if ($LASTEXITCODE -ne 0) { throw ('icacls failed (' + $LASTEXITCODE + ') on ' + $target) }
}

$enc = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $dest 'install-manifest.txt'), ((($installedRel | Select-Object -Unique) -join "`n") + "`n"), $enc)
Write-Output ('Installed monitor agent to ' + $dest)
if ($Service) {
    & (Join-Path $dest 'bin\install-service.ps1') -InstallDir $dest -TaskName $TaskName -Start
} elseif ($Start) {
    & (Join-Path $dest 'bin\start.ps1') -InstallDir $dest
} else {
    Write-Output ('Start with: ' + (Join-Path $dest 'bin\start.ps1'))
    Write-Output ('Or register scheduled task: powershell -ExecutionPolicy Bypass -File "' + (Join-Path $dest 'bin\install-service.ps1') + '" -InstallDir "' + $dest + '"')
}
