set -euo pipefail
R=/home/demxdev/w4-fresh
export DEMX_HOME=$R
bash $R/agent/bin/stop.sh || true
bash $R/bin/stop.sh || true
cp /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar $R/app/southgrid-dem-server.jar
cp /home/demxdev/w4-lead/artifacts/demx-agent.jar $R/agent/demx-agent.jar
bash $R/bin/start.sh
echo '--- migration log'; grep -E 'Applied migration V0(17|20)|Schema migration check|schema tables|ERROR|Exception' $R/logs/server.out | tail -12
bash $R/agent/bin/start.sh
sleep 8
grep -E 'DEMX agent starting|Registered|Config applied|ERROR' $R/agent/logs/agent.log | tail -5 | cut -c1-260
curl -sS http://127.0.0.1:18087/api/health; echo