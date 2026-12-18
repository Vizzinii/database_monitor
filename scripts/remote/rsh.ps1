param(
    [Parameter(Mandatory=$true)][string]$ScriptFile,
    [string]$RemotePath = '/tmp/demx-cmd.sh',
    [int]$TimeoutSec = 120
)
# Run a local bash script on the DEMX Kylin test VM via the rotating Pinggy SSH tunnel.
# Fetches the latest endpoint from ntfy on every call. ASCII-only.
$ErrorActionPreference = 'Stop'
$workspace = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$key = Join-Path $workspace 'demx-laptop-access\demx_laptop'
if (-not (Test-Path -LiteralPath $key)) { throw "key not found: $key" }
$raw = & curl.exe -sS --max-time 40 'https://ntfy.sh/demx-<ntfy-topic-redacted>/raw?poll=1'
$line = ($raw -split "`n" | Where-Object { $_ -match '^ssh -p (\d+) ' } | Select-Object -Last 1)
if (-not $line) { throw "no endpoint from ntfy" }
if ($line -match '^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@(.+)$') {
    $port = $Matches[1]; $hostName = $Matches[2]
} else { throw "unexpected endpoint: $line" }
$content = [System.IO.File]::ReadAllText($ScriptFile, [System.Text.Encoding]::UTF8)
$content = $content.Replace("`r`n", "`n")
$b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($content))
$remote = "echo $b64 | base64 -d > $RemotePath && bash $RemotePath"
& ssh.exe -i $key -p $port -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=20 -o BatchMode=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=3 "demxdev@$hostName" $remote
exit $LASTEXITCODE
