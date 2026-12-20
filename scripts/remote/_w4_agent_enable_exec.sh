set -euo pipefail
A=/home/demxdev/w4-fresh/agent/conf/agent.properties
python3 - <<'PY'
p='/home/demxdev/w4-fresh/agent/conf/agent.properties'
lines=open(p,encoding='utf-8').read().splitlines()
out=[]
for l in lines:
    if l.startswith('agent.exec.allowScripts='): continue
    if l.startswith('agent.exec.cwd.roots='): continue
    out.append(l)
out.append('agent.exec.allowScripts=true')
out.append('agent.exec.cwd.roots=/home/demxdev/w4-fresh/agent/data')
open(p,'w',encoding='utf-8').write('\n'.join(out)+'\n')
import os; os.chmod(p,0o600)
PY
bash /home/demxdev/w4-fresh/agent/bin/stop.sh || true
bash /home/demxdev/w4-fresh/agent/bin/start.sh
sleep 8
grep -E 'DEMX agent starting|Registered|Config applied|ERROR' /home/demxdev/w4-fresh/agent/logs/agent.log | tail -4 | cut -c1-240
echo AGENT_RESTARTED_FOR_EXEC_E2E