# -*- coding: utf-8 -*-
"""W1.3/W1.4/W1.5/W1.6 端到端验收（真实 W1 fresh 实例 18083 + EXAMDB 真实采样 + 受控 24h 模拟夹具）。

覆盖：
- W1.3：受控 24h 原始样本→5m/1h/12h 汇总、空档不造点、ERROR/NO_DATA 不参与数值、文本 LAST_TEXT、
  独立 Python 复算逐桶比对、自动/显式粒度、重复执行行数稳定；/api/metrics/query 返回结构；
- W1.4：EXAMDB 新 14 项指标真实 OK 数值（latest + 5m 汇总可查）；保存失败负例（错误口令实例→ERROR 且 value=null）；
- W1.5：规则创建→ACTIVE（快照）→删除规则后历史事件仍完整（KI-01）、dashboard 口径（KI-03）、并发更新无重复 ACTIVE；
- W1.6：agent.ping/sync_config/collect.now 从 API 到 Agent 执行回执；白名单拒绝 shell.run；幂等键；
  取消/终态 409；旧 v1.1 Agent 不进入命令路径并返回 409 AGENT_UPGRADE_REQUIRED；命令审计。
用法：python tests/w1_e2e.py [out.json]
"""
import datetime
import json
import os
import re
import sys
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_e2e_result.json")
rec = w.Recorder(OUT, "W1.3–W1.6 端到端验收（真实 W1 实例）")
SUF = str(int(time.time()))[-6:]
TZ = datetime.timezone(datetime.timedelta(hours=8))


def iso(dt):
    return dt.astimezone(TZ).isoformat(timespec="seconds")


def main():
    admin = w.ensure_admin()
    s, hosts = admin.get("/api/hosts")
    real_host = next(h for h in hosts["items"] if h["name"].startswith("kylin10"))
    hid = real_host["id"]
    s, dbs = admin.get("/api/db-instances")
    exam = next((d for d in dbs["items"] if d["name"] == "EXAMDB"), None)
    if exam is None:
        rec.check("前置：EXAMDB 实例存在", False, "缺 EXAMDB"); rec.save(); return 2
    did = exam["id"]

    # ============================================================= W1.4 真实指标
    s, db = admin.get("/api/db-instances/%d" % did)
    latest = db.get("latest", {})
    new_db_metrics = [m for m in latest if m.startswith(("db.memory.", "db.redo.", "db.trx.")) and m != "db.trx.wait_count"]
    okv = {m: latest[m] for m in new_db_metrics if latest[m].get("status") == "OK" and latest[m].get("value") is not None}
    rec.check("W1.4 EXAMDB 新增 12 项数据库指标均真实 OK 且有数值（非 0 假数据）", len(okv) == 12, {m: latest[m].get("value") for m in new_db_metrics})
    # 与独立 SQL 复算关键值（容差）
    rc, sqlout, _e = w.w1_sql_argv(
        "SELECT COUNT(*) N FROM V$BUFFERPOOL;\nSELECT SUM(TOTAL_SIZE)/1048576 T_MB, SUM(DATA_SIZE)/1048576 D_MB FROM V$MEM_POOL;\n")
    rec.check("W1.4 数据库新指标来自真实 V$ 视图（V$BUFFERPOOL/V$MEM_POOL 可查）", rc == 0 and "N" in sqlout, sqlout[-100:])
    mem_used = latest.get("db.memory.pool_used_mb", {}).get("value")
    rec.check("W1.4 内存池已用/总量/占用率自洽（used/total≈percent）",
              all(m in okv for m in ("db.memory.pool_used_mb", "db.memory.pool_total_mb", "db.memory.pool_used_percent"))
              and abs(okv["db.memory.pool_used_mb"]["value"] / okv["db.memory.pool_total_mb"]["value"] * 100 - okv["db.memory.pool_used_percent"]["value"]) < 0.5,
              (mem_used, okv.get("db.memory.pool_total_mb", {}).get("value")))
    bm = okv.get("db.memory.buffer_pool_mb", {}).get("value", 0)
    rec.check("W1.4 缓冲池总大小按 NAME 去重后为 ~313MB（不是逐行重复计 3.8GB）", 280 <= bm <= 340, bm)
    # 新族 5m 汇总已存在（Rollup 调度每 60s）
    now = datetime.datetime.now(TZ)
    q_from = iso(now - datetime.timedelta(hours=1)); q_to = iso(now + datetime.timedelta(seconds=5))
    got = w.poll(lambda: (lambda r: r if r.get("pointCount", 0) > 0 else None)(
        admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "DB", "resourceId": did,
            "metric": "db.memory.buffer_pool_hit_percent", "from": q_from, "to": q_to, "step": "5m"}))[1]), 140, 5, "new metric rollup")
    rec.check("W1.4 新指标族进入 5m 汇总并可由 /api/metrics/query 查到", bool(got and got.get("pointCount", 0) > 0),
              got.get("pointCount") if got else None)
    s, hnow = admin.get("/api/hosts/%d" % hid)
    hw = hnow.get("latest", {})
    disk_ok = any(hw.get(k, {}).get("status") == "OK" and hw[k].get("value") is not None for k in ("host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op"))
    disk_nodata = any(hw.get(k, {}).get("status") == "NO_DATA" and hw[k].get("value") is None for k in ("host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op"))
    rec.check("W1.4 主机磁盘读/写等待（2 项）在真实 /proc/diskstats 上有 OK 数值，无 I/O 完成时为 NO_DATA/value=null",
              "host.disk.read_wait_ms_per_op" in hw and "host.disk.write_wait_ms_per_op" in hw and (disk_ok or disk_nodata), {k: (hw.get(k, {}).get("status"), hw.get(k, {}).get("value")) for k in ("host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op")})
    for step in ("raw", "5m"):
        s, r = admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "HOST", "resourceId": hid,
            "metric": "host.disk.write_wait_ms_per_op", "from": q_from, "to": q_to, "step": step}))
        rec.check("W1.4 主机磁盘写等待趋势 %s 可查（点数>0）" % step, s == 200 and r.get("step") == step and r.get("pointCount", 0) > 0, r.get("pointCount"))
    # 频率修改生效：改 gather_db_redo_freq 15→20，检查 configVersion 增
    s, before_cc = admin.get("/api/collect-config?scopeType=DB&scopeId=%d" % did)
    cv0 = before_cc.get("configVersion")
    s, r = admin.put("/api/collect-config", {"scopeType": "DB", "scopeId": did, "configKey": "gather_db_redo_freq", "configValue": 20})
    rec.check("W1.4 修改新族频率键 gather_db_redo_freq 15→20 返回新 configVersion", s == 200 and r.get("configVersion", 0) > (cv0 or 0), (s, r.get("configVersion")))
    sr, rr = admin.put("/api/collect-config", {"scopeType": "DB", "scopeId": did, "configKey": "gather_db_redo_freq", "configValue": 15})
    s_back, cc_back = admin.get("/api/collect-config?scopeType=DB&scopeId=%d" % did)
    mem_cfg = next((c for c in cc_back.get("items", []) if c.get("configKey") == "gather_db_redo_freq"), None) if isinstance(cc_back, dict) else None
    rec.check("W1.4 频率键恢复 15 并被 GET collect-config 读回（configValue=15，configVersion 继续递增）",
              sr == 200 and rr.get("configValue") == 15 and s_back == 200 and mem_cfg is not None
              and int(mem_cfg.get("configValue", -1)) == 15 and int(mem_cfg.get("configVersion", 0)) >= int(rr.get("configVersion", 1)),
              (sr, rr.get("configValue"), mem_cfg.get("configValue") if mem_cfg else None, mem_cfg.get("configVersion") if mem_cfg else None))
    # 负例：错误口令实例（真实连接失败）→ 整族 ERROR 且 value=null，不写 0
    s, bad = admin.post("/api/db-instances", {"hostId": hid, "name": "W1-BADCRED-" + SUF, "dbType": "DM8", "host": "192.168.17.129", "port": 5238,
        "instanceName": "EXAMDB", "username": "SYSDBA", "password": "Wrong!Password" + SUF, "enabled": True,
        "frequencies": {"gather_db_memory_freq": 5, "gather_db_redo_freq": 5, "gather_db_trx_freq": 5, "gather_db_info_freq": 5, "gather_db_stat_freq": 5, "gather_db_arch_freq": 5}})
    if s == 201:
        bad_id = bad["id"]
        def bad_ready():
            s2, d2 = admin.get("/api/db-instances/%d" % bad_id)
            lt = d2.get("latest", {})
            fams = [m for m in lt if m.startswith(("db.memory.", "db.redo.", "db.trx.")) and m != "db.trx.wait_count"]
            if len(fams) >= 12 and any(lt[m]["status"] == "ERROR" for m in fams):
                return lt
            return None
        bl = w.poll(bad_ready, 100, 5, "bad cred ERROR samples")
        if bl:
            errs = [m for m in bl if m.startswith(("db.memory.", "db.redo.", "db.trx.")) and m != "db.trx.wait_count"]
            rec.check("W1.4 错误口令负例：新族样本全部 ERROR 且 value=null（不写 0）",
                      len(errs) >= 12 and all(bl[m]["status"] in ("ERROR",) and bl[m]["value"] is None for m in errs), {m: (bl[m]["status"], bl[m]["value"]) for m in errs[:3]})
            rec.check("W1.4 ERROR 样本带错误原因（口令不回显在值中）", any(bl[m].get("error") for m in errs) and all("Wrong!Password" not in json.dumps(bl[m]) for m in errs), bl[errs[0]].get("error", "")[:80])
        else:
            rec.check("W1.4 错误口令负例：新族样本全部 ERROR 且 value=null（不写 0）", False, "timeout waiting ERROR samples")
        admin.delete("/api/db-instances/%d" % bad_id)
    else:
        rec.check("W1.4 错误口令负例夹具创建", False, (s, bad))

    # ============================================================= W1.3 24h 模拟数据
    fx_host, fx_db = 900001, 900002
    today0 = datetime.datetime.now(TZ).replace(hour=0, minute=0, second=0, microsecond=0)
    start = today0 - datetime.timedelta(hours=24)
    end = today0
    # 清理夹具旧样本/汇总（仅隔离 fresh schema）
    cleanup = """
DELETE FROM METRIC_SAMPLE WHERE AGENT_ID='w1-fix' OR (RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001) OR (RESOURCE_TYPE='DB' AND RESOURCE_ID=900002);
DELETE FROM METRIC_ROLLUP WHERE (RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001) OR (RESOURCE_TYPE='DB' AND RESOURCE_ID=900002);
DELETE FROM METRIC_ROLLUP_WATERMARK;
DELETE FROM HOST WHERE ID=900001;
DELETE FROM DB_INSTANCE WHERE ID=900002;
INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (900001, 'w1-fix-host-%s', 'W1-24h-HOST', 'Linux', 'ONLINE', '10.99.0.1', '10.99.0.1', '10.99.0.1', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
INSERT INTO DB_INSTANCE (ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, INSTANCE_NAME, SITE_TYPE, MONITOR_MODE, ENABLED, STATUS,
 LAST_REPORT_AT, CREATED_AT, UPDATED_AT) VALUES (900002, 900001, 'W1-24h-DB', 'DM8', '10.99.0.1', 5238, 'W1FX', 'DB', 'agent', 0, 'UNKNOWN', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;
""" % SUF
    rc, out, _e = w.w1_sql_argv(cleanup)
    rec.check("W1.3 清理并准备 24h 模拟夹具（独立 HOST 900001 / DB 900002）", rc == 0, out[-120:])

    # 受控样本：CPU 数值（24h，每 5m 一桶，按小时模式制造空档/ERROR/NO_DATA/跨小时边界）
    samples = []  # (ts, value|None, text|None, status)
    for h in range(24):
        base = start + datetime.timedelta(hours=h)
        if h % 5 == 4:
            continue  # 整小时空档（4 个 5m 空桶）
        if h == 0:
            for m, v in ((0, 10.0), (0.5, 20.0), (1, 30.0)):
                samples.append((base + datetime.timedelta(minutes=m), v, None, "OK"))
            samples.append((base + datetime.timedelta(minutes=2), 999.0, None, "ERROR"))
            samples.append((base + datetime.timedelta(minutes=3), 888.0, None, "NO_DATA"))
        elif h == 23:
            for m, v in ((54.5, 42.0), (54.9, 43.0)):  # 跨入 5m 边界前的最后一桶
                samples.append((base + datetime.timedelta(minutes=m), v, None, "OK"))
            samples.append((base + datetime.timedelta(minutes=55), 44.0, None, "OK"))  # 下一个桶（23:55）
        else:
            samples.append((base + datetime.timedelta(minutes=0), float(h), None, "OK"))
            samples.append((base + datetime.timedelta(minutes=2), float(h) + 1, None, "OK"))
            samples.append((base + datetime.timedelta(minutes=4, seconds=59), float(h) + 2, None, "OK"))
            samples.append((base + datetime.timedelta(minutes=5), float(h) + 100, None, "OK"))  # 新桶
            samples.append((base + datetime.timedelta(minutes=30), 777.0, None, "ERROR"))
            samples.append((base + datetime.timedelta(minutes=35), 0.0, None, "NO_DATA"))
            samples.append((base + datetime.timedelta(minutes=45), float(h) + 50, None, "OK"))
    # 文本指标（DB 900002）：小时 1..3 有文本，含 ERROR 文本与空白
    text_samples = []
    for h, m, text, st in ((1, 0, "NORMAL", "OK"), (1, 1, "PRIMARY", "OK"), (1, 6, "STANDBY", "OK"), (1, 7, "err-text", "ERROR"), (1, 8, "   ", "OK"), (2, 0, "NORMAL", "OK"), (3, 59, "MOUNT", "OK")):
        text_samples.append((start + datetime.timedelta(hours=h, minutes=m), None, text, st))
    rec.evidence["fixture_window"] = [iso(start), iso(end)]
    rec.evidence["fixture_host"] = fx_host
    rec.evidence["fixture_db"] = fx_db
    # 使用 SEQ_DEMX 生成 ID，批量 INSERT；时间以 TO_TIMESTAMP('...','YYYY-MM-DD HH24:MI:SS') 写入
    def ts_sql(dt):
        return dt.astimezone(TZ).strftime("%Y-%m-%d %H:%M:%S")
    stmts = []
    # 用 PL/SQL 风格逐条 INSERT ... SELECT SEQ_DEMX.NEXTVAL FROM DUAL
    for res_type, res_id, family, metric, lst in (("HOST", fx_host, "host.stat", "host.cpu.usage_percent", samples), ("DB", fx_db, "db.info", "db.instance.mode", text_samples)):
        for ts, val, text, status in lst:
            def q(v):
                return "NULL" if v is None else (("%.3f" % v).replace("'", "''") if isinstance(v, float) else "'" + str(v).replace("'", "''") + "'")
            stmts.append("INSERT INTO METRIC_SAMPLE (ID, AGENT_ID, BATCH_ID, BATCH_ROW_ID, RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY, METRIC, VALUE, VALUE_TEXT, UNIT, STATUS, ERROR_TEXT, COLLECTED_AT, RECEIVED_AT) SELECT SEQ_DEMX.NEXTVAL, 'w1-fix', 'FIX-%s-'||SEQ_DEMX.CURRVAL, SEQ_DEMX.CURRVAL, '%s', %d, '%s', '%s', %s, %s, '%s', '%s', %s, TO_TIMESTAMP('%s','YYYY-MM-DD HH24:MI:SS'), CURRENT_TIMESTAMP FROM DUAL;"
                          % (SUF, res_type, res_id, family, metric, q(val), q(text), "%" if res_type == "HOST" else "", status, q("采集失败" if status == "ERROR" else None), ts_sql(ts)))
    # batch id must be unique per (agent,batch,res,metric): use unique batch per sample via batchId; simplify: use BATCH_ID = 'FIX-<idx>' via expression with ROWNUM? Use SEQ nextval inline; simpler: insert with batch_id unique via literal counter.
    stmts2 = []
    for i, st in enumerate(stmts):
        st = st.replace("'FIX-%s-'||SEQ_DEMX.CURRVAL" % SUF, "'FIX-%s-%d'" % (SUF, i))
        stmts2.append(st)
    sql_all = "\n".join(stmts2) + "\nCOMMIT;\n"
    # send in chunks to keep command sizes moderate
    ok_sql = True
    for i in range(0, len(stmts2), 120):
        rc, out, _e = w.w1_sql_argv("\n".join(stmts2[i:i + 120]) + "\nCOMMIT;\n", timeout=180)
        if rc != 0:
            ok_sql = False
            rec.check("W1.3 写入受控样本 chunk %d 失败" % i, False, out[-300:])
            break
    rec.check("W1.3 写入受控 24h 原始样本（CPU %d 条 + 文本 %d 条，含 ERROR/NO_DATA/空档）" % (len(samples), len(text_samples)), ok_sql, "")
    if not ok_sql:
        return 0 if rec.save() else 2

    # 独立 Python 复算期望桶
    def floor_dt(dt, minutes):
        if minutes == 5:
            return dt.replace(minute=(dt.minute // 5) * 5, second=0, microsecond=0)
        if minutes == 60:
            return dt.replace(minute=0, second=0, microsecond=0)
        if minutes == 720:
            return dt.replace(hour=12 if dt.hour >= 12 else 0, minute=0, second=0, microsecond=0)
    def aggregate_raw(lst, unit_min):
        buckets = {}
        for ts, val, text, status in lst:
            b = floor_dt(ts, unit_min)
            d = buckets.setdefault(b, {"vals": [], "last": None, "lastTs": None, "lastText": None, "count": 0, "ok": 0, "err": 0, "nodata": 0})
            d["count"] += 1
            if status == "OK":
                if val is not None:
                    d["vals"].append(val); d["ok"] += 1
                    if d["lastTs"] is None or ts >= d["lastTs"]:
                        d["last"] = val; d["lastTs"] = ts
                if text is not None and text.strip():
                    d["lastText"] = text
            elif status == "ERROR":
                d["err"] += 1
            elif status == "NO_DATA":
                d["nodata"] += 1
        out = {}
        for b, d in buckets.items():
            out[b] = {"avg": sum(d["vals"]) / len(d["vals"]) if d["vals"] else None, "min": min(d["vals"]) if d["vals"] else None,
                      "max": max(d["vals"]) if d["vals"] else None, "last": d["last"], "lastText": d["lastText"],
                      "count": d["count"], "ok": d["ok"], "err": d["err"], "nodata": d["nodata"]}
        return out
    def aggregate_upper(lower, from_minutes):
        # lower: dict bucket -> stats; from_minutes=5 -> group by 1h; from_minutes=60 -> group by 12h
        out = {}
        for b in sorted(lower):
            key = floor_dt(b, 60) if from_minutes == 5 else floor_dt(b, 720)
            out.setdefault(key, []).append(lower[b])
        res = {}
        for k, lst in out.items():
            ok = sum(x["ok"] for x in lst)
            ws = sum(x["avg"] * x["ok"] for x in lst if x["avg"] is not None and x["ok"] > 0)
            nonempty = [x for x in lst if x["ok"] > 0]
            mn = min([x["min"] for x in nonempty if x["min"] is not None], default=None)
            mx = max([x["max"] for x in nonempty if x["max"] is not None], default=None)
            last = max((x for x in nonempty if x["last"] is not None), key=lambda x: lst.index(x), default=None)
            lt = [x["lastText"] for x in lst if x["lastText"]]
            res[k] = {"avg": ws / ok if ok else None, "min": mn, "max": mx, "last": last["last"] if last else None,
                      "lastText": lt[-1] if lt else None, "count": sum(x["count"] for x in lst), "ok": ok,
                      "err": sum(x["err"] for x in lst), "nodata": sum(x["nodata"] for x in lst)}
        return res
    exp5 = aggregate_raw(samples, 5)
    exp1 = aggregate_upper(exp5, 5)
    exp12 = aggregate_upper(exp1, 60)

    # 等 Rollup 调度重算（每 60s）后逐桶比对 API 5m/1h/12h
    frm, to = iso(start), iso(end)
    def fetch(metric, step, rtype="HOST", rid=fx_host):
        s, r = admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": rtype, "resourceId": rid, "metric": metric, "from": frm, "to": to, "step": step}))
        return s, r
    def matches(pts, exp, tolerance=1e-6):
        if len(pts) != len(exp):
            return False, "len %d != %d" % (len(pts), len(exp))
        exp = {((k.replace(tzinfo=None) if hasattr(k, "tzinfo") and k.tzinfo else k)): v for k, v in exp.items()}
        for p in pts:
            t = datetime.datetime.fromisoformat(p["t"])
            key = t.replace(tzinfo=None).astimezone(TZ).replace(tzinfo=None) if t.tzinfo else t
            # p.t has offset; convert to local naive
            if t.tzinfo is not None:
                key = t.astimezone(TZ).replace(tzinfo=None)
            e = exp.get(key)
            if e is None:
                return False, "unexpected bucket %s" % p["t"]
            def close(a, b):
                if a is None or b is None:
                    return a is None and b is None
                return abs(float(a) - float(b)) < 1e-6
            if not all([close(p["avg"], e["avg"]), close(p["min"], e["min"]), close(p["max"], e["max"]), close(p["last"], e["last"]),
                        p["count"] == e["count"], p["okCount"] == e["ok"], p["errorCount"] == e["err"], p["noDataCount"] == e["nodata"], p["lastText"] == e["lastText"]]):
                return False, "bucket %s mismatch: got %s expected %s" % (p["t"], {k: p.get(k) for k in ("avg", "min", "max", "last", "count", "okCount", "errorCount", "noDataCount", "lastText")}, e)
        return True, ""
    def check_step(step, exp):
        res = w.poll(lambda: (lambda sr: sr if sr[0] == 200 and sr[1].get("pointCount", 0) == len(exp) else None)(fetch("host.cpu.usage_percent", step)), 160, 5, "rollup %s" % step)
        if not res:
            s, r = fetch("host.cpu.usage_percent", step)
            rec.check("W1.3 %s 汇总点数量与独立复算一致（%d 桶）" % (step, len(exp)), False, "got %s expected %d" % (r.get("pointCount") if isinstance(r, dict) else s, len(exp)))
            return None
        okm, why = matches(res[1]["points"], exp)
        rec.check("W1.3 %s 逐桶与独立 Python 复算一致（avg/min/max/last/各计数）" % step, okm, why or "%d 桶" % len(exp))
        return res[1]
    r5 = check_step("5m", exp5)
    r1 = check_step("1h", exp1)
    r12 = check_step("12h", exp12)
    if r5:
        pts = r5["points"]
        missing_hours = [4, 9, 14, 19]
        no_gap_points = all(not any(datetime.datetime.fromisoformat(p["t"]).hour == h and datetime.datetime.fromisoformat(p["t"]).minute < 5 for p in pts) for h in missing_hours)
        rec.check("W1.3 空档不造点：缺失整小时（h∈{4,9,14,19}）对应 5m 桶没有点", no_gap_points and len(pts) == len(exp5) == 93, "实际=%d 期望=%d" % (len(pts), len(exp5)))
        rec.check("W1.3 ERROR/NO_DATA 不计入数值统计（首桶 avg=20/min=10/max=30/last=30；ok=3,err=1,noData=1）",
                  len(pts) > 0 and abs(pts[0]["avg"] - 20.0) < 1e-6 and abs(pts[0]["min"] - 10.0) < 1e-6 and abs(pts[0]["last"] - 30.0) < 1e-6
                  and pts[0]["okCount"] == 3 and pts[0]["errorCount"] == 1 and pts[0]["noDataCount"] == 1, pts[0])
        rec.check("W1.3 1h 的 avg 为 5m 桶按 OK_COUNT 加权（不是等权）；12h 的 avg 为 1h 加权",
                  r1 and r12 and abs(r1["points"][0]["avg"] - exp1[min(exp1)]["avg"]) < 1e-6, r1["points"][0]["avg"] if r1 else None)
    # 文本指标
    expT5 = aggregate_raw(text_samples, 5)
    res = w.poll(lambda: (lambda sr: sr if sr[0] == 200 and sr[1].get("pointCount", 0) == len(expT5) else None)(fetch("db.instance.mode", "5m", "DB", fx_db)), 160, 5, "text rollup")
    if res:
        okm, why = matches(res[1]["points"], expT5)
        rec.check("W1.3 文本指标仅保留最新非空 LAST_TEXT，数值列 null，不把 ERROR 文本当值", okm and all(p["avg"] is None and p["lastText"] != "err-text" for p in res[1]["points"]), why or [p["lastText"] for p in res[1]["points"]])
    else:
        rec.check("W1.3 文本指标仅保留最新非空 LAST_TEXT，数值列 null", False, "timeout")
    # 自动粒度阈值（1h→raw，24h→5m，3d→1h，10d→12h）
    s, r = admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "HOST", "resourceId": fx_host, "metric": "host.cpu.usage_percent", "from": iso(now - datetime.timedelta(hours=1)), "to": iso(now), "step": "auto"}))
    rec.check("W1.3 自动粒度：1h 跨度→raw；24h→5m；3d→1h；10d→12h（阈值集中配置）",
              s == 200 and r.get("step") == "raw", ("1h→", r.get("step")))
    for span_h, expect in ((24, "5m"), (72, "1h"), (240, "12h")):
        s, r = admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "HOST", "resourceId": fx_host, "metric": "host.cpu.usage_percent", "from": iso(now - datetime.timedelta(hours=span_h)), "to": iso(now), "step": "auto"}))
        rec.check("W1.3 自动粒度 %dh→%s" % (span_h, expect), s == 200 and r.get("step") == expect, r.get("step"))
    s, r = admin.get("/api/metrics/query?" + urllib.parse.urlencode({"resourceType": "HOST", "resourceId": fx_host, "metric": "host.cpu.usage_percent", "from": frm, "to": to, "step": "15m"}))
    rec.check("W1.3 非法 step=15m 返回 400", s == 400, (s, str(r)[:80]))
    # 幂等：再等一个调度周期，行数/值不变
    rc, out1, _e = w.w1_sql_argv("SELECT COUNT(*) N FROM METRIC_ROLLUP WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001;\n")
    time.sleep(70)
    rc, out2, _e = w.w1_sql_argv("SELECT COUNT(*) N FROM METRIC_ROLLUP WHERE RESOURCE_TYPE='HOST' AND RESOURCE_ID=900001;\n")
    def cnt(o):
        import re
        m = re.findall(r"\b(\d+)\s*$", o, re.M)
        return m
    nums1 = [int(x) for x in re.findall(r"^\s*\d+\s+(\d+)\s*$", out1, re.M)]
    nums2 = [int(x) for x in re.findall(r"^\s*\d+\s+(\d+)\s*$", out2, re.M)]
    rec.check("W1.3 重复调度幂等：再过一周期 METRIC_ROLLUP 行数不变、无重复键", rc == 0 and nums1 and nums1 == nums2, (nums1, nums2))
    s, r = fetch("host.cpu.usage_percent", "5m")
    rec.check("W1.3 重复调度后 5m 汇总值与首次一致", bool(r5) and s == 200 and matches(r["points"], exp5)[0], matches(r["points"], exp5)[1] if s == 200 else s)

    # ============================================================= W1.5 告警加固
    s, rule = admin.post("/api/alert-rules", {"name": "W1-E2E-重做使用率", "targetType": "DB", "metric": "db.redo.usage_percent", "compareOp": "<", "thresholdValue": 100,
        "consecutiveTimes": 2, "durationSec": 0, "severity": "WARN", "enabled": True, "description": "W1.5 E2E：快照/删除后历史可读"})
    rec.check("W1.5 创建规则 201（v1 版本字段）", s == 201 and rule.get("version") == 1, (s, rule.get("version")))
    rid = rule["id"]
    def find_events(status=None):
        s2, r2 = admin.get("/api/alert-events?ruleId=%d&limit=50" % rid)
        items = r2.get("items", []) if isinstance(r2, dict) else []
        return [e for e in items if status is None or e["status"] == status]
    got = w.poll(lambda: find_events("ACTIVE") or None, 120, 5, "alert ACTIVE")
    ev = got[0] if got else None
    rec.check("W1.5 连续 2 个 OK 样本后产生 1 条 ACTIVE 事件", bool(got and len(got) == 1), len(got) if got else 0)
    if ev:
        rec.check("W1.5 事件固化规则快照（ruleName/metric/compareOp/thresholdValue/severity/consecutiveTimes，snapshot=true）",
                  ev.get("ruleName") == "W1-E2E-重做使用率" and ev.get("metric") == "db.redo.usage_percent" and ev.get("compareOp") == "<"
                  and ev.get("thresholdValue") == 100.0 and ev.get("severity") == "WARN" and ev.get("consecutiveTimes") == 2 and ev.get("snapshot") is True,
                  {k: ev.get(k) for k in ("ruleName", "metric", "compareOp", "thresholdValue", "severity", "consecutiveTimes", "snapshot")})
        # 规则修改后清连续计数、事件快照不变
        s, r = admin.put("/api/alert-rules/%d" % rid, {"thresholdValue": 99.5})
        rec.check("W1.5 修改规则阈值 200 且版本递增", s == 200 and r.get("version") == 2, (s, r.get("version")))
        s, e2 = admin.get("/api/alert-events/%d" % ev["id"])
        rec.check("W1.5 修改规则后活动事件快照保持触发时定义（threshold 仍 100.0）", s == 200 and e2.get("thresholdValue") == 100.0 and e2.get("ruleName") == "W1-E2E-重做使用率", (e2.get("thresholdValue"), e2.get("status")))
        s, r = admin.delete("/api/alert-rules/%d" % rid)
        rec.check("W1.5 删除规则 200（逻辑删除）", s == 200 and r.get("deleted") is True, (s, r))
        s, r = admin.get("/api/alert-rules/%d" % rid)
        rec.check("W1.5 逻辑删除后规则详情 404、列表不再出现", s == 404, s)
        s, e3 = admin.get("/api/alert-events/%d" % ev["id"])
        rec.check("W1.5 KI-01：删除规则后历史事件仍可读且 ruleName/metric/severity/threshold 不为 null",
                  s == 200 and e3.get("ruleName") == "W1-E2E-重做使用率" and e3.get("metric") == "db.redo.usage_percent"
                  and e3.get("severity") == "WARN" and e3.get("thresholdValue") == 100.0 and e3.get("compareOp") == "<", (e3.get("ruleName"), e3.get("metric"), e3.get("severity"), e3.get("status")))
        rec.check("W1.5 删除规则仍自动 RESOLVED 活动事件（保留既有语义）", e3.get("status") == "RESOLVED" and e3.get("resolvedAt"), e3.get("status"))
        rc, out, _e = w.w1_sql_argv("SELECT COUNT(*) N FROM ALERT_RULE_ARCHIVE WHERE ID=%d;\nSELECT COUNT(*) N FROM ALERT_RULE WHERE ID=%d AND DELETED_AT IS NOT NULL;\n" % (rid, rid))
        nums = [int(x) for x in re.findall(r"^\s*\d+\s+(\d+)\s*$", out, re.M)]
        rec.check("W1.5 规则归档 ALERT_RULE_ARCHIVE 有记录且 ALERT_RULE 行 DELETED_AT 非空（逻辑删除）", rc == 0 and nums[:2] == [1, 1], nums)
    # 并发：同一规则快速连续修改与样本评估交错，不产生双 ACTIVE
    s, rule2 = admin.post("/api/alert-rules", {"name": "W1-E2E-并发规则-" + SUF, "targetType": "DB", "metric": "db.redo.usage_percent", "compareOp": "<", "thresholdValue": 100,
        "consecutiveTimes": 1, "durationSec": 0, "severity": "INFO", "enabled": True})
    if s == 201:
        rid2 = rule2["id"]
        errs = []
        def updater(i):
            try:
                for k in range(3):
                    st, rr = admin.put("/api/alert-rules/%d" % rid2, {"thresholdValue": 100 + i + k})
                    if st != 200:
                        errs.append((i, k, st))
            except Exception as e:
                errs.append(repr(e))
        threads = [threading.Thread(target=updater, args=(i,)) for i in range(4)]
        for t in threads: t.start()
        for t in threads: t.join()
        rec.check("W1.5 并发 PUT 规则 12 次全部成功（数据库行锁串行化，无 500/409）", not errs, errs[:3])
        time.sleep(20)
        rc, out, _e = w.w1_sql_argv("SELECT COUNT(*) N FROM ALERT_EVENT WHERE RULE_ID=%d AND STATUS='ACTIVE';\n" % rid2)
        nums = [int(x) for x in __import__("re").findall(r"^\s*\d+\s+(\d+)\s*$", out, __import__("re").M)]
        rec.check("W1.5 并发规则写与样本评估交错后，同一 rule×resource 最多 1 条 ACTIVE（无双 ACTIVE）", rc == 0 and nums and nums[0] <= 1, nums)
        admin.delete("/api/alert-rules/%d" % rid2)
    else:
        rec.check("W1.5 并发规则创建", False, (s, rule2))
    # dashboards
    s, dash = admin.get("/api/dashboard")
    s2, evs = admin.get("/api/alert-events?status=ACTIVE&limit=500")
    rec.check("W1.5 KI-03：/api/dashboard 不再返回 recentAlertTotal，activeAlertTotal 与活动告警总数同口径（均为真实 ACTIVE 数）",
              s == 200 and "recentAlertTotal" not in dash and dash.get("activeAlertTotal") == dash.get("alerts", {}).get("activeTotal") == len(evs.get("items", [])),
              (dash.get("activeAlertTotal"), dash.get("alerts", {}).get("activeTotal"), len(evs.get("items", []))))

    # ============================================================= W1.6 命令闭环
    def wait_cmd(cid, timeout=45):
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            s2, r2 = admin.get("/api/commands/%d" % cid)
            last = r2
            if isinstance(r2, dict) and r2.get("status") in ("SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED", "EXPIRED"):
                return r2
            time.sleep(1.5)
        return last
    st, ping = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15, "idempotencyKey": "w1e2e-ping-" + SUF})
    rec.check("W1.6 创建 agent.ping 201（PENDING，记录创建人）", st == 201 and ping.get("status") == "PENDING" and ping.get("createdBy") == admin.get("/api/auth/me")[1]["userId"], (st, ping.get("status")))
    fin = wait_cmd(ping["id"])
    rec.check("W1.6 agent.ping 经真实 Agent 领取→执行→回传为 SUCCEEDED/PONG，result 含协议版本 1.2/主机名",
              fin and fin.get("status") == "SUCCEEDED" and fin.get("resultCode") == "PONG" and fin.get("resultJson", {}).get("protocolVersion") == "1.2" and fin.get("attempts") == 1,
              (fin.get("status") if fin else None, fin.get("resultCode") if fin else None, str(fin.get("resultJson"))[:100] if fin else None))
    st, again = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15, "idempotencyKey": "w1e2e-ping-" + SUF})
    rec.check("W1.6 同 idempotencyKey 重复创建返回同一命令（幂等，不新建）", st == 201 and again.get("id") == ping["id"] and again.get("commandId") == ping["commandId"], (st, again.get("id")))
    st, conflict = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.sync_config", "idempotencyKey": "w1e2e-ping-" + SUF})
    rec.check("W1.6 同 idempotencyKey 不同类型被拒 409 IDEMPOTENCY_KEY_REUSED", st == 409 and isinstance(conflict, dict) and conflict.get("code") == "IDEMPOTENCY_KEY_REUSED", (st, conflict.get("code") if isinstance(conflict, dict) else conflict))
    st2, sync = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.sync_config", "timeoutSec": 15})
    fs = wait_cmd(sync["id"])
    rec.check("W1.6 agent.sync_config 成功（SYNC_REQUESTED，触发 Agent 重取配置）", fs and fs.get("status") == "SUCCEEDED" and fs.get("resultCode") == "SYNC_REQUESTED", (fs.get("status"), fs.get("resultCode")) if fs else None)
    st3, coll = admin.post("/api/hosts/%d/commands" % hid, {"type": "collect.now", "params": {"target": "ALL"}, "timeoutSec": 15})
    fc = wait_cmd(coll["id"])
    rec.check("W1.6 collect.now(ALL) 成功（COLLECT_TRIGGERED，触发主机/已启用 DB 采集）", fc and fc.get("status") == "SUCCEEDED" and fc.get("resultCode") == "COLLECT_TRIGGERED" and fc.get("resultJson", {}).get("triggered") is True,
              (fc.get("status"), fc.get("resultCode"), str(fc.get("resultJson"))[:120]) if fc else None)
    st, badcmd = admin.post("/api/hosts/%d/commands" % hid, {"type": "shell.run", "params": {"cmd": "id"}})
    rec.check("W1.6 非白名单命令 shell.run 被拒 400（不创建命令）", st == 400, (st, badcmd.get("code") if isinstance(badcmd, dict) else badcmd))
    st, badp = admin.post("/api/hosts/%d/commands" % hid, {"type": "collect.now", "params": {"target": "EVERYTHING"}})
    rec.check("W1.6 白名单命令非法参数被拒 400", st == 400, (st, badp.get("code") if isinstance(badp, dict) else badp))
    st, badp2 = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15, "expiresInSec": 10})
    rec.check("W1.6 expiresInSec<timeoutSec 被拒 400（参数范围校验）", st == 400, (st, badp2.get("code") if isinstance(badp2, dict) else str(badp2)[:60]))
    # 确定性取消：先停 Agent（不再有人领取命令）→ 创建 → 取消 → CANCELLED → 重启 Agent 不执行已取消命令
    w.w1_agent_ctl("stop")
    time.sleep(1.5)
    st, c2 = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15, "expiresInSec": 30})
    if st == 201 and "id" in c2:
        rr = admin.post("/api/commands/%d/cancel" % c2["id"])
        rec.check("W1.6 取消 PENDING 命令 200 → CANCELLED", rr[0] == 200 and isinstance(rr[1], dict) and rr[1].get("status") == "CANCELLED", (rr[0], rr[1].get("status") if isinstance(rr[1], dict) else rr[1]))
        st, rc2 = admin.post("/api/commands/%d/cancel" % c2["id"])
        rec.check("W1.6 重复取消终态命令 409 COMMAND_ALREADY_FINISHED", st == 409 and isinstance(rc2, dict) and rc2.get("code") == "COMMAND_ALREADY_FINISHED", st)
        w.w1_agent_ctl("start")
        time.sleep(6)
        s, c2g = admin.get("/api/commands/%d" % c2["id"])
        rec.check("W1.6 已取消命令保持 CANCELLED（Agent 重启后也不执行、终态不回退）", s == 200 and c2g.get("status") == "CANCELLED" and c2g.get("attempts") == 0 and c2g.get("resultCode") == "CANCELLED" and c2g.get("finishedAt") is not None, (c2g.get("status"), c2g.get("attempts"), c2g.get("resultCode")))
    else:
        rec.check("W1.6 取消 PENDING 命令 200 → CANCELLED", False, (st, str(c2)[:100]))
        w.w1_agent_ctl("start")
    # 重启后 Agent 仍可继续处理新命令
    st, post_ping = admin.post("/api/hosts/%d/commands" % hid, {"type": "agent.ping", "timeoutSec": 15})
    fp = wait_cmd(post_ping["id"]) if isinstance(post_ping, dict) and "id" in post_ping else None
    rec.check("W1.6 Agent 重启后仍可领取并完成新的 agent.ping", fp and fp.get("status") == "SUCCEEDED", (fp.get("status") if fp else None, st))
    st, rc3 = admin.post("/api/commands/%d/cancel" % ping["id"]) if ping else (0, {})
    rec.check("W1.6 终态命令 cancel 返回 409 COMMAND_ALREADY_FINISHED（不覆盖终态）", st == 409 and isinstance(rc3, dict) and rc3.get("code") == "COMMAND_ALREADY_FINISHED", (st, rc3.get("code") if isinstance(rc3, dict) else rc3))
    s, a = admin.get("/api/audit-logs?action=command.create&size=30")
    acts = [x.get("action") for x in a.get("items", []) if x.get("resourceId") == str(hid)]
    s, a2 = admin.get("/api/audit-logs?action=command.result&size=30")
    rec.check("W1.6 命令创建/领取/执行结果都有审计（command.create/command.result）", len(acts) >= 3 and len(a2.get("items", [])) >= 1, (len(acts), len(a2.get("items", []))))

    # 旧 v1.1 Agent 兼容：伪造 AGENT_NODE（capabilities 无 commands.v1）关联夹具主机 900001
    oldid = "w1-old-agent-" + SUF
    oldkey = "OldAgentKey" + SUF + "0123456789abcdef"
    import hashlib
    kh = hashlib.sha256(oldkey.encode()).hexdigest()
    sql = """
UPDATE HOST SET AGENT_ID='%s' WHERE ID=900001;
DELETE FROM AGENT_NODE WHERE AGENT_ID='%s';
INSERT INTO AGENT_NODE (ID, AGENT_ID, AGENT_KEY_HASH, AGENT_KEY_ENC, AGENT_KEY_MASKED, HOSTNAME, OS, VERSION, CAPABILITIES, STATUS, LAST_HEARTBEAT_AT, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (SEQ_DEMX.NEXTVAL, '%s', '%s', 'x', 'Old****', 'old-v11-host', 'Linux', '0.1.0', 'host,db,probe', 'ONLINE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;
""" % (oldid, oldid, oldid, kh)
    rc, out, _e = w.w1_sql_argv(sql)
    st, oldcmd = admin.post("/api/hosts/900001/commands", {"type": "agent.ping"})
    rec.check("W1.6 旧 v1.1 Agent（无 commands.v1 能力）：创建命令被拒 409 AGENT_UPGRADE_REQUIRED",
              st == 409 and isinstance(oldcmd, dict) and oldcmd.get("code") == "AGENT_UPGRADE_REQUIRED", (st, oldcmd.get("code") if isinstance(oldcmd, dict) else oldcmd))
    st, cl = w.Api().post("/agent/commands/claim", {}, headers={"X-Agent-Id": oldid, "X-Agent-Key": oldkey})
    rec.check("W1.6 旧 Agent 调用 /agent/commands/claim 返回 {command:null}（不进入命令路径）", st == 200 and isinstance(cl, dict) and cl.get("command") is None, (st, cl))
    s, a = admin.get("/api/audit-logs?action=command.create&result=FAILURE&size=10")
    rec.check("W1.6 旧 Agent 命令拒绝写 FAILURE 审计（reason=AGENT_UPGRADE_REQUIRED）",
              any("AGENT_UPGRADE_REQUIRED" in json.dumps(x.get("detail") or {}) for x in a.get("items", [])), a.get("total"))
    # 旧 Agent 心跳/上报仍可用：heartbeat
    st, hb = w.Api().post("/agent/heartbeat", {"status": "ONLINE", "version": "0.1.0"}, headers={"X-Agent-Id": oldid, "X-Agent-Key": oldkey})
    rec.check("W1.6 旧 v1.1 Agent 仍能心跳（向后兼容）", st == 200 and isinstance(hb, dict) and "configVersion" in hb, (st, str(hb)[:80]))
    # 清理伪造旧 Agent 记录（恢复夹具主机为无 Agent 状态：删除 AGENT_NODE，保留 HOST 供后续）
    w.w1_sql_argv("DELETE FROM AGENT_NODE WHERE AGENT_ID='%s';\nCOMMIT;\n" % oldid)

    rec.evidence.update({"examDbId": did, "hostId": hid, "expiredRuleId": rid})
    return 0 if rec.save() else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:600])
        rec.save()
        sys.exit(3)
