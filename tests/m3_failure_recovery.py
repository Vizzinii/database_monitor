# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.4）：失败/恢复/持久化/配置下发/告警触发-去重-失败不消警-恢复 验收（fresh 实例 18081）。

步骤：
  A. 基线 + 平台重启（旧会话 401、样本/配置/告警不丢、重启后继续出样本）
  B. Agent 重启（不重复注册：AGENT_NODE=1、agentId 不变、继续上报）
  C. 采集频率下发 60→10s 生效（db.stat 实际样本间隔 ≤15s，configVersion 递增）
  D. 告警规则（db.sessions.total >= 1 连续 2 次）→ 第 2 次才建 1 条 ACTIVE → 重复命中合并
     → 平台重启后仍 ACTIVE 同一事件 → 改错口令 ERROR 期间不消警/不误报 → 还原口令仍同一事件
     → 阈值改 999 → 恢复自动 RESOLVED → 停用规则
  E. 还原采集频率 10→60
用法：$env:DEMX_EXAM_PASSWORD='<EXAMDB 口令>'; python tests/m3_failure_recovery.py
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from m3_common import Api, Recorder, admin_pw, fresh_sql, ids, out_dir, reset_ids, ssh  # noqa: E402

OUT_DIR = out_dir()
EXAM_PW = os.environ.get("DEMX_EXAM_PASSWORD", "")
rec = Recorder(os.path.join(OUT_DIR, "failure_recovery_result.json"), "W0-B M3 失败/恢复/持久化/告警验收（fresh 18081）")
FRSH = "/home/demxdev/m3-fresh"
RESTART_PLATFORM = (
    "export DEMX_HOME=%s/opt\n%s/opt/bin/stop.sh\nsleep 1\n%s/opt/bin/start.sh\necho RESTART_DONE_PLATFORM\n"
    "curl -sS --max-time 5 http://127.0.0.1:18081/api/health; echo\n" % (FRSH, FRSH, FRSH)
)
RESTART_AGENT = (
    "export DEMX_AGENT_HOME=%s/agent\n%s/agent/bin/stop.sh\n%s/agent/bin/start.sh\necho RESTART_DONE_AGENT\n" % (FRSH, FRSH, FRSH)
)
api = Api()


def scalar(txt, name):
    import re
    m = re.search(r"(?m)^\s*\d+\s+" + name + r"=(\S+)", txt)
    return m.group(1) if m else None


def sql_probe():
    rc, out, err = fresh_sql(
        "select 'SAMPLES='||COUNT(*) from METRIC_SAMPLE;\n"
        "select 'BATCHES='||COUNT(*) from INGEST_BATCH;\n"
        "select 'AGENTS='||COUNT(*) from AGENT_NODE;\n"
        "select 'DBS='||COUNT(*) from DB_INSTANCE;\n"
        "select 'CV='||CONFIG_VERSION from CONFIG_STATE;\n"
        "select 'AGENTS_ONLINE='||COUNT(*) from AGENT_NODE where STATUS='ONLINE';\n"
        "select 'EVENTS='||COUNT(*) from ALERT_EVENT;\n"
        "select 'RULES='||COUNT(*) from ALERT_RULE;\n")
    keys = ["SAMPLES", "BATCHES", "AGENTS", "DBS", "CV", "AGENTS_ONLINE", "EVENTS", "RULES"]
    return {k: scalar(out, k) for k in keys}, out


def login_fresh():
    return api.login()


def main():
    rec.save()
    if not EXAM_PW:
        print("missing DEMX_EXAM_PASSWORD env", flush=True)
        return 2
    ok, r = login_fresh()
    rec.check("登录 fresh 实例（18081）管理员会话", ok, r)
    fid = ids(api)
    host_id, db_id, agent_id = fid["host_id"], fid["db_id"], fid["agent_id"]
    rec.evidence["ids"] = {"hostId": host_id, "dbId": db_id, "agentId": agent_id}
    s, hb = api.get("/api/hosts")
    rec.check("前置：fresh host ONLINE、DB EXAMDB ONLINE、Agent ONLINE", fid["host"].get("status") == "ONLINE" and fid["db"].get("status") == "ONLINE" and fid["agent"].get("status") == "ONLINE",
              {"host": fid["host"].get("status"), "db": fid["db"].get("status"), "agent": fid["agent"].get("status")})

    # ---------- A. 平台重启持久化 ----------
    before, raw = sql_probe()
    rec.evidence["beforePlatformRestart"] = before
    print("before restart:", before, flush=True)
    rc, out, err = ssh(RESTART_PLATFORM, timeout=120)
    rec.check("fresh 平台 stop → start（health UP，RESTART_DONE_PLATFORM）", rc == 0 and "RESTART_DONE_PLATFORM" in out and '"status":"UP"' in out,
              [l for l in out.splitlines() if "DEMX platform" in l or '"status"' in l][-3:])
    t_restart = time.time()
    # W1 语义更新（2026-12-18，W1 Gate #2）：会话从 W0-B 的 JVM 内存态升级为 USER_SESSION 持久会话。
    # 原断言“平台重启后旧会话失效→401”与 W1 要求“平台重启后会话可恢复（未过期）”相反，故更新为等价的
    # 更强断言：重启后旧 Cookie 仍有效（200）；随后 logout 必须立即撤销该会话（401）；再重新登录成功。
    # 对应 W1 用例见 tests/w1_auth_rbac.py 的“重启后未过期的 DB 会话仍有效/logout 立即失效”。
    s_old, r_old = api.get("/api/hosts")
    rec.check("W1 语义：平台重启后未过期的持久会话仍有效（旧 Cookie 访问 /api/hosts → 200，会话从 DB 恢复）",
              s_old == 200 and isinstance(r_old, dict) and "items" in r_old, {"status": s_old, "items": len(r_old.get("items") or []) if isinstance(r_old, dict) else None})
    old_api_save = api
    s_lo, r_lo = api.post("/api/auth/logout", {})
    s_after_logout, _ = old_api_save.get("/api/hosts")
    rec.check("W1 语义：重启恢复的会话 logout 后立即失效（旧 Cookie → 401 UNAUTHENTICATED）",
              s_lo == 200 and s_after_logout == 401, {"logout": s_lo, "after": s_after_logout})
    globals()["api"] = Api()
    ok, r = login_fresh()
    rec.check("重启后重新登录成功", ok, r)
    after, raw = sql_probe()
    rec.evidence["afterPlatformRestart"] = after
    rec.check("SQL：重启后样本/批次/Agent/DB 数量未减少、AGENT_NODE 仍 1（无重复注册）、CONFIG_VERSION 未回退",
              int(after["SAMPLES"]) >= int(before["SAMPLES"]) and int(after["BATCHES"]) >= int(before["BATCHES"])
              and after["AGENTS"] == "1" and after["DBS"] == "1" and int(after["CV"]) >= int(before["CV"]), {"before": before, "after": after})
    s, dbs = api.get("/api/db-instances")
    # W1.4 语义更新：默认频率集合新增 3 个 W1 新族键（默认 60）；旧 4 键保持 60/60/600/60，凭据仍在。
    rec.check("重启后配置仍在：EXAMDB 实例、默认频率 旧4键60/60/600/60 + W1新3键60、hasPassword=true（凭据未丢）",
              any(d.get("name") == "EXAMDB" and all(d.get("frequencies", {}).get(k) == v for k, v in {"gather_db_info_freq": 60, "gather_db_stat_freq": 60, "gather_db_tablespace_freq": 600, "gather_db_arch_freq": 60, "gather_db_memory_freq": 60, "gather_db_redo_freq": 60, "gather_db_trx_freq": 60}.items()) and d.get("hasPassword") is True for d in dbs.get("items") or []),
              [d.get("name") for d in dbs.get("items") or []])
    # 重启后新样本继续出现（collect time > restart）
    import datetime
    t_iso = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
    new_samples = None
    deadline = time.time() + 90
    while time.time() < deadline:
        s, sam = api.get("/api/samples?resourceType=HOST&resourceId=%d&limit=10" % host_id)
        items = sam.get("items") or []
        if items and items[0].get("collectedAt", "") >= t_iso:
            new_samples = items[0]
            break
        time.sleep(3)
    rec.check("平台重启后 Agent 继续上报：出现 collectedAt 晚于重启时刻的新样本", new_samples is not None,
              {"since": t_iso, "latest": (new_samples or {}).get("collectedAt")})
    rec.evidence["newSampleAfterPlatformRestart"] = {k: (new_samples or {}).get(k) for k in ("metric", "value", "status", "collectedAt")}

    # ---------- B. Agent 重启不重复注册 ----------
    rc, st_before, _ = ssh("grep -E 'agentId|agent.id' %s/agent/data/state.properties | head -2" % FRSH, check=False)
    rc, out, err = ssh(RESTART_AGENT, timeout=90)
    rec.check("fresh Agent stop → start 成功（RESTART_DONE_AGENT）", rc == 0 and "RESTART_DONE_AGENT" in out, out.strip().splitlines()[-3:])
    deadline = time.time() + 60
    state_ok = False
    while time.time() < deadline:
        s, ag = api.get("/api/agents")
        items = ag.get("items") or []
        if len(items) == 1 and items[0].get("status") == "ONLINE":
            state_ok = True
            break
        time.sleep(2)
    rc, st_after, _ = ssh("grep -E 'agentId|agent.id' %s/agent/data/state.properties | head -2" % FRSH, check=False)
    rec.check("Agent 重启后：AGENT_NODE 仍 1 条、同一 agentId（state.properties 未变）、状态回到 ONLINE",
              state_ok and st_before.strip() == st_after.strip() and st_after.strip() != "",
              {"before": st_before.strip()[:80], "after": st_after.strip()[:80]})
    after_agent, _ = sql_probe()
    rec.check("Agent 重启后 SQL：AGENTS=1、DBS=1、样本数继续增长（不重复注册/不丢配置）",
              after_agent["AGENTS"] == "1" and after_agent["DBS"] == "1" and int(after_agent["SAMPLES"]) >= int(after["SAMPLES"]),
              {"before": after["SAMPLES"], "after": after_agent["SAMPLES"], "agents": after_agent["AGENTS"]})

    # ---------- C. 采集频率下发 60 → 10s ----------
    s, ccv = api.get("/api/collect-config?scopeType=DB&scopeId=%d" % db_id)
    cv_before = ccv.get("configVersion")
    t_change = time.time()
    s, pcc = api.put("/api/collect-config", {"scopeType": "DB", "scopeId": db_id, "configKey": "gather_db_stat_freq", "configValue": 10})
    rec.check("PUT /api/collect-config：gather_db_stat_freq 60→10s，返回新 configVersion（递增）",
              s == 200 and pcc.get("configValue") == 10 and isinstance(pcc.get("configVersion"), int) and isinstance(cv_before, int) and pcc.get("configVersion", 0) > cv_before,
              {"before": cv_before, "resp": pcc})
    rec.evidence["freqChange"] = {"before": cv_before, "resp": pcc, "at": t_change}
    # 等新频率下的连续样本（db.sessions.total，family db.stat）：至少 3 个样本，间隔 ≤ 15s
    # 注意：变更时旧 60s 周期可能还剩下一次到期点（Agent 采用 lastRunAt+freq），故轮询最多 75s
    import datetime as _dt
    def parse(t):
        # 2026-12-18 返工：服务端可能返回 5 位小数秒，Python 3.10 的 fromisoformat 只接受 3 或 6 位，需先归一化。
        import re as _re
        t = _re.sub(r"\.(\d+)(?=[+-]\d\d:\d\d$|$)", lambda m: "." + (m.group(1) + "000000")[:6], t.strip())
        return _dt.datetime.fromisoformat(t)
    change_iso = _dt.datetime.fromtimestamp(t_change).astimezone().isoformat(timespec="seconds")
    seq = []
    dl = time.time() + 80
    while time.time() < dl:
        s, sam = api.get("/api/samples?resourceType=DB&resourceId=%d&metric=db.sessions.total&limit=20" % db_id)
        items = [x for x in (sam.get("items") or []) if x.get("collectedAt", "") >= change_iso]
        seq = sorted(items, key=lambda x: x.get("collectedAt", ""))
        if len(seq) >= 4:
            break
        time.sleep(5)
    gaps = []
    if len(seq) >= 2:
        gaps = [round((parse(seq[i + 1]["collectedAt"]) - parse(seq[i]["collectedAt"])).total_seconds(), 2) for i in range(len(seq) - 1)]
    rec.check("Agent 采纳新频率：变更后 db.stat 样本出现且相邻采集间隔 ≤15s（原 60s，证明下次上报按新 configVersion 采集）",
              len(seq) >= 4 and all(g <= 15 for g in gaps) and len(gaps) >= 3,
              {"samplesAfterChange": len(seq), "gapsSec": gaps[:8], "collectedAt": [x.get("collectedAt") for x in seq][:6]})
    rec.evidence["freqChange"]["gapsSec"] = gaps
    rec.evidence["freqChange"]["samplesAfterChange"] = len(seq)
    s, ccv2 = api.get("/api/collect-config?scopeType=DB&scopeId=%d" % db_id)
    rec.check("collect-config 读回 gather_db_stat_freq=10", any(str(x.get("configValue")) == "10" and x.get("configKey") == "gather_db_stat_freq" for x in (ccv2.get("items") or [ccv2]) if isinstance(x, dict)),
              str(ccv2)[:160])

    # ---------- D. 告警：触发 → 去重 → 重启持久化 → 失败不消警 → 恢复 → RESOLVED ----------
    s, existing = api.get("/api/alert-rules")
    for old in existing.get("items") or []:
        if old["name"].startswith("M3验收-"):
            api.delete("/api/alert-rules/%d" % old["id"])
    rule_body = {"name": "M3验收-会话数告警", "targetType": "DB", "metric": "db.sessions.total", "compareOp": ">=",
                 "thresholdValue": 1, "consecutiveTimes": 2, "durationSec": 0, "severity": "WARN", "enabled": True,
                 "description": "M3 阶段三验收：fresh 实例触发/去重/失败不消警/恢复自动 RESOLVED"}
    s, rule = api.post("/api/alert-rules", rule_body)
    rec.check("创建告警规则 201（db.sessions.total >= 1，连续 2 次，WARN，enabled）", s == 201 and rule.get("consecutiveTimes") == 2, rule)
    rule_id = rule["id"]
    rec.evidence["rule"] = rule
    ev_id = None
    ev_history = []
    deadline = time.time() + 120
    while time.time() < deadline:
        s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
        items = lst.get("items") or []
        if items:
            ev = items[0]
            ev_history.append(ev)
            ev_id = ev["id"]
            break
        time.sleep(1.5)
    act = [e for e in (ev_history or []) if e["status"] == "ACTIVE"]
    rec.check("连续命中第 2 次才创建 1 条 ACTIVE（事件出现时 consecutiveCount=2 且事件总数=1；首次不报警）",
              len(act) == 1 and act[0].get("consecutiveCount") == 2 and act[0].get("triggerValue") is not None,
              {"id": ev_id, "count": act[0].get("consecutiveCount") if act else None, "startedAt": act[0].get("startedAt") if act else None})
    if not act:
        rec.save()
        return 2
    ev1 = act[0]
    rec.evidence["eventAtTrigger"] = ev1
    # 去重：等下一次命中，同一 id，count>2，仍 1 条
    dl = time.time() + 90
    ev_dedupe = None
    while time.time() < dl:
        s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
        items = lst.get("items") or []
        if len(items) == 1 and items[0]["status"] == "ACTIVE" and items[0]["consecutiveCount"] > ev1["consecutiveCount"]:
            ev_dedupe = items[0]
            break
        time.sleep(1.5)
    rec.check("重复命中合并：同一事件 id、连续计数递增、事件总数仍 1（不新建/不刷屏）",
              ev_dedupe is not None and ev_dedupe["id"] == ev_id, {"id": ev_dedupe["id"] if ev_dedupe else None, "count": ev_dedupe["consecutiveCount"] if ev_dedupe else None})
    rec.evidence["eventAfterDedupe"] = ev_dedupe
    # 在 ACTIVE 时重启平台
    rc, out, err = ssh(RESTART_PLATFORM, timeout=120)
    rec.check("ACTIVE 告警存在时重启 fresh 平台（health UP）", rc == 0 and "RESTART_DONE_PLATFORM" in out and '"status":"UP"' in out,
              [l for l in out.splitlines() if '"status"' in l][-1:])
    ok, r = login_fresh()
    s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
    active_after = [e for e in (lst.get("items") or []) if e["status"] == "ACTIVE"]
    rec.check("平台重启后：同一 ACTIVE 事件仍在（id 不变、计数不丢、仍 1 条）",
              ok and len(active_after) == 1 and active_after[0]["id"] == ev_id and active_after[0]["consecutiveCount"] >= (ev_dedupe or ev1)["consecutiveCount"],
              {"id": active_after[0]["id"] if active_after else None, "count": active_after[0]["consecutiveCount"] if active_after else None})
    rec.evidence["eventAfterRestart"] = active_after[0] if active_after else None
    # 改错口令 → ERROR 不消警
    s, r = api.put("/api/db-instances/%d" % db_id, {"password": "M3-wrong-password-after-rule"})
    rec.check("临时改错 EXAMDB 监控口令（PUT 200，响应无明文 password）", s == 200 and "password" not in json.dumps(r).lower().replace("haspassword", ""), {"status": s, "hasPassword": r.get("hasPassword") if isinstance(r, dict) else None})
    err_sample = None
    dl = time.time() + 90
    while time.time() < dl:
        s, sam = api.get("/api/samples?resourceType=DB&resourceId=%d&metric=db.sessions.total&limit=3" % db_id)
        for x in sam.get("items") or []:
            if x.get("status") == "ERROR" and x.get("value") is None and x.get("error"):
                err_sample = x
                break
        if err_sample:
            break
        time.sleep(2)
    rec.check("错口令后采集失败：db.sessions.total 样本 status=ERROR、value=null、有 error 文本（不写 0）",
              err_sample is not None, {"error": (err_sample or {}).get("error", "")[:120]})
    rec.evidence["errorSample"] = {k: (err_sample or {}).get(k) for k in ("status", "value", "error", "collectedAt")}
    s, d = api.get("/api/db-instances/%d" % db_id)
    rec.check("采集失败后 DB_INSTANCE.status=ERROR、lastError 有文本", d.get("status") == "ERROR" and bool(d.get("lastError")), {"status": d.get("status")})
    # 以“第一轮 ERROR 已经评估完毕”后的状态为基线（改错口令前可能还有一轮正常 OK 样本推进计数，属正常）
    s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
    act0 = [e for e in (lst.get("items") or []) if e["status"] == "ACTIVE"]
    count_before_error = act0[0]["consecutiveCount"] if act0 else None
    rec.evidence["eventAtFirstError"] = act0[0] if act0 else None
    time.sleep(22)  # 再多几轮 ERROR 样本（当前 db.stat 频率 10s）
    s, sam = api.get("/api/samples?resourceType=DB&resourceId=%d&metric=db.sessions.total&status=ERROR&limit=20" % db_id)
    err_items = [x for x in (sam.get("items") or []) if x.get("status") == "ERROR" and x.get("value") is None]
    rec.check("ERROR 期间连续出现多轮失败样本（value=null，有 error 文本）",
              len(err_items) >= 2, {"errorSamples": len(err_items), "first": err_items[0].get("collectedAt") if err_items else None})
    s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
    act_err = [e for e in (lst.get("items") or []) if e["status"] == "ACTIVE"]
    rec.check("采集失败（连续 ERROR 样本）期间：事件仍 ACTIVE、id 不变、计数未推进、事件总数仍 1（不消警、不误报）",
              len(act_err) == 1 and act_err[0]["id"] == ev_id and act_err[0]["consecutiveCount"] == count_before_error and len(lst.get("items") or []) == 1,
              {"status": act_err[0]["status"] if act_err else None, "count": act_err[0]["consecutiveCount"] if act_err else None, "beforeError": count_before_error})
    rec.evidence["eventDuringError"] = act_err[0] if act_err else None
    # 还原正确口令
    s, r = api.put("/api/db-instances/%d" % db_id, {"password": EXAM_PW})
    rec.check("恢复 EXAMDB 正确口令（PUT 200）", s == 200, s)
    ok_sample = None
    dl = time.time() + 90
    while time.time() < dl:
        s, sam = api.get("/api/samples?resourceType=DB&resourceId=%d&metric=db.sessions.total&limit=3" % db_id)
        for x in sam.get("items") or []:
            if x.get("status") == "OK" and x.get("value") is not None and x.get("collectedAt", "") > ((err_sample or {}).get("collectedAt") or ""):
                ok_sample = x
                break
        if ok_sample:
            break
        time.sleep(2)
    rec.check("恢复口令后样本回到 OK（value 非空）", ok_sample is not None, {"value": (ok_sample or {}).get("value"), "collectedAt": (ok_sample or {}).get("collectedAt")})
    s, d = api.get("/api/db-instances/%d" % db_id)
    rec.check("恢复后 DB_INSTANCE.status=ONLINE、lastError 清空", d.get("status") == "ONLINE" and not d.get("lastError"), {"status": d.get("status")})
    s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
    act_rec = [e for e in (lst.get("items") or []) if e["status"] == "ACTIVE"]
    rec.check("恢复后仍命中：仍是同一 ACTIVE 事件 id（未重复新建）", len(act_rec) == 1 and act_rec[0]["id"] == ev_id, [e["id"] for e in act_rec])
    rec.evidence["eventAfterRecover"] = act_rec[0] if act_rec else None
    # 阈值改 999 → 正常样本不再命中 → RESOLVED
    s, rr = api.put("/api/alert-rules/%d" % rule_id, {"thresholdValue": 999})
    rec.check("修改规则阈值 1 → 999（PUT 200）", s == 200 and rr.get("thresholdValue") == 999, rr.get("thresholdValue") if isinstance(rr, dict) else rr)
    resolved = None
    dl = time.time() + 90
    while time.time() < dl:
        s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
        for x in lst.get("items") or []:
            if x["status"] == "RESOLVED":
                resolved = x
                break
        if resolved:
            break
        time.sleep(2)
    rec.check("正常样本（会话数 < 999）自动恢复：事件 RESOLVED、resolvedAt 有值、lastValue<999、consecutiveCount=0",
              resolved is not None and bool(resolved.get("resolvedAt")) and resolved["lastValue"] < 999 and resolved["consecutiveCount"] == 0,
              {"status": resolved["status"] if resolved else None, "resolvedAt": resolved.get("resolvedAt") if resolved else None, "lastValue": resolved.get("lastValue") if resolved else None})
    rec.evidence["eventResolved"] = resolved
    s, lst = api.get("/api/alert-events?ruleId=%d" % rule_id)
    rec.check("RESOLVED 后无 ACTIVE 事件、历史事件保留 1 条", len([e for e in lst.get("items") or [] if e["status"] == "ACTIVE"]) == 0 and len(lst.get("items") or []) == 1, len(lst.get("items") or []))
    # 停用规则留证
    s, rr = api.put("/api/alert-rules/%d" % rule_id, {"enabled": False})
    rec.check("停用 M3 验收规则（enabled=false，历史事件保留）", s == 200 and rr.get("enabled") is False, rr.get("enabled") if isinstance(rr, dict) else rr)
    rec.evidence["ruleFinal"] = rr

    # ---------- E. 还原采集频率 ----------
    s, pcc2 = api.put("/api/collect-config", {"scopeType": "DB", "scopeId": db_id, "configKey": "gather_db_stat_freq", "configValue": 60})
    rec.check("还原 gather_db_stat_freq=60（PUT 200，configVersion 递增）", s == 200 and pcc2.get("configValue") == 60, pcc2)
    s, hh = api.get("/api/hosts/%d" % host_id)
    s, dd = api.get("/api/db-instances/%d" % db_id)
    rec.check("最终：fresh 主机/数据库均 ONLINE、数据库无活动告警", hh.get("status") == "ONLINE" and dd.get("status") == "ONLINE" and dd.get("activeAlerts") == 0,
              {"host": hh.get("status"), "db": dd.get("status"), "dbActiveAlerts": dd.get("activeAlerts")})
    okall = rec.save()
    return 0 if okall else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        rec.save()
        sys.exit(3)
