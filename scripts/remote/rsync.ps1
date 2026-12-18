param(
    [Parameter(Mandatory = $true)][string]$LocalDir,
    [string]$RemoteDir = '/home/demxdev/southgrid-dem',
    [string]$SshKey = '',
    [string]$TopicFile = ''
)
# Sync the southgrid-dem source tree (without build outputs / node_modules / .git) to the VM.
# W1.0: rotating endpoint + non-synchronised key/topic via demx-lab.ps1 (no embedded secrets).
$ErrorActionPreference = 'Stop'
if ($SshKey) { $env:DEMX_SSH_KEY = $SshKey }
if ($TopicFile) { $env:DEMX_NTFY_TOPIC_FILE = $TopicFile }
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep = Get-DemxEndpoint
$sshArgs = Get-DemxSshArgs -Endpoint $ep
$scpArgs = @('-i', $ep.Key, '-P', $ep.Port, '-o', 'IdentitiesOnly=yes', '-o', 'StrictHostKeyChecking=no',
    '-o', 'UserKnownHostsFile=NUL', '-o', 'ConnectTimeout=20', '-o', 'BatchMode=yes')
$tmp = Join-Path $env:TEMP ('demx-src-' + [guid]::NewGuid().ToString('N') + '.tgz')
Push-Location $LocalDir
try {
    & tar.exe -czf $tmp --exclude=.git --exclude=target --exclude=node_modules --exclude=.idea --exclude='*.tgz' --exclude='*.baiduyun.*' .
    if ($LASTEXITCODE -ne 0) { throw "tar failed" }
    & scp.exe @scpArgs $tmp "demxdev@$($ep.HostName):/home/demxdev/southgrid-dem-sync.tgz"
    if ($LASTEXITCODE -ne 0) { throw "scp failed" }
    # RemoteDir is interpolated into a single-quoted shell path; only allow a simple absolute path.
    if ($RemoteDir -notmatch '^/[A-Za-z0-9._/-]+$') { throw "unsafe RemoteDir: $RemoteDir" }
    & ssh.exe @sshArgs "demxdev@$($ep.HostName)" "mkdir -p '$RemoteDir' && tar -xzf /home/demxdev/southgrid-dem-sync.tgz -C '$RemoteDir' && echo synced-to-$RemoteDir"
    if ($LASTEXITCODE -ne 0) { throw "remote extract failed" }
} finally {
    Pop-Location
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
}
