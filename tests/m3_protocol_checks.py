# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.4）：Agent 协议负例/幂等检查（在测试机上对 fresh 实例 127.0.0.1:18081 执行）。

读取 fresh Agent 的 conf/agent.properties（不打印密钥）发起真实 /agent/** 请求：
  1) 正确密钥心跳 200
  2) 错误密钥 / 未知 agentId 心跳 → 401 UNAUTHORIZED
  3) 新 key + 错误注册密钥 → 403 ENROLL_DENIED（不新建 Agent）
  4) 同一 batchId 上报两次：第一次 ACCEPTED，第二次 DUPLICATE；样本不重复入库；INGEST_BATCH.duplicate_count 递增
  5) 过去样本 300s（>180s skew、≤7d）→ 200 ACCEPTED LATE，LATE_FLAG=1 / INGEST_MODE=LATE，样本入库
  6) 过去样本超过 7 天 → 400 TIME_TOO_OLD，隔离记录 REJECTED_TOO_OLD，样本未入库
  7) 未来样本超前 3600s（>180s）→ 400 TIME_OUT_OF_WINDOW，隔离记录 REJECTED_TIME，样本未入库
  8) ERROR 样本带 value → 400 INVALID_BATCH；ERROR 不带 error 文本 → 400；记录 REJECTED_INVALID
该脚本在测试机上用 python3 运行（宿主机经 SSH 传入 /tmp，未落仓库的临时副本）；自身不读管理员口令、不打印密钥。
"""
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
import datetime

ROOT = "/home/demxdev/m3-fresh"
BASE = "http://127.0.0.1:18081"
DISQL = "/dm/dmdbms/bin/disql"


def conf():
    out = {}
    for line in open(ROOT + "/agent/conf/agent.properties", encoding="utf-8"):
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1)
            out[k.strip()] = v.strip()
    st = {}
    for line in open(ROOT + "/agent/data/state.properties", encoding="utf-8"):
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1)
            st[k.strip()] = v.strip()
    return out, st


def req(path, method="GET", body=None, headers=None, timeout=30):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = dict(headers or {})
    if body is not None:
        h["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        resp = urllib.request.urlopen(r, timeout=timeout)
        text = resp.read().decode("utf-8", "replace")
        return resp.status, (json.loads(text) if text and text[0] in "[{" else text)
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            return e.code, text


def sql(statements):
    env = {}
    for line in open(ROOT + "/opt/config/server.env", encoding="utf-8"):
        s = line.strip()
        if s.startswith("export "):
            s = s[7:]
            if "=" in s:
                k, v = s.split("=", 1)
                env[k.strip()] = v.strip().strip("'\"")
    p = subprocess.run([DISQL, "%s/%s@127.0.0.1:5237" % (env["DEMX_META_USER"], env["DEMX_META_PASSWORD"])],
                       input=("set linesize 260 pagesize 200\n" + statements + "\n").encode("utf-8"),
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60)
    return p.stdout.decode("utf-8", "replace")


def main():
    results = []
    evidence = {}

    def check(name, ok, detail=""):
        results.append({"name": name, "ok": bool(ok), "detail": str(detail)[:500], "at": time.strftime("%Y-%m-%d %H:%M:%S")})
        print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:260] if detail else ""), flush=True)
        return ok

    c, st = conf()
    agent_key = c["agent.key"]
    agent_id = st.get("agentId") or st.get("agent.id")
    if not agent_id:
        # state.properties 可能用别的键名；用数据库只读查询兜底
        out = sql("select 'AGENTID='||AGENT_ID from AGENT_NODE;")
        agent_id = out.split("AGENTID=")[1].strip().split()[0] if "AGENTID=" in out else None
    base_h = {"X-Agent-Id": agent_id or "", "X-Agent-Key": agent_key}
    s, r = req("/agent/heartbeat", "POST", {"status": "RUNNING", "version": "0.1.0"}, headers=base_h)
    check("正确 agentId+agentKey 心跳 → 200，返回 configVersion", s == 200 and isinstance(r, dict) and "configVersion" in r, r if isinstance(r, dict) else r)
    evidence["heartbeat"] = r if isinstance(r, dict) else {"status": s}
    s, r = req("/agent/heartbeat", "POST", {"status": "RUNNING"}, headers={"X-Agent-Id": agent_id, "X-Agent-Key": agent_key[:-4] + "dead"})
    check("错误 agentKey 心跳 → 401 UNAUTHORIZED（密钥校验失败）", s == 401 and isinstance(r, dict) and r.get("code") == "UNAUTHORIZED", {"status": s, "code": r.get("code") if isinstance(r, dict) else r})
    s, r = req("/agent/heartbeat", "POST", {"status": "RUNNING"}, headers={"X-Agent-Id": str(uuid.uuid4()), "X-Agent-Key": agent_key})
    check("未注册 agentId 心跳 → 401 UNAUTHORIZED", s == 401 and isinstance(r, dict) and r.get("code") == "UNAUTHORIZED", {"status": s, "code": r.get("code") if isinstance(r, dict) else r})
    # 错误注册密钥：新 agent.key（足够长的随机串）+ 错 enroll key
    new_key = uuid.uuid4().hex + uuid.uuid4().hex
    s, r = req("/agent/register", "POST", {"hostname": "m3-negative-host", "os": "Linux", "version": "0.1.0"},
               headers={"X-Agent-Key": new_key, "X-Agent-Enroll-Key": "wrong-enroll-key-00000000"})
    check("新 agent.key + 错误 enroll key 注册 → 403 ENROLL_DENIED，不新建 Agent",
              s == 403 and isinstance(r, dict) and r.get("code") == "ENROLL_DENIED", {"status": s, "code": r.get("code") if isinstance(r, dict) else r})
    out = sql("select 'AGENTCOUNT='||COUNT(*) from AGENT_NODE;\nselect 'HOSTCOUNT='||COUNT(*) from HOST;")
    check("错误注册后 AGENT_NODE 仍为 1（未产生脏数据）", "AGENTCOUNT=1" in out and "HOSTCOUNT=1" in out, [l.strip() for l in out.splitlines() if "COUNT=" in l])
    # 幂等批次：一条合法 HOST 样本
    out = sql("select 'HOSTID='||ID from HOST;\nselect 'CV='||CONFIG_VERSION from CONFIG_STATE;")
    import re
    m = re.search(r"HOSTID=(\d+)", out)
    host_id = int(m.group(1))
    tz = datetime.timezone(datetime.timedelta(hours=8))
    now_dt = datetime.datetime.now(tz)
    now = now_dt.isoformat(timespec="seconds")
    bid = "m3-idem-" + uuid.uuid4().hex[:16]
    sample = {"family": "host.stat", "resourceType": "HOST", "resourceId": host_id, "metric": "host.uptime_seconds",
              "value": 123456.0, "unit": "s", "status": "OK"}
    body = {"batchId": bid, "collectedAt": now, "configVersion": 1, "samples": [sample]}
    s1, r1 = req("/agent/report", "POST", body, headers=base_h)
    s2, r2 = req("/agent/report", "POST", body, headers=base_h)
    check("首次上报新 batchId → 200 ACCEPTED（acceptedCount=1）", s1 == 200 and isinstance(r1, dict) and r1.get("status") == "ACCEPTED" and r1.get("acceptedCount") == 1, r1)
    check("重复 batchId 上报 → 200 DUPLICATE（duplicate=true，不重复入库）", s2 == 200 and isinstance(r2, dict) and r2.get("status") == "DUPLICATE" and r2.get("duplicate") is True, r2)
    out = sql("select 'SAMPLES='||COUNT(*) from METRIC_SAMPLE where BATCH_ID='%s';\n"
              "select 'DUP='||DUPLICATE_COUNT from INGEST_BATCH where BATCH_ID='%s';\n"
              "select 'BATCHSTATUS='||STATUS from INGEST_BATCH where BATCH_ID='%s';" % (bid, bid, bid))
    check("SQL：重复批次只有 1 条样本、INGEST_BATCH 记录 DUPLICATE_COUNT≥1、状态 ACCEPTED",
              "SAMPLES=1" in out and "BATCHSTATUS=ACCEPTED" in out and ("DUP=1" in out or "DUP=2" in out), [l.strip() for l in out.splitlines() if "SAMPLES=" in l or "DUP=" in l or "BATCHSTATUS=" in l])
    evidence["duplicateBatch"] = {"batchId": bid, "first": r1, "second": r2}
    # W4.1：300s 前仍在 7 天补传窗口内 → 接收并记 LATE（旧断言按 180s 绝对窗拒绝已不成立）
    late = (now_dt - datetime.timedelta(seconds=300)).isoformat(timespec="seconds")
    bid2 = "m3-late-" + uuid.uuid4().hex[:16]
    s3, r3 = req("/agent/report", "POST", {"batchId": bid2, "collectedAt": late, "configVersion": 1, "samples": [sample]}, headers=base_h)
    check("collectedAt 300s 前（>180s skew、≤7d）→ 200 ACCEPTED LATE，LATE_FLAG=1，INGEST_MODE=LATE",
          s3 == 200 and isinstance(r3, dict) and r3.get("status") == "ACCEPTED"
          and r3.get("late") is True and r3.get("lateFlag") == 1 and r3.get("ingestMode") == "LATE",
          {"status": s3, "body": r3})
    out = sql("select 'LATESAMPLES='||COUNT(*) from METRIC_SAMPLE where BATCH_ID='%s';\n"
              "select 'LATEFLAG='||LATE_FLAG from INGEST_BATCH where BATCH_ID='%s';\n"
              "select 'LATEMODE='||INGEST_MODE from INGEST_BATCH where BATCH_ID='%s';" % (bid2, bid2, bid2))
    check("SQL：300s 迟到批次有 1 条样本入库，INGEST_BATCH 为 ACCEPTED / LATE_FLAG=1 / INGEST_MODE=LATE",
          "LATESAMPLES=1" in out and "LATEFLAG=1" in out and "LATEMODE=LATE" in out,
          [l.strip() for l in out.splitlines() if "LATESAMPLES=" in l or "LATEFLAG=" in l or "LATEMODE=" in l])
    # 真正 TOO_OLD：超过 7 天补传期限 1 小时；现行实现错误码 TIME_TOO_OLD、隔离状态 REJECTED_TOO_OLD。
    too_old = (now_dt - datetime.timedelta(seconds=604800 + 3600)).isoformat(timespec="seconds")
    bid_too_old = "m3-too-old-" + uuid.uuid4().hex[:16]
    s_old, r_old = req("/agent/report", "POST", {"batchId": bid_too_old, "collectedAt": too_old, "configVersion": 1, "samples": [sample]}, headers=base_h)
    check("collectedAt 超过 7 天补传时限（-608400s）→ 400 TIME_TOO_OLD（整批拒绝）",
          s_old == 400 and isinstance(r_old, dict) and r_old.get("code") == "TIME_TOO_OLD",
          {"status": s_old, "code": r_old.get("code") if isinstance(r_old, dict) else r_old})
    out = sql("select 'OLDSAMPLES='||COUNT(*) from METRIC_SAMPLE where BATCH_ID='%s';\n"
              "select 'OLDBATCH='||STATUS from INGEST_BATCH where BATCH_ID='%s';" % (bid_too_old, bid_too_old))
    check("SQL：超期批次无样本入库，INGEST_BATCH 留 REJECTED_TOO_OLD 隔离记录",
          "OLDSAMPLES=0" in out and "OLDBATCH=REJECTED_TOO_OLD" in out,
          [l.strip() for l in out.splitlines() if "OLDSAMPLES=" in l or "OLDBATCH=" in l])
    # 未来时钟仍严格拒绝：超前 3600s 超过 max-clock-skew-sec=180。
    future = (now_dt + datetime.timedelta(seconds=3600)).isoformat(timespec="seconds")
    bid_future = "m3-future-" + uuid.uuid4().hex[:16]
    s_future, r_future = req("/agent/report", "POST", {"batchId": bid_future, "collectedAt": future, "configVersion": 1, "samples": [sample]}, headers=base_h)
    check("未来时钟 collectedAt 超前 3600s（>180s）→ 400 TIME_OUT_OF_WINDOW（整批拒绝）",
          s_future == 400 and isinstance(r_future, dict) and r_future.get("code") == "TIME_OUT_OF_WINDOW",
          {"status": s_future, "code": r_future.get("code") if isinstance(r_future, dict) else r_future})
    out = sql("select 'FUTURESAMPLES='||COUNT(*) from METRIC_SAMPLE where BATCH_ID='%s';\n"
              "select 'FUTUREBATCH='||STATUS from INGEST_BATCH where BATCH_ID='%s';" % (bid_future, bid_future))
    check("SQL：未来时钟批次无样本入库，INGEST_BATCH 留 REJECTED_TIME 隔离记录",
          "FUTURESAMPLES=0" in out and "FUTUREBATCH=REJECTED_TIME" in out,
          [l.strip() for l in out.splitlines() if "FUTURESAMPLES=" in l or "FUTUREBATCH=" in l])
    # ERROR 样本带 value / 无 error 文本
    bid3 = "m3-invalid-" + uuid.uuid4().hex[:16]
    bad = dict(sample, status="ERROR", value=0.0, error="boom")
    s4, r4 = req("/agent/report", "POST", {"batchId": bid3, "collectedAt": datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8))).isoformat(timespec="seconds"), "configVersion": 1, "samples": [bad]}, headers=base_h)
    check("ERROR 样本带 value → 400 INVALID_BATCH（失败不得写 0）", s4 == 400 and isinstance(r4, dict) and r4.get("code") == "INVALID_BATCH", {"status": s4, "code": r4.get("code") if isinstance(r4, dict) else r4})
    bad2 = dict(sample, status="ERROR", value=None, error="   ")
    bid4 = "m3-notxt-" + uuid.uuid4().hex[:16]
    s5, r5 = req("/agent/report", "POST", {"batchId": bid4, "collectedAt": datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8))).isoformat(timespec="seconds"), "configVersion": 1, "samples": [bad2]}, headers=base_h)
    check("ERROR 样本无 error 文本 → 400 INVALID_BATCH", s5 == 400 and isinstance(r5, dict) and r5.get("code") == "INVALID_BATCH", {"status": s5, "code": r5.get("code") if isinstance(r5, dict) else r5})
    out = sql("select STATUS, COUNT(*) N from INGEST_BATCH group by STATUS order by STATUS;")
    check("SQL：INGEST_BATCH 含 ACCEPTED / REJECTED_TIME / REJECTED_TOO_OLD / REJECTED_INVALID 四种状态（隔离统计）",
              "ACCEPTED" in out and "REJECTED_TIME" in out and "REJECTED_TOO_OLD" in out and "REJECTED_INVALID" in out,
              [l.strip() for l in out.splitlines() if "REJECT" in l or "ACCEPT" in l])
    evidence["batchStatusCounts"] = [l.strip() for l in out.splitlines() if "REJECT" in l or "ACCEPT" in l]
    evidence["lateAccepted"] = {"status": s3, "late": r3.get("late") if isinstance(r3, dict) else None,
                                "lateFlag": r3.get("lateFlag") if isinstance(r3, dict) else None,
                                "ingestMode": r3.get("ingestMode") if isinstance(r3, dict) else None}
    evidence["rejected"] = {"tooOld": {"status": s_old, "code": r_old.get("code") if isinstance(r_old, dict) else None},
                            "future": {"status": s_future, "code": r_future.get("code") if isinstance(r_future, dict) else None},
                            "errorWithValue": {"status": s4, "code": r4.get("code") if isinstance(r4, dict) else None},
                            "errorWithoutText": {"status": s5, "code": r5.get("code") if isinstance(r5, dict) else None}}
    passed = sum(1 for x in results if x["ok"])
    print("M3PROTO_JSON=" + json.dumps({"passed": passed, "total": len(results), "results": results, "evidence": evidence}, ensure_ascii=False), flush=True)
    return 0 if passed == len(results) else 2


if __name__ == "__main__":
    sys.exit(main())
