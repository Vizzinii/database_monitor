param(
    [Parameter(Mandatory=$true)][string]$LocalFile,
    [Parameter(Mandatory=$true)][string]$RemotePath
)
# Upload one small file to the DEMX Kylin test VM via the latest Pinggy SSH endpoint.
$ErrorActionPreference = 'Stop'
$workspace = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$key = Join-Path $workspace 'demx-laptop-access\demx_laptop'
$raw = & curl.exe -sS --max-time 40 'https://ntfy.sh/demx-<ntfy-topic-redacted>/raw?poll=1'
$line = ($raw -split "`n" | Where-Object { $_ -match '^ssh -p (\d+) ' } | Select-Object -Last 1)
if (-not $line) { throw "no endpoint from ntfy" }
if ($line -notmatch '^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@(.+)$') { throw "unexpected endpoint: $line" }
$port = $Matches[1]; $hostName = $Matches[2]
$bytes = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $LocalFile).Path)
$b64 = [Convert]::ToBase64String($bytes)
$remote = "mkdir -p `$(dirname '$RemotePath') && echo $b64 | base64 -d > '$RemotePath'"
& ssh.exe -i $key -p $port -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=20 -o BatchMode=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=3 "demxdev@$hostName" $remote
exit $LASTEXITCODE
