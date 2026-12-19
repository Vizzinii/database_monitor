# -*- coding: utf-8 -*-
"""W2 审批整改回归 E2E（18085）：P0-6 模板就地更新、P1-1 同名重建、P0-3 权限收口、P0-4 输入校验、P1-2 级联/空 hostId。"""
import json, os, sys, time, urllib.parse
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), 'w2_review_result.json')
rec = w.Recorder(OUT, 'W2 审批整改回归 E2E（P0/P1 关键项）')
SUF = str(int(time.time()))[-6:]

def wait_rule(admin, cid, timeout=30):
    def f():
        s, r = admin.get('/api/alert-rules')
        for rule in r.get('items', []):
            if rule.get('configId') == cid:
                return rule
        return None
    return w.poll(f, timeout, 1, 'rule for config')

def wait_active_event(admin, rid, timeout=150):
    def f():
        s, r = admin.get('/api/alert-events?ruleId=%d&limit=100' % rid)
        for e in r.get('items', []):
            if e.get('status') in ('ACTIVE', 'ACKNOWLEDGED', 'IGNORED'):
                return e
        return None
    return w.poll(f, timeout, 3, 'active event for rule %d' % rid)

def main():
    admin = w.ensure_admin()
    s, hosts = admin.get('/api/hosts')
    host_a = next(h['id'] for h in hosts['items'] if h['name'].startswith('kylin10'))
    host_b = 900011
    s, tpl = admin.post('/api/alert-templates', {'name': 'W2审核模板-' + SUF, 'enabled': True, 'rules': [
        {'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last',
         'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True, 'description': '原规则'}]})
    rec.check('审核夹具：创建模板 201', s == 201, s)
    s, cfg = admin.post('/api/alert-configs', {'name': 'W2审核配置-' + SUF, 'templateId': tpl['id'], 'targetType': 'HOST', 'targetId': host_a, 'enabled': True})
    rec.check('审核夹具：创建 HOST 配置 201', s == 201, s)
    rule = wait_rule(admin, cfg.get('id'))
    rec.check('审核夹具：配置生成规则', bool(rule), '')
    ev = wait_active_event(admin, rule['id']) if rule else None
    rec.check('审核夹具：产生 ACTIVE 事件', bool(ev), '')
    old_rule_id = rule['id']; old_tr_id = rule.get('templateRuleId')

    # ---- P0-6：编辑模板规则（带 id）→ 规则 ID/模板规则 ID 不变，ACTIVE 不被误关闭，无孤儿规则
    s, got = admin.get('/api/alert-templates/%d' % tpl['id'])
    trules = got.get('rules', [])
    if trules:
        tr = trules[0]
        body = {'name': got['name'], 'enabled': True, 'rules': [dict(tr, description='改描述')]}
        s2, t2 = admin.put('/api/alert-templates/%d' % tpl['id'], body)
        rec.check('P0-6 PUT 模板（回传规则 id）→ 200', s2 == 200, s2)
        rule2 = wait_rule(admin, cfg.get('id')) if s2 == 200 else None
        rec.check('P0-6 编辑模板后生成规则 ID 不变（复用而非重建）', bool(rule2) and rule2['id'] == old_rule_id, (old_rule_id, rule2 and rule2.get('id')))
        rec.check('P0-6 编辑模板后 templateRuleId 不变', bool(rule2) and rule2.get('templateRuleId') == old_tr_id, old_tr_id)
        s3, rules_all = admin.get('/api/alert-rules')
        cfg_rules = [x for x in rules_all.get('items', []) if x.get('configId') == cfg['id']]
        rec.check('P0-6 无孤儿/重复生成规则（该配置仍只有 1 条）', len(cfg_rules) == 1, len(cfg_rules))
        s4, ev2 = admin.get('/api/alert-events/%d' % ev['id'])
        rec.check('P0-6 编辑模板后活动事件保持 ACTIVE（未被误关闭）', s4 == 200 and ev2.get('status') == 'ACTIVE', ev2.get('status'))
        # 追加第二条规则（无 id）→ 已存在规则 id 仍不变，新规则新建
        tr = admin.get('/api/alert-templates/%d' % tpl['id'])[1]['rules'][0]
        body = {'name': got['name'], 'enabled': True, 'rules': [dict(tr), {'metric': 'host.memory.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'INFO', 'enabled': True}]}
        s5, t3 = admin.put('/api/alert-templates/%d' % tpl['id'], body)
        rule3 = wait_rule(admin, cfg.get('id')) if s5 == 200 else None
        s6, rules_all = admin.get('/api/alert-rules')
        cfg_rules = [x for x in rules_all.get('items', []) if x.get('configId') == cfg['id']]
        rec.check('P0-6 追加规则后：原规则 ID 不变 + 新规则新增（共 2 条）', s5 == 200 and bool(rule3) and rule3['id'] == old_rule_id and len(cfg_rules) == 2, (s5, rule3 and rule3['id'], len(cfg_rules)))
        s7, ev3 = admin.get('/api/alert-events/%d' % ev['id'])
        rec.check('P0-6 追加规则后活动事件仍 ACTIVE', s7 == 200 and ev3.get('status') == 'ACTIVE', ev3.get('status'))
        # 清理
        admin.delete('/api/alert-configs/%d' % cfg['id'])
        admin.delete('/api/alert-templates/%d' % tpl['id'])

    # ---- P1-1：逻辑删除后同名可重建
    s, tt = admin.post('/api/alert-templates', {'name': 'W2重名模板-' + SUF, 'enabled': True, 'rules': [{'metric': 'host.cpu.usage_percent', 'compareOp': '>', 'thresholdValue': 1, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    s_del = admin.delete('/api/alert-templates/%d' % tt['id'])[0] if s == 201 else 0
    s2, tt2 = admin.post('/api/alert-templates', {'name': 'W2重名模板-' + SUF, 'enabled': True, 'rules': [{'metric': 'host.cpu.usage_percent', 'compareOp': '>', 'thresholdValue': 1, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    rec.check('P1-1 逻辑删除模板后同名重建 201（不再 500 唯一键冲突）', s == 201 and s_del == 200 and s2 == 201, (s, s_del, s2))
    if s2 == 201: admin.delete('/api/alert-templates/%d' % tt2['id'])
    s, ch = admin.post('/api/notify-channels', {'name': 'W2重名渠道-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/x', 'method': 'POST', 'allowPrivate': True}})
    s_del = admin.delete('/api/notify-channels/%d' % ch['id'])[0] if s == 201 else 0
    s2, ch2 = admin.post('/api/notify-channels', {'name': 'W2重名渠道-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/x', 'method': 'POST', 'allowPrivate': True}})
    rec.check('P1-1 逻辑删除通知渠道后同名重建 201', s == 201 and s_del == 200 and s2 == 201, (s, s_del, s2))
    if s2 == 201: admin.delete('/api/notify-channels/%d' % ch2['id'])

    # ---- P0-4：SMTP 注入输入校验
    def smtp(extra):
        body = {'name': 'W2注入测试-' + SUF + '-' + str(time.time_ns())[-6:], 'type': 'SMTP', 'enabled': True,
                'config': {'host': 'smtp.example.com', 'port': 25, 'tls': 'NONE', 'from': 'ok@example.com',
                           'recipients': ['ops@example.com'], 'allowPrivate': False, 'timeoutSec': 5}}
        body['config'].update(extra)
        return admin.post('/api/notify-channels', body)[0]
    for label, bad in [('from 含 CRLF 命令注入', {'from': 'ok@example.com\r\nRCPT TO:<x@example.com>'}),
                       ('from 含尖括号', {'from': 'ok<x@example.com'}),
                       ('recipient 含 CRLF', {'recipients': ['ops@example.com\r\nBcc: x@example.com']}),
                       ('recipient 含尖括号', {'recipients': ['ops<x@example.com']})]:
        code = smtp(bad)
        rec.check('P0-4 SMTP %s → 400' % label, code == 400, code)

    # ---- P0-3：受限 operator（含 alert.manage + host A 授权，非超管）权限收口
    s, role = admin.post('/api/roles', {'code': 'W2OPS' + SUF, 'name': 'W2 运维操作员', 'permissions': ['host.view', 'host.manage', 'db.view', 'alert.view', 'alert.manage'], 'grants': [{'resourceType': 'HOST', 'resourceId': host_a}]})
    rec.check('创建含 alert.manage/host.manage 的受限 operator 角色', s == 201, (s, str(role)[:120]))
    uname = 'w2ops' + SUF; init_pw = 'W2OpsInit!' + SUF + 'aA1'; new_pw = 'W2OpsNew!' + SUF + 'bB2'
    s, user = admin.post('/api/users', {'username': uname, 'displayName': 'W2 运维操作员', 'password': init_pw, 'roleIds': [role['id']]})
    u = w.Api(); ok, _ = u.login(init_pw, uname)
    u.post('/api/auth/change-password', {'currentPassword': init_pw, 'newPassword': new_pw})
    ok, lr = u.login(new_pw, uname)
    rec.check('operator 登录成功', ok, lr.get('permissions'))

    s, tA = admin.post('/api/alert-templates', {'name': 'W2范围模板-' + SUF, 'enabled': True, 'rules': [{'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    tpl_id = tA['id']
    s, _ = u.post('/api/alert-templates', {'name': 'W2ops模板-' + SUF, 'enabled': True, 'rules': [{'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    rec.check('P0-3 非超管创建全局告警模板 → 403', s == 403, s)
    s, _ = u.put('/api/alert-templates/%d' % tpl_id, {'name': '被改名'})
    rec.check('P0-3 非超管修改全局告警模板 → 403', s == 403, s)
    s, _ = u.delete('/api/alert-templates/%d' % tpl_id)
    rec.check('P0-3 非超管删除全局告警模板 → 403', s == 403, s)
    s, _ = u.post('/api/notify-channels', {'name': 'W2ops渠道-' + SUF, 'type': 'WEBHOOK', 'config': {'url': 'http://127.0.0.1:1/x', 'allowPrivate': True}})
    rec.check('P0-3 非超管创建全局通知渠道 → 403', s == 403, s)
    s, chA = admin.post('/api/notify-channels', {'name': 'W2范围渠道-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/x', 'method': 'POST', 'allowPrivate': True}})
    s2, _ = u.put('/api/notify-channels/%d' % chA['id'], {'name': '改名', 'type': 'WEBHOOK', 'config': {'url': 'http://127.0.0.1:1/y', 'allowPrivate': True}})
    s3, _ = u.post('/api/notify-channels/%d/test' % chA['id'], {})
    s4, _ = u.delete('/api/notify-channels/%d' % chA['id'])
    rec.check('P0-3 非超管改/测/删全局通知渠道均 403', s2 == 403 and s3 == 403 and s4 == 403, (s2, s3, s4))
    s, _ = u.post('/api/alert-silences', {'scopeType': 'GLOBAL', 'startAt': '2026-12-19T00:00:00+08:00', 'endAt': '2026-12-20T00:00:00+08:00'})
    rec.check('P0-3 非超管创建 GLOBAL 静默 → 403', s == 403, s)
    s, _ = u.post('/api/alert-silences', {'scopeType': 'RESOURCE', 'resourceType': 'HOST', 'scopeId': host_b, 'startAt': '2026-12-19T00:00:00+08:00', 'endAt': '2026-12-20T00:00:00+08:00'})
    rec.check('P0-3 operator 对未授权主机 B 建静默 → 403', s == 403, s)
    s, silA = u.post('/api/alert-silences', {'scopeType': 'RESOURCE', 'resourceType': 'HOST', 'scopeId': host_a, 'startAt': '2026-12-19T00:00:00+08:00', 'endAt': '2026-12-20T00:00:00+08:00'})
    rec.check('operator 对授权主机 A 建静默 → 201', s == 201, s)
    s, silB = admin.post('/api/alert-silences', {'scopeType': 'RESOURCE', 'resourceType': 'HOST', 'scopeId': host_b, 'startAt': '2026-12-19T00:00:00+08:00', 'endAt': '2026-12-20T00:00:00+08:00'})
    s2, _ = u.post('/api/alert-silences/%d/cancel' % silB['id'], {})
    rec.check('P0-3 operator 取消未授权主机 B 的静默 → 403', s2 == 403, s2)
    if silA.get('id'): u.post('/api/alert-silences/%d/cancel' % silA['id'], {})
    if silB.get('id'): admin.post('/api/alert-silences/%d/cancel' % silB['id'], {})

    # 配置生成规则按 target 过滤
    s, cB = admin.post('/api/alert-configs', {'name': 'W2范围配置B-' + SUF, 'templateId': tpl_id, 'targetType': 'HOST', 'targetId': host_b, 'enabled': True})
    rule_b = wait_rule(admin, cB['id']) if s == 201 else None
    s, rl = u.get('/api/alert-rules')
    rids = [x['id'] for x in rl.get('items', [])]
    rec.check('P0-3 受限用户 /api/alert-rules 不返回绑定未授权主机 B 的配置规则', bool(rule_b) and rule_b['id'] not in rids, rule_b and rule_b['id'])
    if rule_b:
        s2, _ = u.get('/api/alert-rules/%d' % rule_b['id'])
        rec.check('P0-3 受限用户读取绑定未授权主机 B 的规则详情 → 403', s2 == 403, s2)
    if s == 201: admin.delete('/api/alert-configs/%d' % cB['id'])
    admin.delete('/api/alert-templates/%d' % tpl_id)
    admin.delete('/api/notify-channels/%d' % chA['id'])

    # ---- P1-2：仅有 host.manage（无 alert.manage）的用户删除绑定告警配置的受管进程应成功（内部级联）
    s, role2 = admin.post('/api/roles', {'code': 'W2HOSTONLY' + SUF, 'name': 'W2 主机管理（无告警）', 'permissions': ['host.view', 'host.manage'], 'grants': [{'resourceType': 'HOST', 'resourceId': host_a}]})
    uname2 = 'w2host' + SUF; init2 = 'W2HostInit!' + SUF + 'aA1'; new2 = 'W2HostNew!' + SUF + 'bB2'
    s, u2 = admin.post('/api/users', {'username': uname2, 'displayName': 'W2 主机管理员', 'password': init2, 'roleIds': [role2['id']]})
    h = w.Api(); h.login(init2, uname2); h.post('/api/auth/change-password', {'currentPassword': init2, 'newPassword': new2}); h.login(new2, uname2)
    s, _ = h.post('/api/processes', {'name': '缺hostId-' + SUF, 'matchType': 'NAME', 'matchValue': 'x'})
    rec.check('P1-2 创建进程缺 hostId → 400（不是 500 NPE）', s == 400, s)
    s, pr = h.post('/api/processes', {'hostId': host_a, 'name': 'W2级联进程-' + SUF, 'matchType': 'COMMAND', 'matchValue': 'no-such-cascade-' + SUF, 'enabled': True, 'collectFreq': 10})
    rec.check('host.manage 用户可登记受管进程', s == 201, s)
    pid = pr.get('id') if s == 201 else None
    s, tP = admin.post('/api/alert-templates', {'name': 'W2级联模板-' + SUF, 'enabled': True, 'rules': [{'metric': 'process.exists', 'compareOp': '>=', 'thresholdValue': 1, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    s2, cP = admin.post('/api/alert-configs', {'name': 'W2级联配置-' + SUF, 'templateId': tP['id'], 'targetType': 'PROCESS', 'targetId': pid, 'enabled': True}) if pid else (0, {})
    rec.check('管理员为进程建告警配置 201', s2 == 201, s2)
    if pid:
        s3, delr = h.delete('/api/processes/%d' % pid)
        rec.check('P1-2 仅有 host.manage 的用户删除绑定告警配置的进程 → 200（内部级联不要求 alert.manage）', s3 == 200, (s3, str(delr)[:200]))
        s4, c_after = admin.get('/api/alert-configs/%d' % cP['id'])
        rec.check('P1-2 进程删除成功后其告警配置已逻辑删除（GET 404）', s4 == 404, s4)
    admin.delete('/api/alert-configs/%d' % cP['id']) if cP.get('id') else None
    admin.delete('/api/alert-templates/%d' % tP['id'])

    # ---- P1-4：事件视图返回处置时间/操作人；审计 from 不为 null
    s, tpl4 = admin.post('/api/alert-templates', {'name': 'W2处置视图-' + SUF, 'enabled': True, 'rules': [{'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}]})
    s, cfg4 = admin.post('/api/alert-configs', {'name': 'W2处置视图配置-' + SUF, 'templateId': tpl4['id'], 'targetType': 'HOST', 'targetId': host_a, 'enabled': True})
    rule4 = wait_rule(admin, cfg4['id'])
    ev4 = wait_active_event(admin, rule4['id']) if rule4 else None
    if ev4:
        s, a = admin.post('/api/alert-events/%d/acknowledge' % ev4['id'], {'note': 'P1-4 审核'})
        rec.check('P1-4 ACK 响应含 acknowledgedAt/acknowledgedBy', s == 200 and bool(a.get('acknowledgedAt')) and a.get('acknowledgedBy') == 'admin', (a.get('acknowledgedAt'), a.get('acknowledgedBy')))
        s, au = admin.get('/api/audit-logs?action=alert.event.acknowledge&size=10')
        hit = next((x for x in au.get('items', []) if str(ev4['id']) == str(x.get('resourceId'))), None)
        rec.check('P1-4 审计 detail 含 from=ACTIVE（非 null）', bool(hit) and 'ACTIVE' in str(hit.get('detailJson') or hit.get('detail')), str(hit)[:200])
        admin.post('/api/alert-events/%d/close' % ev4['id'], {'note': 'P1-4 关闭'})
        s, ev5 = admin.get('/api/alert-events/%d' % ev4['id'])
        rec.check('P1-4 CLOSED 事件视图含 closedAt/closedBy', bool(ev5.get('closedAt')) and ev5.get('closedBy') == 'admin', (ev5.get('closedAt'), ev5.get('closedBy')))
    admin.delete('/api/alert-configs/%d' % cfg4['id'])
    admin.delete('/api/alert-templates/%d' % tpl4['id'])

    # ============================================================ 二审尾项（2026-12-19 晚）
    # 尾项 1：删除 PROCESS 时清理资源组成员 + 角色资源直授
    s, roleP = admin.post('/api/roles', {'code': 'W2PROCLEAN' + SUF, 'name': 'W2 PROCESS 清理验证', 'permissions': ['host.view'], 'grants': []})
    s, grp = admin.post('/api/resource-groups', {'name': 'W2尾项组-' + SUF, 'description': 'W2 review tail', 'members': []})
    s, prT = admin.post('/api/processes', {'hostId': host_a, 'name': 'W2尾项清理进程-' + SUF, 'matchType': 'COMMAND', 'matchValue': 'no-such-tail-' + SUF, 'enabled': True, 'collectFreq': 30})
    pidT = prT.get('id') if isinstance(prT, dict) else None
    rec.check('尾项1 夹具：创建用于清理验证的 PROCESS', s == 201 and bool(pidT), (s, pidT))
    if pidT:
        s1, g1 = admin.post('/api/resource-groups/%d/members' % grp['id'], {'resourceType': 'PROCESS', 'resourceId': pidT})
        rec.check('尾项1 夹具：PROCESS 可作为资源组成员', s1 == 200, (s1, str(g1)[:120]))
        s2, roleU = admin.put('/api/roles/%d' % roleP['id'], {'grants': [{'resourceType': 'PROCESS', 'resourceId': pidT}]})
        rec.check('尾项1 夹具：PROCESS 可加入角色资源直授', s2 == 200, (s2, str(roleU)[:120]))
        s3, _ = admin.delete('/api/processes/%d' % pidT)
        rec.check('尾项1 删除 PROCESS → 200', s3 == 200, s3)
        s4, roleAfter = admin.get('/api/roles/%d' % roleP['id'])
        grants_after = roleAfter.get('grants', []) if isinstance(roleAfter, dict) else []
        rec.check('尾项1 删除 PROCESS 后角色资源直授已清理', s4 == 200 and not any(g.get('resourceType') == 'PROCESS' and g.get('resourceId') == pidT for g in grants_after), grants_after)
        s5, grpAfter = admin.get('/api/resource-groups/%d' % grp['id'])
        mem_after = grpAfter.get('members', []) if isinstance(grpAfter, dict) else []
        rec.check('尾项1 删除 PROCESS 后资源组成员已清理', s5 == 200 and not any(m.get('resourceType') == 'PROCESS' and m.get('resourceId') == pidT for m in mem_after), mem_after)
    admin.delete('/api/resource-groups/%d' % grp['id'])
    admin.delete('/api/roles/%d' % roleP['id'])

    # 尾项 1b：删除主机（deleteByHost 路径）同样清理其下 PROCESS 的成员/直授
    host_c = 900021
    w.w1_sql_argv("""
DELETE FROM PROCESS WHERE HOST_ID = 900021;
DELETE FROM HOST WHERE ID = 900021;
INSERT INTO HOST (ID, AGENT_ID, NAME, OS, STATUS, INNER_IP, OUTER_IP, IP_LIST, REGISTERED_AT, CREATED_AT, UPDATED_AT)
 VALUES (900021, 'w2-tail-host-%s', 'W2-TAIL-HOST', 'Linux', 'ONLINE', '10.99.0.21', '10.99.0.21', '10.99.0.21', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
COMMIT;
""" % SUF)
    s, roleP2 = admin.post('/api/roles', {'code': 'W2PROCLEAN2' + SUF, 'name': 'W2 PROCESS 清理验证2', 'permissions': ['host.view'], 'grants': []})
    s, grp2 = admin.post('/api/resource-groups', {'name': 'W2尾项组2-' + SUF, 'description': 'W2 review tail host', 'members': []})
    s, prH = admin.post('/api/processes', {'hostId': host_c, 'name': 'W2尾项主机进程-' + SUF, 'matchType': 'COMMAND', 'matchValue': 'no-such-tail-h-' + SUF, 'enabled': True, 'collectFreq': 30})
    pidH = prH.get('id') if isinstance(prH, dict) else None
    rec.check('尾项1b 夹具：在夹具主机上创建 PROCESS', s == 201 and bool(pidH), (s, pidH))
    if pidH:
        admin.post('/api/resource-groups/%d/members' % grp2['id'], {'resourceType': 'PROCESS', 'resourceId': pidH})
        admin.put('/api/roles/%d' % roleP2['id'], {'grants': [{'resourceType': 'PROCESS', 'resourceId': pidH}]})
        s3, _ = admin.delete('/api/hosts/%d' % host_c)
        rec.check('尾项1b 删除夹具主机 → 200', s3 == 200, s3)
        s4, roleAfter2 = admin.get('/api/roles/%d' % roleP2['id'])
        grants_after2 = roleAfter2.get('grants', []) if isinstance(roleAfter2, dict) else []
        rec.check('尾项1b 删除主机后其下 PROCESS 角色直授已清理', not any(g.get('resourceType') == 'PROCESS' and g.get('resourceId') == pidH for g in grants_after2), grants_after2)
        s5, grpAfter2 = admin.get('/api/resource-groups/%d' % grp2['id'])
        mem_after2 = grpAfter2.get('members', []) if isinstance(grpAfter2, dict) else []
        rec.check('尾项1b 删除主机后其下 PROCESS 资源组成员已清理', not any(m.get('resourceType') == 'PROCESS' and m.get('resourceId') == pidH for m in mem_after2), mem_after2)
    admin.delete('/api/resource-groups/%d' % grp2['id'])
    admin.delete('/api/roles/%d' % roleP2['id'])

    # 尾项 2：TEST 通知记录（eventId=null）重试权限与 testChannel 对齐（仅超管）
    s, chT = admin.post('/api/notify-channels', {'name': 'W2尾项TEST渠道-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/tail', 'method': 'POST', 'allowPrivate': True, 'timeoutSec': 2}})
    s, trT = admin.post('/api/notify-channels/%d/test' % chT['id'], {})
    trId = trT.get('recordId') if isinstance(trT, dict) else None
    rec.check('尾项2 夹具：测试发送生成 TEST 通知记录（eventId=null）', bool(trId) and trT.get('ok') is False, trT.get('message'))
    if trId:
        s2, r2 = u.post('/api/notify-records/%d/retry' % trId, {})
        rec.check('尾项2 非超管（有 alert.manage）重试 TEST 记录 → 403', s2 == 403, (s2, str(r2)[:120]))
        s3, r3 = admin.post('/api/notify-records/%d/retry' % trId, {})
        rec.check('尾项2 超管重试 TEST 记录 → 200（重置 PENDING）', s3 == 200 and r3.get('status') == 'PENDING', (s3, str(r3)[:120]))
    admin.delete('/api/notify-channels/%d' % chT['id'])

    return rec.save()

if __name__ == '__main__':
    try:
        ok = main()
    except Exception as ex:
        import traceback; traceback.print_exc(); rec.check('未捕获异常', False, repr(ex)[:400]); rec.save(); ok = False
    sys.exit(0 if ok else 1)
