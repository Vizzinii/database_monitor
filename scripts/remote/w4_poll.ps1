param([string]$Cmd = 'tail -30 /home/demxdev/w4-lead/evidence/W4/upgrade_drill_console.log', [string]$CmdFile = '')
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'demx-lab.ps1')
$ep=Get-DemxEndpoint; $a=Get-DemxSshArgs -Endpoint $ep
if($CmdFile){ $Cmd = [IO.File]::ReadAllText($CmdFile, [Text.Encoding]::UTF8) }
$b64=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Cmd))
& ssh.exe @a "demxdev@$($ep.HostName)" "echo $b64 | base64 -d | bash"