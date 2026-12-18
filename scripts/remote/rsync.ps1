param(
    [Parameter(Mandatory=$true)][string]$LocalDir,
    [string]$RemoteDir = '/home/demxdev/southgrid-dem'
)
# Sync the southgrid-dem source tree (without build outputs / node_modules / .git) to the VM.
$ErrorActionPreference = 'Stop'
$workspace = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$key = Join-Path $workspace 'demx-laptop-access\demx_laptop'
$raw = & curl.exe -sS --max-time 40 'https://ntfy.sh/demx-<ntfy-topic-redacted>/raw?poll=1'
$line = ($raw -split "`n" | Where-Object { $_ -match '^ssh -p (\d+) ' } | Select-Object -Last 1)
if (-not $line) { throw "no endpoint from ntfy" }
if ($line -notmatch '^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@(.+)$') { throw "unexpected endpoint: $line" }
$port = $Matches[1]; $hostName = $Matches[2]
$tmp = Join-Path $env:TEMP ('southgrid-dem-src-' + [guid]::NewGuid().ToString('N') + '.tgz')
& tar.exe -czf $tmp -C $LocalDir --exclude=.git --exclude=target --exclude=node_modules --exclude=.idea --exclude='*.tgz' --exclude='*.baiduyun.*' .
if ($LASTEXITCODE -ne 0) { throw "tar failed" }
try {
    & scp.exe -i $key -P $port -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=20 -o BatchMode=yes $tmp "demxdev@${hostName}:/home/demxdev/southgrid-dem-sync.tgz"
    if ($LASTEXITCODE -ne 0) { throw "scp failed" }
    & ssh.exe -i $key -p $port -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=20 -o BatchMode=yes -o ServerAliveInterval=30 "demxdev@$hostName" "mkdir -p '$RemoteDir' && tar -xzf /home/demxdev/southgrid-dem-sync.tgz -C '$RemoteDir' && echo synced-to-$RemoteDir"
    if ($LASTEXITCODE -ne 0) { throw "remote extract failed" }
} finally {
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
}
