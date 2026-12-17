#!/usr/bin/env bash
# M1 Agent 重启不重复注册验证：记录重启前 agent 记录/样本，重启 Agent（保留 state/conf），
# 等待自动重注册与上报，核对 AGENT_NODE/HOST 仍只有一条、agentId 不变、样本继续增长。
set -u
BASE=http://127.0.0.1:18080
OUTDIR=/home/demxdev/southgrid-dem/evidence/M1
cd "$OUTDIR" || exit 1
QUERY='import json,sys,urllib.request
B="http://127.0.0.1:18080"
def g(p): return json.load(urllib.request.urlopen(B+p,timeout=30))
a=g("/api/agents")["items"]; h=g("/api/hosts")["items"]
b=g("/api/ingest-batches?limit=500")["items"]
res={"agentCount":len(a),"agentId":a[0]["agentId"] if a else None,"hostId":a[0].get("hostId") if a else None,
 "hostCount":len(h),"batchCount":len(b),"lastBatchId":b[0]["batchId"] if b else None,
 "lastBatchAt":b[0]["receivedAt"] if b else None,"lastSampleAt":g("/api/samples?resourceType=HOST&limit=1")["items"][0]["receivedAt"] if a else None}
print(json.dumps(res,ensure_ascii=False))'
echo "=== before agent restart ==="
python3 -c "$QUERY" | tee "$OUTDIR/13_agent_restart_before.json"
PID_BEFORE=$(cat /home/demxdev/demx-agent/run/agent.pid)
echo "agent pid before=$PID_BEFORE"
grep -E '^agent.id=|^agent.hostId=' /home/demxdev/demx-agent/data/state.properties | tee "$OUTDIR/13_agent_state_before.txt"
/home/demxdev/demx-agent/bin/stop.sh
sleep 2
/home/demxdev/demx-agent/bin/start.sh
sleep 24
echo "=== after agent restart ==="
python3 -c "$QUERY" | tee "$OUTDIR/13_agent_restart_after.json"
echo "agent pid after=$(cat /home/demxdev/demx-agent/run/agent.pid)"
grep -E '^agent.id=|^agent.hostId=' /home/demxdev/demx-agent/data/state.properties | tee "$OUTDIR/13_agent_state_after.txt"
echo "=== latest agent log: restart + registration ==="
grep -E 'starting|Registered|Config applied|Report accepted' /home/demxdev/demx-agent/logs/agent.log | tail -8 | tee "$OUTDIR/13_agent_restart_log.txt"
echo "=== check ==="
python3 - "$OUTDIR" <<'PY'
import json,sys
d=sys.argv[1]
b=json.load(open(d+"/13_agent_restart_before.json")); a=json.load(open(d+"/13_agent_restart_after.json"))
checks=[("AGENT_NODE still exactly 1 after agent restart", a["agentCount"]==1 and b["agentCount"]==1),
        ("agentId unchanged after agent restart (no duplicate registration)", a["agentId"]==b["agentId"]),
        ("HOST still exactly 1", a["hostCount"]==1),
        ("samples continue arriving after agent restart", a["lastBatchAt"]!=b["lastBatchAt"]),
        ("batch count grew", a["batchCount"]>b["batchCount"])]
ok=True
for n,c in checks:
    print(("PASS " if c else "FAIL ")+n); ok = ok and c
json.dump({"passed":sum(1 for _,c in checks if c),"total":len(checks),"results":[{"name":n,"pass":c} for n,c in checks],"before":b,"after":a},open(d+"/13_agent_restart.json","w"),ensure_ascii=False,indent=2)
sys.exit(0 if ok else 1)
PY
