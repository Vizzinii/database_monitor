# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.3）：全新隔离实例上的主流程验收（Playwright + API + SQL）。

针对 fresh 实例（http://127.0.0.1:18081，DEMX_M3）：空库 → 管理员登录 → 首页/主机空态基线 →
UI 添加 EXAMDB 监控（直连/代理测试：错口令、错端口、正确；不可达经 API）→ 保存 → UNKNOWN → ONLINE →
页面列表/详情真实指标 → SQL 证明样本/密文/版本。
用法：
  $env:DEMX_EXAM_PASSWORD='<EXAMDB 口令>'; python tests/m3_main_flow.py
输出：evidence/M3/main_flow_result.json、console、screens/fresh_*.png
"""
import json
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from m3_common import Api, Recorder, BASE, REPO, admin_pw, fresh_sql, ids, out_dir, poll, reset_ids  # noqa: E402

OUT_DIR = out_dir()
SHOTS = os.path.join(OUT_DIR, "screens")
os.makedirs(SHOTS, exist_ok=True)
EXAM_PW = os.environ.get("DEMX_EXAM_PASSWORD", "")
rec = Recorder(os.path.join(OUT_DIR, "main_flow_result.json"), "W0-B M3 主流程验收（fresh 实例 18081）")
api = Api()


def latest_migration_version():
    """与 SchemaMigrator 同一规则：取 deploy/db/migrations 中按文件名排序的最后一份迁移版本。"""
    migration_dir = os.path.join(REPO, "deploy", "db", "migrations")
    pattern = re.compile(r"^V([0-9][0-9A-Za-z_.-]*)__.*\.sql$")
    names = sorted(name for name in os.listdir(migration_dir) if pattern.match(name))
    if not names:
        raise RuntimeError("no V*.sql migration found under " + migration_dir)
    return pattern.match(names[-1]).group(1)


def test_result(page):
    page.wait_for_selector("[data-testid=db-test-result]", timeout=20000)
    deadline = time.time() + 40
    while time.time() < deadline:
        st = page.locator("[data-testid=db-test-result]").get_attribute("data-test-status")
        if st and st != "RUNNING":
            return st, page.locator("[data-testid=db-test-result]").inner_text()
        time.sleep(0.4)
    return "WAIT_TIMEOUT", page.locator("[data-testid=db-test-result]").inner_text()


def run_test(page, kind):
    page.click("[data-testid=db-test-btn]")
    page.wait_for_selector("[data-testid=db-test-menu]", timeout=8000)
    page.click("[data-testid=db-test-%s]" % kind)
    return test_result(page)


def shot(page, name, full=False):
    page.screenshot(path=os.path.join(SHOTS, name + ".png"), full_page=full)


def main():
    rec.save()
    if not EXAM_PW:
        print("missing DEMX_EXAM_PASSWORD env", flush=True)
        return 2
    ok, r = api.login()
    rec.check("fresh 实例：管理员登录成功（新环境新管理员口令）", ok, r)
    s, h = api.get("/api/health")
    rec.check("fresh 实例健康：/api/health UP + database UP", s == 200 and h.get("status") == "UP" and h.get("database") == "UP", h)
    s, dash0 = api.get("/api/dashboard")
    rec.evidence["dashboardBefore"] = dash0
    rec.check("空库基线：首页主机总数 1（Agent 已自动注册并 ONLINE）、数据库总数 0、告警 0",
              dash0["hosts"]["total"] == 1 and dash0["hosts"]["normal"] == 1 and dash0["databases"]["total"] == 0
              and dash0["alerts"]["activeTotal"] == 0, {"hosts": dash0["hosts"], "databases": dash0["databases"]})
    s, hv = api.get("/api/hosts")
    host = (hv.get("items") or [None])[0]
    s, av = api.get("/api/agents")
    agent = (av.get("items") or [None])[0]
    rec.check("Agent 自动注册（AGENT_NODE=1）且 ONLINE、host ONLINE、agentKeyMasked 为掩码、无明文密钥字段",
              agent is not None and agent.get("status") == "ONLINE" and "****" in (agent.get("agentKeyMasked") or "")
              and "agentKeyEnc" not in json.dumps(agent) and "agentKeyHash" not in json.dumps(agent)
              and host.get("status") == "ONLINE" and host.get("innerIp") == "192.168.17.129", {"agent": agent, "hostId": host.get("id")})
    reset_ids()
    fid = ids(api)
    rec.evidence["ids"] = fid
    host_id = fid["host_id"]
    rec.check("fresh 实例的 hostId/agentId 与主实例（1020/9a827344…）不同（独立环境）",
              host_id != 1020 and fid["agent_id"] != "9a827344-6562-4ebc-9ffc-e3b71de714d9", {"hostId": host_id, "agentId": fid["agent_id"]})

    from playwright.sync_api import sync_playwright
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page_errors = []
        page.on("pageerror", lambda e: page_errors.append(str(e)[:300]))
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", admin_pw())
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)
        time.sleep(0.8)
        shot(page, "fresh_01_home_empty")
        home_text = page.locator("body").inner_text()
        rec.check("空库首页：数据库总览空态显示“当前没有管理任何数据库”且数值为 --（不显示假 0）",
                  "当前没有管理任何数据库" in home_text and page.locator("[data-testid=home-db-normal] .stat-box-value").inner_text().strip() == "--",
                  page.locator("[data-testid=home-db-overview]").inner_text().replace("\n", " | ")[:160])
        rec.check("空库首页：主机总览总数 1 / 正常运行 1",
                  page.locator("[data-testid=home-host-normal] .stat-box-value").inner_text().strip() == "1"
                  and "主机总数：1" in page.locator("[data-testid=home-host-overview]").inner_text())
        # W1 补丁回归稳定性：平台重启后主机先注册（行出现、status=ONLINE）→ 首个 host.stat 样本才到达。
        # 原脚本在行出现的瞬间断言 CPU/内存为真实数值，存在时序竞争；这里在打开主机列表前先等首份主机样本入库
        # （不放松任何断言：仍然要求真实 CPU/内存数值，非假 0）。
        w = poll(lambda: (lambda hh: hh if hh.get("latest", {}).get("host.cpu.usage_percent", {}).get("status") == "OK" else None)(
            api.get("/api/hosts/%d" % host_id)[1]), 120, 2, "first host.stat sample")
        rec.evidence["hostFirstSampleReady"] = bool(w)
        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id='%d']" % host_id, timeout=40000)
        time.sleep(0.8)
        shot(page, "fresh_02_hosts")
        hrow = page.locator("tr[data-host-id='%d']" % host_id).inner_text()
        rec.check("空库首页 → 主机列表：kylin10 显示“正常”并有真实 CPU/内存数值（非假 0）",
                  "kylin10" in hrow and "正常" in hrow and "%" in hrow, hrow.replace("\n", " | ")[:200])
        page.click("a[href='/databases']")
        page.wait_for_selector("[data-testid=db-table]", timeout=40000)
        time.sleep(0.5)
        shot(page, "fresh_03_databases_empty")
        rec.check("空库数据库列表：空态提示（暂无数据库监控对象），无假数据行",
                  "暂无数据库监控对象" in page.locator("[data-testid=db-table]").inner_text()
                  and page.locator("[data-testid=db-table] tbody tr[data-db-id]").count() == 0)

        # ---------- 添加实例表单 ----------
        page.click("[data-testid=db-add-btn]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", timeout=10000)
        time.sleep(0.4)
        opts = page.locator("[data-testid=db-host-select] option").all_inner_texts()
        rec.check("添加实例表单：主机下拉自动带出已注册主机的 inner_ip（kylin10 / 192.168.17.129）",
                  any("kylin10" in o and "192.168.17.129" in o for o in opts), opts)
        page.select_option("[data-testid=db-host-select]", str(host_id))
        page.fill("[data-testid=db-port]", "5238")
        page.fill("[data-testid=db-username]", "SYSDBA")
        page.fill("[data-testid=db-password]", "M3-wrong-password")
        page.fill("[data-testid=db-name]", "EXAMDB")
        page.fill("[data-testid=db-instance-name]", "EXAMSVR")
        page.fill("[data-testid=db-description]", "M3 阶段三全新实例验收（EXAMDB）")
        shot(page, "fresh_04_db_add_form")

        st, txt = run_test(page, "direct")
        rec.check("直连测试 · 错误口令：FAILED 且提示“用户名或密码错误”，页面不含明文口令",
                  st == "FAILED" and "用户名或密码错误" in txt and "M3-wrong-password" not in txt, {"status": st, "text": txt[:200]})
        rec.evidence["directWrongPassword"] = {"status": st, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "fresh_05_direct_wrong_password.png"))

        page.fill("[data-testid=db-port]", "5239")
        st, txt = run_test(page, "direct")
        rec.check("直连测试 · 错误端口 5239：FAILED 且给出连接被拒原因",
                  st == "FAILED" and ("refused" in txt.lower() or "拒绝" in txt), {"status": st, "text": txt[:200]})
        rec.evidence["directWrongPort"] = {"status": st, "text": txt[:220]}

        page.fill("[data-testid=db-port]", "5238")
        page.fill("[data-testid=db-password]", EXAM_PW)
        st, txt = run_test(page, "direct")
        rec.check("直连测试 · 正确口令：SUCCESS 并返回 DM Database Server 版本",
                  st == "SUCCESS" and "DM Database Server" in txt, {"status": st, "text": txt[:200]})
        rec.evidence["directSuccess"] = {"status": st, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "fresh_06_direct_success.png"))

        page.fill("[data-testid=db-password]", "M3-wrong-password")
        t0 = time.time()
        st, txt = run_test(page, "probe")
        el = round(time.time() - t0, 2)
        rec.check("代理测试 · 错误口令：经 fresh 自研 Agent 探针回传 FAILED + 原因（用户名或密码错误）",
                  st == "FAILED" and "用户名或密码错误" in txt and "M3-wrong-password" not in txt, {"elapsed": el, "status": st, "text": txt[:200]})
        rec.evidence["probeWrongPassword"] = {"status": st, "elapsedSec": el, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "fresh_07_probe_failed.png"))

        page.fill("[data-testid=db-port]", "5239")
        page.fill("[data-testid=db-password]", EXAM_PW)
        t0 = time.time()
        st, txt = run_test(page, "probe")
        el = round(time.time() - t0, 2)
        rec.check("代理测试 · 错误端口 5239：经 fresh Agent 返回 FAILED + 连接被拒原因",
                  st == "FAILED" and ("refused" in txt.lower() or "拒绝" in txt), {"elapsed": el, "status": st, "text": txt[:200]})
        rec.evidence["probeWrongPort"] = {"status": st, "elapsedSec": el, "text": txt[:220]}

        page.fill("[data-testid=db-port]", "5238")
        t0 = time.time()
        st, txt = run_test(page, "probe")
        el = round(time.time() - t0, 2)
        rec.check("代理测试 · 正确口令：fresh Agent 实时领取并回传 SUCCESS（EXAMSVR / DM Database Server）",
                  st == "SUCCESS" and "EXAMSVR" in txt and "DM Database Server" in txt, {"elapsed": el, "status": st, "text": txt[:200]})
        rec.evidence["probeSuccess"] = {"status": st, "elapsedSec": el, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "fresh_08_probe_success.png"))

        # 保存并关闭 → UNKNOWN → ONLINE（不暂停 Agent，短周期 1s 上报→尽快看到 UNKNOWN；如太快跳过初态则只记录实际）
        t_save = time.time()
        page.click("[data-testid=db-save-close]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", state="detached", timeout=20000)
        time.sleep(0.5)
        s, dbs = api.get("/api/db-instances")
        newdb = next((d for d in dbs.get("items") or [] if d.get("name") == "EXAMDB"), None)
        # W1.4 语义更新：新建 DB 实例默认频率在旧 4 键（60/60/600/60）基础上增加 W1 新族 3 键
        # （gather_db_memory_freq/gather_db_redo_freq/gather_db_trx_freq，默认 60）。旧 4 键保持原默认值不变。
        rec.check("保存并关闭：fresh 库 DB_INSTANCE 新增 EXAMDB（hasPassword=true、无明文、DM8、默认频率 旧4键60/60/600/60 + W1新3键60）",
            newdb is not None and newdb.get("hasPassword") is True and newdb.get("port") == 5238
            and all(newdb.get("frequencies", {}).get(k) == v for k, v in {"gather_db_info_freq": 60, "gather_db_stat_freq": 60,
            "gather_db_tablespace_freq": 600, "gather_db_arch_freq": 60, "gather_db_memory_freq": 60,
            "gather_db_redo_freq": 60, "gather_db_trx_freq": 60}.items())
            and set(newdb.get("frequencies", {}).keys()) == {"gather_db_info_freq", "gather_db_stat_freq",
            "gather_db_tablespace_freq", "gather_db_arch_freq", "gather_db_memory_freq", "gather_db_redo_freq",
            "gather_db_trx_freq"}
            and "password" not in json.dumps(newdb).lower().replace("haspassword", "")
            and EXAM_PW not in json.dumps(newdb), {k: newdb.get(k) for k in ("id", "name", "status", "hasPassword", "frequencies")} if newdb else None)
        if newdb is None:
            rec.save()
            browser.close()
            return 2
        db_id = newdb["id"]
        rec.evidence["newDbId"] = db_id
        first_status = newdb.get("status")
        rec.evidence["statusAfterSave"] = first_status
        if first_status == "UNKNOWN":
            shot(page, "fresh_09_db_list_unknown")
        # 等 ONLINE
        online = None
        deadline = time.time() + 150
        while time.time() < deadline:
            s, dd = api.get("/api/db-instances/%d" % db_id)
            if dd.get("status") == "ONLINE":
                online = dd
                break
            time.sleep(2)
        took = round(time.time() - t_save, 1)
        rec.check("保存后 Agent 下一周期拉取配置并采集：状态 → ONLINE（≤120s，实测耗时记录）",
                  online is not None and took <= 120, {"statusAfterSave": first_status, "onlineAfterSec": took})
        rec.evidence["onlineAfterSec"] = took
        if online:
            rec.evidence["onlineDb"] = {k: online.get(k) for k in ("id", "name", "status", "version", "host", "port", "username", "hasPassword")}
        # 等 12+20 个指标全量出现
        # 轮询 SQL 直至 DB 20 个不同指标 OK（最多 150s）
        deadline = time.time() + 160
        db_metrics_n = host_metrics_n = 0
        while time.time() < deadline:
            rc, out, err = fresh_sql("select RESOURCE_TYPE RT, COUNT(DISTINCT METRIC) METRICS from METRIC_SAMPLE where STATUS='OK' group by RESOURCE_TYPE order by RT;")
            m1 = re.search(r"HOST\s+(\d+)\s*$", out, re.M)
            m2 = re.search(r"DB\s+(\d+)\s*$", out, re.M)
            host_metrics_n = int(m1.group(1)) if m1 else 0
            db_metrics_n = int(m2.group(1)) if m2 else 0
            if host_metrics_n >= 12 and db_metrics_n >= 20:
                break
            time.sleep(5)
        rec.check("真实样本入库：主机 12 项 + 数据库 20 项指标均 OK 入库（fresh 模式 SQL）",
                  host_metrics_n >= 12 and db_metrics_n >= 20, {"hostMetrics": host_metrics_n, "dbMetrics": db_metrics_n})
        # 2026-12-18 返工：旧断言只检查字符串存在（"错误" 不在输出 / ONLINE、001、002 出现），并未真正断言数值。
        # 现改为逐项解析 marker=value 的实际结果后再断言。
        rc, out, err = fresh_sql(
            "select 'ERR_WITH_VALUE='||COUNT(*) from METRIC_SAMPLE where STATUS='ERROR' and VALUE is not null;\n"
            "select 'DB_SAMPLES='||COUNT(*) from METRIC_SAMPLE where RESOURCE_TYPE='DB' and RESOURCE_ID=%d;\n"
            "select 'CRED_ROWS='||COUNT(*) from DB_CREDENTIAL where DB_INSTANCE_ID=%d;\n"
            "select 'ENC_LEN='||LENGTH(PASSWORD_ENC) from DB_CREDENTIAL where DB_INSTANCE_ID=%d;\n"
            "select 'DB_ROW='||STATUS||'|'||VERSION||'|'||DB_TYPE from DB_INSTANCE where ID=%d;\n"
            "select 'CRED_USER='||USERNAME from DB_CREDENTIAL where DB_INSTANCE_ID=%d;\n"
            "select 'SCHEMA_MAX='||MAX(VERSION) from SCHEMA_VERSION;\n"
            "select 'LAST_REPORT_SET='||COUNT(*) from DB_INSTANCE where ID=%d and LAST_REPORT_AT is not null;\n"
            % (db_id, db_id, db_id, db_id, db_id, db_id))
        rec.evidence["freshSqlProof"] = [l.strip() for l in out.splitlines() if l.strip() and not l.startswith(("SQL>", "已用", "行号", "---", "DIsql"))]

        def sql_val(key):
            # 只认 disql 数据行（以行号+空白开头），不匹配被回显的 SQL 文本（含 '||COUNT(*)' 等）
            mm = re.search(r"^\s*\d+\s+" + re.escape(key) + r"=(.*?)\s*$", out, re.M)
            return mm.group(1).strip() if mm else None

        parsed = {k: sql_val(k) for k in ("ERR_WITH_VALUE", "DB_SAMPLES", "CRED_ROWS", "ENC_LEN", "DB_ROW",
                                          "CRED_USER", "SCHEMA_MAX", "LAST_REPORT_SET")}
        rec.evidence["freshSqlParsed"] = parsed
        expected_schema = latest_migration_version()
        rec.evidence["expectedSchemaMax"] = expected_schema
        enc_len = int(parsed["ENC_LEN"]) if parsed.get("ENC_LEN", "").isdigit() else 0
        db_row = (parsed.get("DB_ROW") or "").split("|")
        # G2 语义校准：不写死版本号，期望值随 deploy/db/migrations/V*.sql 的最后一份迁移更新（当前全部迁移已应用）。
        rec.check("SQL 逐项解析：ERROR 带 value 条数=0；DB 样本>0；凭据 1 行且密文长度>20；DB ONLINE/含 DM 版本；schema 最大版本=%s（当前全部迁移已应用）；LAST_REPORT_AT 已写" % expected_schema,
                  rc == 0 and parsed.get("ERR_WITH_VALUE") == "0" and parsed.get("DB_SAMPLES", "0").isdigit()
                  and int(parsed["DB_SAMPLES"]) > 0 and parsed.get("CRED_ROWS") == "1" and enc_len > 20
                  and len(db_row) == 3 and db_row[0] == "ONLINE" and "DM Database Server" in (db_row[1] or "")
                  and db_row[2] == "DM8" and parsed.get("SCHEMA_MAX") == expected_schema
                  and parsed.get("LAST_REPORT_SET") == "1",
                  parsed)
        s, sam = api.get("/api/samples?resourceType=DB&resourceId=%d&limit=50" % db_id)
        items = sam.get("items") or []
        rec.check("API /api/samples：fresh DB 有真实 OK 样本（value 非空；tps/qps 首次可 NO_DATA）",
                  len(items) > 0 and any((x.get("status") == "OK" and x.get("value") is not None) for x in items),
                  {"total": sam.get("total"), "first": items[0] if items else None})
        s, d = api.get("/api/db-instances/%d" % db_id)
        rec.check("API DB 详情：status=ONLINE、version 为真实 DM 版本、hasPassword=true、无 password/passwordEnc 字段",
                  d.get("status") == "ONLINE" and "DM Database Server" in (d.get("version") or "") and d.get("hasPassword") is True
                  and "passwordEnc" not in json.dumps(d) and "password" not in json.dumps(d).lower().replace("haspassword", ""), {k: d.get(k) for k in ("status", "version", "hasPassword")})

        # 页面刷新看列表 & 详情
        page.goto(BASE + "/databases", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id='%d']" % db_id, timeout=40000)
        time.sleep(0.8)
        shot(page, "fresh_10_db_list_online")
        drow = page.locator("tr[data-db-id='%d']" % db_id).inner_text()
        rec.check("页面数据库列表：EXAMDB 显示“正常”+ OPEN/NORMAL/会话等真实字段",
                  "EXAMDB" in drow and "正常" in drow and "OPEN" in drow and "NORMAL" in drow, drow.replace("\n", " | ")[:240])
        page.locator("tr[data-db-id='%d'] .res-name a" % db_id).click()
        page.wait_for_selector("[data-testid=db-detail]", timeout=60000)
        time.sleep(1.2)
        shot(page, "fresh_11_db_detail", full=True)
        rec.check("页面数据库详情：20 项已采指标行、用户名可见、密码不回显（“已加密保存”）",
                  page.locator("[data-testid=db-metric-table] tbody tr").count() == 20
                  and "SYSDBA" in page.locator("[data-testid=db-basic-info]").inner_text()
                  and "已加密保存" in page.locator("[data-testid=db-basic-info]").inner_text(),
                  page.locator("[data-testid=db-metric-table] tbody tr").count())

        rec.check("浏览器全过程无 pageerror（前端运行时异常）", len(page_errors) == 0, page_errors[:3])
        browser.close()

    # ---------- 负例（不可达）API ----------
    t0 = time.time()
    s, unr = api.post("/api/db-instances/test-connection", {"host": "10.255.255.1", "port": 5238, "username": "SYSDBA", "password": EXAM_PW}, timeout=70)
    e1 = round(time.time() - t0, 2)
    rec.check("直连测试 · 不可达地址 10.255.255.1：success=false 且给出原因（不静默成功）",
              isinstance(unr, dict) and unr.get("success") is False and bool(unr.get("message")), {"elapsed": e1, "message": (unr or {}).get("message", "")[:160]})
    rec.evidence["directUnreachable"] = {"elapsedSec": e1, "message": (unr.get("message") or "")[:200] if isinstance(unr, dict) else str(unr)[:200]}
    t0 = time.time()
    s, pr = api.post("/api/probes", {"agentId": fid["agent_id"], "host": "10.255.255.1", "port": 5238, "username": "SYSDBA",
                                     "password": EXAM_PW, "instanceName": "EXAMSVR", "waitMs": 12000, "timeoutMs": 5000}, timeout=40)
    e2 = round(time.time() - t0, 2)
    rec.check("代理测试 · 不可达地址：返回 FAILED 或 TIMEOUT，≤15s 左右给出结论（经 fresh Agent）",
              s == 200 and isinstance(pr, dict) and pr.get("status") in ("FAILED", "TIMEOUT") and bool(pr.get("message")) and e2 <= 22,
              {"status": pr.get("status") if isinstance(pr, dict) else None, "elapsed": e2, "message": (pr.get("message") or "")[:160] if isinstance(pr, dict) else None})
    rec.evidence["probeUnreachable"] = {"status": pr.get("status") if isinstance(pr, dict) else None, "elapsedSec": e2,
                                         "message": (pr.get("message") or "")[:200] if isinstance(pr, dict) else str(pr)[:200]}
    # DB_INSTANCE 配置版本在保存后已递增（保存前后）
    # 注：保存前不存在该实例，故用 SQL 观察 CONFIG_VERSION > 初始; 初始在 fresh 安装时=1
    rec.evidence["note"] = "CONFIG_VERSION 见 fresh 实例 SQL（保存/恢复口令/频率变更均递增，详见 alert_e2e_result.json 与 20_m3_sql_evidence.txt）"
    ok = rec.save()
    return 0 if ok else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        rec.save()
        sys.exit(3)
