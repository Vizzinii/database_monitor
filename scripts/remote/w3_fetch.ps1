param([string]$RemoteFile='/home/demxdev/w3-evidence.tgz',[string]$LocalFile='C:\Users\10951\AppData\Local\Temp\w3-evidence.tgz')
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep=Get-DemxEndpoint
$sshArgs=Get-DemxSshArgs -Endpoint $ep
$scpArgs=@('-i',$ep.Key,'-P',$ep.Port,'-o','IdentitiesOnly=yes','-o','StrictHostKeyChecking=no','-o','UserKnownHostsFile=NUL','-o','ConnectTimeout=20','-o','BatchMode=yes')
& scp.exe @scpArgs "demxdev@$($ep.HostName):$RemoteFile" $LocalFile
if($LASTEXITCODE -ne 0){ throw 'scp failed' }
Write-Output "fetched $LocalFile"
