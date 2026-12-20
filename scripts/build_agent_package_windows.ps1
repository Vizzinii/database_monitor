[CmdletBinding()]
param(
    [string]$OutDir = '',
    [string]$Maven = '',
    [string]$JavaHome = '',
    [switch]$RunTests
)
# Build the DEMX Agent Windows offline package (W4.4).
# Usage (from anywhere): powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build_agent_package_windows.ps1
# Output: dist\w4-windows\demx-agent-windows-0.1.0.zip + dist\w4-windows\pkg\ (extracted layout).
$ErrorActionPreference = 'Stop'
$repo = [System.IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
if (-not $OutDir) { $OutDir = Join-Path $repo 'dist\w4-windows' }
$OutDir = [System.IO.Path]::GetFullPath($OutDir)
if (-not $JavaHome) {
    # Prefer a known local JDK 17 over a possibly stale machine-wide JAVA_HOME (this lab has a JDK 8 JAVA_HOME).
    if ($env:DEMX_JAVA_HOME) { $JavaHome = $env:DEMX_JAVA_HOME }
    elseif (Test-Path 'C:\Users\10951\.dem-lab\jdk17-win\jdk\bin\java.exe') { $JavaHome = 'C:\Users\10951\.dem-lab\jdk17-win\jdk' }
    elseif ($env:JAVA_HOME) { $JavaHome = $env:JAVA_HOME }
    else { throw 'JDK 17 not found: set DEMX_JAVA_HOME/JAVA_HOME or pass -JavaHome' }
}
$javaExe = Join-Path $JavaHome 'bin\java.exe'
if (-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) { throw ('JDK 17 not found: ' + $javaExe) }
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try { $javaVerText = (& $javaExe -version 2>&1 | Out-String) } finally { $ErrorActionPreference = $prevEap }
if ($javaVerText -notmatch 'version "17\.') { throw ('build requires JDK 17, got: ' + $javaVerText) }
if (-not $Maven) {
    if ($env:DEMX_MVN) { $Maven = $env:DEMX_MVN }
    elseif (Get-Command mvn.cmd -ErrorAction SilentlyContinue) { $Maven = (Get-Command mvn.cmd).Source }
    elseif (Test-Path 'C:\Users\10951\.dem-lab\w1\tools_agentcmd\apache-maven-3.9.9\bin\mvn.cmd') {
        $Maven = 'C:\Users\10951\.dem-lab\w1\tools_agentcmd\apache-maven-3.9.9\bin\mvn.cmd'
    } else { throw 'Maven not found: set DEMX_MVN or pass -Maven' }
}
$env:JAVA_HOME = $JavaHome
if (-not $env:MAVEN_OPTS) { $env:MAVEN_OPTS = '-Xmx400m' }
$pom = Join-Path $repo 'agents\demx-agent\pom.xml'
Write-Output ('Building agent with ' + $Maven)
$mvnArgs = @('-B', '-f', $pom, 'clean', 'package')
if (-not $RunTests) { $mvnArgs += '-DskipTests' }
& $Maven @mvnArgs
if ($LASTEXITCODE -ne 0) { throw ('mvn package failed: ' + $LASTEXITCODE) }
& $Maven -B -q -f $pom 'dependency:build-classpath' ('-Dmdep.outputFile=' + (Join-Path $repo 'agents\demx-agent\target\build-classpath.txt'))
if ($LASTEXITCODE -ne 0) { throw ('mvn dependency:build-classpath failed: ' + $LASTEXITCODE) }
$jar = Join-Path $repo 'agents\demx-agent\target\demx-agent.jar'
if (-not (Test-Path -LiteralPath $jar)) { throw ('missing ' + $jar) }
$cpFile = Join-Path $repo 'agents\demx-agent\target\build-classpath.txt'
$cpEntries = ([System.IO.File]::ReadAllText($cpFile)) -split ';' | Where-Object { $_ -and $_.Trim() }
$want = @('oshi-core', 'jna-platform', 'jna-', 'slf4j-api')
$libJars = New-Object System.Collections.Generic.List[string]
foreach ($e in $cpEntries) {
    $n = [System.IO.Path]::GetFileName($e)
    if ($n -match '^oshi-core-.*\.jar$' -or $n -match '^jna-.*\.jar$' -or $n -match '^jna-platform-.*\.jar$' -or $n -match '^slf4j-api-.*\.jar$') {
        $libJars.Add($e)
    }
}
foreach ($need in @('oshi-core-', 'jna-5', 'jna-platform-', 'slf4j-api-')) {
    if (-not ($libJars | Where-Object { [System.IO.Path]::GetFileName($_) -like ($need + '*') })) { throw ('dependency jar missing from classpath: ' + $need) }
}

$stage = Join-Path $OutDir 'pkg'
if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
foreach ($d in @('bin', 'lib', 'conf')) { New-Item -ItemType Directory -Force -Path (Join-Path $stage $d) | Out-Null }
Copy-Item -LiteralPath $jar -Destination (Join-Path $stage 'demx-agent.jar') -Force
Copy-Item -LiteralPath (Join-Path $repo 'libs\DmJdbcDriver.jar') -Destination (Join-Path $stage 'lib\DmJdbcDriver.jar') -Force
foreach ($j in $libJars) { Copy-Item -LiteralPath $j -Destination (Join-Path $stage ('lib\' + [System.IO.Path]::GetFileName($j))) -Force }
foreach ($name in @('common.ps1', 'start.ps1', 'stop.ps1', 'status.ps1', 'install-service.ps1', 'uninstall.ps1')) {
    Copy-Item -LiteralPath (Join-Path $repo ('deploy\agent-windows\' + $name)) -Destination (Join-Path $stage ('bin\' + $name)) -Force
}
Copy-Item -LiteralPath (Join-Path $repo 'deploy\agent-windows\install.ps1') -Destination (Join-Path $stage 'install.ps1') -Force
Copy-Item -LiteralPath (Join-Path $repo 'deploy\agent-windows\agent.properties.template') -Destination (Join-Path $stage 'conf\agent.properties.template') -Force
Copy-Item -LiteralPath (Join-Path $repo 'deploy\agent-windows\README-Windows.md') -Destination (Join-Path $stage 'README-Windows.md') -Force
Copy-Item -LiteralPath (Join-Path $repo 'THIRD_PARTY_NOTICES.txt') -Destination (Join-Path $stage 'THIRD_PARTY_NOTICES.txt') -Force
New-Item -ItemType Directory -Force -Path (Join-Path $stage 'licenses') | Out-Null
foreach ($lf in Get-ChildItem -LiteralPath (Join-Path $repo 'licenses') -File) {
    Copy-Item -LiteralPath $lf.FullName -Destination (Join-Path $stage ('licenses\' + $lf.Name)) -Force
}

# SHA256SUMS.txt over all payload files (relative paths).
$hashLines = New-Object System.Collections.Generic.List[string]
$files = Get-ChildItem -LiteralPath $stage -Recurse -File | Sort-Object FullName
foreach ($f in $files) {
    $rel = $f.FullName.Substring($stage.Length + 1).Replace('\', '/')
    $h = (Get-FileHash -Algorithm SHA256 -LiteralPath $f.FullName).Hash.ToLowerInvariant()
    $hashLines.Add($h + '  ' + $rel)
}
$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines((Join-Path $stage 'SHA256SUMS.txt'), $hashLines, $utf8)

$zipPath = Join-Path $OutDir 'demx-agent-windows-0.1.0.zip'
if (Test-Path -LiteralPath $zipPath) { Remove-Item -LiteralPath $zipPath -Force }
Compress-Archive -Path (Join-Path $stage '*') -DestinationPath $zipPath -CompressionLevel Optimal
$zipHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $zipPath).Hash.ToLowerInvariant()
$jarHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $stage 'demx-agent.jar')).Hash.ToLowerInvariant()
$info = @(
    ('zip=' + $zipPath),
    ('zip_sha256=' + $zipHash),
    ('jar_sha256=' + $jarHash),
    ('built_at=' + (Get-Date).ToString('yyyy-MM-dd HH:mm:ss zzz')),
    ('java=' + $env:JAVA_HOME)
) -join "`n"
[System.IO.File]::WriteAllText((Join-Path $OutDir 'BUILD-INFO.txt'), ($info + "`n"), $utf8)
Write-Output ('package: ' + $zipPath)
Write-Output ('sha256: ' + $zipHash)
Write-Output ('jar sha256: ' + $jarHash)
Write-Output ('contents: ' + ((Get-ChildItem -LiteralPath $stage -Recurse -File | ForEach-Object { $_.FullName.Substring($stage.Length + 1) }) -join ', '))
