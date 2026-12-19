# -*- coding: utf-8 -*-
"""W2 权限隔离 / 审计 / 静默语义 E2E（W2 fresh 18085）。"""
import json, os, sys, time, urllib.parse
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), 'w2_security_result.json')
rec = w.Recorder(OUT, 'W2 权限隔离 / 审计 / 静默语义 E2E')
SUF = str(int(time.time()))[-6:]

def main():
    admin = w.ensure_admin()
    s, hosts = admin.get('/api/hosts')
    host_a = next(h['id'] for h in hosts['items'] if h['name'].startswith('kylin10'))
    host_b, db_b = 900011, 900012
    sql = """
DELETE FROM PROCESS WHERE HOST_ID = 900011;
DELETE FROM HOST WHERE ID = 900011;
DELETE FROM DB_INSTANCE WHERE ID = 900012;
INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (900011, 'w2-fixture-b-%s', 'W2-B-HOST', 'Linux', 'ONLINE', '10.99.0.2', '10.99.0.2', '10.99.0.2', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
INSERT INTO DB_INSTANCE (ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, INSTANCE_NAME, SITE_TYPE, MONITOR_MODE, ENABLED, STATUS, CREATED_AT, UPDATED_AT)
 VALUES (900012, 900011, 'W2-B-DB', 'DM8', '10.99.0.2', 5238, 'W2BDB', 'DB', 'agent', 0, 'UNKNOWN', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
INSERT INTO PROCESS (ID, HOST_ID, NAME, MATCH_TYPE, MATCH_VALUE, ENABLED, COLLECT_FREQ, CREATED_AT, UPDATED_AT)
 VALUES (900013, 900011, 'W2-B-PROC', 'NAME', 'no-such', 1, 30, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;""" % SUF
    rc, out, err = w.w1_sql_argv(sql)
    rec.check('夹具 SQL：未授权主机 B / DB B / PROCESS B 创建', rc == 0, (out or '')[-100:])
    s, tpl = admin.post('/api/alert-templates', {'name': 'W2安全模板-' + SUF, 'enabled': True, 'rules': [
        {'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    rec.check('管理员创建模板', s == 201, s)
    s, cB = admin.post('/api/alert-configs', {'name': 'W2安全配置-B-' + SUF, 'templateId': tpl['id'], 'targetType': 'HOST', 'targetId': host_b, 'enabled': True})
    rec.check('管理员创建绑定未授权主机 B 的配置', s == 201, (s, str(cB)[:150]))
    code = 'W2VIEW' + SUF
    s, role = admin.post('/api/roles', {'code': code, 'name': 'W2 受限只读', 'permissions': ['host.view', 'db.view', 'alert.view'], 'grants': [{'resourceType': 'HOST', 'resourceId': host_a}]})
    rec.check('创建只授权主机 A 的自定义只读角色', s == 201, (s, str(role)[:150]))
    uname = 'w2user' + SUF
    init_pw = 'W2Init!' + SUF + 'aA1'; new_pw = 'W2New!' + SUF + 'bB2'
    s, user = admin.post('/api/users', {'username': uname, 'displayName': 'W2 受限用户', 'password': init_pw, 'roleIds': [role['id']]})
    rec.check('创建受限用户', s == 201, s)
    u = w.Api()
    ok, lr = u.login(init_pw, uname)
    s, r = u.post('/api/auth/change-password', {'currentPassword': init_pw, 'newPassword': new_pw})
    ok, lr = u.login(new_pw, uname)
    rec.check('受限用户首次改密并登录成功', ok and lr.get('authenticated') is True, lr.get('username'))

    s, cs = u.get('/api/alert-configs')
    ids = [c['id'] for c in cs.get('items', [])]
    rec.check('受限用户告警配置列表不含未授权主机 B 的配置', s == 200 and cB['id'] not in ids, ids[:8])
    s, r = u.get('/api/alert-configs/%d' % cB['id'])
    rec.check('受限用户读未授权配置详情 403', s == 403, s)
    s, r = u.post('/api/alert-configs', {'name': 'x', 'templateId': tpl['id'], 'targetType': 'HOST', 'targetId': host_a, 'enabled': True})
    rec.check('受限用户（无 alert.manage）创建配置 403', s == 403, s)
    s, ps = u.get('/api/processes')
    pids = [p['id'] for p in ps.get('items', [])]
    rec.check('受限用户进程列表不含未授权主机 B 的进程', s == 200 and 900013 not in pids and all(p['hostId'] == host_a for p in ps.get('items', [])), pids[:8])
    s, r = u.get('/api/processes/900013')
    rec.check('受限用户读未授权进程详情 403', s == 403, s)
    s, ov = u.get('/api/dashboard/overview')
    rec.check('受限用户总览主机数=1（只授权主机 A），不含主机 B', s == 200 and ov['hosts']['total'] == 1, ov.get('hosts'))
    s, mp = u.get('/api/dashboard/resource-map')
    nodes = mp.get('nodes', [])
    rec.check('受限用户资源云点图无主机 B/DB B/进程 B', s == 200 and not any(n['resourceId'] in (900011, 900012, 900013) for n in nodes) and all(n.get('resourceType') != 'HOST' or n['resourceId'] == host_a for n in nodes), len(nodes))
    s, r = u.get('/api/alert-events?resourceType=HOST&resourceId=%d' % host_b)
    rec.check('受限用户查询未授权主机告警事件 403', s == 403, s)
    s, r = u.get('/api/db-instances/%d/deep-snapshots' % db_b)
    rec.check('受限用户查询未授权 DB 深度快照 403', s == 403, s)
    s, r = u.get('/api/alert-events?limit=50')
    bad = [e for e in r.get('items', []) if e['resourceType'] == 'HOST' and e['resourceId'] == host_b] if isinstance(r, dict) else []
    rec.check('受限用户不限筛选的告警事件列表不含未授权主机 B', s == 200 and not bad, len(r.get('items', [])) if isinstance(r, dict) else None)
    s, r = u.post('/api/alert-silences', {'scopeType': 'GLOBAL', 'startAt': '2026-12-19T00:00:00+08:00', 'endAt': '2026-12-20T00:00:00+08:00'})
    rec.check('受限用户创建静默 403（无 alert.manage）', s == 403, s)
    s, r = u.post('/api/notify-channels', {'name': 'x', 'type': 'WEBHOOK', 'config': {'url': 'https://example.com/h'}})
    rec.check('受限用户创建通知渠道 403', s == 403, s)
    s, chs = u.get('/api/notify-channels')
    txt = json.dumps(chs)
    rec.check('通知渠道 GET 不返回明文 secret/password（只掩码）', s == 200 and 'w2-secret-xyz' not in txt and 'smtp-secret-xyz' not in txt and '******' in txt, s)

    # 审计
    s, au = admin.get('/api/audit-logs?action=alert.config.create&size=10')
    rec.check('审计包含 alert.config.create（操作人 admin）', s == 200 and au.get('total', 0) >= 1, au.get('total'))
    s, au2 = admin.get('/api/audit-logs?action=alert.template.create&size=10')
    rec.check('审计包含 alert.template.create', s == 200 and au2.get('total', 0) >= 1, au2.get('total'))

    # 静默语义：静默只抑制通知，不阻止事件
    now = time.time()
    iso = lambda t: time.strftime('%Y-%m-%dT%H:%M:%S+08:00', time.localtime(t))
    s, sil = admin.post('/api/alert-silences', {'name': 'W2静默夹具-' + SUF, 'scopeType': 'GLOBAL', 'startAt': iso(now - 60), 'endAt': iso(now + 300), 'reason': 'W2 E2E'})
    rec.check('创建 GLOBAL 静默 201 active=true', s == 201 and sil.get('active') is True, (s, str(sil)[:150]))
    s, ch = admin.post('/api/notify-channels', {'name': 'W2静默Webhook-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/never', 'method': 'POST', 'allowPrivate': True, 'timeoutSec': 2}})
    s, ct = admin.post('/api/alert-configs', {'name': 'W2静默配置-' + SUF, 'templateId': tpl['id'], 'targetType': 'HOST', 'targetId': host_a, 'enabled': True, 'channelIds': [ch['id']]})
    rec.check('创建带通知渠道的 HOST 配置（静默中）', s == 201, s)
    s, rules = admin.get('/api/alert-rules')
    rule = next((r for r in rules.get('items', []) if r.get('configId') == ct.get('id')), None)
    ev = w.poll(lambda: (lambda q: next((e for e in q.get('items', []) if e.get('ruleId') == rule['id'] and e.get('status') == 'ACTIVE'), None))(admin.get('/api/alert-events?ruleId=%d&limit=50' % rule['id'])[1]) if rule else None, 150, 5, 'silenced event')
    rec.check('静默期间事件仍生成（ACTIVE）', bool(ev), '')
    if ev:
        rrs = admin.get('/api/notify-records?eventId=%d&limit=50' % ev['id'])[1].get('items', [])
        rec.check('静默期间该事件未入队任何通知记录（只抑制通知）', len(rrs) == 0, rrs[:2])
        s, _ = admin.post('/api/alert-silences/%d/cancel' % sil['id'], {})
        rec.check('取消静默 200', s == 200, s)
        s, a = admin.post('/api/alert-events/%d/acknowledge' % ev['id'], {'note': '静默后认领'})
        rr2 = w.poll(lambda: (lambda q: q if any(x['transition'] == 'ACKNOWLEDGED' for x in q) else None)(admin.get('/api/notify-records?eventId=%d&limit=50' % ev['id'])[1].get('items', [])), 30, 2, 'post-silence ack record')
        rec.check('取消静默后的状态转换重新产生通知记录（ACKNOWLEDGED × 渠道）', bool(rr2) and any(x['transition'] == 'ACKNOWLEDGED' for x in rr2), len(rr2 or []))
    return rec.save()

if __name__ == '__main__':
    try:
        ok = main()
    except Exception as ex:
        import traceback; traceback.print_exc(); rec.check('未捕获异常', False, repr(ex)[:400]); rec.save(); ok = False
    sys.exit(0 if ok else 1)