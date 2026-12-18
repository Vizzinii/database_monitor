# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.5）：fresh 实例最终 UI 截图走查（官方页面对照用）。

在 fresh 实例（18081，业务数据为全新安装后真实产生）上以 Playwright 截图并做字段断言：
登录 → 首页 → 主机列表 → 主机详情 → 数据库列表 → 数据库详情 → 告警事件 → 告警规则 →
系统配置 → 配置网络弹窗 → 添加实例表单（打开后取消）。
用法：python tests/m3_ui_walk.py
输出：evidence/M3/screens/m3_*.png、evidence/M3/ui_walk_result.json
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from m3_common import Api, Recorder, BASE, admin_pw, ids, out_dir  # noqa: E402

OUT_DIR = out_dir()
# 2026-12-18 复审三轮：经 Pinggy 免费隧道的实测带宽会波动（单次 268KB 前端 JS 约 20s），
# 默认 30s 的 goto 超时不足以完成 networkidle；按环境变量放大页面导航超时，不改任何断言。
GOTO_TIMEOUT = int(os.environ.get("DEMX_UI_GOTO_TIMEOUT_MS", "120000"))
SHOTS = os.path.join(OUT_DIR, "screens")
os.makedirs(SHOTS, exist_ok=True)
rec = Recorder(os.path.join(OUT_DIR, "ui_walk_result.json"), "W0-B M3 页面走查（fresh 18081）")
api = Api()


def main():
    from playwright.sync_api import sync_playwright
    rec.save()
    ok, r = api.login()
    fid = ids(api)
    host_id, db_id = fid["host_id"], fid["db_id"]
    console_errors, failed_requests = [], []
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.on("console", lambda m: console_errors.append(m.text) if m.type == "error" else None)
        page.on("pageerror", lambda e: console_errors.append("pageerror: " + str(e)))
        page.on("response", lambda r: failed_requests.append((r.status, r.url)) if r.status >= 500 else None)

        def shot(name, full=False):
            page.screenshot(path=os.path.join(SHOTS, name + ".png"), full_page=full)

        page.goto(BASE + "/", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        rec.check("未登录访问根路径跳转登录页", "/login" in page.url, page.url)
        shot("m3_01_login")
        rec.check("登录页标题/字段（官方对照项：系统名+账号/密码/登录）",
                  page.locator(".login-title").inner_text() == "数据库监控平台" and page.locator(".login-field input").count() == 2 and page.locator(".login-submit").count() == 1)
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", "wrong-password")
        page.click(".login-submit")
        page.wait_for_selector(".login-error", timeout=20000)
        rec.check("错误口令提示“账号或密码错误”", "账号或密码错误" in page.locator(".login-error").inner_text(), page.locator(".login-error").inner_text())
        shot("m3_02_login_error")
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", admin_pw())
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("m3_03_home")
        labels = page.locator(".rail-item .rail-label").all_inner_texts()
        rec.check("左侧主导航仅渲染已实现入口 首页/监控/告警/系统（无灰掉空壳）", labels == ["首页", "监控", "告警", "系统"], labels)
        rec.check("首页：告警总览数字存在；数据库/主机总览正常 1",
                  page.locator(".alert-total-num").inner_text().strip().isdigit()
                  and page.locator("[data-testid=home-db-normal] .stat-box-value").inner_text().strip() == "1"
                  and page.locator("[data-testid=home-host-normal] .stat-box-value").inner_text().strip() == "1")
        rec.check("首页：最新告警实例区为空态（当前无 ACTIVE；历史已恢复事件不计入）",
                  "暂无告警" in page.locator("[data-testid=home-latest-alerts]").inner_text())

        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id='%d']" % host_id, timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("m3_04_hosts")
        hrow = page.locator("tr[data-host-id='%d']" % host_id).inner_text()
        rec.check("主机列表：kylin10 正常、CPU/内存/交换区/文件系统/磁盘/网络真实数值、健康度 --",
                  "kylin10" in hrow and "正常" in hrow and "%" in hrow and "--" in hrow, hrow.replace("\n", " | ")[:260])
        page.locator("tr[data-host-id='%d'] .res-name a" % host_id).click()
        page.wait_for_selector("[data-testid=host-detail]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("m3_05_host_detail", full=True)
        rec.check("主机详情：12 项已采指标、基础信息/代理信息、Agent 密钥掩码",
                  page.locator("[data-testid=host-metric-table] tbody tr").count() == 12
                  and page.locator("[data-testid=host-agent-info]").count() == 1
                  and "****" in page.locator("[data-testid=host-agent-info]").inner_text(),
                  page.locator("[data-testid=host-metric-table] tbody tr").count())

        page.click("a[href='/databases']")
        page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id='%d']" % db_id, timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("m3_06_databases")
        drow = page.locator("tr[data-db-id='%d']" % db_id).inner_text()
        rec.check("数据库列表：EXAMDB 正常、运行时长、许可证天数、OPEN/NORMAL、会话/TPS/QPS、健康度 --",
                  "EXAMDB" in drow and "正常" in drow and "OPEN" in drow and "NORMAL" in drow and "/s" in drow, drow.replace("\n", " | ")[:260])
        page.locator("tr[data-db-id='%d'] .res-name a" % db_id).click()
        page.wait_for_selector("[data-testid=db-detail]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("m3_07_db_detail", full=True)
        rec.check("数据库详情：20 项指标行、用户名可见、密码“已加密保存”不回显",
                  page.locator("[data-testid=db-metric-table] tbody tr").count() == 20
                  and "SYSDBA" in page.locator("[data-testid=db-basic-info]").inner_text()
                  and "已加密保存" in page.locator("[data-testid=db-basic-info]").inner_text())

        page.click("a[href='/alerts']")
        page.wait_for_selector("[data-testid=alert-events-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("m3_08_alerts")
        rec.check("告警事件页：状态筛选（ACTIVE/已恢复）存在，历史 RESOLVED 事件可见（M3 验收会话数告警）",
                  page.locator("[data-testid=filter-status-ACTIVE]").count() == 1
                  and "M3验收" in page.locator("[data-testid=alert-events-table]").inner_text(),
                  page.locator("[data-testid=alert-events-table]").inner_text().replace("\n", " | ")[:200])
        page.click("[data-testid=goto-rules-btn]")
        page.wait_for_selector("[data-testid=alert-rules-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("m3_09_alert_rules")
        rec.check("告警规则页：规则表存在 M3 验收规则（已停用）",
                  "M3验收" in page.locator("[data-testid=alert-rules-table]").inner_text(),
                  page.locator("[data-testid=alert-rules-table]").inner_text().replace("\n", " | ")[:200])

        page.click("a[href='/system']")
        page.wait_for_selector("[data-testid=sysconfig-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("m3_10_system_config")
        svc = page.locator("tr[data-config-key='service_key']")
        rec.check("系统配置：service_key 仅 ******；mf_invalid_time=180、db_invalid_time=300 可见",
                  "******" in svc.inner_text() and svc.get_attribute("data-config-value") == "******"
                  and "180" in page.locator("tr[data-config-key='mf_invalid_time']").inner_text()
                  and "300" in page.locator("tr[data-config-key='db_invalid_time']").inner_text())

        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id='%d']" % host_id, timeout=GOTO_TIMEOUT)
        time.sleep(0.5)
        page.click("[data-testid=config-network-btn]")
        page.wait_for_selector("[data-testid=network-dialog]", timeout=8000)
        time.sleep(0.3)
        rec.check("主机“配置网络”弹窗：回显 HOST.inner_ip（192.168.17.129）",
                  page.input_value("[data-testid=network-inner-ip]") == "192.168.17.129", page.input_value("[data-testid=network-inner-ip]"))
        shot("m3_11_network_dialog")
        page.keyboard.press("Escape")
        page.wait_for_timeout(400)
        if page.locator("[data-testid=network-dialog]").count():
            # 关掉弹窗（取消按钮若存在）
            cancel = page.locator("[data-testid=network-dialog] .btn").filter(has_text="取消")
            if cancel.count():
                cancel.first.click()
            else:
                page.locator("[data-testid=network-dialog] .modal-close, [data-testid=network-dialog] button[aria-label]").first.click()

        page.goto(BASE + "/databases", wait_until="networkidle", timeout=60000)
        page.wait_for_selector("[data-testid=db-table]", timeout=GOTO_TIMEOUT)
        page.click("[data-testid=db-add-btn]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", timeout=10000)
        time.sleep(0.4)
        shot("m3_12_db_add_form")
        dlg_text = page.locator("[data-testid=db-instance-dialog]").inner_text()
        rec.check("添加实例表单：字段齐全（站点类型/主机/端口号/用户名/密码/连接参数/名称/启用/服务名/实例名/描述/监控配置）+ 官方未实现字段差异标注",
                  all(k in dlg_text for k in ("站点类型", "主机", "端口号", "用户名", "密码", "连接参数", "名称", "启用", "服务名", "实例名", "描述", "监控配置"))
                  and page.locator("[data-testid=db-unsupported-fields]").count() == 1
                  and page.locator("[data-testid=db-test-btn]").count() == 1, dlg_text[:120].replace("\n", " | "))
        page.click("[data-testid=db-test-btn]")
        page.wait_for_selector("[data-testid=db-test-menu]", timeout=5000)
        rec.check("测试按钮下拉含“直连测试”“代理测试”两项",
                  page.locator("[data-testid=db-test-direct]").count() == 1 and page.locator("[data-testid=db-test-probe]").count() == 1)
        shot("m3_13_db_test_menu")
        page.click("[data-testid=db-cancel]")
        page.wait_for_selector("[data-testid=db-instance-dialog]", state="detached", timeout=8000)

        unexpected = [e for e in console_errors if not ("Failed to load resource" in e and "401" in e)]
        rec.check("全程无未预期 console error/pageerror（仅错误口令登录的 1 条预期 401 资源日志）",
                  len(unexpected) == 0 and len([e for e in console_errors if "Failed to load resource" in e and "401" in e]) == 1,
                  {"unexpected": unexpected[:3], "all": console_errors[:5]})
        rec.check("全程无 5xx 请求", len(failed_requests) == 0, failed_requests[:3])

        page.click(".user-btn")
        page.click(".user-logout")
        page.wait_for_url("**/login", timeout=20000)
        rec.check("退出登录回到登录页", "/login" in page.url)
        page.goto(BASE + "/hosts", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        time.sleep(0.5)
        rec.check("退出后直接访问 /hosts 被重定向登录", "/login" in page.url, page.url)
        browser.close()
    rec.save()
    return 0 if all(r["ok"] for r in rec.results) else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        rec.save()
        sys.exit(3)
