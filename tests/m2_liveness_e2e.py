# -*- coding: utf-8 -*-
"""W0-B 阶段二：失联判定与“未知”显示真实计时 E2E（执行计划 2.5 / M2）。

步骤：停自研 Agent → 后台 LivenessService 按 SYSTEM_CONFIG 阈值判定
      主机/Agent：mf_invalid_time=180s → AGENT_NODE.OFFLINE / HOST.UNKNOWN
      数据库：db_invalid_time=300s → DB_INSTANCE.UNKNOWN
      期间：首页/主机列表/数据库列表显示“未知”，数值显示“—”（不显示过期缓存/0/正常）；
           代理测试立即 AGENT_OFFLINE（不再等满 12s）。
      再启动 Agent → 心跳/上报写回 ONLINE → 页面恢复“正常”并继续出现新样本。
用法: python m2_liveness_e2e.py <out_json> <shots_dir> [admin_password_file]
注意：脚本会停止再启动测试机上的自研 Agent（进程），耗时为真实阈值计时（约 6 分钟）。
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
SHOTS = sys.argv[2]
ADMIN_PW = open(sys.argv[3], encoding="ascii").read().strip() if len(sys.argv) > 3 else ""
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
RSH = os.path.join(REPO, "scripts", "remote", "rsh.ps1")
HOST_ID, DB_ID = 1020, 1036
os.makedirs(SHOTS, exist_ok=True)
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


def save():
    passed = sum(1 for r in results if r["ok"])
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump({"passed": passed, "total": len(results), "results": results, "evidence": evidence}, f,
                  ensure_ascii=False, indent=2)
    print("TOTAL %d/%d" % (passed, len(results)), flush=True)


def state():
    hs, h = req("/api/hosts/%d" % HOST_ID)
    ds, d = req("/api/db-instances/%d" % DB_ID)
    s, dash = req("/api/dashboard")
    s, agents = req("/api/agents")
    ag = next((a for a in agents.get("items") or [] if a.get("hostId") == HOST_ID), {})
    return {"host": h.get("status"), "db": d.get("status"), "agent": ag.get("status"),
            "hostHeartbeatAgeSec": h.get("heartbeatAgeSec"), "agentHeartbeatAgeSec": ag.get("heartbeatAgeSec"),
            "dashHosts": dash.get("hosts"), "dashDbs": dash.get("databases")}


def shots(page, prefix):
    try:
        page.goto(BASE + "/", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=home-alerts]", timeout=40000)
        time.sleep(0.8)
        page.screenshot(path=os.path.join(SHOTS, prefix + "_home.png"))
        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id]", timeout=60000)
        time.sleep(0.8)
        page.screenshot(path=os.path.join(SHOTS, prefix + "_hosts.png"))
        page.click("a[href='/databases']")
        page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id]", timeout=60000)
        time.sleep(0.8)
        page.screenshot(path=os.path.join(SHOTS, prefix + "_databases.png"))
    except Exception as e:  # noqa
        check("截图 " + prefix, False, str(e)[:300])


def main():
    from playwright.sync_api import sync_playwright
    save()
    s, r = req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("登录成功", s == 200 and r.get("authenticated") is True)
    st0 = state()
    evidence["initial"] = st0
    check("初始：主机/数据库/Agent 均正常 ONLINE", st0["host"] == "ONLINE" and st0["db"] == "ONLINE" and st0["agent"] == "ONLINE", st0)
    s, cfg = req("/api/system-config")
    cfgs = {c["configKey"]: c["configValue"] for c in cfg.get("items") or []}
    evidence["thresholds"] = {k: cfgs.get(k) for k in ("mf_invalid_time", "db_invalid_time", "dem_page_refresh_freq")}
    check("阈值来自系统配置：mf_invalid_time=180s、db_invalid_time=300s",
          cfgs.get("mf_invalid_time") == "180" and cfgs.get("db_invalid_time") == "300", evidence["thresholds"])

    # ---- 停 Agent
    rc, out, err = ssh("set -e\n/home/demxdev/demx-agent/bin/stop.sh\nsleep 2\nif pgrep -f demx-agent.jar >/dev/null; then echo AGENT_STILL_RUNNING; exit 1; fi\necho AGENT_STOPPED\n")
    check("停止自研 Agent 进程（无 demx-agent.jar 进程）", rc == 0 and "AGENT_STOPPED" in out, out.strip().splitlines()[-1:] if out else rc)
    evidence["stopAt"] = time.strftime("%Y-%m-%d %H:%M:%S")
    t0 = time.time()

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", ADMIN_PW)
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)

        # 在阈值前先确认仍是正常（例如 t<120s）
        time.sleep(20)
        st_mid = state()
        evidence["beforeThreshold"] = {"elapsed": round(time.time() - t0, 1), **st_mid}
        check("阈值未到（约 25s）：主机仍 ONLINE 正常，不提前误判", st_mid["host"] == "ONLINE" and st_mid["db"] == "ONLINE", st_mid)

        # 等待主机 UNKNOWN（真实计时）
        host_unknown_at = None
        db_unknown_at = None
        timeline = []
        deadline = time.time() + 420
        last_record = None
        while time.time() < deadline:
            st = state()
            el = round(time.time() - t0, 1)
            if last_record != (st["host"], st["db"], st["agent"]):
                timeline.append({"elapsed": el, **st})
                last_record = (st["host"], st["db"], st["agent"])
            if st["host"] == "UNKNOWN" and st["agent"] == "OFFLINE" and host_unknown_at is None:
                host_unknown_at = el
                evidence["hostUnknownState"] = st
                evidence["hostTimeline"] = list(timeline)
                shots(page, "offline")
                page.click("a[href='/hosts']")
                page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id]", timeout=60000)
                time.sleep(0.5)
                hostrow = page.locator("tr[data-host-id='%d']" % HOST_ID).inner_text()
                evidence["hostRowOfflineText"] = hostrow
                check("主机失联后列表显示“未知”，数值列显示“—”（不显示过期值/0/正常）",
                      "未知" in hostrow and "—" in hostrow and "正常" not in hostrow and "%" not in hostrow, hostrow.replace("\n", " ")[:300])
                page.click("a[href='/databases']")
                page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id]", timeout=60000)
                time.sleep(0.5)
                dbrow = page.locator("tr[data-db-id='%d']" % DB_ID).inner_text()
                evidence["dbRowAtHostUnknown"] = dbrow
                check("主机阈值 180s 到、数据库阈值 300s 未到：数据库此时仍为正常（两阈值独立生效）", "正常" in dbrow, dbrow.replace("\n", " ")[:200])
                page.click("a[href='/']")
                page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
                time.sleep(0.8)
                dash_off = state()
                evidence["dashboardAtHostUnknown"] = {"hosts": dash_off["dashHosts"], "databases": dash_off["dashDbs"]}
                check("首页主机总览：正常 0 / 未知 1（与主机列表一致）", dash_off["dashHosts"]["unknown"] == 1 and dash_off["dashHosts"]["normal"] == 0 and dash_off["dashHosts"]["total"] == 1,
                      dash_off["dashHosts"])
                page.click("a[href='/hosts']")
                page.wait_for_selector("[data-testid=hosts-table]", timeout=60000)
                page.screenshot(path=os.path.join(SHOTS, "offline_hosts_after_home.png"))
            if st["db"] == "UNKNOWN" and db_unknown_at is None:
                db_unknown_at = el
                evidence["dbUnknownState"] = st
                evidence["timeline"] = timeline
                shots(page, "offline_db")
                page.click("a[href='/']")
                page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
                time.sleep(0.8)
                dash_off2 = state()
                evidence["dashboardAtDbUnknown"] = {"hosts": dash_off2["dashHosts"], "databases": dash_off2["dashDbs"]}
                check("首页数据库总览：正常 0 / 未知 1（与数据库列表一致）", dash_off2["dashDbs"]["unknown"] == 1 and dash_off2["dashDbs"]["normal"] == 0 and dash_off2["dashDbs"]["total"] == 1,
                      dash_off2["dashDbs"])
                page.click("[data-testid=home-db-unknown]")
                page.wait_for_selector("[data-testid=db-table]", timeout=60000)
                time.sleep(0.5)
                dbrow2 = page.locator("tr[data-db-id='%d']" % DB_ID).inner_text()
                evidence["dbRowOfflineText"] = dbrow2
                check("数据库失联后列表显示“未知”，数值列显示“—”（不显示过期值/0/正常）",
                      "未知" in dbrow2 and "—" in dbrow2 and "正常" not in dbrow2, dbrow2.replace("\n", " ")[:300])
                page.screenshot(path=os.path.join(SHOTS, "offline_databases.png"))
                # 代理测试在 Agent 离线时立即 AGENT_OFFLINE
                t_probe = time.time()
                s, pr = req("/api/probes", "POST", {"dbInstanceId": DB_ID, "waitMs": 12000, "timeoutMs": 5000}, timeout=30)
                probe_elapsed = round(time.time() - t_probe, 2)
                evidence["probeWhileOffline"] = {"status": pr.get("status") if isinstance(pr, dict) else pr, "elapsedSec": probe_elapsed,
                                                 "message": pr.get("message") if isinstance(pr, dict) else None}
                check("Agent 离线时发起代理测试：立即 AGENT_OFFLINE（耗时 < 3s，不等待 12s 超时）",
                      s == 200 and pr.get("status") == "AGENT_OFFLINE" and probe_elapsed < 3.0, evidence["probeWhileOffline"])
                break
            time.sleep(3)
        browser.close()

    check("主机/Agent 在阈值 180s 后被判定失联（真实计时 180–205s）", host_unknown_at is not None and 180 <= host_unknown_at <= 205,
          {"elapsedSec": host_unknown_at, "threshold": 180})
    check("数据库在阈值 300s 后被判定失联（真实计时 300–325s）", db_unknown_at is not None and 300 <= db_unknown_at <= 325,
          {"elapsedSec": db_unknown_at, "threshold": 300})
    check("两个阈值独立：数据库失联时刻晚于主机（约 300s vs 180s）", host_unknown_at is not None and db_unknown_at is not None and db_unknown_at > host_unknown_at)
    st_off = state()
    check("失联期间 API：AGENT_NODE=OFFLINE、HOST=UNKNOWN、DB_INSTANCE=UNKNOWN", st_off["agent"] == "OFFLINE" and st_off["host"] == "UNKNOWN" and st_off["db"] == "UNKNOWN", st_off)
    evidence["offline"] = st_off

    # ---- 恢复 Agent
    rc, out, err = ssh("set -e\n/home/demxdev/demx-agent/bin/start.sh\nsleep 1\necho AGENT_START_REQUESTED\n")
    check("重新启动自研 Agent", rc == 0 and "AGENT_START_REQUESTED" in out, out.strip().splitlines()[-1:] if out else rc)
    t1 = time.time()
    evidence["startAt"] = time.strftime("%Y-%m-%d %H:%M:%S")
    rec = None
    deadline = time.time() + 150
    while time.time() < deadline:
        st = state()
        if st["host"] == "ONLINE" and st["db"] == "ONLINE" and st["agent"] == "ONLINE":
            rec = st
            break
        time.sleep(2)
    rec_elapsed = round(time.time() - t1, 1)
    evidence["recovered"] = {"elapsedSec": rec_elapsed, **(rec or {})}
    check("Agent 启动后自动恢复：AGENT_NODE/HOST/DB 均回到 ONLINE（≤90s，无需重启平台）", rec is not None and rec_elapsed <= 90,
          {"elapsedSec": rec_elapsed, "state": rec})
    # 确认新样本继续入库（恢复后收到的新样本 collectedAt 晚于启动时间附近）
    s, smp = req("/api/samples?resourceType=HOST&resourceId=%d&limit=20" % HOST_ID)
    items = smp.get("items") or []
    found_new = any(it.get("collectedAt") and it["collectedAt"] >= evidence["startAt"].replace(" ", "T") for it in items)
    check("恢复后继续收到新样本（样本 collectedAt 晚于重启时刻）", found_new,
          {"latest": items[0].get("collectedAt") if items else None, "startAt": evidence["startAt"], "n": len(items)})
    evidence["latestHostSamplesAfterRecover"] = [{k: it.get(k) for k in ("metric", "value", "status", "collectedAt")} for it in items[:4]]

    # 恢复后页面 & 代理测试成功
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", ADMIN_PW)
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
        shots(page, "recovered")
        browser.close()
    st_r = state()
    evidence["final"] = st_r
    check("恢复后首页计数：主机/数据库 正常 1、未知 0", st_r["dashHosts"]["normal"] == 1 and st_r["dashHosts"]["unknown"] == 0 and st_r["dashDbs"]["normal"] == 1 and st_r["dashDbs"]["unknown"] == 0,
          {"hosts": st_r["dashHosts"], "dbs": st_r["dashDbs"]})
    t_probe = time.time()
    s, pr = req("/api/probes", "POST", {"dbInstanceId": DB_ID, "waitMs": 12000, "timeoutMs": 5000}, timeout=30)
    probe_elapsed2 = round(time.time() - t_probe, 2)
    evidence["probeAfterRecover"] = {"status": pr.get("status") if isinstance(pr, dict) else pr, "elapsedSec": probe_elapsed2,
                                     "message": pr.get("message") if isinstance(pr, dict) else None}
    check("恢复后代理测试成功（SUCCESS，真实 Agent 领取并回传）", s == 200 and pr.get("status") == "SUCCESS" and pr.get("success") is True,
          evidence["probeAfterRecover"])
    save()
    return 0 if all(r["ok"] for r in results) else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        # 失败时尽力恢复 Agent（避免测试机长期无 Agent）
        try:
            ssh("nohup /home/demxdev/demx-agent/bin/start.sh >/dev/null 2>&1 || true\n")
        except Exception:
            pass
        save()
        sys.exit(3)
