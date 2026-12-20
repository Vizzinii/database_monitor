$ErrorActionPreference='Stop'
Get-Content -Raw scripts/remote/demx-lab.ps1 | Invoke-Expression
$ep=Get-DemxEndpoint; $sshArgs=Get-DemxSshArgs -Endpoint $ep
New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\.dem-lab\w4" | Out-Null
# fetch enroll key + admin password into non-synchronised local files (not printed)
& ssh.exe @sshArgs "demxdev@$($ep.HostName)" 'cat /home/demxdev/w4-secrets/enroll.key' | Set-Content -NoNewline -Encoding ASCII "$env:USERPROFILE\.dem-lab\w4\enroll.key"
& ssh.exe @sshArgs "demxdev@$($ep.HostName)" 'cat /home/demxdev/w4-secrets/admin.pass' | Set-Content -NoNewline -Encoding ASCII "$env:USERPROFILE\.dem-lab\w4\admin.pass"
Write-Output ('enroll_len=' + (Get-Content -Raw "$env:USERPROFILE\.dem-lab\w4\enroll.key").Length + ' admin_len=' + (Get-Content -Raw "$env:USERPROFILE\.dem-lab\w4\admin.pass").Length)
# kill any old tunnel on 18187
Get-NetTCPConnection -LocalPort 18187 -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }
$log = "$env:USERPROFILE\.dem-lab\w4\tunnel.log"
$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = 'ssh.exe'
$psi.Arguments = (($sshArgs | ForEach-Object { '"' + ($_ -replace '"','\"') + '"' }) -join ' ') + " -N -L 18187:127.0.0.1:18087 demxdev@$($ep.HostName)"
$psi.UseShellExecute = $false; $psi.CreateNoWindow = $true; $psi.RedirectStandardError = $true; $psi.RedirectStandardOutput = $true
$p = [System.Diagnostics.Process]::Start($psi); $p.Id | Set-Content "$env:USERPROFILE\.dem-lab\w4\tunnel.pid"
Start-Sleep -Seconds 3
$ok=$false; for($i=0;$i -lt 15;$i++){ try { $r=Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 'http://127.0.0.1:18187/api/health'; if($r.StatusCode -eq 200){ $ok=$true; break } } catch { Start-Sleep -Milliseconds 700 } }
Write-Output ('tunnel_pid=' + $p.Id + ' health=' + $ok)
if($ok){ Write-Output $r.Content } elseif(-not $p.HasExited){ $p.Kill() }