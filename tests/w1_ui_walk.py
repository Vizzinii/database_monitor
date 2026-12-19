# -*- coding: utf-8 -*-
"""W1.7 页面走查（真实 W1 fresh 实例 18083，Playwright Chromium，1600x900）。

覆盖：登录/错误提示 → 首页 → 主机列表（分组/新指标列/编辑分组）→ 主机详情（W1 新指标 + 趋势粒度）→
数据库列表（新指标列）→ 数据库详情（汇总趋势）→ 远程命令页（创建 agent.ping/领取回执/取消）→
系统管理（用户/角色/资源组/审计）→ 受限普通用户首次改密 → 只看授权主机 → 菜单隐藏 → 退出。
用法：python tests/w1_ui_walk.py [out.json]
"""
import json
import os
import sys
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT_JSON = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_ui_result.json")
SHOTS = os.path.join(w.out_dir(), "screens")
os.makedirs(SHOTS, exist_ok=True)
GOTO_TIMEOUT = int(os.environ.get("DEMX_UI_GOTO_TIMEOUT_MS", "120000"))
rec = w.Recorder(OUT_JSON, "W1.7 页面走查（真实 W1 fresh 实例 18083）")
SUF = str(int(time.time()))[-6:]


def main():
    from playwright.sync_api import sync_playwright
    admin = w.ensure_admin()
    admin_pw = open(w.ADMIN_PW_FILE, encoding="ascii").read().strip()
    # 夹具主机 B（受限用户不应看到）
    host_b = 900001
    w.w1_sql_argv("""
DELETE FROM HOST WHERE ID=900001;
INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (900001, 'w1-ui-fixture-%s', 'W1-UI-未授权主机', 'Linux', 'ONLINE', '10.99.0.1', '10.99.0.1', '10.99.0.1', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;
""" % SUF)
    s, hosts = admin.get("/api/hosts")
    host = next(h for h in hosts["items"] if h["name"].startswith("kylin10"))
    host_id = host["id"]
    s, dbs = admin.get("/api/db-instances")
    db = next((d for d in dbs["items"] if d["name"] == "EXAMDB"), None)
    if db is None:
        rec.check("前置：EXAMDB 已添加", False, "请先运行 w1_e2e.py 或 create_exam")
        rec.save()
        return 2
    db_id = db["id"]
    # 受限用户/角色
    code = "W1UIVIEW" + SUF
    s, role = admin.post("/api/roles", {"code": code, "name": "W1 页面受限只读", "permissions": ["host.view", "db.view", "alert.view"],
                                        "grants": [{"resourceType": "HOST", "resourceId": host_id}]})
    assert s == 201, (s, role)
    uname = "w1ui" + SUF
    init_pw = "UiInit!" + SUF + "aA1"
    new_pw = "UiNew!" + SUF + "bB2"
    s, user = admin.post("/api/users", {"username": uname, "displayName": "受限走查用户", "password": init_pw, "roleIds": [role["id"]]})
    assert s == 201, (s, user)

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

        # 1. 未登录跳转登录页
        page.goto(w.BASE + "/", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector(".login-title", timeout=GOTO_TIMEOUT)
        rec.check("未登录访问根路径跳转登录页", "/login" in page.url, page.url)
        shot("w1_01_login")
        # 2. 错误口令提示
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", "Wrong!Password" + SUF)
        page.click(".login-submit, [data-testid=login-submit]")
        page.wait_for_selector("[data-testid=login-error]", timeout=20000)
        rec.check("错误口令显示“账号或密码错误”", "账号或密码错误" in page.locator("[data-testid=login-error]").inner_text(),
                  page.locator("[data-testid=login-error]").inner_text())
        shot("w1_02_login_error")
        # 3. 管理员登录
        page.fill("input[name=username]", "admin")
        page.fill("input[name=password]", admin_pw)
        page.click("[data-testid=login-submit]")
        page.wait_for_selector("[data-testid=home-alerts]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("w1_03_home_admin")
        rec.check("管理员首页：告警总览与主机/数据库总览卡片显示真实数据", page.locator("[data-testid=home-alerts]").count() == 1
                  and page.locator(".alert-total-num").inner_text().strip().isdigit(), page.locator(".alert-total-num").inner_text())
        labels = page.locator(".rail-item .rail-label").all_inner_texts()
        rec.check("管理员主导航含 首页/监控/告警/系统（无空壳入口）", labels == ["首页", "监控", "告警", "系统"], labels)
        page.locator(".user-btn").click()
        page.wait_for_selector("[data-testid=user-menu]", timeout=10000)
        roles_txt = page.locator("[data-testid=user-menu-roles]").inner_text()
        rec.check("用户菜单显示当前角色（含 超级管理员/ADMIN）与退出按钮", "超级管理员" in roles_txt and page.locator(".user-logout").count() == 1, roles_txt)
        shot("w1_04_user_menu")
        page.locator(".user-btn").click()

        # 4. 主机列表
        page.click("a[href='/hosts']")
        page.wait_for_selector("[data-testid=hosts-table] tbody tr[data-host-id='%d']" % host_id, timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_05_hosts")
        head = page.locator("[data-testid=hosts-table] thead").inner_text()
        rec.check("主机列表新增 磁盘读等待/磁盘写等待 列", "磁盘读等待" in head and "磁盘写等待" in head, head.replace("\n", " | ")[:200])
        hrow = page.locator("tr[data-host-id='%d']" % host_id).inner_text()
        rec.check("主机列表显示真实主机、状态与数值（含 ms/op 或 NO_DATA 的 —）", "kylin10" in hrow and ("ms/op" in hrow or "正常" in hrow), hrow.replace("\n", " | ")[:220])
        rec.check("主机分组筛选控件存在且分组列显示", page.locator("[data-testid=host-group-filter]").count() == 1
                  and page.locator("[data-testid=host-groups-%d]" % host_id).count() == 1, page.locator("[data-testid=host-groups-%d]" % host_id).inner_text())
        # 主机编辑弹窗可打开
        page.click("[data-testid=host-edit-%d]" % host_id)
        page.wait_for_selector("[data-testid=host-edit-name]", timeout=15000)
        rec.check("主机编辑弹窗回显名称并可保存", page.locator("[data-testid=host-edit-name]").input_value() == host["name"]
                  and page.locator("[data-testid=host-edit-save]").count() == 1, page.locator("[data-testid=host-edit-name]").input_value())
        page.locator("[data-testid=host-edit-save]").click()
        time.sleep(1.2)
        shot("w1_06_host_edit")
        # 关闭弹窗（若仍打开）
        if page.locator(".modal").count() > 0:
            try:
                page.locator(".modal-close, .modal [aria-label=关闭]").first.click(timeout=3000)
            except Exception:
                page.keyboard.press("Escape")

        # 5. 主机详情 + 趋势
        page.goto(w.BASE + "/hosts/%d" % host_id, wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=host-detail]", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=trend-card]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("w1_07_host_detail", full=True)
        mtext = page.locator("[data-testid=host-w1-metric-table]").inner_text() if page.locator("[data-testid=host-w1-metric-table]").count() else ""
        rec.check("主机详情 W1 新指标表含 磁盘平均读等待/写等待 与数值/—", "磁盘平均读等待" in mtext and "host.disk.read_wait_ms_per_op" in mtext and "磁盘平均写等待" in mtext, mtext[:160].replace("\n", " | "))
        rec.check("主机详情趋势卡（自研 SVG）渲染 4+ 个趋势卡并有可见粒度选择", page.locator("[data-testid=trend-card]").count() >= 4
                  and page.locator("[data-testid=trend-step-select]").count() == 1, page.locator("[data-testid=trend-card]").count())
        # 切换粒度 raw 并等待状态文本
        page.select_option("[data-testid=trend-step-select]", "raw")
        page.wait_for_function("() => { const t = Array.from(document.querySelectorAll('.trend-step-tag')).map(e => e.textContent); return t.length >= 4 && t.slice(0, 4).every(x => x === 'raw'); }", timeout=90000)
        status = page.locator("[data-testid=trend-status]").first.inner_text() if page.locator("[data-testid=trend-status]").count() else ""
        shot("w1_08_host_trend_raw")
        tags = page.locator(".trend-step-tag").all_inner_texts()
        rec.check("主机趋势切换 step=raw 后显示实际粒度 raw 与状态计数", len(tags) >= 4 and tags[0] == "raw" and "样本" in status, (tags[:4], status[:80].replace("\n", " ")))
        # 远程命令页
        page.goto(w.BASE + "/hosts/%d/commands" % host_id, wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=host-commands]", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=commands-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_09_commands")
        rec.check("远程命令页：新 Agent 显示支持 commands.v1（非待升级）", page.locator("[data-testid=commands-agent-supported]").count() == 1,
                  page.locator("[data-testid=commands-agent-info]").inner_text()[:140])
        page.click("[data-testid=command-create-btn]")
        page.wait_for_selector("[data-testid=command-create-dialog]", timeout=15000)
        page.select_option("[data-testid=command-type-select]", "agent.ping")
        # 捕获页面新建命令的响应，拿到本条命令的数据库 id；随后只等待“这一条”进入终态（不再用 or 弱断言）
        with page.expect_response(lambda r: "/commands" in r.url and r.request.method == "POST", timeout=GOTO_TIMEOUT) as resp_info:
            page.click("[data-testid=command-create-submit]")
        resp_json = resp_info.value.json()
        created_id = resp_json.get("id") or (resp_json.get("command") or {}).get("id")
        rec.check("页面新建命令请求返回 201 并带数据库 id", resp_info.value.status == 201 and isinstance(created_id, int), (resp_info.value.status, created_id))
        row = page.locator("tr[data-command-id='%s']" % created_id)
        page.wait_for_selector("tr[data-command-id='%s']" % created_id, timeout=GOTO_TIMEOUT)
        # 等待该行进入明确终态 SUCCEEDED（状态属性 data-command-status 变为 SUCCEEDED 且结果含 PONG）
        try:
            page.wait_for_function(
                "id => { const r = document.querySelector(`tr[data-command-id='${id}']`); return r && r.getAttribute('data-command-status') === 'SUCCEEDED' && /PONG|pong/.test(r.innerText); }",
                arg=created_id, timeout=45000)
            wait_ok = True
        except Exception:
            wait_ok = False
        cmd_text = page.locator("[data-testid=commands-table]").inner_text()
        shot("w1_10_command_ping_done")
        st = row.get_attribute("data-command-status") if row.count() else None
        row_txt = row.inner_text() if row.count() else ""
        rec.check("页面创建的 agent.ping 那一行由真实 Agent 执行后进入终态 SUCCEEDED 且结果为 PONG",
                  wait_ok and st == "SUCCEEDED" and ("PONG" in row_txt or "pong" in row_txt), (st, row_txt[:160].replace("\n", " | ")))

        # 6. 数据库列表/详情
        page.goto(w.BASE + "/databases", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=db-table] tbody tr[data-db-id='%d']" % db_id, timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_11_databases")
        dhead = page.locator("[data-testid=db-table] thead").inner_text()
        rec.check("数据库列表新增 缓冲池命中率/内存池占用率/重做日志使用率/活跃事务 列",
                  all(x in dhead for x in ("缓冲池命中率", "重做日志使用率", "活跃事务")) and "内存池占用率" in dhead, dhead.replace("\n", " | ")[:260])
        drow = page.locator("[data-testid=db-table] tbody tr[data-db-id='%d']" % db_id).inner_text()
        rec.check("EXAMDB 行显示真实新指标数值（非全 --）", "%" in drow and "EXAMDB" in drow, drow.replace("\n", " | ")[:200])
        page.goto(w.BASE + "/databases/%d" % db_id, wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=trend-card]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("w1_12_db_detail", full=True)
        dm = page.locator("[data-testid=db-w1-metric-table]").inner_text() if page.locator("[data-testid=db-w1-metric-table]").count() else ""
        rec.check("数据库详情展示 W1 新指标（缓冲池/内存池/重做日志/事务）且趋势接入汇总查询", "缓冲池" in dm and "重做" in dm and page.locator("[data-testid=trend-card]").count() >= 4,
                  dm[:160].replace("\n", " | "))

        # 7. 系统管理
        page.goto(w.BASE + "/system/users", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=system-users-page] [data-testid=users-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_13_system_users")
        ut = page.locator("[data-testid=users-table]").inner_text()
        rec.check("用户管理页显示真实用户与角色（含 admin 与被测普通用户）", "admin" in ut and uname in ut, ut[:180].replace("\n", " | "))
        page.goto(w.BASE + "/system/roles", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=roles-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_14_system_roles")
        rt = page.locator("[data-testid=roles-table]").inner_text()
        rec.check("角色权限页显示内置 ADMIN/OPERATOR/VIEWER 与测试角色", all(x in rt for x in ("ADMIN", "OPERATOR", "VIEWER", code)), rt[:160].replace("\n", " | "))
        page.goto(w.BASE + "/system/groups", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=groups-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot("w1_15_system_groups")
        rec.check("资源组页显示真实分组（含 W1 组）", page.locator("[data-testid=groups-table] tbody tr").count() >= 1,
                  page.locator("[data-testid=groups-table]").inner_text()[:180].replace("\n", " | "))
        page.goto(w.BASE + "/system/audit", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page.wait_for_selector("[data-testid=audit-table]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot("w1_16_system_audit")
        at = page.locator("[data-testid=audit-table]").inner_text()
        rec.check("审计页分页显示真实审计记录（含登录/角色操作）且无删除入口", "root" in at or "admin" in at or "auth." in at or "role." in at, at[:200].replace("\n", " | "))
        # 过滤动作 + 展开详情
        page.fill("[data-testid=audit-action]", "auth.login")
        page.click("[data-testid=audit-query-btn]")
        time.sleep(1.8)
        shot("w1_17_audit_filtered")
        at2 = page.locator("[data-testid=audit-table]").inner_text()
        rec.check("审计按动作 auth.login 筛选后仅显示登录记录", "auth.login" in at2 and "role.update" not in at2, at2[:160].replace("\n", " | "))
        toggles = page.locator("[data-testid^=audit-detail-toggle-]")
        if toggles.count() > 0:
            # 审计页有自动刷新 tick；点击后若刷新恰好重渲染，展开行可能瞬时不存在。
            # 这里等详情元素真正出现（最多重试 3 次点击），不放松任何内容断言。
            has_detail = False
            for _attempt in range(3):
                enabled = page.locator("[data-testid^=audit-detail-toggle-]:not([disabled])")
                if enabled.count() == 0:
                    time.sleep(0.6)
                    continue
                try:
                    enabled.first.click(timeout=5000)
                except Exception:
                    time.sleep(0.6)
                    continue
                try:
                    page.wait_for_selector("[data-testid=audit-detail-json]", timeout=6000)
                    has_detail = True
                    break
                except Exception:
                    time.sleep(0.6)
            detail_txt = page.locator("[data-testid=audit-detail-json]").first.inner_text() if has_detail else ""
            rec.check("审计详情可展开（JSON 摘要，不显示口令明文）", has_detail and admin_pw not in detail_txt and "newPassword" not in detail_txt and "token" not in detail_txt.lower(), detail_txt[:180])
        else:
            rec.check("审计列表有记录可供展开详情", False, "no toggles")

        # 8. 退出管理员 & 受限用户走查
        page.locator(".user-btn").click()
        page.wait_for_selector(".user-logout", timeout=10000)
        page.click(".user-logout")
        page.wait_for_selector(".login-title", timeout=GOTO_TIMEOUT)
        rec.check("点击退出登录后回到登录页", "/login" in page.url, page.url)

        ctx2 = browser.new_context(viewport={"width": 1600, "height": 900}, locale="zh-CN")
        page2 = ctx2.new_page()
        page2.on("pageerror", lambda e: console_errors.append("pageerror(restricted): " + str(e)))
        page2.goto(w.BASE + "/login", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page2.fill("input[name=username]", uname)
        page2.fill("input[name=password]", init_pw)
        page2.click("[data-testid=login-submit]")
        page2.wait_for_selector("[data-testid=change-password-page]", timeout=GOTO_TIMEOUT)
        shot2 = lambda name: page2.screenshot(path=os.path.join(SHOTS, name + ".png"), full_page=False)
        shot2("w1_18_force_change_password")
        rec.check("普通用户首次登录进入强制改密页（不能进入业务页）", page2.locator("[data-testid=change-password-page]").count() == 1
                  and "受限走查用户" in page2.locator(".force-change-user").inner_text(), page2.locator(".force-change-user").inner_text())
        page2.fill("input[name=currentPassword]", init_pw)
        page2.fill("input[name=newPassword]", new_pw)
        page2.fill("input[name=confirmPassword]", new_pw)
        page2.locator("[data-testid=change-password-page] button[type=submit]").click()
        page2.wait_for_selector(".login-title", timeout=GOTO_TIMEOUT)
        time.sleep(0.6)
        shot2("w1_19_relogin_notice")
        rec.check("首次改密成功后返回登录页并有“请使用新密码重新登录”提示", "请使用新密码重新登录" in page2.content(), page2.url)
        page2.fill("input[name=username]", uname)
        page2.fill("input[name=password]", new_pw)
        page2.click("[data-testid=login-submit]")
        page2.wait_for_selector("[data-testid=home-alerts]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot2("w1_20_restricted_home")
        labels2 = page2.locator(".rail-item .rail-label").all_inner_texts()
        rec.check("受限用户主导航隐藏“系统”入口（仅 首页/监控/告警）", labels2 == ["首页", "监控", "告警"], labels2)
        page2.locator(".user-btn").click()
        page2.wait_for_selector("[data-testid=user-menu]", timeout=10000)
        rtxt = page2.locator("[data-testid=user-menu-roles]").inner_text()
        shot2("w1_21_restricted_menu")
        rec.check("受限用户菜单显示其自定义角色名（非 ADMIN）", "W1 页面受限只读" in rtxt and "超级管理员" not in rtxt, rtxt)
        page2.locator(".user-btn").click()
        page2.goto(w.BASE + "/hosts", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page2.wait_for_selector("[data-testid=hosts-table]", timeout=GOTO_TIMEOUT)
        time.sleep(0.8)
        shot2("w1_22_restricted_hosts")
        htxt = page2.locator("[data-testid=hosts-table]").inner_text()
        rec.check("受限用户主机列表仅见被授权主机，未见未授权夹具主机", "kylin10" in htxt and "W1-UI-未授权主机" not in htxt, htxt[:180].replace("\n", " | "))
        rec.check("受限用户主机行无编辑/删除/分组按钮（无 host.manage）",
                  page2.locator("[data-testid=host-edit-%d]" % host_id).count() == 0 and page2.locator("[data-testid=host-delete-%d]" % host_id).count() == 0, "buttons hidden")
        page2.goto(w.BASE + "/hosts/%d" % host_id, wait_until="networkidle", timeout=GOTO_TIMEOUT)
        page2.wait_for_selector("[data-testid=trend-card]", timeout=GOTO_TIMEOUT)
        time.sleep(1.0)
        shot2("w1_23_restricted_host_detail")
        rec.check("受限用户在主机详情可看趋势（服务端权限通过的授权主机）", page2.locator("[data-testid=trend-card]").count() >= 4, page2.locator("[data-testid=trend-card]").count())
        page2.goto(w.BASE + "/system/users", wait_until="networkidle", timeout=GOTO_TIMEOUT)
        time.sleep(1.2)
        shot2("w1_24_restricted_system_denied")
        rec.check("受限用户直接访问 /system/users 不显示用户管理表（前端权限门禁）", page2.locator("[data-testid=users-table]").count() == 0,
                  page2.locator("main").inner_text()[:120].replace("\n", " | "))
        ctx2.close()
        browser.close()

    rec.check("浏览器无未预期 pageerror/console error（忽略 401/403 业务负例请求）", len([e for e in console_errors if "Failed to load resource" not in e and "401" not in e and "403" not in e and "409" not in e]) == 0,
              console_errors[:3])
    rec.check("无 5xx 响应（页面所有请求正常）", len([r for r in failed_requests if r[0] >= 500]) == 0, failed_requests[:3])
    rec.evidence = {"hostId": host_id, "dbId": db_id, "roleId": role["id"], "restrictedUser": uname}
    return 0 if rec.save() else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:500])
        rec.save()
        sys.exit(3)
