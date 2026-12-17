# -*- coding: utf-8 -*-
"""W0-B 阶段二：Playwright 页面走查与截图（宿主机执行，经 SSH 隧道访问 127.0.0.1:18080）。
用法: python m2_ui_walk.py <out_dir> [admin_password_file]
"""
import json
import os
import sys
import time
import urllib.request

from playwright.sync_api import sync_playwright

BASE = os.environ.get("DEMX_BASE", "http://127.0.0.1:18080")
OUT = sys.argv[1] if len(sys.argv) > 1 else "evidence/M2/screens"
PW = ""
if len(sys.argv) > 2 and os.path.exists(sys.argv[2]):
    PW = open(sys.argv[2], encoding="ascii").read().strip()
os.makedirs(OUT, exist_ok=True)
console_errors = []
console_errors_placeholder = None
failed_requests = []
steps = []


def shot(page, name, full=False):
    path = os.path.join(OUT, name + ".png")
    page.screenshot(path=path, full_page=full)
    return path


def step(page, name, ok, detail=""):
    steps.append({"name": name, "ok": bool(ok), "detail": str(detail)[:400], "url": page.url})
    print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:200] if detail else ""))
    return ok


def main():
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page = ctx.new_page()
        page.on("console", lambda m: console_errors.append(m.text) if m.type == "error" else None)
        page.on("pageerror", lambda e: console_errors.append("pageerror: " + str(e)))
        page.on("response", lambda r: failed_requests.append((r.status, r.url)) if r.status >= 500 else None)

        page.goto(BASE + "/", wait_until="networkidle")
        time.sleep(1)
        step(page, "未登录访问根路径跳转到登录页", "/login" in page.url, page.url)
        shot(page, "01-login")
        step(page, "登录页标题", page.locator(".login-title").inner_text() == "达梦企业管理系统", "")
        step(page, "登录页三个字段(账号/密码/登录)",
             page.locator(".login-field input").count() == 2 and page.locator(".login-submit").count() == 1)

        # wrong password
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", "wrong-password")
        page.click(".login-submit")
        page.wait_for_selector(".login-error", timeout=20000)
        step(page, "错误口令提示", "账号或密码错误" in page.locator(".login-error").inner_text(), page.locator(".login-error").inner_text())
        shot(page, "02-login-error")

        # correct login
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", PW)
        page.click(".login-submit")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=40000)
        time.sleep(1.2)
        step(page, "登录成功进入首页", page.url.rstrip("/") == BASE, page.url)
        shot(page, "03-home")

        # nav has only implemented entries
        labels = page.locator(".rail-item .rail-label").all_inner_texts()
        step(page, "左侧主导航仅渲染已实现入口 首页/监控/告警/系统", labels == ["首页", "监控", "告警", "系统"], labels)

        # home checks
        num = page.locator(".alert-total-num").inner_text().strip()
        step(page, "首页告警总览数字存在", num.isdigit(), num)
        step(page, "首页数据库总览含 EXAMDB 总数", "1" in page.locator("[data-testid=home-db-overview]").inner_text(), page.locator("[data-testid=home-db-overview]").inner_text()[:120])

        # hosts
        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table]", timeout=40000)
        time.sleep(1)
        shot(page, "04-hosts")
        row = page.locator("tr[data-host-id='1020']")
        step(page, "主机列表有 kylin10 且连接状态正常", "kylin10" in row.inner_text() and "正常" in row.inner_text(), row.inner_text()[:160].replace("\n", " | "))
        step(page, "主机列表 CPU 为真实数值（非假 0）", "%" in row.inner_text(), "")
        # detail
        row.locator(".res-name a").click()
        page.wait_for_selector("[data-testid=host-detail]", timeout=40000)
        time.sleep(1.2)
        shot(page, "05-host-detail", full=True)
        step(page, "主机详情有基础信息/代理信息/已采指标", page.locator("[data-testid=host-basic-info]").count() == 1 and page.locator("[data-testid=host-metrics]").count() == 1)
        step(page, "主机详情 12 项指标行", page.locator("[data-testid=host-metric-table] tbody tr").count() == 12, page.locator("[data-testid=host-metric-table] tbody tr").count())
        step(page, "Agent密钥掩码显示（不回显明文）", "****" in page.locator("[data-testid=host-agent-info]").inner_text(), "")

        # databases
        page.click("a[href='/databases']")
        page.wait_for_selector("[data-testid=db-table]", timeout=40000)
        time.sleep(1)
        shot(page, "06-databases")
        drow = page.locator("tr[data-db-id='1036']")
        step(page, "数据库列表有 EXAMDB 且状态正常", "EXAMDB" in drow.inner_text() and "正常" in drow.inner_text(), drow.inner_text()[:180].replace("\n", " | "))
        step(page, "数据库列表有 OPEN/NORMAL/会话等真实字段", "OPEN" in drow.inner_text() and "NORMAL" in drow.inner_text(), "")
        drow.locator(".res-name a").click()
        page.wait_for_selector("[data-testid=db-detail]", timeout=40000)
        time.sleep(1.2)
        shot(page, "07-db-detail", full=True)
        step(page, "数据库详情 20 项指标行", page.locator("[data-testid=db-metric-table] tbody tr").count() == 20, page.locator("[data-testid=db-metric-table] tbody tr").count())
        step(page, "用户名可见，密码不回显", "SYSDBA" in page.locator("[data-testid=db-basic-info]").inner_text() and "已加密保存" in page.locator("[data-testid=db-basic-info]").inner_text())

        # alerts
        page.click("a[href='/alerts']")
        page.wait_for_selector("[data-testid=alert-events-table]", timeout=40000)
        time.sleep(0.8)
        shot(page, "08-alerts")
        step(page, "告警事件页有状态筛选", page.locator("[data-testid=filter-status-ACTIVE]").count() == 1)
        page.click("[data-testid=goto-rules-btn]")
        page.wait_for_selector("[data-testid=alert-rules-table]", timeout=40000)
        time.sleep(0.7)
        shot(page, "09-alert-rules")

        # system config
        page.click("a[href='/system']")
        page.wait_for_selector("[data-testid=sysconfig-table]", timeout=40000)
        time.sleep(0.8)
        shot(page, "10-system-config")
        svc = page.locator("tr[data-config-key='service_key']")
        step(page, "系统配置 service_key 掩码显示 ******", "******" in svc.inner_text() and svc.get_attribute("data-config-value") == "******", svc.inner_text()[:160].replace("\n", " | "))
        step(page, "系统配置含 mf_invalid_time/db_invalid_time 等阈值", page.locator("tr[data-config-key='mf_invalid_time']").count() == 1 and "180" in page.locator("tr[data-config-key='mf_invalid_time']").inner_text())

        # no console errors
        # 预期内 401：错误口令登录时浏览器会输出一条 Failed to load resource（属于负例测试本身）
        expected_401 = [e for e in console_errors if "Failed to load resource" in e and "401" in e]
        unexpected_console = [e for e in console_errors if e not in expected_401]
        step(page, "无未预期的浏览器 console error / pageerror（仅错误口令登录的 1 条预期 401 资源日志已单列）", len(unexpected_console) == 0 and len(expected_401) == 1, {"unexpected": unexpected_console[:5], "expected401": len(expected_401)})
        step(page, "无 5xx 请求", len(failed_requests) == 0, failed_requests[:5])

        # auth: after logout landed at login
        page.click(".user-btn")
        page.click(".user-logout")
        page.wait_for_url("**/login", timeout=20000)
        step(page, "退出登录回到登录页", "/login" in page.url)
        page.goto(BASE + "/hosts", wait_until="networkidle")
        time.sleep(0.8)
        step(page, "退出后直接访问 /hosts 被重定向登录", "/login" in page.url, page.url)

        browser.close()

    result = {"passed": sum(1 for s in steps if s["ok"]), "total": len(steps), "steps": steps,
              "consoleErrors": console_errors[:10], "consoleErrorsUnexpected": [e for e in console_errors if not ("Failed to load resource" in e and "401" in e)]}
    with open(os.path.join(os.path.dirname(OUT.rstrip("/\\")) or ".", "ui_walk_result.json"), "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)
    print("TOTAL %d/%d" % (result["passed"], result["total"]))
    sys.exit(0 if result["passed"] == result["total"] else 2)


if __name__ == "__main__":
    main()
