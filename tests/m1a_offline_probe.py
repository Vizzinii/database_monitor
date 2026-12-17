#!/usr/bin/env python3
"""M1a 探针离线路径：将 Agent 心跳回拨超过 mf_invalid_time=180s（不等待 180s），
验证 POST /api/probes 立即返回 AGENT_OFFLINE；随后心跳恢复在线。
用法：python3 m1a_offline_probe.py <base> <agent_id> <meta_user> <meta_password>
"""
import json
import subprocess
import sys
import urllib.request
import urllib.error

BASE = sys.argv[1]
AGENT_ID = sys.argv[2]
META_USER = sys.argv[3]
META_PASSWORD = sys.argv[4]
OUT = sys.argv[5] if len(sys.argv) > 5 else "/tmp/m1a_offline.json"
results = []


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:600]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:300] if detail else ""))


def call(method, path, body=None, headers=None, timeout=20):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = {"Accept": "application/json"}
    if data:
        h["Content-Type"] = "application/json"
    if headers:
        h.update(headers)
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode("utf-8", "replace"))


def disql(sql):
    p = subprocess.run(["/dm/dmdbms/bin/disql", "%s/%s@127.0.0.1:5237" % (META_USER, META_PASSWORD)],
                       input=sql + "\nexit;\n", capture_output=True, text=True, timeout=60)
    return p.stdout + p.stderr


def main():
    # 记录当前心跳，回拨 300s（>180s）
    out = disql("UPDATE AGENT_NODE SET LAST_HEARTBEAT_AT = DATEADD(MINUTE, -5, CURRENT_TIMESTAMP) WHERE AGENT_ID='%s';"
                "UPDATE HOST SET LAST_HEARTBEAT_AT = DATEADD(MINUTE, -5, CURRENT_TIMESTAMP) WHERE AGENT_ID='%s';"
                "COMMIT;" % (AGENT_ID, AGENT_ID))
    check("offline setup: backdated last_heartbeat_at by 5min in DB",
          "成功完成" in out or "影响行数" in out or "affected" in out.lower(),
          "disql out tail: " + out.strip()[-160:].replace("\n", " "))
    st, agents = call("GET", "/api/agents")
    a = [x for x in agents.get("items", []) if x.get("agentId") == AGENT_ID]
    check("GET /api/agents shows heartbeatAgeSec > 180s", bool(a) and a[0].get("heartbeatAgeSec", 0) > 180,
          "heartbeatAgeSec=%s" % (a[0].get("heartbeatAgeSec") if a else None))
    st, pb = call("POST", "/api/probes", {"agentId": AGENT_ID, "host": "127.0.0.1", "port": 5238,
                                          "username": "SYSDBA", "password": "x", "waitMs": 5000, "timeoutMs": 2000})
    check("POST /api/probes with offline agent -> AGENT_OFFLINE immediately (no 12s wait)",
          st == 200 and pb.get("status") == "AGENT_OFFLINE" and pb.get("success") is False
          and "心跳" in (pb.get("message") or ""), "HTTP %s %s" % (st, pb))
    st, hb = call("POST", "/agent/heartbeat", {"status": "ONLINE", "version": "0.0.0-m1a"},
                  {"X-Agent-Id": AGENT_ID, "X-Agent-Key": sys.argv[6] if len(sys.argv) > 6 else ""})
    # agent key from arg6 optional; fall back: heartbeat needs key, so caller must pass it
    check("heartbeat after offline -> 200 ONLINE", st == 200, "HTTP %s %s" % (st, hb))
    st, agents = call("GET", "/api/agents")
    a = [x for x in agents.get("items", []) if x.get("agentId") == AGENT_ID]
    check("GET /api/agents back to ONLINE with fresh heartbeat", bool(a) and a[0].get("status") == "ONLINE"
          and a[0].get("heartbeatAgeSec", 999) < 10, "%s" % (a[0].get("status") if a else None))
    passed = sum(1 for r in results if r["pass"])
    with open(OUT, "w") as f:
        json.dump({"total": len(results), "passed": passed, "failed": len(results) - passed, "results": results}, f,
                  ensure_ascii=False, indent=2)
    print("SUMMARY: %d/%d passed" % (passed, len(results)))
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
