#!/usr/bin/env python3
"""M1 采集失败语义联调：错误数据库口令 → ERROR 样本(value=null，不写 0) + COLLECT_HEALTH.lastError + DB 状态 ERROR；
恢复正确口令 → OK 恢复、lastError 清空、consecutiveFailures 归零。

用法：python3 m1_failure_semantics.py <base> <db_id> <correct_password> <out_json>
"""
import json
import sys
import time
import urllib.request
import urllib.error

BASE = sys.argv[1]
DB_ID = int(sys.argv[2])
CORRECT_PASSWORD = sys.argv[3]
OUT = sys.argv[4]
results = []
state = {}


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:1500]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if detail else ""))


def call(method, path, body=None, timeout=30):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = {"Accept": "application/json"}
    if data is not None:
        h["Content-Type"] = "application/json"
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


def db():
    return call("GET", "/api/db-instances/%d" % DB_ID)[1]


def latest_by_metric(family):
    st, res = call("GET", "/api/samples?resourceType=DB&resourceId=%d&family=%s&limit=200" % (DB_ID, family))
    latest = {}
    for s in res.get("items", []):
        m = s["metric"]
        if m not in latest:
            latest[m] = s
    return latest


def wait_for(predicate, timeout_sec, interval=2.0):
    deadline = time.time() + timeout_sec
    last = None
    while time.time() < deadline:
        last = predicate()
        if last and last.get("done"):
            return last
        time.sleep(interval)
    return last or {"done": False}


def finish():
    passed = sum(1 for r in results if r["pass"])
    with open(OUT, "w") as f:
        json.dump({"total": len(results), "passed": passed, "failed": len(results) - passed,
                   "results": results, "state": state}, f, ensure_ascii=False, indent=2)
    print("SUMMARY[failure-semantics]: %d/%d passed" % (passed, len(results)))
    sys.exit(0 if passed == len(results) else 1)


def main():
    result = {}
    d0 = db()
    orig_freqs = d0.get("frequencies", {})
    state["frequenciesOriginal"] = orig_freqs
    state["dbBefore"] = {k: d0.get(k) for k in ("status", "version", "lastSuccessAt", "lastError")}
    # speed up db.info to 15s for the failure test
    st, up = call("PUT", "/api/collect-config", {"scopeType": "DB", "scopeId": DB_ID,
                                                "configKey": "gather_db_info_freq", "configValue": 15})
    check("shorten gather_db_info_freq to 15s for failure test", st == 200 and up.get("configValue") == 15, "HTTP %s %s" % (st, up))
    time.sleep(17)
    d1 = db()
    last_success_before_failure = d1.get("lastSuccessAt")

    # ---- break: wrong password
    st, upd = call("PUT", "/api/db-instances/%d" % DB_ID, {"password": "definitely-wrong-password-123"})
    check("PUT db-instance with wrong password -> 200, response never echoes password",
          st == 200 and "definitely-wrong-password-123" not in json.dumps(upd, ensure_ascii=False)
          and upd.get("hasPassword") is True, "HTTP %s" % st)
    state["configVersionAfterPasswordChange"] = call("GET", "/api/collect-health")[1] is not None

    def broken():
        latest = latest_by_metric("db.info")
        if not latest:
            return {"done": False}
        states = set(s["status"] for s in latest.values())
        return {"done": states == {"ERROR"}, "latest": latest}

    res = wait_for(broken, 75)
    latest = res.get("latest", {})
    state["errorLatest"] = {k: {kk: v.get(kk) for kk in ("status", "value", "valueText", "error", "collectedAt", "batchId")}
                            for k, v in latest.items()}
    check("db.info samples turn ERROR for all 5 metrics after wrong password", res.get("done") is True,
          "statuses=%s" % [(k, v.get("status")) for k, v in latest.items()])
    check("every ERROR sample has value=null (failure never written as 0)",
          bool(latest) and all(v.get("value") is None for v in latest.values()),
          "values=%s" % [(k, v.get("value")) for k, v in latest.items()])
    check("every ERROR sample has a non-empty error text",
          bool(latest) and all((v.get("error") or "").strip() for v in latest.values()),
          "errors=%s" % [(k, (v.get("error") or "")[:80]) for k, v in latest.items()])
    db_after = db()
    state["dbAfterWrongPassword"] = {k: db_after.get(k) for k in ("status", "version", "lastSuccessAt", "lastError")}
    check("DB instance status=ERROR with lastError after wrong password",
          db_after.get("status") == "ERROR" and (db_after.get("lastError") or "").strip(), str(state["dbAfterWrongPassword"]))
    st, health = call("GET", "/api/collect-health?resourceType=DB&resourceId=%d" % DB_ID)
    hrow = [h for h in health.get("items", []) if h.get("family") == "db.info"]
    state["healthAfterWrongPassword"] = hrow
    check("COLLECT_HEALTH db.info has lastError and consecutiveFailures>=1; lastSuccessAt not advanced",
          bool(hrow) and bool(hrow[0].get("lastError")) and hrow[0].get("consecutiveFailures", 0) >= 1
          and hrow[0].get("lastSuccessAt") == last_success_before_failure,
          "lastSuccessBefore=%s healthLastSuccess=%s" % (last_success_before_failure, hrow[0].get("lastSuccessAt") if hrow else None))

    # ---- restore
    st, rest = call("PUT", "/api/db-instances/%d" % DB_ID, {"password": CORRECT_PASSWORD})
    check("PUT db-instance with correct password -> 200, no echo", st == 200 and CORRECT_PASSWORD not in json.dumps(rest, ensure_ascii=False),
          "HTTP %s" % st)
    st, up2 = call("PUT", "/api/collect-config", {"scopeType": "DB", "scopeId": DB_ID,
                                                 "configKey": "gather_db_info_freq", "configValue": orig_freqs.get("gather_db_info_freq", 60)})

    def recovered():
        latest = latest_by_metric("db.info")
        if not latest:
            return {"done": False}
        states = set(s["status"] for s in latest.values())
        return {"done": states == {"OK"}, "latest": latest}

    res2 = wait_for(recovered, 90)
    latest2 = res2.get("latest", {})
    state["recoveredLatest"] = {k: {kk: v.get(kk) for kk in ("status", "value", "valueText", "collectedAt", "batchId")}
                                for k, v in latest2.items()}
    check("db.info samples recover to OK after correct password restored", res2.get("done") is True,
          "statuses=%s" % [(k, v.get("status")) for k, v in latest2.items()])
    db_after2 = db()
    state["dbAfterRecovery"] = {k: db_after2.get(k) for k in ("status", "version", "lastSuccessAt", "lastError")}
    check("DB instance back to ONLINE, lastError cleared, lastSuccessAt advanced",
          db_after2.get("status") == "ONLINE" and not db_after2.get("lastError")
          and db_after2.get("lastSuccessAt") != d0.get("lastSuccessAt"), str(state["dbAfterRecovery"]))
    st, health2 = call("GET", "/api/collect-health?resourceType=DB&resourceId=%d" % DB_ID)
    hrow2 = [h for h in health2.get("items", []) if h.get("family") == "db.info"]
    state["healthAfterRecovery"] = hrow2
    check("COLLECT_HEALTH db.info consecutiveFailures reset to 0, lastError null after recovery",
          bool(hrow2) and hrow2[0].get("consecutiveFailures") == 0 and not hrow2[0].get("lastError"),
          "row=%s" % (hrow2[:1],))
    finish()


if __name__ == "__main__":
    main()
