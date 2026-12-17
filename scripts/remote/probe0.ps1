$s = @'
set -u
echo "=== date/host ==="; date '+%F %T %Z'; hostname; uname -a
echo "=== memory ==="; free -m
echo "=== disk ==="; df -h / /home /opt /dm 2>/dev/null | awk 'NR==1 || !seen[$0]++'
echo "=== ports ==="; ss -lntp 2>/dev/null | grep -E ':(5237|5238|5236|32156|18080|6363|6364)\b' || true
echo "=== jdk/mvn ==="; ls -d /opt/demx/tools/jdk-17* /opt/demx/tools/apache-maven-* 2>/dev/null; /opt/demx/tools/jdk-17.0.21.1+2/bin/java -version 2>&1 | head -2
echo "=== opt/demx ==="; ls -la /opt/demx 2>/dev/null; ls -la /opt/demx/app 2>/dev/null
echo "=== home ==="; ls -la /home/demxdev
echo "=== sudo ==="; sudo -n true && echo sudo-ok
echo "=== dm jdbc jars ==="; find /opt/demx /opt/dmdem /home/demxdev /dm -maxdepth 6 -iname '*DmJdbcDriver*.jar' -o -iname 'DmJdbcDriver*.jar' 2>/dev/null | head -20
echo "=== DMX env ==="; ls -la /opt/demx/*.env* /opt/demx/deploy 2>/dev/null | head -40
echo "=== procs ==="; ps -eo user,pid,rss,cmd --sort=-rss | head -12 | cut -c1-160
'@
Set-Content -Path (Join-Path $env:TEMP 'probe0.sh') -Value $s -Encoding utf8
& (Join-Path $PSScriptRoot 'rsh.ps1') -ScriptFile (Join-Path $env:TEMP 'probe0.sh')
