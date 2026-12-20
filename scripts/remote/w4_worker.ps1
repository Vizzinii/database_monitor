param(
    [Parameter(Mandatory = $true)][ValidateSet('sync','server-test','agent-test','both','shell')][string]$Action,
    [string]$Name = 'lead',
    [string]$LocalDir = '',
    [string]$ScriptFile = '',
    [string]$Extra = ''
)
# W4 worker helper: per-agent remote workspace /home/demxdev/w4-<Name>.
# Serialises Maven builds with a remote flock so parallel teammates do not OOM the 2.9GB VM.
$ErrorActionPreference = 'Stop'
if (-not $LocalDir) { $LocalDir = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }
if ($Name -notmatch '^[a-z0-9][a-z0-9-]{0,20}$') { throw 'Name must be lower-case ascii/digits/dash (<=21 chars)' }
$remoteDir = "/home/demxdev/w4-$Name"
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep = Get-DemxEndpoint
$sshArgs = Get-DemxSshArgs -Endpoint $ep
$scpArgs = @('-i', $ep.Key, '-P', $ep.Port, '-o', 'IdentitiesOnly=yes', '-o', 'StrictHostKeyChecking=no',
    '-o', 'UserKnownHostsFile=NUL', '-o', 'ConnectTimeout=20', '-o', 'BatchMode=yes')
function Invoke-Remote([string]$Body) {
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Body))
    & ssh.exe @sshArgs "demxdev@$($ep.HostName)" "echo $b64 | base64 -d | bash"
    if ($LASTEXITCODE -ne 0) { throw "remote command failed (exit $LASTEXITCODE)" }
}
$prefix = 'export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2; export PATH=/opt/demx/tools/jdk-17.0.21.1+2/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH; export MAVEN_OPTS="-Xmx300m -XX:MaxMetaspaceSize=160m"; '
$repo = "REPO=$remoteDir"
switch ($Action) {
    'sync' {
        $tmp = Join-Path $env:TEMP ('demx-w4-' + [guid]::NewGuid().ToString('N') + '.tgz')
        Push-Location $LocalDir
        try {
            & tar.exe -czf $tmp --exclude=.git --exclude=target --exclude=node_modules --exclude=evidence --exclude='*.tgz' --exclude='*.baiduyun.*' --exclude=artifacts --exclude=release --exclude=./release --exclude=./dist --exclude=./evidence --exclude=./scripts/remote/_w4 --exclude=dist/w4-windows --exclude=./build --exclude='*.zip' --exclude='*.dmp' .
            if ($LASTEXITCODE -ne 0) { throw 'tar failed' }
            & scp.exe @scpArgs $tmp "demxdev@$($ep.HostName):$remoteDir-src.tgz"
            if ($LASTEXITCODE -ne 0) { throw 'scp failed' }
            $r = "mkdir -p '$remoteDir' && tar -xzf '$remoteDir-src.tgz' -C '$remoteDir' && echo synced-$remoteDir"
            & ssh.exe @sshArgs "demxdev@$($ep.HostName)" $r
            if ($LASTEXITCODE -ne 0) { throw 'remote extract failed' }
        } finally { Pop-Location; Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue }
    }
    'server-test' {
        Invoke-Remote ("$prefix cd '$remoteDir' && (flock -w 900 /tmp/demx-w4-build.lock mvn -B -f apps/server/pom.xml test > /tmp/w4-$Name-server.log 2>&1; echo server_exit=\$?; grep -E 'Tests run:|BUILD|ERROR' /tmp/w4-$Name-server.log | tail -30)")
    }
    'agent-test' {
        Invoke-Remote ("$prefix cd '$remoteDir' && (flock -w 900 /tmp/demx-w4-build.lock mvn -B -f agents/demx-agent/pom.xml test > /tmp/w4-$Name-agent.log 2>&1; echo agent_exit=\$?; grep -E 'Tests run:|BUILD|ERROR' /tmp/w4-$Name-agent.log | tail -30)")
    }
    'both' {
        Invoke-Remote ("$prefix cd '$remoteDir' && (flock -w 900 /tmp/demx-w4-build.lock sh -c 'mvn -B -f apps/server/pom.xml test > /tmp/w4-$Name-server.log 2>&1; echo server_exit=\$?; tail -12 /tmp/w4-$Name-server.log; mvn -B -f agents/demx-agent/pom.xml test > /tmp/w4-$Name-agent.log 2>&1; echo agent_exit=\$?; tail -12 /tmp/w4-$Name-agent.log')")
    }
    'shell' {
        if (-not $ScriptFile) { throw 'shell needs -ScriptFile' }
        $text = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $ScriptFile).Path, [Text.Encoding]::UTF8)
        $text = $text -replace "`r`n", "`n"
        Invoke-Remote ($prefix + "export REPO='$remoteDir'; " + $text)
    }
}