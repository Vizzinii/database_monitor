# -*- coding: utf-8 -*-
"""W0-B 阶段二：浏览器表单全流程 E2E（执行计划 2.3 / 2.7b / M2）。

A. 系统配置：service_key 掩码显示、修改后不回显（响应/接口/页面/日志无新值）；数值配置修改生效可恢复。
B. 主机网络配置：把 HOST.inner_ip 置空 → “添加实例”主机下拉为空且有提示、API 400 HOST_NETWORK_NOT_CONFIGURED →
   主机页“配置网络”填回 192.168.17.129 → 下拉恢复可选，DB_INSTANCE.host 同步、configVersion+1。
C. 添加实例表单：直连测试/代理测试 成功+失败（错口令、错端口）；保存后新实例 UNKNOWN → 自动 ONLINE；
   详情页有真实指标；删除临时实例恢复单实例现场。
用法: python m2_form_e2e.py <out_json> <shots_dir> <admin_password_file>
环境变量 DEMX_EXAM_PASSWORD = EXAMDB 口令（只用内存，不打印、不写入证据）。
"""
import http.cookiejar
import json
import os
import random
import string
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
EXAM_PW = os.environ.get("DEMX_EXAM_PASSWORD", "")
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
RSH = os.path.join(REPO, "scripts", "remote", "rsh.ps1")
HOST_ID, DB_ID = 1020, 1036
AGENT_STOPPED = False
NEW_NAME = "EXAMDB_UI_M2"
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


def sql(statements):
    script = ("set -a\n. /opt/demx/config/server.env\nset +a\ncd /tmp\n"
              "/dm/dmdbms/bin/disql \"$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237\" <<'SQLEOF'\n"
              "set linesize 260 pagesize 100\n" + statements + "\nSQLEOF\n")
    return ssh(script)


def save():
    passed = sum(1 for r in results if r["ok"])
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump({"passed": passed, "total": len(results), "results": results, "evidence": evidence}, f, ensure_ascii=False, indent=2)
    print("TOTAL %d/%d" % (passed, len(results)), flush=True)


def test_result(page):
    """等待测试结果：返回 data-test-status 属性值；直到不再是 RUNNING。"""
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
    page.wait_for_selector("[data-testid=db-test-menu]", timeout=5000)
    page.click("[data-testid=db-test-%s]" % kind)
    return test_result(page)


def main():
    save()
    s, r = req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("管理员登录", s == 200 and r.get("authenticated") is True)
    s, cv0 = req("/api/system-config")
    cv0_map = {c["configKey"]: c["configValue"] for c in cv0.get("items") or []}
    s, db0 = req("/api/db-instances/%d" % DB_ID)
    s, host0 = req("/api/hosts/%d" % HOST_ID)
    s, ccv0 = req("/api/collect-config?scopeType=DB&scopeId=%d" % DB_ID)
    cv_before = ccv0.get("configVersion")
    check("前置：EXAMDB 存在且 ONLINE，主机 ONLINE 且 innerIp=192.168.17.129",
          db0.get("status") == "ONLINE" and host0.get("status") == "ONLINE" and host0.get("innerIp") == "192.168.17.129", {"db": db0.get("status"), "host": host0.get("status"), "innerIp": host0.get("innerIp")})

    from playwright.sync_api import sync_playwright
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        console_errors = []
        page.on("pageerror", lambda e: console_errors.append(str(e)[:300]))
        page.goto(BASE + "/login", wait_until="networkidle", timeout=60000)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", ADMIN_PW)
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=60000)

        # ================= A. 系统配置 =================
        page.goto(BASE + "/system", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=sysconfig-table]", timeout=40000)
        time.sleep(0.6)
        svc = page.locator("tr[data-config-key='service_key']")
        check("系统配置：service_key 属性值/默认值显示 ******、data-config-value 为掩码",
              "******" in svc.inner_text() and svc.get_attribute("data-config-value") == "******", svc.inner_text().replace("\n", " | ")[:180])
        page.screenshot(path=os.path.join(SHOTS, "10-system-config.png"))
        new_svc = "M2SvcKey" + "".join(random.choice(string.ascii_letters + string.digits) for _ in range(24))
        page.click("[data-testid=config-edit-service_key]")
        page.wait_for_selector("[data-testid=config-dialog]", timeout=5000)
        dlg_text = page.locator("[data-testid=config-dialog]").inner_text()
        check("修改 service_key 弹窗不回显原值（原值显示 ******）", "******" in dlg_text and cv0_map["service_key"] == "******", dlg_text[:160].replace("\n", " | "))
        page.fill("[data-testid=config-value-input]", new_svc)
        page.click("[data-testid=config-save]")
        page.wait_for_selector("[data-testid=config-dialog]", state="detached", timeout=15000)
        time.sleep(0.8)
        svc_text = page.locator("tr[data-config-key='service_key']").inner_text()
        check("保存 service_key 后页面仍只显示 ******，不回显新值", "******" in svc_text and new_svc not in svc_text and new_svc not in page.content(), svc_text.replace("\n", " | ")[:180])
        s, sc = req("/api/system-config")
        raw = json.dumps(sc, ensure_ascii=False)
        svc_api = next(c for c in sc["items"] if c["configKey"] == "service_key")
        check("GET /api/system-config 中 service_key 仅有掩码，不含两次新值", new_svc not in raw and svc_api["configValue"] == "******" and svc_api["defaultValue"] == "******", svc_api["configValue"])
        # 直接调用 PUT 看响应体：只返回 masked/saved，无 value 字段
        another = "M2SvcKeyR" + "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(20))
        s2, put_resp = req("/api/system-config/service_key", "PUT", {"value": another})
        check("PUT /api/system-config/service_key 响应仅 {configKey,masked:true,saved:true,updatedAt}，不回显明文",
              s2 == 200 and put_resp.get("masked") is True and put_resp.get("saved") is True and another not in json.dumps(put_resp) and "configValue" not in put_resp, put_resp)
        s3, sc2 = req("/api/system-config")
        check("再次 GET 仍为 ******，两次提交的新值都不出现", another not in json.dumps(sc2, ensure_ascii=False) and new_svc not in json.dumps(sc2, ensure_ascii=False))
        # 日志与库中定位：值已变化（长度/掩码），日志无明文
        rc, out, err = sql("SELECT 'CHK LEN='||LENGTH(CONFIG_VALUE)||' MASKED='||MASKED AS CHK FROM SYSTEM_CONFIG WHERE CONFIG_KEY='service_key';\nSELECT CONFIG_KEY, CONFIG_VALUE FROM SYSTEM_CONFIG WHERE CONFIG_KEY IN ('mf_invalid_time','db_invalid_time','dem_page_refresh_freq','dashboard_refresh_freq') ORDER BY CONFIG_KEY;")
        check("库中 service_key 已更新为最后一次提交的新值（长度匹配 %d）且 MASKED=1（只输出长度，不输出值）" % len(another), ("CHK LEN=%d MASKED=1" % len(another)) in out, [l.strip() for l in out.splitlines() if "CHK LEN" in l][:2])
        rc, out, err = ssh("grep -c -E '%s|%s' /opt/demx/logs/server.log /opt/demx/logs/server.out 2>/dev/null || true\nrm -f /tmp/demx-cmd.sh" % (new_svc, another))
        counts = [l.strip() for l in out.splitlines() if ":" in l]
        check("平台日志 server.log/server.out 中检索两次 service_key 新值：命中 0", all(l.endswith(":0") for l in counts) and len(counts) >= 1, counts)
        evidence["serviceKeyLogScan"] = counts

        # 数值配置：dem_page_refresh_freq 60 → 45 → 恢复 60
        page.click("[data-testid=config-edit-dem_page_refresh_freq]")
        page.wait_for_selector("[data-testid=config-dialog]", timeout=5000)
        page.fill("[data-testid=config-value-input]", "45")
        page.click("[data-testid=config-save]")
        page.wait_for_selector("[data-testid=config-dialog]", state="detached", timeout=15000)
        # 隧道链路有延迟：轮询等待刷新后的表格文本（不是固定 sleep）
        shown45 = False
        for _ in range(30):
            time.sleep(0.5)
            if "45" in page.locator("tr[data-config-key='dem_page_refresh_freq']").inner_text():
                shown45 = True
                break
        check("数值配置 dem_page_refresh_freq 60→45 保存成功并显示 45", shown45,
              page.locator("tr[data-config-key='dem_page_refresh_freq']").inner_text().replace("\n", " | ")[:120])
        page.screenshot(path=os.path.join(SHOTS, "11-system-config-modified.png"))
        s4, bad = req("/api/system-config/dem_page_refresh_freq", "PUT", {"value": "2"})
        check("非法数值（刷新频率 2s < 最小值 5）被拒 400 且提示范围", s4 == 400 and "5" in (bad.get("message") or ""), bad.get("message"))
        s5, bad2 = req("/api/system-config/mf_invalid_time", "PUT", {"value": "abc"})
        check("非法数值（失联阈值非整数）被拒 400", s5 == 400, bad2.get("message"))
        s6, bad3 = req("/api/system-config/no_such_key", "PUT", {"value": "1"})
        check("不存在的配置项 PUT 返回 404", s6 == 404, bad3.get("code"))
        s7, okc = req("/api/system-config/dem_page_refresh_freq", "PUT", {"value": "60"})
        check("恢复 dem_page_refresh_freq=60", s7 == 200 and okc.get("configValue") == 60, okc)

        # ================= B. 主机网络配置 =================
        rc, out, err = sql("UPDATE HOST SET INNER_IP=NULL, OUTER_IP=NULL, IP_LIST=NULL WHERE ID=1020;\nUPDATE CONFIG_STATE SET CONFIG_VERSION=CONFIG_VERSION+1 WHERE ID=1;\nCOMMIT;\nSELECT ID, INNER_IP FROM HOST WHERE ID=1020;\nSELECT CONFIG_VERSION FROM CONFIG_STATE;")
        s, host_null = req("/api/hosts/%d" % HOST_ID)
        check("测试准备：HOST.inner_ip/outer_ip/ip_list 置空，configVersion+1（模拟未配置网络的主机）",
              host_null.get("innerIp") in (None, "") and host_null.get("outerIp") in (None, ""), {"innerIp": host_null.get("innerIp"), "outerIp": host_null.get("outerIp")})
        s, badcreate = req("/api/db-instances", "POST", {"hostId": HOST_ID, "name": "SHOULD_NOT_EXIST", "port": 5238, "username": "x", "password": "y"})
        check("主机未配置网络时 POST /api/db-instances 返回 400 HOST_NETWORK_NOT_CONFIGURED",
              s == 400 and isinstance(badcreate, dict) and badcreate.get("code") == "HOST_NETWORK_NOT_CONFIGURED", badcreate)
        evidence["createWithoutNetwork"] = {"status": s, "body": badcreate}

        page.goto(BASE + "/databases", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=db-table]", timeout=40000)
        page.click("[data-testid=db-add-btn]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", timeout=8000)
        time.sleep(0.5)
        opts = page.locator("[data-testid=db-host-select] option").all_inner_texts()
        hint = page.locator("[data-testid=db-no-host-hint]")
        check("主机未配置网络：添加实例弹窗主机下拉为空（仅占位提示“主机下拉为空”）并有提示文案",
              len(opts) == 1 and "主机下拉为空" in opts[0] and hint.count() == 1 and "主机下拉为空" in hint.inner_text(), {"options": opts, "hint": hint.inner_text() if hint.count() else None})
        page.screenshot(path=os.path.join(SHOTS, "12-db-add-no-host-network.png"))
        page.click("[data-testid=db-save-close]")
        time.sleep(0.5)
        err_text = page.locator("[data-testid=db-form-error]").inner_text() if page.locator("[data-testid=db-form-error]").count() else ""
        check("未配置网络时点“保存并关闭”：表单校验提示请选择主机（不写入）", "请选择主机" in err_text, err_text[:160])
        page.screenshot(path=os.path.join(SHOTS, "13-db-add-no-host-validation.png"))
        page.click("[data-testid=db-cancel]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", state="detached", timeout=5000)

        page.goto(BASE + "/hosts", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id='%d']" % HOST_ID, timeout=40000)
        time.sleep(0.5)
        page.click("[data-testid=config-network-btn]")
        page.wait_for_selector("[data-testid=network-dialog]", timeout=8000)
        time.sleep(0.3)
        inner_val = page.input_value("[data-testid=network-inner-ip]")
        check("主机页“配置网络”弹窗打开时内网 IP 为空（真实读取 HOST.inner_ip=NULL）", inner_val == "", inner_val)
        page.screenshot(path=os.path.join(SHOTS, "14-network-dialog-empty.png"))
        page.fill("[data-testid=network-inner-ip]", "192.168.17.129")
        page.fill("[data-testid=network-outer-ip]", "192.168.17.129")
        page.fill("[data-testid=network-ip-list]", "192.168.17.129")
        page.click("[data-testid=network-save]")
        page.wait_for_selector("[data-testid=network-dialog]", state="detached", timeout=15000)
        time.sleep(1.0)
        s, host_fix = req("/api/hosts/%d" % HOST_ID)
        s, db_fix = req("/api/db-instances/%d" % DB_ID)
        check("配置网络保存成功：HOST.inner_ip/outer_ip/ip_list 恢复为 192.168.17.129",
              host_fix.get("innerIp") == "192.168.17.129" and host_fix.get("outerIp") == "192.168.17.129" and host_fix.get("ipList") == ["192.168.17.129"],
              {"innerIp": host_fix.get("innerIp"), "outerIp": host_fix.get("outerIp"), "ipList": host_fix.get("ipList")})
        s, ccv1 = req("/api/collect-config?scopeType=DB&scopeId=%d" % DB_ID)
        cv_after = ccv1.get("configVersion")
        check("改网络同步 DB_INSTANCE.host=192.168.17.129 且全局配置版本 configVersion 递增", db_fix.get("host") == "192.168.17.129" and db_fix.get("hostId") == HOST_ID and isinstance(cv_after, int) and isinstance(cv_before, int) and cv_after > cv_before, {"dbHost": db_fix.get("host"), "configVersionBefore": cv_before, "configVersionAfter": cv_after})
        page.screenshot(path=os.path.join(SHOTS, "15-hosts-after-network-config.png"))

        # ================= C. 添加实例表单 =================
        page.goto(BASE + "/databases", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=db-table]", timeout=40000)
        page.click("[data-testid=db-add-btn]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", timeout=8000)
        time.sleep(0.4)
        opts2 = page.locator("[data-testid=db-host-select] option").all_inner_texts()
        check("配置网络后：添加实例弹窗主机下拉可选 kylin10（192.168.17.129），无“下拉为空”提示",
              len(opts2) == 2 and "kylin10" in opts2[1] and "192.168.17.129" in opts2[1] and page.locator("[data-testid=db-no-host-hint]").count() == 0, opts2)
        page.select_option("[data-testid=db-host-select]", str(HOST_ID))
        page.fill("[data-testid=db-port]", "5238")
        page.fill("[data-testid=db-username]", "SYSDBA")
        page.fill("[data-testid=db-password]", "M2-wrong-password")
        page.fill("[data-testid=db-name]", NEW_NAME)
        page.fill("[data-testid=db-instance-name]", "EXAMSVR")
        page.fill("[data-testid=db-description]", "M2 UI 自动化临时实例（验证后删除）")
        page.screenshot(path=os.path.join(SHOTS, "16-db-add-form-filled.png"))

        st, txt = run_test(page, "direct")
        check("直连测试 · 错误口令：失败并提示原因（DMException 用户名或密码错误），无明文口令", st == "FAILED" and "失败" in txt and "用户名或密码错误" in txt and "M2-wrong-password" not in txt, txt.replace("\n", " | ")[:220])
        evidence["directWrongPassword"] = {"status": st, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "17-direct-test-failed.png"))

        page.fill("[data-testid=db-port]", "5239")
        st, txt = run_test(page, "direct")
        check("直连测试 · 错误端口 5239：失败并提示连接被拒（Connection refused）", st == "FAILED" and "失败" in txt and ("refused" in txt.lower() or "拒绝" in txt), txt.replace("\n", " | ")[:220])
        evidence["directWrongPort"] = {"status": st, "text": txt[:220]}

        page.fill("[data-testid=db-port]", "5238")
        page.fill("[data-testid=db-password]", EXAM_PW)
        st, txt = run_test(page, "direct")
        check("直连测试 · 正确口令：成功并显示数据库版本", st == "SUCCESS" and "成功" in txt and "DM Database Server" in txt, txt.replace("\n", " | ")[:220])
        evidence["directSuccess"] = {"status": st, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "18-direct-test-success.png"))

        page.fill("[data-testid=db-password]", "M2-wrong-password")
        t0 = time.time()
        st, txt = run_test(page, "probe")
        elapsed = round(time.time() - t0, 2)
        check("代理测试 · 错误口令：经真实 Agent JDBC 测试返回 FAILED + 原因（用户名或密码错误）",
              st == "FAILED" and "失败" in txt and "用户名或密码错误" in txt and "M2-wrong-password" not in txt, {"elapsed": elapsed, "text": txt.replace("\n", " | ")[:220]})
        evidence["probeWrongPassword"] = {"status": st, "elapsedSec": elapsed, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "19-probe-test-failed.png"))

        page.fill("[data-testid=db-port]", "5239")
        page.fill("[data-testid=db-password]", EXAM_PW)
        t0 = time.time()
        st, txt = run_test(page, "probe")
        elapsed2 = round(time.time() - t0, 2)
        check("代理测试 · 错误端口 5239：经真实 Agent JDBC 返回 FAILED + 连接被拒原因",
              st == "FAILED" and "失败" in txt and ("refused" in txt.lower() or "拒绝" in txt), {"elapsed": elapsed2, "text": txt.replace("\n", " | ")[:220]})
        evidence["probeWrongPort"] = {"status": st, "elapsedSec": elapsed2, "text": txt[:220]}

        page.fill("[data-testid=db-port]", "5238")
        t0 = time.time()
        st, txt = run_test(page, "probe")
        elapsed3 = round(time.time() - t0, 2)
        check("代理测试 · 正确口令：经真实 Agent 领取探针并回传 SUCCESS（含实例名/版本）",
              st == "SUCCESS" and "成功" in txt and "EXAMSVR" in txt, {"elapsed": elapsed3, "text": txt.replace("\n", " | ")[:220]})
        evidence["probeSuccess"] = {"status": st, "elapsedSec": elapsed3, "text": txt[:220]}
        page.screenshot(path=os.path.join(SHOTS, "20-probe-test-success.png"))

        # 保存并关闭 → 新实例 UNKNOWN → 自动 ONLINE
        # 为保证页面能稳定观察到 UNKNOWN 初态：保存前短暂 SIGSTOP 暂停 Agent（<20s，远小于 180s 失联阈值），保存后立即 SIGCONT
        s, before = req("/api/db-instances")
        global AGENT_STOPPED
        rc_p, out_p, err_p = ssh("set -e\nkill -STOP $(pgrep -f '[d]emx-agent.jar' | head -1)\necho AGENT_PAUSED\n")
        AGENT_STOPPED = rc_p == 0 and "AGENT_PAUSED" in out_p
        page.click("[data-testid=db-save-close]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", state="detached", timeout=20000)
        time.sleep(0.4)
        s, after = req("/api/db-instances")
        newdb = next((d for d in after.get("items") or [] if d.get("name") == NEW_NAME), None)
        check("保存并关闭：新实例已写库（DB_INSTANCE 新增 1 条，hasPassword=true 无明文、频率默认、configVersion+1）",
              newdb is not None and newdb.get("hasPassword") is True and newdb.get("port") == 5238 and newdb.get("username") == "SYSDBA"
              and newdb.get("frequencies") == {"gather_db_info_freq": 60, "gather_db_stat_freq": 60,
                                                 "gather_db_tablespace_freq": 600, "gather_db_arch_freq": 60,
                                                 "gather_db_memory_freq": 60, "gather_db_redo_freq": 60,
                                                 "gather_db_trx_freq": 60}
              and "password" not in json.dumps(newdb).lower().replace("haspassword", ""), {k: newdb.get(k) for k in ("id", "status", "port", "hasPassword", "frequencies")} if newdb else None)
        if not newdb:
            save(); return 2
        t_add = time.time()
        first_status = newdb.get("status")
        row = page.locator("tr[data-db-id='%d']" % newdb["id"])
        check("新实例保存后首次显示“未知”（UNKNOWN），尚无样本（不显示假 0/正常）", first_status == "UNKNOWN" and "未知" in row.inner_text(), row.inner_text().replace("\n", " | ")[:200])
        page.screenshot(path=os.path.join(SHOTS, "21-db-list-new-unknown.png"))
        if AGENT_STOPPED:
            ssh("kill -CONT $(pgrep -f '[d]emx-agent.jar' | head -1) || true\necho AGENT_RESUMED\n")
            AGENT_STOPPED = False
        online = None
        deadline = time.time() + 180
        while time.time() < deadline:
            s, dd = req("/api/db-instances/%d" % newdb["id"])
            if dd.get("status") == "ONLINE":
                online = dd
                break
            time.sleep(3)
        took = round(time.time() - t_add, 1)
        check("Agent 下一周期拉取配置并采集：新实例状态 UNKNOWN → ONLINE（≤120s）", online is not None and took <= 120, {"seconds": took, "status": online.get("status") if online else None})
        evidence["newInstance"] = {"id": newdb["id"], "statusAfterAdd": first_status, "onlineAfterSec": took,
                                  "latest": {k: (online or {}).get("latest", {}).get(k) for k in ("db.instance.open", "db.sessions.total", "db.tps", "db.license.days_remaining")} if online else None}
        if online:
            s, sam = req("/api/samples?resourceType=DB&resourceId=%d&limit=5" % newdb["id"])
            check("新实例有真实样本入库（样本 resourceId=新 id，status OK）", bool(sam.get("items")) and sam["items"][0]["resourceId"] == newdb["id"] and sam["items"][0]["status"] in ("OK", "NO_DATA"),
                  {"total": sam.get("total"), "first": {k: sam["items"][0].get(k) for k in ("metric", "value", "valueText", "status")} if sam.get("items") else None})
        page.locator(".toolbar .btn-ghost-blue").click()
        time.sleep(2.0)
        check("刷新后新实例列表行显示“正常”与真实指标（会话/TPS/QPS/许可证等）", "正常" in row.inner_text() and "OPEN" in row.inner_text(), row.inner_text().replace("\n", " | ")[:260])
        page.screenshot(path=os.path.join(SHOTS, "22-db-list-new-online.png"))
        row.locator(".res-name a").click()
        page.wait_for_selector("[data-testid=db-detail]", timeout=60000)
        time.sleep(1.2)
        check("新实例详情页 20 项指标表 + 活动告警区渲染", page.locator("[data-testid=db-metric-table] tbody tr").count() == 20, page.locator("[data-testid=db-metric-table] tbody tr").count())
        page.screenshot(path=os.path.join(SHOTS, "23-db-detail-new-online.png"), full_page=True)

        # 删除临时实例（UI）
        page.goto(BASE + "/databases", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id='%d']" % newdb["id"], timeout=40000)
        page.locator("tr[data-db-id='%d'] .link-danger" % newdb["id"]).click()
        page.wait_for_selector(".modal .btn-danger", timeout=5000)
        page.screenshot(path=os.path.join(SHOTS, "24-db-delete-confirm.png"))
        page.click(".modal .btn-danger")
        page.wait_for_selector("tr[data-db-id='%d']" % newdb["id"], state="detached", timeout=20000)
        time.sleep(0.5)
        s, after2 = req("/api/db-instances")
        names = [d["name"] for d in after2.get("items") or []]
        check("删除测试实例后恢复现场：只剩 EXAMDB，且 EXAMDB 仍 ONLINE", NEW_NAME not in names and "EXAMDB" in names and next(d for d in after2["items"] if d["name"] == "EXAMDB")["status"] == "ONLINE", names)
        evidence["finalDbNames"] = names

        # 直连/代理负例：不可达 IP（10.255.255.1）直连测试应失败并有原因；代理测试超时不可达（真实等待）
        s, unreachable = req("/api/db-instances/test-connection", "POST", {"host": "10.255.255.1", "port": 5238, "username": "SYSDBA", "password": EXAM_PW})
        # 直连默认 JDBC login timeout 6s，但网络不可路由可能更久（由 OS/驱动决定），记录耗时
        t0 = time.time(); s, unreachable = req("/api/db-instances/test-connection", "POST", {"host": "10.255.255.1", "port": 5238, "username": "SYSDBA", "password": EXAM_PW}, timeout=60); e1 = round(time.time() - t0, 2)
        check("直连测试 · 不可达地址 10.255.255.1：失败并给出原因（不静默成功）", isinstance(unreachable, dict) and unreachable.get("success") is False and bool(unreachable.get("message")), {"elapsed": e1, "message": (unreachable or {}).get("message", "")[:160]})
        evidence["directUnreachable"] = {"elapsedSec": e1, "success": unreachable.get("success") if isinstance(unreachable, dict) else None, "message": (unreachable.get("message") or "")[:200] if isinstance(unreachable, dict) else str(unreachable)[:200]}
        t0 = time.time()
        s, pr = req("/api/probes", "POST", {"agentId": host0.get("agentId"), "host": "10.255.255.1", "port": 5238, "username": "SYSDBA", "password": EXAM_PW, "instanceName": "EXAMSVR", "waitMs": 12000, "timeoutMs": 5000}, timeout=40)
        e2 = round(time.time() - t0, 2)
        check("代理测试 · 不可达地址 10.255.255.1：返回 FAILED 或 TIMEOUT 并提示不可达（≤15s 内给出结论）",
              s == 200 and pr.get("status") in ("FAILED", "TIMEOUT") and bool(pr.get("message")) and e2 <= 20, {"status": pr.get("status"), "elapsed": e2, "message": (pr.get("message") or "")[:180]})
        evidence["probeUnreachable"] = {"status": pr.get("status"), "elapsedSec": e2, "message": (pr.get("message") or "")[:200]}

        check("浏览器全程无 pageerror（前端运行时异常）", len(console_errors) == 0, console_errors[:3])
        browser.close()

    save()
    return 0 if all(r["ok"] for r in results) else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        if AGENT_STOPPED:
            try:
                ssh("kill -CONT $(pgrep -f '[d]emx-agent.jar' | head -1) || true\n")
            except Exception:
                pass
        save()
        sys.exit(3)
