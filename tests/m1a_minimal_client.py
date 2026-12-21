#!/usr/bin/env python3
"""W0-B M1a 最小客户端闸门（curl/最小脚本充当 Agent 客户端）。

覆盖：register → heartbeat → report → SELECT 见样本；重复 batch_id 不重复入库；错误密钥被拒；
W4.1 时间窗：300s 前样本接收并记 LATE，超过 7 天补传时限拒绝（隔离统计），未来时钟仍拒绝；
config 拉取/unchanged；probe 领取→结果回传（成功）→超时→离线。
用法：python3 m1a_minimal_client.py <base_url> <enroll_key> <agent_key> <out_json>
"""
import json
import sys
import time
import urllib.request
import urllib.error
from datetime import datetime, timedelta, timezone

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:18080"
ENROLL_KEY = sys.argv[2]
AGENT_KEY = sys.argv[3]
OUT = sys.argv[4] if len(sys.argv) > 4 else "/tmp/m1a_result.json"
TZ = timezone(timedelta(hours=8))

results = []
meta = {"agentId": None, "hostId": None}


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:600]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:300] if detail else ""))
    return bool(cond)


def now_iso(delta_sec=0):
    return (datetime.now(TZ) + timedelta(seconds=delta_sec)).isoformat(timespec="milliseconds")


def call(method, path, body=None, headers=None, timeout=30):
    url = BASE + path
    data = None
    h = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        h["Content-Type"] = "application/json"
    if headers:
        h.update(headers)
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            try:
                return resp.status, json.loads(raw) if raw else None
            except ValueError:
                return resp.status, raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw


def agent_headers(agent_id=None, key=None):
    h = {"X-Agent-Key": key or AGENT_KEY}
    if agent_id:
        h["X-Agent-Id"] = agent_id
    return h


def main():
    # 1. register (enroll key required for the first registration)
    reg_headers = agent_headers()
    reg_headers["X-Agent-Enroll-Key"] = ENROLL_KEY
    st, body = call("POST", "/agent/register", {
        "hostname": "m1a-minimal-client",
        "os": "Linux", "osVersion": "Kylin V10 SP3", "arch": "amd64",
        "ipList": ["127.0.0.1"], "cpuCores": 2, "memTotalMb": 2908, "diskTotalMb": 36864,
        "version": "0.0.0-m1a", "capabilities": ["host", "probe"],
        "installTime": now_iso()
    }, reg_headers)
    ok = check("1. register with enroll key -> 200 + agentId", st == 200 and isinstance(body, dict) and body.get("agentId"), "HTTP %s %s" % (st, body))
    agent_id = body.get("agentId") if isinstance(body, dict) else None
    host_id = body.get("hostId") if isinstance(body, dict) else None
    if not ok:
        finish()
    meta["agentId"] = agent_id
    meta["hostId"] = host_id
    print("agentId=%s hostId=%s configVersion=%s" % (agent_id, host_id, body.get("configVersion")))

    # 1b. register again with same key and saved agentId -> same agentId, no new row
    st, body2 = call("POST", "/agent/register", {
        "agentId": agent_id, "hostname": "m1a-minimal-client", "os": "Linux",
        "ipList": ["127.0.0.1"], "version": "0.0.0-m1a", "capabilities": ["host", "probe"]
    }, agent_headers())
    check("1b. re-register (idempotent) returns same agentId", st == 200 and body2.get("agentId") == agent_id,
          "HTTP %s agentId=%s" % (st, body2.get("agentId") if isinstance(body2, dict) else body2))
    # 1c. wrong enroll key for a brand-new agent key -> 403
    st, body3 = call("POST", "/agent/register", {
        "hostname": "bad-enroll", "os": "Linux", "ipList": ["127.0.0.2"], "version": "0.0.0"
    }, agent_headers(key="another-agent-key-0123456789abcdef"))
    check("1c. register with missing/wrong enroll key -> 403 ENROLL_DENIED", st == 403 and body3.get("code") == "ENROLL_DENIED",
          "HTTP %s %s" % (st, body3))

    # 2. heartbeat
    st, hb = call("POST", "/agent/heartbeat", {"status": "ONLINE", "version": "0.0.0-m1a"}, agent_headers(agent_id))
    check("2. heartbeat -> 200 + configVersion", st == 200 and "configVersion" in (hb or {}), "HTTP %s %s" % (st, hb))
    cv = hb.get("configVersion")

    # 3. config: initial full, then unchanged with same version, then full after change
    st, cfg = call("GET", "/agent/config", headers=agent_headers(agent_id))
    check("3. GET /agent/config (no version) -> full config", st == 200 and cfg.get("unchanged") is False and "host" in cfg and "databases" in cfg,
          "HTTP %s configVersion=%s host=%s dbs=%s" % (st, cfg.get("configVersion") if isinstance(cfg, dict) else None,
                                                    bool(cfg.get("host")) if isinstance(cfg, dict) else None,
                                                    len(cfg.get("databases", [])) if isinstance(cfg, dict) else None))
    st, cfg2 = call("GET", "/agent/config?version=%s" % cfg.get("configVersion"), headers=agent_headers(agent_id))
    check("3b. GET /agent/config?version=<current> -> unchanged=true", st == 200 and cfg2.get("unchanged") is True, "HTTP %s %s" % (st, cfg2))
    # change host frequency 60 -> 45 then check version bump + config reflects it
    st, up = call("PUT", "/api/collect-config", {"scopeType": "HOST", "scopeId": host_id, "configKey": "gather_mf_stat_freq", "configValue": 45})
    check("3c. PUT /api/collect-config (HOST freq 60->45) bumps configVersion", st == 200 and up.get("configVersion", 0) > cv,
          "HTTP %s %s" % (st, up))
    st, cfg3 = call("GET", "/agent/config?version=%s" % cv, headers=agent_headers(agent_id))
    check("3d. config with stale version -> unchanged=false + new freq=45",
          st == 200 and cfg3.get("unchanged") is False and cfg3.get("host", {}).get("frequencies", {}).get("gather_mf_stat_freq") == 45,
          "HTTP %s host.frequencies=%s" % (st, cfg3.get("host", {}).get("frequencies") if isinstance(cfg3, dict) else None))
    # restore 60 for later default evidence
    st, up0 = call("PUT", "/api/collect-config", {"scopeType": "HOST", "scopeId": host_id, "configKey": "gather_mf_stat_freq", "configValue": 60})
    cv = up0.get("configVersion", cv)

    # 4. report one test metric (host CPU) -> accepted
    batch1 = "m1a-batch-1-" + str(int(time.time()))
    report1 = {
        "batchId": batch1, "collectedAt": now_iso(), "configVersion": cv,
        "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                     "metric": "host.cpu.usage_percent", "value": 12.34, "unit": "%", "status": "OK"}]
    }
    st, rep = call("POST", "/agent/report", report1, agent_headers(agent_id))
    check("4. report 1 sample -> 200 ACCEPTED", st == 200 and rep.get("status") == "ACCEPTED" and rep.get("sampleCount") == 1,
          "HTTP %s %s" % (st, rep))
    st, samples = call("GET", "/api/samples?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&limit=5" % host_id)
    ok = st == 200 and samples.get("total", 0) >= 1 and any(abs(x.get("value", 0) - 12.34) < 1e-9 for x in samples.get("items", []))
    check("4b. GET /api/samples sees the reported sample (value 12.34)", ok, "HTTP %s total=%s" % (st, samples.get("total") if isinstance(samples, dict) else samples))

    # 5. duplicate batch_id -> DUPLICATE, no new sample
    st, dup = call("POST", "/agent/report", report1, agent_headers(agent_id))
    check("5. duplicate batch_id -> 200 DUPLICATE", st == 200 and dup.get("duplicate") is True and dup.get("status") == "DUPLICATE",
          "HTTP %s %s" % (st, dup))
    st, samples_after = call("GET", "/api/samples?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&limit=10" % host_id)
    check("5b. duplicate did not add samples", samples_after.get("total") == samples.get("total"),
          "before=%s after=%s" % (samples.get("total"), samples_after.get("total")))

    # 6. wrong key -> 401
    st, bad = call("POST", "/agent/report", report1, agent_headers(agent_id, key="wrong-key-0123456789abcdef"))
    check("6. report with wrong X-Agent-Key -> 401 UNAUTHORIZED", st == 401 and bad.get("code") == "UNAUTHORIZED", "HTTP %s %s" % (st, bad))

    # 7. W4.1：300s 前超过 180s 时钟偏差，但仍在 7 天补传窗口内 -> 200 ACCEPTED，LATE_FLAG=1 / INGEST_MODE=LATE
    late_batch = "m1a-late-" + str(int(time.time()))
    late = {
        "batchId": late_batch, "collectedAt": now_iso(-300), "configVersion": cv,
        "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                     "metric": "host.memory.usage_percent", "value": 33.0, "unit": "%", "status": "OK"}]
    }
    st, late_ack = call("POST", "/agent/report", late, agent_headers(agent_id))
    check("7. collectedAt 300s old (replay window) -> 200 ACCEPTED LATE, LATE_FLAG=1",
          st == 200 and late_ack.get("status") == "ACCEPTED" and late_ack.get("late") is True
          and late_ack.get("lateFlag") == 1 and late_ack.get("ingestMode") == "LATE",
          "HTTP %s %s" % (st, late_ack))
    st, batches = call("GET", "/api/ingest-batches?limit=10")
    found = [b for b in batches.get("items", []) if b.get("batchId") == late_batch]
    check("7b. late batch recorded as ACCEPTED/LATE (LATE_FLAG=1, INGEST_MODE=LATE)",
          bool(found) and found[0].get("status") == "ACCEPTED" and found[0].get("late") is True
          and found[0].get("lateFlag") == 1 and found[0].get("ingestMode") == "LATE", "%s" % (found[:1]))
    st, mem = call("GET", "/api/samples?resourceType=HOST&resourceId=%s&metric=host.memory.usage_percent&limit=5" % host_id)
    mem_items = mem.get("items", []) if isinstance(mem, dict) else []
    check("7c. late batch stored its sample with LATE_FLAG=1",
          mem.get("total") == 1 and len(mem_items) == 1 and mem_items[0].get("lateFlag") == 1,
          "total=%s items=%s" % (mem.get("total"), mem_items[:1]))

    # 7d/e. 真正超期：超过 7 天补传时限 1 小时 -> 400；现行实现返回 TIME_TOO_OLD / REJECTED_TOO_OLD。
    old_batch = "m1a-too-old-" + str(int(time.time()))
    old = {
        "batchId": old_batch, "collectedAt": now_iso(-(604800 + 3600)), "configVersion": cv,
        "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                     "metric": "host.memory.usage_percent", "value": 34.0, "unit": "%", "status": "OK"}]
    }
    st, too_old = call("POST", "/agent/report", old, agent_headers(agent_id))
    check("7d. collectedAt beyond the 7-day replay window (-608400s) -> 400 TIME_TOO_OLD",
          st == 400 and too_old.get("code") == "TIME_TOO_OLD", "HTTP %s %s" % (st, too_old))
    st, old_batches = call("GET", "/api/ingest-batches?limit=10")
    found = [b for b in old_batches.get("items", []) if b.get("batchId") == old_batch]
    check("7e. too-old batch recorded in INGEST_BATCH as REJECTED_TOO_OLD (isolated stat)",
          bool(found) and found[0].get("status") == "REJECTED_TOO_OLD", "%s" % (found[:1]))
    st, old_samples = call("GET", "/api/samples?batchId=%s" % old_batch)
    check("7f. too-old rejected batch produced no samples", old_samples.get("total") == 0,
          "total=%s" % old_samples.get("total"))

    # 7g/h. 未来时钟仍严格拒绝：超前 3600s > max-clock-skew-sec=180。
    future_batch = "m1a-future-" + str(int(time.time()))
    future = {
        "batchId": future_batch, "collectedAt": now_iso(3600), "configVersion": cv,
        "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                     "metric": "host.memory.usage_percent", "value": 35.0, "unit": "%", "status": "OK"}]
    }
    st, future_ack = call("POST", "/agent/report", future, agent_headers(agent_id))
    check("7g. future clock skew (+3600s) -> 400 TIME_OUT_OF_WINDOW",
          st == 400 and future_ack.get("code") == "TIME_OUT_OF_WINDOW", "HTTP %s %s" % (st, future_ack))
    st, future_batches = call("GET", "/api/ingest-batches?limit=10")
    found = [b for b in future_batches.get("items", []) if b.get("batchId") == future_batch]
    check("7h. future batch recorded as REJECTED_TIME, no samples",
          bool(found) and found[0].get("status") == "REJECTED_TIME"
          and call("GET", "/api/samples?batchId=%s" % future_batch)[1].get("total") == 0,
          "%s" % (found[:1]))

    # 8. error sample: value must be null; value 0 must be rejected (failure cannot become 0)
    st, b = call("POST", "/agent/report", {
        "batchId": "m1a-errorzero-" + str(int(time.time())), "collectedAt": now_iso(), "configVersion": cv,
        "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                     "metric": "host.cpu.usage_percent", "value": 0, "unit": "%", "status": "ERROR", "error": "x"}]
    }, agent_headers(agent_id))
    check("8. ERROR sample with value=0 is rejected (failure must not become 0)", st == 400 and b.get("code") == "INVALID_BATCH", "HTTP %s %s" % (st, b))

    # 9. probe: agent claims -> returns connection-test fields only -> posts result -> API sees SUCCESS
    probe_body = {"agentId": agent_id, "host": "127.0.0.1", "port": 5238, "username": "SYSDBA",
                  "password": "example-db-password", "instanceName": "EXAMSVR", "waitMs": 8000, "timeoutMs": 3000}
    import threading
    probe_resp = {}

    def call_probe():
        probe_resp["st"], probe_resp["body"] = call("POST", "/api/probes", probe_body, timeout=30)

    t = threading.Thread(target=call_probe)
    t.start()
    claimed = []
    for _ in range(90):
        st, pr = call("GET", "/agent/probes", headers=agent_headers(agent_id))
        if st == 200 and pr.get("probes"):
            claimed = pr["probes"]
            break
        time.sleep(0.1)
    p0 = claimed[0] if claimed else {}
    allowed = {"probeId", "dbInstanceId", "host", "port", "username", "passwordAlg", "passwordCipher", "instanceName",
               "connectParams", "timeoutMs", "expiresAt"}
    check("9. probe claim: GET /agent/probes returns exactly one connection-test task",
          len(claimed) == 1 and set(p0.keys()) <= allowed, "got=%s" % (list(p0.keys()) if p0 else claimed))
    check("9b. probe task carries no script/command/SQL fields", not any(k in p0 for k in ("script", "command", "sql", "commands")),
          "keys=%s" % (list(p0.keys()),))
    if p0:
        st, rr = call("POST", "/agent/probes/result", {"probeId": p0["probeId"], "success": True,
                                                       "message": "连接成功(最小客户端模拟)", "latencyMs": 5,
                                                       "finishedAt": now_iso()}, agent_headers(agent_id))
        check("9c. POST /agent/probes/result -> DONE", st == 200 and rr.get("status") == "DONE", "HTTP %s %s" % (st, rr))
        st, rr2 = call("POST", "/agent/probes/result", {"probeId": p0["probeId"], "success": True, "message": "dup",
                                                        "latencyMs": 5}, agent_headers(agent_id))
        check("9d. duplicate same probe result -> idempotent 200", st == 200, "HTTP %s %s" % (st, rr2))
        st, rr3 = call("POST", "/agent/probes/result", {"probeId": p0["probeId"], "success": False, "message": "diff"},
                       agent_headers(agent_id))
        check("9e. conflicting probe result -> 409 PROBE_ALREADY_DONE", st == 409 and rr3.get("code") == "PROBE_ALREADY_DONE",
              "HTTP %s %s" % (st, rr3))
    t.join(timeout=20)
    st, pb = probe_resp.get("st"), probe_resp.get("body")
    check("9f. synchronous POST /api/probes returned SUCCESS with agent message",
          st == 200 and pb.get("status") == "SUCCESS" and pb.get("success") is True, "HTTP %s %s" % (st, pb))

    # 10. probe timeout path: no one claims -> TIMEOUT after waitMs
    st, pb2 = call("POST", "/api/probes", {"agentId": agent_id, "host": "127.0.0.1", "port": 5238,
                                           "username": "SYSDBA", "password": "x", "waitMs": 1500, "timeoutMs": 1000})
    check("10. probe with no claim -> TIMEOUT (不可达)", st == 200 and pb2.get("status") == "TIMEOUT" and pb2.get("success") is False,
          "HTTP %s %s" % (st, pb2))
    st, pbd = call("GET", "/api/probes/%s" % pb2.get("probeId"))
    check("10b. probe timeout persisted as TIMEOUT", st == 200 and pbd.get("status") == "TIMEOUT", "HTTP %s status=%s" % (st, pbd.get("status")))

    # 11. probe unknown id -> 404
    st, nf = call("POST", "/agent/probes/result", {"probeId": "no-such-probe", "success": True, "message": "x"}, agent_headers(agent_id))
    check("11. unknown probeId -> 404", st == 404, "HTTP %s %s" % (st, nf))

    finish()


def finish():
    passed = sum(1 for r in results if r["pass"])
    failed = [r for r in results if not r["pass"]]
    summary = {"total": len(results), "passed": passed, "failed": len(failed), "results": results,
               "agentId": meta["agentId"], "hostId": meta["hostId"], "finishedAt": now_iso()}
    with open(OUT, "w") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    print("SUMMARY: %d/%d passed" % (passed, len(results)))
    sys.exit(0 if not failed else 1)


if __name__ == "__main__":
    main()
