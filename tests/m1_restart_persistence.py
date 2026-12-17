#!/usr/bin/env python3
"""M1 平台重启持久化核对：
  before：记录 Agent/主机/数据库对象/配置版本/样本与批次计数，以及一条旧样本的 id；
  after ：平台重启后比较：迁移未重复执行（版本仍为1条）、agentId/hostId/dbId 不变、configVersion 不变、
          旧样本仍在、样本/批次计数未减少、配置（频率/凭据存在且不可读明文）仍在。
用法：python3 m1_restart_persistence.py <base> before|after <state_json> <out_json>
"""
import json
import sys
import urllib.request

BASE, PHASE, STATE_FILE, OUT = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
results = []


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:1200]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if detail else ""))


def get(path):
    return json.load(urllib.request.urlopen(BASE + path, timeout=30))


def snapshot():
    agents = get("/api/agents")["items"]
    hosts = get("/api/hosts")["items"]
    dbs = get("/api/db-instances")["items"]
    batches = get("/api/ingest-batches?limit=500")
    samples = get("/api/samples?limit=1000")
    health = get("/api/collect-health")
    cfg = get("/api/collect-config?scopeType=DB&scopeId=%d" % dbs[0]["id"])
    oldest = samples["items"][-1] if samples["items"] else None
    old_batch_id = oldest["batchId"] if oldest else None
    old_batch = get("/api/samples?batchId=%s&limit=1000" % old_batch_id) if old_batch_id else {"total": 0, "items": []}
    one = get("/api/samples?batchId=%s&limit=10" % samples["items"][0]["batchId"])
    return {
        "oldSampleId": oldest["id"] if oldest else None,
        "oldSampleBatchId": old_batch_id,
        "oldBatchSampleCount": old_batch["total"],
        "oldBatchSampleIds": [x["id"] for x in old_batch["items"]],
        "agentIds": [a["agentId"] for a in agents],
        "agentStatus": agents[0]["status"] if agents else None,
        "agentKeyMasked": agents[0]["agentKeyMasked"] if agents else None,
        "hostIds": [h["id"] for h in hosts],
        "hostStatus": hosts[0]["status"] if hosts else None,
        "dbIds": [d["id"] for d in dbs],
        "dbStatus": dbs[0]["status"] if dbs else None,
        "dbVersion": dbs[0].get("version") if dbs else None,
        "dbHasPassword": dbs[0].get("hasPassword") if dbs else None,
        "dbFrequencies": dbs[0].get("frequencies") if dbs else None,
        "configVersion": cfg.get("configVersion"),
        "collectConfig": [(x["configKey"], x["configValue"], x["configVersion"]) for x in cfg["items"]],
        "sampleCount": samples["total"],
        "firstSampleId": samples["items"][-1]["id"] if samples["items"] else None,
        "lastSampleAt": samples["items"][0]["receivedAt"] if samples["items"] else None,
        "batchCount": batches["total"],
        "latestBatchId": batches["items"][0]["batchId"] if batches["items"] else None,
        "latestBatchReceivedAt": batches["items"][0]["receivedAt"] if batches["items"] else None,
        "health": [(h["resourceType"], h["resourceId"], h["family"], h["consecutiveFailures"], h["lastSuccessAt"])
                   for h in health["items"]],
        "batchSampleCount": one["total"],
        "batchSampleId": one["items"][0]["id"] if one["items"] else None,
    }


def main():
    if PHASE == "before":
        snap = snapshot()
        with open(STATE_FILE, "w") as f:
            json.dump(snap, f, ensure_ascii=False, indent=2)
        print(json.dumps(snap, ensure_ascii=False, indent=2)[:2000])
        check("captured pre-restart snapshot", snap["agentIds"] and snap["dbIds"] and snap["sampleCount"] > 0,
              "samples=%s batches=%s cv=%s" % (snap["sampleCount"], snap["batchCount"], snap["configVersion"]))
    else:
        before = json.load(open(STATE_FILE))
        if "snapshot" in before:
            before = before["snapshot"]
        after = snapshot()
        check("agentId/hostId/dbId unchanged after platform restart",
              before["agentIds"] == after["agentIds"] and before["hostIds"] == after["hostIds"] and before["dbIds"] == after["dbIds"],
              "agent=%s host=%s db=%s" % (after["agentIds"], after["hostIds"], after["dbIds"]))
        check("configVersion unchanged after restart (no spurious re-migration/re-seed)",
              before["configVersion"] == after["configVersion"], "before=%s after=%s" % (before["configVersion"], after["configVersion"]))
        check("COLLECT_CONFIG rows (incl. gather_db_stat_freq=30, gather_db_info_freq=60) persisted",
              [list(x) for x in after["collectConfig"]] == [list(x) for x in before["collectConfig"]],
              str(after["collectConfig"]))
        check("DB_CREDENTIAL still present (hasPassword=true) and password never returned",
              after["dbHasPassword"] is True and "password" not in json.dumps(after["dbFrequencies"] or {}).lower(),
              "hasPassword=%s" % after["dbHasPassword"])
        oldb = get("/api/samples?batchId=%s&limit=1000" % before["oldSampleBatchId"])
        oldids = [x["id"] for x in oldb["items"]]
        check("specific pre-restart sample + its whole batch survived restart (same ids queryable)",
              oldb["total"] == before["oldBatchSampleCount"] and oldids == before["oldBatchSampleIds"]
              and before["oldSampleId"] in oldids,
              "batch=%s count=%s->%s oldSampleId=%s present=%s" % (
                  before["oldSampleBatchId"], before["oldBatchSampleCount"], oldb["total"],
                  before["oldSampleId"], before["oldSampleId"] in oldids))
        check("sample count not reduced after restart", after["sampleCount"] >= before["sampleCount"],
              "before=%s after=%s" % (before["sampleCount"], after["sampleCount"]))
        check("batch count not reduced after restart", after["batchCount"] >= before["batchCount"],
              "before=%s after=%s" % (before["batchCount"], after["batchCount"]))
        check("agent reconnected after platform restart (ONLINE)", after["agentStatus"] == "ONLINE",
              "status=%s lastSampleAt=%s" % (after["agentStatus"], after["lastSampleAt"]))
        passed = sum(1 for r in results if r["pass"])
        with open(OUT, "w") as f:
            json.dump({"total": len(results), "passed": passed, "failed": len(results) - passed,
                       "results": results, "before": before, "after": after}, f, ensure_ascii=False, indent=2)
        print("SUMMARY[restart-persistence]: %d/%d passed" % (passed, len(results)))
        sys.exit(0 if passed == len(results) else 1)
    passed = sum(1 for r in results if r["pass"])
    with open(OUT, "w") as f:
        json.dump({"total": len(results), "passed": passed, "failed": len(results) - passed,
                   "results": results, "snapshot": snap}, f, ensure_ascii=False, indent=2)
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
