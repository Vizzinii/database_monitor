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

        # 普通用户: viewer 看不到运维管理按钮但能看到巡检模板只读
        page.goto(w.BASE + '/system', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=sysconfig-table]', timeout=GOTO)
        rec.check('系统配置页仍可用', page.locator('[data-testid=sysconfig-table]').count() == 1, '')
        shot('w3_09_system_config')

        rec.evidence['consoleErrors'] = console_errors[:20]
        rec.check('页面无 console error', len(console_errors) == 0, console_errors[:5])
        browser.close()
    ok = rec.save()
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
