# -*- coding: utf-8 -*-
"""W2.6/W2.5 页面走查（Playwright Chromium，真实 W2 fresh 18085）。"""
import json, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), 'w2_ui_result.json')
SHOTS = os.path.join(os.path.dirname(os.path.abspath(OUT)), 'screens')
os.makedirs(SHOTS, exist_ok=True)
GOTO = int(os.environ.get('DEMX_UI_GOTO_TIMEOUT_MS', '90000'))
rec = w.Recorder(OUT, 'W2 页面走查（W2 fresh 18085）')
SUF = str(int(time.time()))[-6:]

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
        def shot(name, full=True):
            page.screenshot(path=os.path.join(SHOTS, name + '.png'), full_page=full)
        page.goto(w.BASE + '/login', wait_until='domcontentloaded', timeout=GOTO)
        page.fill('input[name=username]', 'admin')
        page.fill('input[name=password]', admin_pw)
        page.click('[data-testid=login-submit]')
        page.wait_for_selector('[data-testid=home-alerts]', timeout=GOTO)
        time.sleep(1)
        rec.check('首页加载：告警总览与进程总览卡片存在', page.locator('[data-testid=home-alerts]').count() == 1 and page.locator('[data-testid=home-process-overview]').count() == 1, '')
        shot('w2_01_home_light')
        page.click('[data-testid=theme-toggle]')
        time.sleep(0.5)
        theme = page.evaluate("document.documentElement.dataset.theme")
        rec.check('主题切换：点击后 data-theme=dark', theme == 'dark', theme)
        shot('w2_02_home_dark')
        page.reload(wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=home-alerts]', timeout=GOTO)
        rec.check('主题偏好持久化：刷新后仍为 dark', page.evaluate("document.documentElement.dataset.theme") == 'dark', '')
        page.click('[data-testid=theme-toggle]')
        time.sleep(0.3)
        rec.check('可切回浅色主题', page.evaluate("document.documentElement.dataset.theme") == 'light', '')

        page.goto(w.BASE + '/dashboard', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=dashboard-overview]', timeout=GOTO)
        rec.check('基础大盘：资源总览卡片 + 告警 TOP + 资源云点图', page.locator('[data-testid=dashboard-top-alerts]').count() == 1 and page.locator('[data-testid=dashboard-resource-map]').count() == 1, '')
        node_count = page.locator('[data-testid^=rm-node-]').count()
        rec.check('资源云点图渲染真实节点（主机/DB/进程）', node_count >= 3, node_count)
        shot('w2_03_dashboard_light')
        page.click('[data-testid=theme-toggle]')
        time.sleep(0.3)
        shot('w2_04_dashboard_dark')
        page.click('[data-testid=theme-toggle]')

        page.goto(w.BASE + '/alerts/templates', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=alert-templates-table]', timeout=GOTO)
        trows = page.locator('[data-testid=alert-templates-table] tbody tr').count()
        rec.check('告警模板页加载且显示模板列表', trows >= 1, trows)
        shot('w2_05_alert_templates')
        page.goto(w.BASE + '/alerts/configs', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=alert-configs-table]', timeout=GOTO)
        rec.check('告警配置页加载', page.locator('[data-testid=alert-configs-table]').count() == 1, '')
        shot('w2_06_alert_configs')
        page.goto(w.BASE + '/alerts/silences', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=alert-silences-table]', timeout=GOTO)
        rec.check('告警静默页加载', True, '')
        shot('w2_07_alert_silences')
        page.goto(w.BASE + '/alerts/notify-channels', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=notify-channels-table]', timeout=GOTO)
        rec.check('通知渠道页加载（渠道列表）', page.locator('[data-testid=notify-channels-table] tbody tr').count() >= 1, '')
        shot('w2_08_notify_channels')
        page.goto(w.BASE + '/alerts/notify-records', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=notify-records-table]', timeout=GOTO)
        rec.check('通知记录页加载（含通知历史）', page.locator('[data-testid=notify-records-table] tbody tr').count() >= 1, '')
        shot('w2_09_notify_records')

        page.goto(w.BASE + '/processes', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=processes-table]', timeout=GOTO)
        time.sleep(1)
        ptxt = page.locator('[data-testid=processes-table]').inner_text()
        rec.check('进程监控页显示真实状态（运行中/未运行）与 CPU/内存/线程/时长', ('运行中' in ptxt) and ('未运行' in ptxt) and ('线程' in ptxt), ptxt[:200])
        shot('w2_10_processes')
        page.goto(w.BASE + '/alerts', wait_until='domcontentloaded', timeout=GOTO)
        page.wait_for_selector('[data-testid=alert-events-table]', timeout=GOTO)
        txt = page.locator('[data-testid=alerts-summary]').inner_text()
        rec.check('告警页 W2 页签含 告警模板/告警配置/静默 入口', page.locator('.page-tab', has_text='告警模板').count() >= 1 and page.locator('.page-tab', has_text='静默').count() >= 1, txt[:120])
        shot('w2_11_alerts_events')
        rec.check('告警页页签含 通知渠道/通知记录 入口（P0-7）',
                  page.locator('.page-tab', has_text='通知渠道').count() >= 1 and page.locator('.page-tab', has_text='通知记录').count() >= 1, '')
        # P0-7：从告警页签点击进入通知渠道（此前 UI 无入口，只能直接输 URL）
        page.locator('.page-tab', has_text='通知渠道').first.click()
        page.wait_for_selector('[data-testid=notify-channels-table]', timeout=GOTO)
        rec.check('点击告警页签“通知渠道”进入通知渠道页（URL/表格）', '/alerts/notify-channels' in page.url, page.url)
        page.locator('.page-tab', has_text='通知记录').first.click()
        page.wait_for_selector('[data-testid=notify-records-table]', timeout=GOTO)
        rec.check('通知页仍显示完整告警页签（可切回/切到通知记录）', page.locator('.page-tab', has_text='告警模板').count() >= 1 and '/alerts/notify-records' in page.url, page.url)
        # P0-7：UI 编辑已有 Webhook 渠道（URL 留空=保持不变；headers 不清空）
        s, chs = admin.get('/api/notify-channels')
        wh = next((c for c in chs.get('items', []) if c.get('type') == 'WEBHOOK' and c.get('enabled') and 'W2UIWebhook-' in c.get('name', '')), None)
        if not wh:
            s, wh = admin.post('/api/notify-channels', {'name': 'W2UIWebhook-' + SUF, 'type': 'WEBHOOK', 'enabled': True,
                'config': {'url': 'http://127.0.0.1:1/ui-edit-hook', 'method': 'POST', 'allowPrivate': True, 'timeoutSec': 3, 'headers': {'X-Audit': 'yes'}}})
        rec.check('P0-7 夹具：存在带自定义 header 的 Webhook 渠道', bool(wh and wh.get('id')), wh.get('name') if wh else None)
        if wh:
            page.goto(w.BASE + '/alerts/notify-channels', wait_until='domcontentloaded', timeout=GOTO)
            page.wait_for_selector('[data-testid=notify-channels-table]', timeout=GOTO)
            page.locator('tr[data-channel-id="%d"]' % wh['id']).locator('button', has_text='编辑').first.click()
            page.wait_for_selector('[data-testid=channel-dialog]', timeout=15000)
            page.click('[data-testid=channel-save]')
            try:
                page.wait_for_selector('[data-testid=channel-dialog]', state='detached', timeout=30000)
            except Exception:
                pass
            s2, chs2 = admin.get('/api/notify-channels')
            wh2 = next((c for c in chs2.get('items', []) if c.get('id') == wh['id']), None)
            rec.check('P0-7 UI 编辑 Webhook 不填 URL 保存成功（不再 400 url 必填）', wh2 is not None and page.locator('[data-testid=channel-dialog]').count() == 0,
                      (wh2.get('config', {}).get('headerNames') if wh2 else None))
            rec.check('P0-7 UI 编辑 Webhook 保留原有自定义 Headers 与 URL', bool(wh2) and 'X-Audit' in (wh2.get('config', {}).get('headerNames') or []) and '127.0.0.1' in (wh2.get('config', {}).get('urlMasked') or ''), wh2 and wh2.get('config'))
            admin.delete('/api/notify-channels/%d' % wh['id'])

        # DB depth tabs
        s, dbs = admin.get('/api/db-instances')
        db = next((d for d in dbs.get('items', []) if d.get('name') == 'EXAMDB'), None)
        if db:
            page.goto(w.BASE + '/databases/%d' % db['id'], wait_until='domcontentloaded', timeout=GOTO)
            page.wait_for_selector('[data-testid=db-detail]', timeout=GOTO)
            page.wait_for_selector('[data-testid=deep-tab-INI]', timeout=GOTO)
            page.click('[data-testid=deep-tab-INI]')
            try:
                page.wait_for_selector('[data-testid=deep-panel-INI]', timeout=GOTO)
            except Exception:
                pass
            body = page.locator('[data-testid=db-detail-deep]').inner_text()
            rec.check('数据库详情 → INI 深度页签可打开并显示真实参数', 'PARA_NAME' in body or 'PARA_VALUE' in body or 'V$DM_INI' in body, body[:200])
            shot('w2_12_db_deep_ini', full=False)
            page.click('[data-testid=deep-tab-SQL_STAT]')
            try:
                page.wait_for_selector('[data-testid=deep-panel-SQL_STAT]', timeout=GOTO)
            except Exception:
                pass
            shot('w2_13_db_deep_sql', full=False)
            rec.check('数据库详情深度页签有 SQL 统计/SQL 明细/运行日志/备份/作业 五个新增入口', page.locator('[data-testid^=deep-tab-]').count() >= 6, page.locator('[data-testid^=deep-tab-]').count())
        # ================= W2 二审尾项：非超管后端已 requireSuperAdmin 的写按钮应隐藏 ================
        s, hs = admin.get('/api/hosts')
        host_a = next(h['id'] for h in hs['items'] if h['name'].startswith('kylin10'))
        s, role = admin.post('/api/roles', {'code': 'W2UIOP' + SUF, 'name': 'W2 UI 非超管操作员',
            'permissions': ['host.view', 'db.view', 'alert.view', 'alert.manage'], 'grants': [{'resourceType': 'HOST', 'resourceId': host_a}]})
        op_user = 'w2uiop' + SUF; op_init = 'W2UiOpInit!' + SUF + 'aA1'; op_new = 'W2UiOpNew!' + SUF + 'bB2'
        s, op = admin.post('/api/users', {'username': op_user, 'displayName': 'W2 UI 操作员', 'password': op_init, 'roleIds': [role['id']]})
        ou = w.Api(); ou.login(op_init, op_user); ou.post('/api/auth/change-password', {'currentPassword': op_init, 'newPassword': op_new}); ou.login(op_new, op_user)
        rec.check('尾项3 夹具：非超管操作员（有 alert.manage）登录成功', s == 201, s)
        octx = browser.new_context(viewport={'width': 1600, 'height': 900}, locale='zh-CN')
        opage = octx.new_page()
        opage.goto(w.BASE + '/login', wait_until='domcontentloaded', timeout=GOTO)
        opage.fill('input[name=username]', op_user)
        opage.fill('input[name=password]', op_new)
        opage.click('[data-testid=login-submit]')
        opage.wait_for_selector('[data-testid=home-alerts]', timeout=GOTO)
        opage.goto(w.BASE + '/alerts/templates', wait_until='domcontentloaded', timeout=GOTO)
        opage.wait_for_selector('[data-testid=alert-templates-table]', timeout=GOTO)
        rec.check('尾项3 非超管可见告警模板列表，但不显示 新建模板 按钮', opage.locator('[data-testid=alert-templates-table]').count() == 1 and opage.locator('[data-testid=template-add-btn]').count() == 0, opage.locator('[data-testid=template-add-btn]').count())
        opage.goto(w.BASE + '/alerts/notify-channels', wait_until='domcontentloaded', timeout=GOTO)
        opage.wait_for_selector('[data-testid=notify-channels-table]', timeout=GOTO)
        rec.check('尾项3 非超管可见通知渠道列表，但不显示 新建渠道/测试发送 按钮', opage.locator('[data-testid=channel-add-btn]').count() == 0 and opage.locator('button[data-testid^=channel-test-]').count() == 0, '')
        opage.goto(w.BASE + '/alerts/silences', wait_until='domcontentloaded', timeout=GOTO)
        opage.wait_for_selector('[data-testid=alert-silences-table]', timeout=GOTO)
        opage.click('[data-testid=silence-add-btn]')
        opage.wait_for_selector('[data-testid=silence-dialog]', timeout=15000)
        opts = opage.locator('select[data-testid=silence-scope-type] option').evaluate_all('els => els.map(e => e.value)')
        rec.check('尾项3 非超管新建静默对话框不提供 GLOBAL 选项（仅 CONFIG/RESOURCE）', 'GLOBAL' not in opts and 'RESOURCE' in opts, opts)
        opage.locator('[data-testid=silence-dialog] .modal-foot button', has_text='取消').first.click()
        octx.close()
        rec.check('页面无 console error / pageerror', len([e for e in console_errors if e.strip()]) == 0, console_errors[:3])
        browser.close()
    return rec.save()

if __name__ == '__main__':
    try:
        ok = main()
    except Exception as ex:
        import traceback; traceback.print_exc(); rec.check('未捕获异常', False, repr(ex)[:400]); rec.save(); ok = False
    sys.exit(0 if ok else 1)
