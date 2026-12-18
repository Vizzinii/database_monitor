param(
    [Parameter(Mandatory = $true)][string]$ScriptFile,
    [string]$RemotePath = '',
    [int]$TimeoutSec = 120,
    [string]$SshKey = '',
    [string]$TopicFile = ''
)
# Run a local script on the DEMX Kylin test VM through the rotating SSH tunnel.
# W1.0: reads key/topic from non-synchronised ~/.dem-lab (env DEMX_SSH_KEY / DEMX_NTFY_TOPIC_FILE),
# fetches the endpoint with Python urllib instead of curl/Schannel, and passes the script as UTF-8
# bytes (base64) on stdin so non-ASCII / Chinese text survives Windows PowerShell 5.1.
# No script text is written to a remote temporary file. A local ASCII-only temp file is used solely
# for stdin redirection (cmd.exe "< file"), then removed.
$ErrorActionPreference = 'Stop'
if ($SshKey) { $env:DEMX_SSH_KEY = $SshKey }
if ($TopicFile) { $env:DEMX_NTFY_TOPIC_FILE = $TopicFile }
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep = Get-DemxEndpoint
$sshArgs = Get-DemxSshArgs -Endpoint $ep
$resolved = (Resolve-Path -LiteralPath $ScriptFile).Path
$text = [System.IO.File]::ReadAllText($resolved, [System.Text.Encoding]::UTF8)
$text = $text -replace "`r`n", "`n"
$bytes = [System.Text.Encoding]::UTF8.GetBytes($text)
$b64 = [Convert]::ToBase64String($bytes)
$tmp = Join-Path $env:TEMP ('demx-rsh-' + [guid]::NewGuid().ToString('N') + '.b64')
try {
    [System.IO.File]::WriteAllText($tmp, $b64, [System.Text.Encoding]::ASCII)
    $sshExe = (Get-Command ssh.exe -ErrorAction Stop).Source
    $quotedArgs = ($sshArgs | ForEach-Object { '"' + ($_ -replace '"', '\"') + '"' }) -join ' '
    $remote = '"base64 -d | bash -s"'
    $cmdLine = '/d /s /c ""' + $sshExe + '" ' + $quotedArgs + ' "demxdev@' + $ep.HostName + '" ' + $remote + ' < "' + $tmp + '""'
    & cmd.exe $cmdLine
    exit $LASTEXITCODE
} finally {
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
}
