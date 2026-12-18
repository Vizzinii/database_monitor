# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.4）：fresh 隔离实例上的失联判定/恢复真实计时验收（约 6–7 分钟）。

停 fresh 自研 Agent（/home/demxdev/m3-fresh/agent）→
  mf_invalid_time=180s：AGENT=OFFLINE / HOST=UNKNOWN；此时数据库仍 ONLINE（两阈值独立）
  db_invalid_time=300s：DB_INSTANCE=UNKNOWN；页面 首页/主机/数据库 显示“未知”+数值“—”
  离线时代理测试立即 AGENT_OFFLINE
启动 Agent → 自动恢复 ONLINE、新样本继续入库、页面回正常。
用法：python tests/m3_liveness.py
"""
import datetime
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from m3_common import Api, Recorder, BASE, admin_pw, ids, out_dir, ssh  # noqa: E402

OUT_DIR = out_dir()
SHOTS = os.path.join(OUT_DIR, "screens")
os.makedirs(SHOTS, exist_ok=True)
AG = "/home/demxdev/m3-fresh/agent"
rec = Recorder(os.path.join(OUT_DIR, "liveness_result.json"), "W0-B M3 失联/恢复真实计时（fresh 18081）")
api = Api()


def state(host_id, db_id):
    s, h = api.get("/api/hosts/%d" % host_id)
    s, d = api.get("/api/db-instances/%d" % db_id)
    s, dash = api.get("/api/dashboard")
    s, agents = api.get("/api/agents")
    ag = next((a for a in agents.get("items") or [] if a.get("hostId") == host_id), {})
    return {"host": h.get("status"), "db": d.get("status"), "agent": ag.get("status"),
            "hostLastHeartbeatAt": h.get("lastHeartbeatAt"),
            "dbLastReportAt": d.get("lastReportAt"), "dbReportAgeSec": d.get("reportAgeSec"),
            "hostHeartbeatAgeSec": h.get("heartbeatAgeSec"), "agentHeartbeatAgeSec": ag.get("heartbeatAgeSec"),
            "dashHosts": dash.get("hosts"), "dashDbs": dash.get("databases")}


def shots(page, prefix):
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


def main():
    from playwright.sync_api import sync_playwright
    rec.save()
    ok, r = api.login()
    rec.check("登录 fresh 实例（18081）", ok, r)
    fid = ids(api)
    host_id, db_id = fid["host_id"], fid["db_id"]
    rec.evidence["ids"] = {"hostId": host_id, "dbId": db_id}
    st0 = state(host_id, db_id)
    rec.evidence["initial"] = st0
    rec.check("初始：主机/数据库/Agent 均 ONLINE", st0["host"] == "ONLINE" and st0["db"] == "ONLINE" and st0["agent"] == "ONLINE", st0)
    s, cfg = api.get("/api/system-config")
    cfgs = {c["configKey"]: c["configValue"] for c in cfg.get("items") or []}
    rec.evidence["thresholds"] = {k: cfgs.get(k) for k in ("mf_invalid_time", "db_invalid_time", "dem_page_refresh_freq")}
    rec.check("阈值来自系统配置：mf_invalid_time=180s、db_invalid_time=300s",
              str(cfgs.get("mf_invalid_time")) == "180" and str(cfgs.get("db_invalid_time")) == "300", rec.evidence["thresholds"])

    # 阈值以服务端“最后一次心跳/最后一次上报”为基准；记录基准时间戳（stop.sh 优雅停 JVM 本身耗时数秒）
    s, hb = api.get("/api/hosts/%d" % host_id)
    s, ab = api.get("/api/agents")
    ag0 = next((a for a in ab.get("items") or [] if a.get("hostId") == host_id), {})
    s, db0 = api.get("/api/db-instances/%d" % db_id)
    baselines = {"hostLastHeartbeatAt": hb.get("lastHeartbeatAt"), "agentLastHeartbeatAt": ag0.get("lastHeartbeatAt"),
                 "dbLastReportAt": db0.get("lastReportAt")}
    rec.evidence["baselineTimestamps"] = baselines
    t_stop_cmd = time.time()
    rc, out, err = ssh("set -e\n%s/bin/stop.sh\nsleep 2\nif pgrep -f 'm3-fresh/agent' >/dev/null; then echo AGENT_STILL_RUNNING; exit 1; fi\necho M3_AGENT_STOPPED\n" % AG)
    rec.evidence["stopCommandSec"] = round(time.time() - t_stop_cmd, 1)
    rec.check("停止 fresh 自研 Agent 进程（仅 fresh Agent，不影响主实例 Agent）", rc == 0 and "M3_AGENT_STOPPED" in out, out.strip().splitlines()[-2:])
    rec.evidence["stopAt"] = time.strftime("%Y-%m-%d %H:%M:%S")
    t0 = time.time()

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", admin_pw())
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)

        time.sleep(20)
        st_mid = state(host_id, db_id)
        rec.evidence["beforeThreshold"] = {"elapsed": round(time.time() - t0, 1), **st_mid}
        rec.check("阈值未到（约 25s）：主机仍 ONLINE 正常，不提前误判", st_mid["host"] == "ONLINE" and st_mid["db"] == "ONLINE", st_mid)

        host_unknown_at = db_unknown_at = None
        timeline = []
        last = None
        deadline = time.time() + 430
        while time.time() < deadline:
            st = state(host_id, db_id)
            el = round(time.time() - t0, 1)
            if last != (st["host"], st["db"], st["agent"]):
                timeline.append({"elapsed": el, **{k: st[k] for k in ("host", "db", "agent")}})
                last = (st["host"], st["db"], st["agent"])
            if st["host"] == "UNKNOWN" and st["agent"] == "OFFLINE" and host_unknown_at is None:
                host_unknown_at = el
                rec.evidence["hostFlipAt"] = datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")
                rec.evidence["hostUnknownState"] = st
                rec.evidence["hostTimeline"] = list(timeline)
                shots(page, "offline")
                page.click("a[href='/hosts']")
                page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id]", timeout=60000)
                time.sleep(0.5)
                hostrow = page.locator("tr[data-host-id='%d']" % host_id).inner_text()
                rec.evidence["hostRowOfflineText"] = hostrow
                rec.check("主机失联后列表显示“未知”，数值列显示“—”（不显示过期值/0/正常）",
                          "未知" in hostrow and "—" in hostrow and "正常" not in hostrow and "%" not in hostrow, hostrow.replace("\n", " ")[:300])
                page.click("a[href='/databases']")
                page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id]", timeout=60000)
                time.sleep(0.5)
                dbrow = page.locator("tr[data-db-id='%d']" % db_id).inner_text()
                rec.evidence["dbRowAtHostUnknown"] = dbrow
                rec.check("主机阈值 180s 到、数据库阈值 300s 未到：数据库此时仍为正常（两阈值独立生效）", "正常" in dbrow, dbrow.replace("\n", " ")[:200])
                page.click("a[href='/']")
                page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
                time.sleep(0.8)
                dash_off = state(host_id, db_id)
                rec.evidence["dashboardAtHostUnknown"] = {"hosts": dash_off["dashHosts"], "databases": dash_off["dashDbs"]}
                rec.check("首页主机总览：正常 0 / 未知 1（与主机列表一致）",
                          dash_off["dashHosts"]["unknown"] == 1 and dash_off["dashHosts"]["normal"] == 0 and dash_off["dashHosts"]["total"] == 1, dash_off["dashHosts"])
                page.click("a[href='/hosts']")
                page.wait_for_selector("[data-testid=hosts-table]", timeout=60000)
                page.screenshot(path=os.path.join(SHOTS, "offline_hosts_after_home.png"))
            if st["db"] == "UNKNOWN" and db_unknown_at is None:
                db_unknown_at = el
                rec.evidence["dbFlipAt"] = datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")
                rec.evidence["dbUnknownState"] = st
                rec.evidence["timeline"] = timeline
                shots(page, "offline_db")
                page.click("a[href='/']")
                page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
                time.sleep(0.8)
                dash_off2 = state(host_id, db_id)
                rec.evidence["dashboardAtDbUnknown"] = {"hosts": dash_off2["dashHosts"], "databases": dash_off2["dashDbs"]}
                rec.check("首页数据库总览：正常 0 / 未知 1（与数据库列表一致）",
                          dash_off2["dashDbs"]["unknown"] == 1 and dash_off2["dashDbs"]["normal"] == 0 and dash_off2["dashDbs"]["total"] == 1, dash_off2["dashDbs"])
                page.click("[data-testid=home-db-unknown]")
                page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id]", timeout=60000)
                time.sleep(0.5)
                dbrow2 = page.locator("tr[data-db-id='%d']" % db_id).inner_text()
                rec.evidence["dbRowOfflineText"] = dbrow2
                rec.check("数据库失联后列表显示“未知”，数值列显示“—”（不显示过期值/0/正常）",
                          "未知" in dbrow2 and "—" in dbrow2 and "正常" not in dbrow2, dbrow2.replace("\n", " ")[:300])
                page.screenshot(path=os.path.join(SHOTS, "offline_databases.png"))
                # 离线探针
                t_probe = time.time()
                s, pr = api.post("/api/probes", {"dbInstanceId": db_id, "waitMs": 12000, "timeoutMs": 5000}, timeout=30)
                probe_elapsed = round(time.time() - t_probe, 2)
                rec.evidence["probeWhileOffline"] = {"status": pr.get("status") if isinstance(pr, dict) else pr, "elapsedSec": probe_elapsed,
                                                      "message": pr.get("message") if isinstance(pr, dict) else None}
                rec.check("Agent 离线时发起代理测试：立即 AGENT_OFFLINE（耗时 < 3s，不等待 12s 超时）",
                          s == 200 and pr.get("status") == "AGENT_OFFLINE" and probe_elapsed < 3.0, rec.evidence["probeWhileOffline"])
                break
            time.sleep(3)
        browser.close()
    rec.evidence["hostUnknownAt"] = host_unknown_at
    rec.evidence["dbUnknownAt"] = db_unknown_at
    def elapsed_from(base, flip):
        if not base or not flip:
            return None
        import re as _re
        def _p(t):
            # Python 3.10 的 fromisoformat 只接受 3 或 6 位小数秒；服务端可能给出 5 位，先归一化。
            t = _re.sub(r"\.(\d+)(?=[+-]\d\d:\d\d$|$)", lambda m: "." + (m.group(1) + "000000")[:6], t.strip())
            return datetime.datetime.fromisoformat(t)
        return round((_p(flip) - _p(base)).total_seconds(), 1)
    host_thr_elapsed = elapsed_from(baselines["hostLastHeartbeatAt"], rec.evidence.get("hostFlipAt"))
    rec.evidence["hostThresholdElapsedSec"] = host_thr_elapsed
    rec.evidence["measureNote"] = ("阈值只看服务端返回的年龄：主机取首次观测 UNKNOWN 时 hostUnknownState.hostHeartbeatAgeSec"
                                  "（由服务端 LAST_HEARTBEAT_AT 计算）；数据库取首次观测 UNKNOWN 时 dbUnknownState.dbReportAgeSec"
                                  "（由服务端 DB_INSTANCE.LAST_REPORT_AT 计算，独立于 UPDATED_AT）。"
                                  "脚本内 elapsed(自 stop.sh 返回起) 仅作记录（优雅停机耗时 %ss 期间可能有最后一次心跳），不用于断言。"
                                  % rec.evidence.get("stopCommandSec"))
    # 主机阈值：用服务端在首次观测到 UNKNOWN 时返回的 heartbeatAgeSec（基于真实最后一次心跳）判定。
    # 停机前快照的 lastHeartbeatAt 只是下界（快照后 Agent 可能还会发一次心跳），仅作记录不作为断言基准。
    obs_age = (rec.evidence.get("hostUnknownState") or {}).get("hostHeartbeatAgeSec")
    rec.check("主机/Agent 在阈值 180s 后被判定失联：首次观测 UNKNOWN 时服务端 heartbeatAgeSec 在 (180, 200] 内",
              isinstance(obs_age, (int, float)) and 180 < obs_age <= 200,
              {"observedHeartbeatAgeSecAtFlip": obs_age, "threshold": 180,
               "elapsedSincePreStopSnapshotSec": host_thr_elapsed,
               "elapsedSinceStopCompleteSec": host_unknown_at,
               "note": "pre-stop 快照之后 Agent 仍可能有一次心跳，故以服务端 heartbeatAgeSec 为准"})
    db_age = (rec.evidence.get("dbUnknownState") or {}).get("dbReportAgeSec")
    rec.check("数据库在阈值 300s 后被判定失联：首次观测 UNKNOWN 时服务端 reportAgeSec 在 (300, 320] 内",
              isinstance(db_age, (int, float)) and 300 < db_age <= 320,
              {"observedReportAgeSecAtFlip": db_age, "threshold": 300,
               "dbLastReportAt": (rec.evidence.get("dbUnknownState") or {}).get("dbLastReportAt"),
               "dbFlipAt": rec.evidence.get("dbFlipAt"),
               "basis": "服务端 GET /api/db-instances/{id} 返回的 reportAgeSec（基于 DB_INSTANCE.LAST_REPORT_AT）"})
    rec.check("两个阈值独立：数据库失联时刻晚于主机（约 300s vs 180s）", host_unknown_at is not None and db_unknown_at is not None and db_unknown_at > host_unknown_at)
    st_off = state(host_id, db_id)
    rec.check("失联期间 API：AGENT_NODE=OFFLINE、HOST=UNKNOWN、DB_INSTANCE=UNKNOWN", st_off["agent"] == "OFFLINE" and st_off["host"] == "UNKNOWN" and st_off["db"] == "UNKNOWN", st_off)
    rec.evidence["offline"] = st_off

    rc, out, err = ssh("set -e\n%s/bin/start.sh\nsleep 1\necho M3_AGENT_START_REQUESTED\n" % AG)
    rec.check("重新启动 fresh 自研 Agent", rc == 0 and "M3_AGENT_START_REQUESTED" in out, out.strip().splitlines()[-2:])
    t1 = time.time()
    rec.evidence["startAt"] = time.strftime("%Y-%m-%d %H:%M:%S")
    started_iso = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
    recovered = None
    deadline = time.time() + 150
    while time.time() < deadline:
        st = state(host_id, db_id)
        if st["host"] == "ONLINE" and st["db"] == "ONLINE" and st["agent"] == "ONLINE":
            recovered = st
            break
        time.sleep(2)
    rec_elapsed = round(time.time() - t1, 1)
    rec.evidence["recovered"] = {"elapsedSec": rec_elapsed, **(recovered or {})}
    rec.check("Agent 启动后自动恢复：AGENT_NODE/HOST/DB 均回到 ONLINE（≤90s，无需重启平台）", recovered is not None and rec_elapsed <= 90, {"elapsedSec": rec_elapsed, "state": recovered})
    # 新样本 collectedAt >= 启动时刻
    fresh_sample = None
    deadline = time.time() + 90
    while time.time() < deadline:
        s, smp = api.get("/api/samples?resourceType=HOST&resourceId=%d&limit=40" % host_id)
        for it in smp.get("items") or []:
            if it.get("collectedAt") and it["collectedAt"] >= started_iso and it.get("status") in ("OK", "NO_DATA"):
                fresh_sample = it
                break
        if fresh_sample:
            break
        time.sleep(3)
    rec.check("恢复后继续收到新样本（collectedAt 晚于重启时刻）", fresh_sample is not None, {"latest": (fresh_sample or {}).get("collectedAt"), "since": started_iso})
    rec.evidence["newSampleAfterRecover"] = {k: (fresh_sample or {}).get(k) for k in ("metric", "value", "status", "collectedAt")}

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", admin_pw())
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
        shots(page, "recovered")
        browser.close()
    st_r = state(host_id, db_id)
    rec.evidence["final"] = st_r
    rec.check("恢复后首页计数：主机/数据库 正常 1、未知 0",
              st_r["dashHosts"]["normal"] == 1 and st_r["dashHosts"]["unknown"] == 0 and st_r["dashDbs"]["normal"] == 1 and st_r["dashDbs"]["unknown"] == 0,
              {"hosts": st_r["dashHosts"], "dbs": st_r["dashDbs"]})
    t_probe = time.time()
    s, pr = api.post("/api/probes", {"dbInstanceId": db_id, "waitMs": 12000, "timeoutMs": 5000}, timeout=30)
    probe_elapsed2 = round(time.time() - t_probe, 2)
    rec.evidence["probeAfterRecover"] = {"status": pr.get("status") if isinstance(pr, dict) else pr, "elapsedSec": probe_elapsed2,
                                          "message": pr.get("message") if isinstance(pr, dict) else None}
    rec.check("恢复后代理测试成功（SUCCESS，真实 fresh Agent 领取并回传）", s == 200 and pr.get("status") == "SUCCESS" and pr.get("success") is True, rec.evidence["probeAfterRecover"])
    okall = rec.save()
    return 0 if okall else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        # 2026-12-18 复审：异常退出时必须可靠地把停掉的 fresh Agent 拉起来（ssh/隧道可能瞬断，重试几次）。
        for _ in range(5):
            try:
                ssh("set -eu\nif pgrep -f 'm3-fresh/agent/demx-agent.jar' >/dev/null; then echo already_running; else %s/bin/start.sh; fi\n" % AG,
                    timeout=60)
                break
            except Exception:
                time.sleep(4)
        rec.save()
        sys.exit(3)
