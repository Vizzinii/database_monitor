# -*- coding: utf-8 -*-
"""W3 页面走查（Playwright Chromium，宿主机经 SSH 隧道访问 18086 fresh 实例）。"""
import json, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), 'w3_ui_result.json')
SHOTS = os.path.join(os.path.dirname(os.path.abspath(OUT)), 'screens')
os.makedirs(SHOTS, exist_ok=True)
GOTO = int(os.environ.get('DEMX_UI_GOTO_TIMEOUT_MS', '90000'))
rec = w.Recorder(OUT, 'W3 页面走查（fresh 18086）')


def main():
    from playwright.sync_api import sync_playwright
    admin = w.ensure_admin()
    admin_pw = open(w.ADMIN_PW_FILE, encoding='ascii').read().strip()
    console_errors = []
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        ctx = browser.new_context(viewport={'width': 1600, 'height': 900}, locale='zh-CN')
        page = ctx.new_page()
        page.on('console', lambda m: console_errors.append(m.text) if m.type == 'error' else None)
        page.on('pageerror', lambda e: console_errors.append('pageerror: ' + str(e)))

        def shot(name):
            page.screenshot(path=os.path.join(SHOTS, name + '.png'), full_page=True)

        page.goto(w.BASE + '/login', wait_until='domcontentloaded', timeout=GOTO)
        page.fill('input[name=username]', 'admin')
        page.fill('input[name=password]', admin_pw)
        page.click('[data-testid=login-submit]')
        page.wait_for_selector('[data-testid=home-alerts]', timeout=GOTO)
        time.sleep(1)
        rec.check('登录后首页加载', page.locator('[data-testid=home-alerts]').count() == 1, '')
        rec.check('左侧导航出现“运维”入口', page.locator('.rail-nav a', has_text='运维').count() >= 1, '')
        rec.check('首页显示近 7 天联机巡检统计（W3.1 接入）', page.locator('[data-testid=home-inspection-overview]').count() == 1, '')

        page.goto(w.BASE + '/ops/inspect', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=inspect-templates-table]', timeout=GOTO)
        rows = page.locator('[data-testid=inspect-templates-table] tbody tr').count()
        rec.check('联机巡检页：模板列表渲染（内置+用户模板）', rows >= 2, rows)
        shot('w3_01_inspect_templates')
        page.click('[data-testid=inspect-tab-plans]')
        time.sleep(0.5)
        rec.check('联机巡检页：计划表可见', page.locator('[data-testid=inspect-plans-table]').count() == 1, '')
        shot('w3_02_inspect_plans')
        page.click('[data-testid=inspect-tab-runs]')
        time.sleep(0.5)
        rec.check('联机巡检页：运行记录表有真实运行', page.locator('[data-testid=inspect-runs-table] tbody tr').count() >= 1, '')
        shot('w3_03_inspect_runs')

        page.goto(w.BASE + '/ops/custom', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=custom-monitors-table]', timeout=GOTO)
        rec.check('自定义监控页：列表渲染', page.locator('[data-testid=custom-monitors-table] tbody tr').count() >= 1, '')
        shot('w3_04_custom_monitors')

        page.goto(w.BASE + '/ops/batch', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=batch-tasks-table]', timeout=GOTO)
        rec.check('批量执行页：任务列表渲染', page.locator('[data-testid=batch-tasks-table]').count() == 1, '')
        shot('w3_05_batch_tasks')

        page.goto(w.BASE + '/ops/packages', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=packages-table]', timeout=GOTO)
        rec.check('资源包页：上传按钮与列表存在', page.locator('[data-testid=package-upload-btn]').count() == 1
                  and page.locator('[data-testid=packages-table]').count() == 1, '')
        shot('w3_06_packages')

        page.goto(w.BASE + '/system/status', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=system-status]', timeout=GOTO)
        rec.check('系统状态页：管理员可见', page.locator('[data-testid=system-status]').count() == 1, '')
        shot('w3_07_system_status')

        page.goto(w.BASE + '/system/audit', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=system-audit-page]', timeout=GOTO)
        page.wait_for_selector('[data-testid=audit-query-btn]', timeout=GOTO)
        time.sleep(2)
        rec.check('审计页仍可用（W1/W2 回归）', page.locator('[data-testid=system-audit-page]').count() == 1, '')
        shot('w3_08_audit')

        page.goto(w.BASE + '/system', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=sysconfig-table]', timeout=GOTO)
        rec.check('系统配置页仍可用', page.locator('[data-testid=sysconfig-table]').count() == 1, '')
        shot('w3_09_system_config')

        # ---- 普通用户（VIEWER）页面：隐藏写按钮 + 系统状态拒绝 ----
        vname = 'w3uiviewer' + str(int(time.time()))[-5:]
        vpw_init = 'W3Viewer#Passw0rd!'
        vpw = 'W3Viewer#Passw0rd2!'
        admin_api = w.ensure_admin()
        s, cr = admin_api.post('/api/users', {'username': vname, 'displayName': 'W3 UI Viewer',
                                              'password': vpw_init, 'roleIds': [3]})
        vapi = w.Api()
        ok, lr = vapi.login(vpw_init, user=vname)
        if ok:
            vapi.post('/api/auth/change-password', {'currentPassword': vpw_init, 'newPassword': vpw})
            vapi = w.Api()
            ok, lr = vapi.login(vpw, user=vname)
        rec.check('viewer 账号登录可用', ok, '' if ok else str(lr)[:200])
        ctx2 = browser.new_context(viewport={'width': 1600, 'height': 900}, locale='zh-CN')
        page2 = ctx2.new_page()
        page2.on('console', lambda m: console_errors.append(m.text) if m.type == 'error' else None)
        page2.on('pageerror', lambda e: console_errors.append('pageerror: ' + str(e)))
        page2.goto(w.BASE + '/login', wait_until='domcontentloaded', timeout=GOTO)
        page2.fill('input[name=username]', vname)
        page2.fill('input[name=password]', vpw)
        page2.click('[data-testid=login-submit]')
        page2.wait_for_selector('[data-testid=home-alerts]', timeout=GOTO)
        rec.check('viewer 登录后首页可用', page2.locator('[data-testid=home-alerts]').count() == 1, '')
        page2.goto(w.BASE + '/ops/inspect', wait_until='domcontentloaded', timeout=GOTO)
        page2.wait_for_selector('[data-testid=inspect-templates-table]', timeout=GOTO)
        rec.check('viewer 巡检页只读：不显示新建模板按钮',
                  page2.locator('[data-testid=inspect-templates-table]').count() == 1
                  and page2.get_by_role('button', name='新建模板').count() == 0, '')
        page2.goto(w.BASE + '/ops/packages', wait_until='domcontentloaded', timeout=GOTO)
        page2.wait_for_selector('[data-testid=packages-table]', timeout=GOTO)
        rec.check('viewer 资源包页无上传按钮', page2.locator('[data-testid=package-upload-btn]').count() == 0, '')
        page2.goto(w.BASE + '/system/status', wait_until='domcontentloaded', timeout=GOTO)
        page2.wait_for_selector('[data-testid=forbidden-page]', timeout=GOTO)
        rec.check('viewer 不能访问系统状态页（无权限提示）', page2.locator('[data-testid=forbidden-page]').count() == 1, '')
        ctx2.close()

        # ---- 非超管但有 manage 权限的用户：全局写按钮应隐藏（后端已 requireSuperAdmin）----
        sufx = str(int(time.time()))[-5:]
        roles = admin_api.get('/api/roles')[1].get('items', [])
        scope_role = next((x for x in roles if str(x.get('code', '')).startswith('W3UISCOPE')), None)
        if scope_role is None:
            sr = admin_api.post('/api/roles', {'code': 'W3UISCOPE' + sufx, 'name': 'W3 UI Scope ' + sufx,
                'description': 'non-superadmin manager role for W3 UI gating', 'permissions':
                ['inspect.view', 'inspect.manage', 'batch.view', 'batch.manage', 'custom.view', 'package.view',
                 'package.manage'], 'grants': []})
            scope_role = sr[1] if isinstance(sr[1], dict) else None
        if scope_role and scope_role.get('id'):
            sname = 'w3uiscope' + sufx
            admin_api.post('/api/users', {'username': sname, 'displayName': 'W3 UI Scope',
                                          'password': 'W3Scope#Passw0rd!', 'roleIds': [scope_role['id']]})
            sapi = w.Api()
            ok2, lr2 = sapi.login('W3Scope#Passw0rd!', user=sname)
            if ok2:
                sapi.post('/api/auth/change-password', {'currentPassword': 'W3Scope#Passw0rd!', 'newPassword': 'W3Scope#Passw0rd2!'})
                sapi = w.Api()
                ok2, lr2 = sapi.login('W3Scope#Passw0rd2!', user=sname)
            rec.check('非超管 manage 用户登录可用', ok2, '' if ok2 else str(lr2)[:200])
            ctx3 = browser.new_context(viewport={'width': 1600, 'height': 900}, locale='zh-CN')
            page3 = ctx3.new_page()
            scope_errors = []
            # 该角色无 host/db/alert.view：首页 dashboard 类接口 403 属预期；只断言无 JS 异常
            page3.on('console', lambda m: scope_errors.append(m.text) if m.type == 'error' else None)
            page3.on('pageerror', lambda e: scope_errors.append('pageerror: ' + str(e)))
            page3.goto(w.BASE + '/login', wait_until='domcontentloaded', timeout=GOTO)
            page3.fill('input[name=username]', sname)
            page3.fill('input[name=password]', 'W3Scope#Passw0rd2!')
            page3.click('[data-testid=login-submit]')
            # 该角色无 host/db/alert.view，首页无 home-alerts 卡片；等 Shell 导航出现即可
            page3.wait_for_selector('.rail-nav', timeout=GOTO)
            page3.goto(w.BASE + '/ops/inspect', wait_until='domcontentloaded', timeout=GOTO)
            page3.wait_for_selector('[data-testid=inspect-templates-table]', timeout=GOTO)
            rec.check('非超管 manage：巡检模板“新建模板”按钮隐藏',
                      page3.get_by_role('button', name='新建模板').count() == 0, '')
            page3.click('[data-testid=inspect-tab-plans]')
            time.sleep(0.5)
            rec.check('非超管 manage：巡检计划“新建计划”按钮仍显示', page3.get_by_role('button', name='新建计划').count() == 1, '')
            page3.goto(w.BASE + '/ops/batch', wait_until='domcontentloaded', timeout=GOTO)
            page3.wait_for_selector('[data-testid=batch-tasks-table]', timeout=GOTO)
            rec.check('非超管 manage：批量“新建任务”按钮隐藏', page3.get_by_role('button', name='新建任务').count() == 0, '')
            page3.goto(w.BASE + '/ops/packages', wait_until='domcontentloaded', timeout=GOTO)
            page3.wait_for_selector('[data-testid=packages-table]', timeout=GOTO)
            rec.check('非超管 manage：资源包“上传资源包”按钮隐藏', page3.locator('[data-testid=package-upload-btn]').count() == 0, '')
            rec.check('非超管 manage：页面无 JS 异常（仅预期 403 资源请求）',
                      not any('pageerror' in e for e in scope_errors), scope_errors[:5])
            ctx3.close()

        rec.evidence['consoleErrors'] = console_errors[:20]
        rec.check('页面无 console error', len(console_errors) == 0, console_errors[:5])
        browser.close()
    ok = rec.save()
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()