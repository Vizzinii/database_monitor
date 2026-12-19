param()
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep = Get-DemxEndpoint
$sshArgs = Get-DemxSshArgs -Endpoint $ep
$scpArgs = @('-i', $ep.Key, '-P', $ep.Port, '-o', 'IdentitiesOnly=yes', '-o', 'StrictHostKeyChecking=no',
    '-o', 'UserKnownHostsFile=NUL', '-o', 'ConnectTimeout=20', '-o', 'BatchMode=yes')
$tmp = Join-Path $env:TEMP ('demx-w3-' + [guid]::NewGuid().ToString('N') + '.tgz')
Push-Location (Join-Path $PSScriptRoot '..\..')
try {
    & tar.exe -czf $tmp --exclude=node_modules --exclude=target --exclude=evidence --exclude=libs --exclude=.git apps agents deploy docs tests scripts README.md
    if ($LASTEXITCODE -ne 0) { throw "tar failed" }
    Write-Output ("tarball=" + (Get-Item $tmp).Length)
    & scp.exe @scpArgs $tmp "demxdev@$($ep.HostName):/home/demxdev/w3-src.tgz"
    if ($LASTEXITCODE -ne 0) { throw "scp failed" }
    & ssh.exe @sshArgs "demxdev@$($ep.HostName)" "cd /home/demxdev/southgrid-dem && tar -xzf /home/demxdev/w3-src.tgz -C /home/demxdev/southgrid-dem && echo extracted-w3 && ls apps/server/src/main/java/com/southgrid/demx/web/W3Controller.java"
    if ($LASTEXITCODE -ne 0) { throw "extract failed" }
} finally {
    Pop-Location
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
}
