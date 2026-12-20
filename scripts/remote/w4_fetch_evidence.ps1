param([string]$RemotePath='/home/demxdev/w4-lead/evidence/W4', [string]$LocalDest='evidence/W4')
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep=Get-DemxEndpoint; $sshArgs=Get-DemxSshArgs -Endpoint $ep
$scpArgs=@('-i',$ep.Key,'-P',$ep.Port,'-o','IdentitiesOnly=yes','-o','StrictHostKeyChecking=no','-o','UserKnownHostsFile=NUL','-o','ConnectTimeout=20','-o','BatchMode=yes')
$t="$env:TEMP\w4-evidence.tgz"
& ssh.exe @sshArgs "demxdev@$($ep.HostName)" "tar czf /tmp/w4-evidence.tgz --exclude=evidence/W4/upgrade-backups -C /home/demxdev/w4-lead evidence/W4 && ls -l /tmp/w4-evidence.tgz"
if($LASTEXITCODE -ne 0){ throw 'remote tar failed' }
& scp.exe @scpArgs "demxdev@$($ep.HostName):/tmp/w4-evidence.tgz" $t
if($LASTEXITCODE -ne 0){ throw 'scp failed' }
$dest=Join-Path (Get-Location) $LocalDest
New-Item -ItemType Directory -Force -Path $dest | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path (Get-Location) "evidence\W4") | Out-Null
& tar.exe -xzf $t -C (Get-Location) --strip-components=2 "evidence/W4"
if($LASTEXITCODE -ne 0){ throw 'extract failed' }
Remove-Item $t -Force
Get-ChildItem $dest | Select-Object Name,Length | Format-Table -AutoSize