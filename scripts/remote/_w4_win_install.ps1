$ErrorActionPreference='Stop'
$root="$env:USERPROFILE\.dem-lab\w4"
$pkg=Join-Path (Get-Location) 'dist\w4-windows\pkg'
$dir=Join-Path $root 'winagent'
$key=(Get-Content -Raw (Join-Path $root 'enroll.key')).Trim()
$jh="$env:USERPROFILE\.dem-lab\jdk17-win\jdk"
if(Test-Path (Join-Path $dir 'bin\stop.ps1')){ & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $dir 'bin\stop.ps1') -InstallDir $dir | Out-String | Write-Output }
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $pkg 'install.ps1') -ServerUrl 'http://127.0.0.1:18187' -EnrollKey $key -InstallDir $dir -JavaHome $jh -Start -Force
Start-Sleep -Seconds 5
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $dir 'bin\status.ps1') -InstallDir $dir
if(Test-Path (Join-Path $dir 'logs\agent.log')){ Get-Content (Join-Path $dir 'logs\agent.log') -Tail 8 -Encoding UTF8 | ForEach-Object { $_.Substring(0,[Math]::Min(240,$_.Length)) } }