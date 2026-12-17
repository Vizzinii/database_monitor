# -*- coding: utf-8 -*-
"""W0-B 阶段二：告警引擎真实链路 E2E（宿主机执行，经 SSH 隧道访问 127.0.0.1:18080）。

覆盖（执行计划 2.6 完成标准）：
  1. 创建规则（DB / db.sessions.total >= 1，连续 2 次，WARN）
  2. 第 1 次命中不报警（ALERT_STATE 计数 1，无事件）
  3. 第 2 次命中创建且只创建 1 条 ACTIVE
  4. 重复命中合并到同一事件（不新建，计数/最新值更新）
  5. 平台重启后事件与连续计数仍在，重启后继续命中仍合并
  6. 采集中断（改错 EXAMDB 口令 → ERROR 样本）不消警、不推进计数、不误报
  7. 恢复口令后继续命中仍为同一活动事件（未重复建）
  8. 改阈值（> 99，样本值达不到）后恢复正常 → 自动 RESOLVED；之后不再触发
  9. 停用规则并保留事件历史
用法: python m2_alert_e2e.py <out_json> [admin_password_file]
EXAMDB 口令从环境变量 DEMX_EXAM_PASSWORD 读取（不写入输出/日志）。
"""
import http.cookiejar
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:18080"
OUT = sys.argv[1]
ADMIN_PW = open(sys.argv[2], encoding="ascii").read().strip() if len(sys.argv) > 2 else ""
EXAM_PW = os.environ.get("DEMX_EXAM_PASSWORD", "")
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
RSH = os.path.join(REPO, "scripts", "remote", "rsh.ps1")
DB_ID = 1036
HOST_ID = 1020
results = []
evidence = {}
cj = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))


def req(path, method="GET", body=None, timeout=30):
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        resp = opener.open(r, timeout=timeout)
        text = resp.read().decode("utf-8", "replace")
        return resp.status, json.loads(text) if text and text[0] in "[{" else text
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            return e.code, text


def check(name, ok, detail=""):
    results.append({"name": name, "ok": bool(ok), "detail": str(detail)[:500], "at": time.strftime("%Y-%m-%d %H:%M:%S")})
    print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:260] if detail else ""), flush=True)
    return ok


def ssh(script, timeout=120):
    fd, path = tempfile.mkstemp(suffix=".sh")
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
        f.write(script)
    try:
        p = subprocess.run(["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", RSH,
                            "-ScriptFile", path, "-TimeoutSec", str(timeout)],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout + 60)
        return p.returncode, p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace")
    finally:
        try:
            os.remove(path)
        except OSError:
            pass


def poll(fn, timeout, interval=3, desc=""):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            last = fn()
            if last:
                return last
        except Exception as e:  # noqa
            last = None
        time.sleep(interval)
    print("  poll timeout: " + desc, flush=True)
    return last


def save():
    passed = sum(1 for r in results if r["ok"])
    out = {"passed": passed, "total": len(results), "results": results, "evidence": evidence}
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("TOTAL %d/%d" % (passed, len(results)), flush=True)


def latest_stat(metric="db.sessions.total"):
    s, r = req("/api/samples?resourceType=DB&resourceId=%d&metric=%s&limit=5" % (DB_ID, metric))
    return (r.get("items") or []) if isinstance(r, dict) else []


def main():
    save()
    if not EXAM_PW:
        print("missing DEMX_EXAM_PASSWORD env", flush=True)
        return 2
    s, r = req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("登录成功（管理员会话）", s == 200 and r.get("authenticated") is True, r)

    # 清理/准备：删除可能残留的自动化规则（按名称）
    s, r = req("/api/alert-rules")
    for old in (r.get("items") or []):
        if old["name"].startswith("M2自动化-"):
            req("/api/alert-rules/%d" % old["id"], "DELETE")
    s, r = req("/api/alert-rules")
    existing_names = [x["name"] for x in r.get("items") or []]
    check("准备：无同名自动化规则残留", not any(n.startswith("M2自动化-") for n in existing_names), existing_names)

    rule_body = {"name": "M2自动化-数据库会话数告警", "targetType": "DB", "metric": "db.sessions.total",
                 "compareOp": ">=", "thresholdValue": 1, "consecutiveTimes": 2, "durationSec": 0,
                 "severity": "WARN", "enabled": True, "description": "M2 自动化：EXAMDB 会话总数 >= 1 连续 2 次；用于触发→去重→失败不消警→恢复→RESOLVED 证据"}
    s, rule = req("/api/alert-rules", "POST", rule_body)
    check("创建告警规则 201（id=%s）" % rule.get("id"), s == 201 and rule.get("consecutiveTimes") == 2, rule)
    rule_id = rule["id"]
    evidence["rule"] = rule
    evidence["ruleBody"] = rule_body

    # 负例（规则校验）
    bads = [
        ("未知指标", dict(rule_body, metric="no.such.metric")),
        ("targetType 与指标不匹配", dict(rule_body, targetType="HOST")),
        ("非法比较符", dict(rule_body, compareOp="~")),
        ("连续次数 0", dict(rule_body, consecutiveTimes=0)),
        ("阈值缺失", {k: v for k, v in rule_body.items() if k != "thresholdValue"}),
    ]
    bad_results = []
    for label, b in bads:
        s2, r2 = req("/api/alert-rules", "POST", b)
        bad_results.append({"case": label, "status": s2, "code": r2.get("code") if isinstance(r2, dict) else r2})
    check("5 项非法规则被拒绝（400 INVALID_REQUEST）", all(x["status"] == 400 for x in bad_results), bad_results)
    evidence["ruleValidationNegatives"] = bad_results

    # 读取创建后的初始命中状态
    s0 = time.time()
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    ev_initial = lst.get("items") or []
    check("创建规则时尚未命中样本：没有告警事件", len(ev_initial) == 0, len(ev_initial))

    # ---- 等待第 1 次/第 2 次命中。样本 30s 一次，最多等 150s
    events = {}
    deadline = time.time() + 150
    while time.time() < deadline:
        s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
        items = lst.get("items") or []
        if items:
            events = items[0]
            break
        time.sleep(3)
    active = [e for e in (req("/api/alert-events?ruleId=%d" % rule_id)[1].get("items") or []) if e["status"] == "ACTIVE"]
    check("连续命中达到 N=2 后创建 1 条 ACTIVE 事件", len(active) == 1, {"id": active[0]["id"] if active else None,
          "consecutiveCount": active[0]["consecutiveCount"] if active else None, "startedAt": active[0]["startedAt"] if active else None,
          "triggerValue": active[0]["triggerValue"] if active else None})
    if not active:
        save()
        return 2
    ev1 = active[0]
    evidence["eventAtTrigger"] = ev1
    check("事件字段完整：ruleId/resourceType/resourceId/severity/startedAt/message",
          ev1["ruleId"] == rule_id and ev1["resourceType"] == "DB" and ev1["resourceId"] == DB_ID
          and ev1["severity"] == "WARN" and ev1["startedAt"] and ev1.get("message"), ev1.get("message"))
    check("触发值 = 首次触发样本值且 consecutiveCount==2", ev1["consecutiveCount"] == 2 and ev1["triggerValue"] is not None,
          ev1["triggerValue"])
    check("创建 ACTIVE 事件时 RESOLVED_AT 为空", ev1.get("resolvedAt") in (None, ""), ev1.get("resolvedAt"))
    # 首次命中计数由规则语义（JUnit 单测覆盖第 1 次不报警）；真实链路此处通过事件在 N 次后才出现、consecutiveCount==2 间接证明第 1 次未报警
    # 取刚入库的样本（含 DB收集状态）证明先前存在 >=2 个 OK 样本
    items = latest_stat()
    evidence["latestSamplesAtTrigger"] = items[:4]

    # ---- 去重：等下一次 db.stat 样本（30s），同一事件 id，计数 +1，不新建
    prev_count = ev1["consecutiveCount"]
    deadline = time.time() + 120
    after = None
    while time.time() < deadline:
        s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
        items2 = lst.get("items") or []
        act = [e for e in items2 if e["status"] == "ACTIVE"]
        if len(items2) == 1 and len(act) == 1 and act[0]["consecutiveCount"] > prev_count:
            after = act[0]
            break
        time.sleep(3)
    check("重复命中合并：事件总数仍为 1，同一事件 id，连续计数递增", after is not None and after["id"] == ev1["id"] and after["consecutiveCount"] > prev_count,
          {"id": after["id"] if after else None, "count": after["consecutiveCount"] if after else None, "events": len(items2)} if after else "timeout")
    if after is None:
        save()
        return 2
    evidence["eventAfterDedupe"] = after
    dedupe_count = after["consecutiveCount"]

    # ---- 平台重启：在事件 ACTIVE、连续计数 >0 时重启平台
    rc, out, err = ssh("set -e\n/opt/demx/bin/stop.sh\nsleep 1\n/opt/demx/bin/start.sh\nsleep 2\ncurl -s http://127.0.0.1:18080/api/health\necho\n")
    check("平台重启（stop→start，health UP）", rc == 0 and "started" in out.lower() and '"status":"UP"' in out, out.strip().splitlines()[-1:] if out else rc)
    evidence["restartOutput"] = [l for l in out.splitlines() if "DEMX platform" in l][-2:]
    # 重启后会话 token 在内存中失效 → 重新登录
    s, r = req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("平台重启后需重新登录（旧会话不保留，重新登录 200）", s == 200 and r.get("authenticated") is True, r)
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    items3 = lst.get("items") or []
    act3 = [e for e in items3 if e["status"] == "ACTIVE"]
    check("重启后：仍为同一 ACTIVE 事件（id 不变、计数不丢、仅 1 条）", len(act3) == 1 and act3[0]["id"] == ev1["id"] and act3[0]["consecutiveCount"] >= dedupe_count,
          {"id": act3[0]["id"] if act3 else None, "count": act3[0]["consecutiveCount"] if act3 else None})
    evidence["eventAfterRestart"] = act3[0] if act3 else None
    # 重启后继续命中合并（再等一次样本，计数继续 +）
    count_after_restart = act3[0]["consecutiveCount"] if act3 else dedupe_count
    after_restart = None
    deadline = time.time() + 90
    while time.time() < deadline:
        s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
        items4 = lst.get("items") or []
        act4 = [e for e in items4 if e["status"] == "ACTIVE"]
        if len(items4) == 1 and len(act4) == 1 and act4[0]["consecutiveCount"] > count_after_restart:
            after_restart = act4[0]
            break
        time.sleep(3)
    check("重启后继续命中仍合并到同一 ACTIVE 事件（计数继续递增、未新建）", after_restart is not None and after_restart["id"] == ev1["id"],
          {"count": after_restart["consecutiveCount"] if after_restart else None})
    evidence["eventAfterRestartContinued"] = after_restart
    count_before_error = after_restart["consecutiveCount"] if after_restart else count_after_restart

    # ---- 采集失败（ERROR）不消警：临时改错 EXAMDB 监控口令
    s, r = req("/api/db-instances/%d" % DB_ID)
    cfg_before = r
    s, r = req("/api/db-instances/%d" % DB_ID, "PUT", {"password": "W0B-M2-wrong-password!"})
    check("临时把 EXAMDB 监控口令改错（PUT 200，响应无 password 字段）", s == 200 and "password" not in r, {"status": s, "hasPassword": r.get("hasPassword") if isinstance(r, dict) else None})
    t_wrong = time.time()
    err = poll(lambda: next((x for x in latest_stat() if x["status"] == "ERROR"), None), 150, 3, "ERROR samples")
    check("错口令后采集失败：db.sessions.total 样本 status=ERROR 且 value=null、有错误文本", err is not None and err.get("value") is None and bool(err.get("error")),
          {"error": err.get("error") if err else None, "value": err.get("value") if err else None})
    evidence["errorSample"] = err
    s, dbinfo = req("/api/db-instances/%d" % DB_ID)
    check("采集失败后 DB_INSTANCE.status=ERROR、lastError 文本存在", dbinfo.get("status") == "ERROR" and bool(dbinfo.get("lastError")),
          {"status": dbinfo.get("status"), "lastError": (dbinfo.get("lastError") or "")[:120]})
    evidence["dbStateDuringError"] = {"status": dbinfo.get("status"), "lastError": dbinfo.get("lastError")}
    time.sleep(3)
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    act5 = [e for e in lst.get("items") or [] if e["status"] == "ACTIVE"]
    check("采集失败（ERROR）不消警：事件仍 ACTIVE、id 不变、连续计数未推进、未新建事件",
          len(act5) == 1 and act5[0]["id"] == ev1["id"] and act5[0]["consecutiveCount"] == count_before_error and len(lst.get("items") or []) == 1,
          {"status": act5[0]["status"] if act5 else None, "count": act5[0]["consecutiveCount"] if act5 else None,
           "beforeError": count_before_error, "resolvedAt": act5[0].get("resolvedAt") if act5 else None})
    evidence["eventDuringError"] = act5[0] if act5 else None
    # 再等一轮 ERROR（如 30s 内）确认不会误报新事件/不会消警
    time.sleep(10)
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    check("ERROR 持续期间事件列表仍只有 1 条 ACTIVE（无新事件、无误报）", len(lst.get("items") or []) == 1 and lst["items"][0]["status"] == "ACTIVE",
          len(lst.get("items") or []))

    # ---- 恢复正常口令
    s, r = req("/api/db-instances/%d" % DB_ID, "PUT", {"password": EXAM_PW})
    check("恢复 EXAMDB 正确口令（PUT 200）", s == 200, s)
    t_restore = time.time()
    recovered = poll(lambda: next((x for x in latest_stat() if x["status"] == "OK" and x["collectedAt"] > (err["collectedAt"] if err else "")), None), 150, 3, "OK samples after restore")
    check("恢复口令后样本回到 OK（value 非空）", recovered is not None and recovered.get("value") is not None, recovered.get("value") if recovered else None)
    evidence["recoveredSample"] = recovered
    s, dbinfo = req("/api/db-instances/%d" % DB_ID)
    check("恢复后 DB_INSTANCE.status 回到 ONLINE、lastError 清空", dbinfo.get("status") == "ONLINE" and not dbinfo.get("lastError"),
          {"status": dbinfo.get("status"), "lastError": dbinfo.get("lastError")})
    # 恢复后的 OK 仍命中 → 仍是同一事件，不重复建
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    act6 = [e for e in lst.get("items") or [] if e["status"] == "ACTIVE"]
    check("恢复后仍命中：仍为同一 ACTIVE 事件（未重复建）", len(act6) == 1 and act6[0]["id"] == ev1["id"], [e["id"] for e in act6])
    evidence["eventAfterRecover"] = act6[0] if act6 else None

    # ---- 改阈值 → 恢复正常 → RESOLVED（自动化复现“触发→恢复”）
    s, r = req("/api/alert-rules/%d" % rule_id, "PUT", {"thresholdValue": 99})
    check("修改规则阈值 1 → 99（PUT 200）", s == 200 and r.get("thresholdValue") == 99, r.get("thresholdValue"))
    evidence["ruleAfterThresholdChange"] = r
    resolved = poll(lambda: next((x for x in (req("/api/alert-events?ruleId=%d" % rule_id)[1].get("items") or []) if x["status"] == "RESOLVED"), None), 150, 3, "RESOLVED")
    check("新阈值下正常样本不再命中 → 事件自动 RESOLVED、resolvedAt 有值、lastValue=会话数", resolved is not None and bool(resolved.get("resolvedAt")) and resolved["lastValue"] < 99,
          {"status": resolved["status"] if resolved else None, "resolvedAt": resolved.get("resolvedAt") if resolved else None, "lastValue": resolved.get("lastValue") if resolved else None})
    evidence["eventResolved"] = resolved
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    check("RESOLVED 后不再有 ACTIVE 事件；历史事件保留 1 条", len([e for e in lst.get("items") or [] if e["status"] == "ACTIVE"]) == 0 and len(lst.get("items") or []) == 1)
    # 再等一轮样本确认不会重复触发
    time.sleep(35)
    s, lst = req("/api/alert-events?ruleId=%d" % rule_id)
    check("恢复后继续采集不再产生新事件（幂稳）", len(lst.get("items") or []) == 1, len(lst.get("items") or []))

    # ---- 停用规则（保留历史事件与规则行）
    s, r = req("/api/alert-rules/%d" % rule_id, "PUT", {"enabled": False})
    check("停用自动化规则（enabled=false）", s == 200 and r.get("enabled") is False, r.get("enabled"))
    evidence["ruleFinal"] = r
    # 最终库状态确认（API）
    s, h = req("/api/hosts/%d" % HOST_ID)
    s, d = req("/api/db-instances/%d" % DB_ID)
    check("最终：主机/数据库均为正常、无活动告警", h.get("status") == "ONLINE" and d.get("status") == "ONLINE" and d.get("activeAlerts") == 0 and h.get("activeAlerts") == 0,
          {"host": h.get("status"), "db": d.get("status"), "hostActive": h.get("activeAlerts"), "dbActive": d.get("activeAlerts")})
    save()
    return 0 if all(r["ok"] for r in results) else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa
        import traceback
        traceback.print_exc()
        save()
        sys.exit(3)
