param(
    [Parameter(Mandatory = $true)][string]$LocalFile,
    [Parameter(Mandatory = $true)][string]$RemotePath,
    [string]$SshKey = '',
    [string]$TopicFile = ''
)
# Upload one small file to the DEMX Kylin test VM (W1.0: non-synchronised key/topic, Python fetch).
$ErrorActionPreference = 'Stop'
if ($SshKey) { $env:DEMX_SSH_KEY = $SshKey }
if ($TopicFile) { $env:DEMX_NTFY_TOPIC_FILE = $TopicFile }
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep = Get-DemxEndpoint
$sshArgs = Get-DemxSshArgs -Endpoint $ep
if ($RemotePath -notmatch "^/[A-Za-z0-9._/ -]+$" -or $RemotePath.Contains("'")) { throw "unsafe RemotePath" }
$bytes = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $LocalFile).Path)
$b64 = [Convert]::ToBase64String($bytes)
$remoteDir = $RemotePath.Substring(0, $RemotePath.LastIndexOf('/'))
$remote = "mkdir -p '$remoteDir' && echo $b64 | base64 -d > '$RemotePath' && chmod 600 '$RemotePath'"
& ssh.exe @sshArgs "demxdev@$($ep.HostName)" $remote
exit $LASTEXITCODE
