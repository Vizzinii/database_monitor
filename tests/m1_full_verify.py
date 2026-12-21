#!/usr/bin/env python3
"""W0-B 阶段一 M1 全链路联调脚本（真实自研 Agent 运行中）。

模式：
  setup           确认真实 Agent 已注册，创建 EXAMDB 监控对象（若不存在）
  wait-samples    轮询等待 主机 + 数据库 全部核心指标出现真实样本
  freq-before     记录改频率前 db.stat 样本时间
  freq-change     调 DB stat 频率 60→30，并验证 configVersion 递增
  freq-after      等待并验证改后样本间隔约 30s
  negative        重复 batch_id / W4.1 时间窗（300s 迟到接收、超 7 天拒绝、未来拒绝）/ 错误密钥
  probe-success   经真实 Agent 的 JDBC 代理探针（成功）
  probe-fail      经真实 Agent 的代理探针（错误口令、错误端口）
  probe-offline   离线（心跳过期）→ AGENT_OFFLINE
  probe-timeout   在线但 Agent 不领取 → TIMEOUT
  list            打印当前 agents/hosts/db-instances 摘要

用法：python3 m1_full_verify.py <base_url> <mode> <out_json> [--agent-key=..] [--db-password=..] [--host-id=..] [--db-id=..]
"""
import json
import sys
import time
import urllib.request
import urllib.error
from datetime import datetime, timedelta, timezone

BASE = sys.argv[1]
MODE = sys.argv[2]
OUT = sys.argv[3]
OPTS = {}
for a in sys.argv[4:]:
    if a.startswith("--") and "=" in a:
        k, v = a[2:].split("=", 1)
        OPTS[k] = v
TZ = timezone(timedelta(hours=8))
AGENT_KEY = OPTS.get("agent-key", "")
DB_PASSWORD = OPTS.get("db-password", "")
results = []
state = {}


def now_iso(delta_sec=0):
    return (datetime.now(TZ) + timedelta(seconds=delta_sec)).isoformat(timespec="milliseconds")


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:1200]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if detail else ""))
    return bool(cond)


def call(method, path, body=None, headers=None, timeout=30):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = {"Accept": "application/json"}
    if data is not None:
        h["Content-Type"] = "application/json"
    if headers:
        h.update(headers)
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw


def agents():
    return call("GET", "/api/agents")[1].get("items", [])


def hosts():
    return call("GET", "/api/hosts")[1].get("items", [])


def dbs():
    return call("GET", "/api/db-instances")[1].get("items", [])


def finish():
    passed = sum(1 for r in results if r["pass"])
    summary = {"mode": MODE, "total": len(results), "passed": passed, "failed": len(results) - passed,
               "results": results, "state": state, "finishedAt": now_iso()}
    with open(OUT, "w") as f:
        json.dump(summary, f, ensure_ascii=False, indent=2)
    print("SUMMARY[%s]: %d/%d passed" % (MODE, passed, len(results)))
    sys.exit(0 if passed == len(results) else 1)


def main():
    global DB_PASSWORD
    if MODE == "list":
        print(json.dumps({"agents": agents(), "hosts": hosts(), "dbs": dbs()}, ensure_ascii=False, indent=2))
        finish()

    if MODE == "setup":
        ag = agents()
        state["agentCount"] = len(ag)
        check("exactly one AGENT_NODE record for the real agent", len(ag) == 1,
              "count=%d ids=%s" % (len(ag), [a.get("agentId") for a in ag]))
        a = ag[0] if ag else {}
        state["agentId"] = a.get("agentId")
        state["hostId"] = a.get("hostId")
        check("agent status ONLINE and key masked (never plaintext)",
              a.get("status") == "ONLINE" and "****" in (a.get("agentKeyMasked") or ""), "status=%s masked=%s" % (a.get("status"), a.get("agentKeyMasked")))
        hs = hosts()
        h = hs[0] if hs else {}
        state["host"] = h
        check("HOST auto-created with inner/outer IP auto-filled from registration",
              len(hs) == 1 and h.get("innerIp") and h.get("outerIp") and h.get("ipList"),
              "hostId=%s innerIp=%s outerIp=%s ipList=%s" % (h.get("id"), h.get("innerIp"), h.get("outerIp"), h.get("ipList")))
        ds = dbs()
        state["dbInstancesBefore"] = len(ds)
        target = None
        for d in ds:
            if d.get("name") == "EXAMDB":
                target = d
                break
        if target is None:
            st, created = call("POST", "/api/db-instances", {
                "hostId": h.get("id"), "name": "EXAMDB", "dbType": "DM8", "port": 5238,
                "instanceName": "EXAMSVR", "serviceName": "", "siteType": "DB",
                "username": "SYSDBA", "password": DB_PASSWORD, "connectParams": "",
                "monitorMode": "agent", "enabled": True, "description": "W0-B EXAMDB（阶段一联调）"
            })
            check("POST /api/db-instances EXAMDB -> 201", st == 201 and created.get("id"), "HTTP %s %s" % (st, created))
            target = created if isinstance(created, dict) else {}
        else:
            check("EXAMDB db-instance already exists", True, "id=%s" % target.get("id"))
        state["dbId"] = target.get("id")
        state["db"] = {k: target.get(k) for k in ("id", "name", "host", "port", "instanceName", "status", "username",
                                                  "hasPassword", "frequencies", "lastSuccessAt") if k in target}
        check("db-instance response never returns password; hasPassword=true; username present",
              target.get("hasPassword") is True and target.get("username") == "SYSDBA"
              and all("password" not in (k.lower().replace("has", "")) or k == "hasPassword" for k in target.keys()),
              "keys=%s" % sorted(target.keys()))
        expected_freqs = {"gather_db_info_freq": 60, "gather_db_stat_freq": 60,
                          "gather_db_tablespace_freq": 600, "gather_db_arch_freq": 60,
                          "gather_db_memory_freq": 60, "gather_db_redo_freq": 60,
                          "gather_db_trx_freq": 60}
        check("db-instance created with current default frequencies (all 7 DB families)",
              target.get("frequencies") == expected_freqs, str(target.get("frequencies")))
        # don't expose the password anywhere in evidence
        state.pop("db-password", None)
        finish()

    if MODE == "wait-samples":
        db_id = int(OPTS.get("db-id", "0"))
        host_id = int(OPTS.get("host-id", "0"))
        expected_host_numeric = [
            "host.cpu.usage_percent", "host.memory.usage_percent", "host.swap.usage_percent",
            "host.disk.usage_percent", "host.load.1m", "host.load.5m", "host.load.15m",
            "host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps", "host.disk.write_kbps",
            "host.uptime_seconds"]
        expected_host_text = []
        expected_db_numeric = [
            "db.instance.open", "db.instance.mode", "db.instance.version", "db.uptime_seconds",
            "db.license.days_remaining", "db.sessions.total", "db.sessions.active", "db.tps", "db.qps",
            "db.locks.total", "db.trx.wait_count", "db.tablespace.usage_percent",
            "db.tablespace.max_usage_percent", "db.tablespace.total_mb", "db.tablespace.used_mb",
            "db.tablespace.free_mb", "db.tablespace.count", "db.archive.mode", "db.archive.enabled",
            "db.archived_log.count"]
        deadline = time.time() + int(OPTS.get("wait-sec", "150"))
        latest = {}
        while time.time() < deadline:
            st, hres = call("GET", "/api/samples?resourceType=HOST&resourceId=%d&limit=200" % host_id)
            st2, dres = call("GET", "/api/samples?resourceType=DB&resourceId=%d&limit=300" % db_id)
            latest = {"host": hres.get("items", []) if isinstance(hres, dict) else [],
                      "db": dres.get("items", []) if isinstance(dres, dict) else []}
            seen = set((s["metric"], s["status"]) for s in latest["host"] + latest["db"])
            need_ok = expected_host_numeric + expected_db_numeric
            ok_set = set(m for m, _ in seen if _ == "OK")
            if all(m in ok_set for m in need_ok):
                break
            time.sleep(3)
        def first_ok(items, metric):
            for s in items:
                if s.get("metric") == metric and s.get("status") == "OK":
                    return s
            return None
        host_ok = {}
        for m in expected_host_numeric:
            s = first_ok(latest["host"], m)
            host_ok[m] = s
            check("HOST metric OK: " + m, s is not None and (s.get("value") is not None or s.get("valueText") is not None),
                  "value=%s %s collectedAt=%s" % (s.get("value") if s else None, s.get("unit") if s else "", s.get("collectedAt") if s else ""))
        db_ok = {}
        for m in expected_db_numeric:
            s = first_ok(latest["db"], m)
            db_ok[m] = s
            check("DB metric OK: " + m, s is not None and (s.get("value") is not None or s.get("valueText") is not None),
                  "value=%s valueText=%s %s collectedAt=%s" % (s.get("value") if s else None, s.get("valueText") if s else None,
                                                             s.get("unit") if s else "", s.get("collectedAt") if s else ""))
        state["hostSamples"] = {k: (v.get("value") if v else None) for k, v in host_ok.items()}
        state["dbSamples"] = {k: (v.get("value") if v else None) for k, v in db_ok.items()}
        state["dbSampleTimes"] = sorted(set(s["collectedAt"] for s in latest["db"] if s.get("family") == "db.stat"))
        state["dbSampleTimeMetric"] = {k: (v.get("collectedAt") if v else None) for k, v in db_ok.items()}
        # verify no ERROR samples for a healthy EXAMDB
        bad_host = [s for s in latest["host"] if s.get("status") == "ERROR"]
        bad_db = [s for s in latest["db"] if s.get("status") == "ERROR"]
        check("no ERROR samples for healthy host/EXAMDB", not bad_host and not bad_db,
              "hostErrors=%d dbErrors=%d sampleErr=%s" % (len(bad_host), len(bad_db), (bad_host + bad_db)[:2]))
        st, health = call("GET", "/api/collect-health")
        state["health"] = health.get("items", []) if isinstance(health, dict) else health
        st, d = call("GET", "/api/db-instances/%d" % db_id)
        state["dbAfter"] = {k: d.get(k) for k in ("status", "version", "lastSuccessAt", "lastError")} if isinstance(d, dict) else d
        check("DB instance status became ONLINE with version and lastSuccessAt (from real samples)",
              d.get("status") == "ONLINE" and d.get("version") and d.get("lastSuccessAt"), "%s" % state["dbAfter"])
        finish()

    if MODE == "freq-before":
        db_id = int(OPTS.get("db-id", "0"))
        st, res = call("GET", "/api/samples?resourceType=DB&resourceId=%d&metric=db.sessions.total&status=OK&limit=80" % db_id)
        times = sorted(s["collectedAt"] for s in res.get("items", []))
        gaps = []
        for i in range(1, len(times)):
            a = datetime.fromisoformat(times[i - 1])
            b = datetime.fromisoformat(times[i])
            gaps.append(round((b - a).total_seconds(), 2))
        check("before change: at least 2 db.stat samples at ~60s interval",
              len(times) >= 2 and any(55 <= g <= 65 for g in gaps), "times=%s gaps=%s" % (times, gaps))
        state["beforeTimes"] = times
        state["beforeGaps"] = gaps
        st, cfg = call("GET", "/api/collect-config?scopeType=DB&scopeId=%d" % db_id)
        state["configBefore"] = cfg
        finish()

    if MODE == "freq-change":
        db_id = int(OPTS.get("db-id", "0"))
        st, cfg = call("GET", "/api/collect-config?scopeType=DB&scopeId=%d" % db_id)
        before_version = cfg.get("configVersion")
        row = [x for x in cfg.get("items", []) if x.get("configKey") == "gather_db_stat_freq"]
        check("before change config has gather_db_stat_freq=60", bool(row) and row[0].get("configValue") == 60,
              "configVersion=%s rows=%s" % (before_version, row))
        st, up = call("PUT", "/api/collect-config", {"scopeType": "DB", "scopeId": db_id,
                                                    "configKey": "gather_db_stat_freq", "configValue": 30})
        state["changeVersion"] = up.get("configVersion") if isinstance(up, dict) else None
        state["changeAt"] = now_iso()
        check("PUT collect-config db.stat 60->30 -> 200, configVersion increments",
              st == 200 and up.get("configVersion", 0) == before_version + 1 and up.get("configValue") == 30,
              "HTTP %s before=%s after=%s" % (st, before_version, up))
        st, hb = call("POST", "/agent/heartbeat", {"status": "ONLINE"}, {})
        # unauthenticated heartbeat must fail: proves agent auth is enforced on heartbeat too
        check("heartbeat without agent key -> 401", st == 401, "HTTP %s" % st)
        finish()

    if MODE == "freq-after":
        db_id = int(OPTS.get("db-id", "0"))
        deadline = time.time() + int(OPTS.get("wait-sec", "130"))
        times = []
        gaps = []
        while time.time() < deadline:
            st, res = call("GET", "/api/samples?resourceType=DB&resourceId=%d&metric=db.tps&status=OK&limit=30" % db_id)
            times = sorted(s["collectedAt"] for s in res.get("items", []))
            gaps = []
            for i in range(1, len(times)):
                a = datetime.fromisoformat(times[i - 1])
                b = datetime.fromisoformat(times[i])
                gaps.append(round((b - a).total_seconds(), 2))
            if len([g for g in gaps if 25 <= g <= 35]) >= 2:
                break
            time.sleep(4)
        state["afterTimes"] = times
        state["afterGaps"] = gaps
        check("after change: at least 2 consecutive db.stat intervals ~30s", len([g for g in gaps if 25 <= g <= 35]) >= 2,
              "times=%s gaps=%s" % (times, gaps))
        st, cfg = call("GET", "/api/collect-config?scopeType=DB&scopeId=%d" % db_id)
        state["configAfter"] = cfg
        row = [x for x in cfg.get("items", []) if x.get("configKey") == "gather_db_stat_freq"]
        check("collect-config persisted gather_db_stat_freq=30 and new configVersion", bool(row) and row[0].get("configValue") == 30,
              "rows=%s configVersion=%s" % (row, cfg.get("configVersion")))
        # samples after change carry configVersion in their INGEST_BATCH rows
        st, batches = call("GET", "/api/ingest-batches?limit=60")
        state["recentBatches"] = [{"batchId": b["batchId"], "receivedAt": b["receivedAt"], "configVersion": b.get("configVersion"),
                                   "status": b["status"], "sampleCount": b["sampleCount"]} for b in batches.get("items", [])[:25]]
        finish()

    if MODE == "negative":
        a = agents()[0]
        host_id = a.get("hostId")
        aid = a.get("agentId")
        key = OPTS.get("agent-key", "")
        h = {"X-Agent-Id": aid, "X-Agent-Key": key}
        # pick latest accepted host.stat batch and replay it verbatim → DUPLICATE
        st, batches = call("GET", "/api/ingest-batches?limit=100")
        cand = [b for b in batches.get("items", []) if b.get("status") == "ACCEPTED" and b.get("sampleCount", 0) > 0]
        if not cand:
            check("need an accepted batch to replay", False)
            finish()
        b = cand[0]
        st, smp = call("GET", "/api/samples?batchId=%s&limit=1000" % b["batchId"])
        samples = []
        for s in smp.get("items", []):
            samples.append({"family": s["family"], "resourceType": s["resourceType"], "resourceId": s["resourceId"],
                            "metric": s["metric"], "value": s["value"], "valueText": s["valueText"],
                            "unit": s["unit"], "status": s["status"], "error": s["error"]})
        body = {"batchId": b["batchId"], "collectedAt": b["collectedAt"], "configVersion": b.get("configVersion"), "samples": samples}
        st_before, samples_before = call("GET", "/api/samples?limit=1000")
        st, dup = call("POST", "/agent/report", body, h)
        check("duplicate batch_id (verbatim replay of real batch) -> 200 DUPLICATE",
              st == 200 and dup.get("duplicate") is True and dup.get("status") == "DUPLICATE", "HTTP %s %s" % (st, dup))
        st, samples_after = call("GET", "/api/samples?limit=1000")
        check("duplicate did not add samples", samples_after.get("total") == samples_before.get("total"),
              "before=%s after=%s" % (samples_before.get("total"), samples_after.get("total")))
        st, batches2 = call("GET", "/api/ingest-batches?limit=100")
        same = [x for x in batches2.get("items", []) if x["batchId"] == b["batchId"]]
        check("INGEST_BATCH.duplicateCount incremented for duplicate batch", bool(same) and same[0].get("duplicateCount", 0) >= 1,
              "duplicateCount=%s" % (same[0].get("duplicateCount") if same else None))
        # W4.1：300s 前超过 180s 时钟偏差，但仍在 7 天补传窗口内 → 接收并记 LATE，不能按旧语义拒绝。
        late_id = "m1-late-" + str(int(time.time()))
        late = {"batchId": late_id, "collectedAt": now_iso(-300), "configVersion": 1,
                "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                             "metric": "host.cpu.usage_percent", "value": 1.23, "unit": "%", "status": "OK"}]}
        st, late_ack = call("POST", "/agent/report", late, h)
        check("collectedAt 300s old (replay window) -> 200 ACCEPTED LATE, LATE_FLAG=1",
              st == 200 and late_ack.get("status") == "ACCEPTED" and late_ack.get("late") is True
              and late_ack.get("lateFlag") == 1 and late_ack.get("ingestMode") == "LATE",
              "HTTP %s %s" % (st, late_ack))
        st, batches3 = call("GET", "/api/ingest-batches?limit=100")
        row = [x for x in batches3.get("items", []) if x["batchId"] == late_id]
        check("late batch persisted as ACCEPTED/LATE with LATE_FLAG=1",
              bool(row) and row[0].get("status") == "ACCEPTED" and row[0].get("late") is True
              and row[0].get("lateFlag") == 1 and row[0].get("ingestMode") == "LATE", "%s" % (row[:1],))
        st, smp2 = call("GET", "/api/samples?batchId=%s" % late_id)
        late_items = smp2.get("items", []) if isinstance(smp2, dict) else []
        check("late batch stored its sample with LATE_FLAG=1",
              smp2.get("total") == 1 and len(late_items) == 1 and late_items[0].get("lateFlag") == 1,
              "total=%s items=%s" % (smp2.get("total"), late_items[:1]))
        # 真正 TOO_OLD：7 天补传上限 + 1 小时缓冲 → 400；隔离状态按现行实现记 REJECTED_TOO_OLD。
        too_old_id = "m1-too-old-" + str(int(time.time()))
        too_old = {"batchId": too_old_id, "collectedAt": now_iso(-(604800 + 3600)), "configVersion": 1,
                   "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                                "metric": "host.cpu.usage_percent", "value": 1.24, "unit": "%", "status": "OK"}]}
        st, too_old_resp = call("POST", "/agent/report", too_old, h)
        check("collectedAt beyond the 7-day replay window (-608400s) -> 400 TIME_TOO_OLD",
              st == 400 and too_old_resp.get("code") == "TIME_TOO_OLD", "HTTP %s %s" % (st, too_old_resp))
        st, batches4 = call("GET", "/api/ingest-batches?limit=100")
        row = [x for x in batches4.get("items", []) if x["batchId"] == too_old_id]
        check("too-old batch isolated as INGEST_BATCH REJECTED_TOO_OLD",
              bool(row) and row[0].get("status") == "REJECTED_TOO_OLD", "%s" % (row[:1],))
        st, old_samples = call("GET", "/api/samples?batchId=%s" % too_old_id)
        check("too-old rejected batch has zero samples", old_samples.get("total") == 0, "total=%s" % old_samples.get("total"))
        # 未来时钟仍严格拒绝：超前 3600s 超过 max-clock-skew-sec=180。
        future_id = "m1-future-" + str(int(time.time()))
        future = {"batchId": future_id, "collectedAt": now_iso(3600), "configVersion": 1,
                  "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                               "metric": "host.cpu.usage_percent", "value": 1.25, "unit": "%", "status": "OK"}]}
        st, future_resp = call("POST", "/agent/report", future, h)
        check("future clock skew (+3600s) -> 400 TIME_OUT_OF_WINDOW",
              st == 400 and future_resp.get("code") == "TIME_OUT_OF_WINDOW", "HTTP %s %s" % (st, future_resp))
        st, batches5 = call("GET", "/api/ingest-batches?limit=100")
        row = [x for x in batches5.get("items", []) if x["batchId"] == future_id]
        check("future batch isolated as INGEST_BATCH REJECTED_TIME, no samples",
              bool(row) and row[0].get("status") == "REJECTED_TIME", "%s" % (row[:1],))
        st, future_samples = call("GET", "/api/samples?batchId=%s" % future_id)
        check("future rejected batch has zero samples", future_samples.get("total") == 0,
              "total=%s" % future_samples.get("total"))
        # wrong agent key → 401
        st, bad = call("POST", "/agent/report", body, {"X-Agent-Id": aid, "X-Agent-Key": "wrong-key-0123456789abcdef"})
        check("wrong X-Agent-Key -> 401 UNAUTHORIZED", st == 401 and bad.get("code") == "UNAUTHORIZED", "HTTP %s %s" % (st, bad))
        # unknown agent id → 401
        st, bad2 = call("POST", "/agent/heartbeat", {"status": "ONLINE"}, {"X-Agent-Id": "no-such-agent", "X-Agent-Key": key})
        check("unknown X-Agent-Id -> 401 UNAUTHORIZED", st == 401, "HTTP %s" % st)
        # unknown metric / wrong family → 400 INVALID_BATCH
        st, inv = call("POST", "/agent/report", {"batchId": "m1-invalid-" + str(int(time.time())), "collectedAt": now_iso(),
                                                 "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                                                              "metric": "host.no_such_metric", "value": 1, "unit": "", "status": "OK"}]}, h)
        check("unknown metric -> 400 INVALID_BATCH", st == 400 and inv.get("code") == "INVALID_BATCH", "HTTP %s %s" % (st, inv))
        # ERROR sample with value is rejected
        st, inv2 = call("POST", "/agent/report", {"batchId": "m1-errval-" + str(int(time.time())), "collectedAt": now_iso(),
                                                  "samples": [{"family": "host.stat", "resourceType": "HOST", "resourceId": host_id,
                                                               "metric": "host.cpu.usage_percent", "value": 0, "unit": "%",
                                                               "status": "ERROR", "error": "x"}]}, h)
        check("ERROR sample with value=0 -> 400 (failure never becomes 0)", st == 400 and inv2.get("code") == "INVALID_BATCH",
              "HTTP %s %s" % (st, inv2))
        finish()

    if MODE == "probe-success":
        db_id = int(OPTS.get("db-id", "0"))
        st, pb = call("POST", "/api/probes", {"dbInstanceId": db_id, "waitMs": 12000, "timeoutMs": 5000})
        state["probe"] = pb
        check("POST /api/probes (dbInstanceId, real agent) -> SUCCESS via real JDBC probe",
              st == 200 and pb.get("status") == "SUCCESS" and pb.get("success") is True and "连接成功" in (pb.get("message") or ""),
              "HTTP %s %s" % (st, pb))
        check("probe returned latencyMs and finishedAt", pb.get("latencyMs") is not None and pb.get("finishedAt"), "latencyMs=%s" % pb.get("latencyMs"))
        st, hist = call("GET", "/api/probes/%s" % pb.get("probeId"))
        check("GET /api/probes/{id} shows persisted SUCCESS", st == 200 and hist.get("status") == "SUCCESS", "HTTP %s status=%s" % (st, hist.get("status")))
        finish()

    if MODE == "probe-fail":
        a = agents()[0]
        aid = a.get("agentId")
        st, bad_pw = call("POST", "/api/probes", {"agentId": aid, "host": "127.0.0.1", "port": 5238,
                                                  "username": "SYSDBA", "password": "definitely-wrong-password",
                                                  "instanceName": "EXAMSVR", "waitMs": 12000, "timeoutMs": 5000})
        state["badPassword"] = bad_pw
        check("proxy probe with wrong password -> FAILED + clear error",
              st == 200 and bad_pw.get("status") == "FAILED" and bad_pw.get("success") is False and bad_pw.get("message"),
              "HTTP %s %s" % (st, bad_pw))
        st, bad_port = call("POST", "/api/probes", {"agentId": aid, "host": "127.0.0.1", "port": 5239,
                                                    "username": "SYSDBA", "password": DB_PASSWORD,
                                                    "instanceName": "EXAMSVR", "waitMs": 12000, "timeoutMs": 5000})
        state["badPort"] = bad_port
        check("proxy probe with wrong port (5239) -> FAILED + clear error",
              st == 200 and bad_port.get("status") == "FAILED" and bad_port.get("success") is False and bad_port.get("message"),
              "HTTP %s %s" % (st, bad_port))
        check("failed probes never expose the password in message",
              "definitely-wrong-password" not in json.dumps(bad_pw, ensure_ascii=False)
              and DB_PASSWORD not in json.dumps({"b": bad_pw, "p": bad_port}, ensure_ascii=False),
              "ok")
        finish()

    if MODE == "probe-offline":
        a = agents()[0]
        aid = a.get("agentId")
        t0 = time.time()
        st, pb = call("POST", "/api/probes", {"agentId": aid, "host": "127.0.0.1", "port": 5238,
                                              "username": "SYSDBA", "password": "x", "waitMs": 12000, "timeoutMs": 2000})
        elapsed = round(time.time() - t0, 2)
        state["probe"] = pb
        state["elapsedSec"] = elapsed
        check("offline agent (heartbeat > 180s) -> AGENT_OFFLINE returned immediately (no 12s wait)",
              st == 200 and pb.get("status") == "AGENT_OFFLINE" and elapsed < 2.0, "elapsed=%ss %s" % (elapsed, pb))
        # agent recovers after heartbeat
        st, hb = call("POST", "/agent/heartbeat", {"status": "ONLINE"}, {"X-Agent-Id": aid, "X-Agent-Key": OPTS.get("agent-key", "")})
        check("fresh heartbeat -> 200 (agent back ONLINE)", st == 200, "HTTP %s" % st)
        st, agents_after = call("GET", "/api/agents")
        aa = [x for x in agents_after.get("items", []) if x.get("agentId") == aid]
        check("GET /api/agents shows ONLINE after recovery", bool(aa) and aa[0].get("status") == "ONLINE", "%s" % (aa[0].get("status") if aa else None))
        finish()

    if MODE == "probe-timeout":
        a = agents()[0]
        aid = a.get("agentId")
        t0 = time.time()
        st, pb = call("POST", "/api/probes", {"agentId": aid, "host": "127.0.0.1", "port": 5238,
                                              "username": "SYSDBA", "password": "x", "waitMs": 3000, "timeoutMs": 1000})
        elapsed = round(time.time() - t0, 2)
        state["probe"] = pb
        state["elapsedSec"] = elapsed
        check("heartbeat fresh but agent not claiming -> TIMEOUT after waitMs ~3s",
              st == 200 and pb.get("status") == "TIMEOUT" and 2.5 <= elapsed <= 6.0, "elapsed=%ss %s" % (elapsed, pb))
        finish()

    raise SystemExit("unknown mode: " + MODE)


if __name__ == "__main__":
    main()
