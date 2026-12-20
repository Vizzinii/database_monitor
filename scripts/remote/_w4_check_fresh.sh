set -euo pipefail
cd /home/demxdev/w4-lead
R=/home/demxdev/w4-fresh
echo '--- install info'; sed -E 's/(PASSWORD|KEY)=.*/\1=<redacted>/' $R/.demx-install-info
echo '--- logs'; grep -E 'Applied migration V0(1[5-9]|20)|Schema migration check|DEMX schema tables|Started DemxApplication|ERROR' $R/logs/server.out | tail -15
echo '--- health'; curl -sS http://127.0.0.1:18087/api/health; echo
echo '--- login page'; curl -sS -o /dev/null -w 'GET / => %{http_code}\n' http://127.0.0.1:18087/
pw=$(cat /home/demxdev/w4-secrets/meta.pass)
echo '--- schema'; printf 'SELECT COUNT(*) AS TABLE_COUNT FROM USER_TABLES;\nSELECT MAX(VERSION) AS MAX_VER FROM SCHEMA_VERSION;\nSELECT COUNT(*) AS VCOUNT FROM SCHEMA_VERSION;\nEXIT\n' | timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" 2>&1 | tr -d '\r' | grep -E '^[0-9]+' | head -8
echo '--- list'; printf 'SELECT VERSION FROM SCHEMA_VERSION ORDER BY VERSION;\nEXIT\n' | timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" 2>&1 | tr -d '\r' | grep -E '^V[0-9]' | tr '\n' ' '; echo
echo '--- tables'; printf 'SELECT TABLE_NAME FROM USER_TABLES WHERE TABLE_NAME LIKE '\''%UPGRADE%'\'';\nEXIT\n' | timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" 2>&1 | tr -d '\r' | grep -E '^[A-Z_]+$' | tail -3
echo '--- perms'; stat -c '%a %n' $R $R/config/server.env $R/.demx-install-info $R/bin/start.sh $R/logs $R/data