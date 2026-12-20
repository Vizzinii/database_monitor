ls /dm/dmdbms/bin | head -50
echo '--- tools'
which flock curl python3 tar base64 unzip 2>&1
echo '--- java'
/opt/demx/tools/jdk-17.0.21.1+2/bin/java -version 2>&1 | head -2
echo '--- schemas'
ls /home/demxdev/w3-fresh/secrets 2>/dev/null | tr '\n' ' '; echo
echo '--- w3 instance'
ps -eo pid,args | grep 'w3-fresh' | grep -v grep | cut -c1-200 | head -5
echo '--- ports'
ss -lnt 2>/dev/null | grep -E ':(52|18)' | head -20
echo '--- docs backup refs'
grep -n '备份\|dexp\|dimp' /home/demxdev/southgrid-dem/docs/deployment/*.md | head -30