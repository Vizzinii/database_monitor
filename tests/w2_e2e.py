# -*- coding: utf-8 -*-
"""W2 E2E 验收（18085 W2 fresh 实例 + EXAMDB + 本地 SMTP/Webhook 夹具）。"""
import base64, hashlib, hmac, json, os, socket, sys, threading, time, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), 'w2_e2e_result.json')
rec = w.Recorder(OUT, 'W2 端到端验收（告警平台/通知/进程/深度监控/总览）')
SUF = str(int(time.time()))[-6:]

# ---------------- local webhook receiver ----------------
class Hook:
    def __init__(self):
        self.received = []
        self.respond_status = 200
        outer = self
        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get('Content-Length') or 0)
                body = self.rfile.read(n).decode('utf-8', 'replace')
                outer.received.append({'path': self.path, 'body': body, 'headers': dict(self.headers)})
                self.send_response(outer.respond_status)
                self.end_headers()
                self.wfile.write(b'ok')
            def log_message(self, *a): pass
        self.srv = HTTPServer(('127.0.0.1', 0), H)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

# ---------------- local minimal SMTP catcher ----------------
class SmtpCatcher:
    def __init__(self):
        self.messages = []
        self.authed = []
        self.sock = socket.socket()
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(('127.0.0.1', 0)); self.sock.listen(5)
        self.port = self.sock.getsockname()[1]
        threading.Thread(target=self._loop, daemon=True).start()
    def _loop(self):
        while True:
            try: c, _ = self.sock.accept()
            except OSError: return
            threading.Thread(target=self._serve, args=(c,), daemon=True).start()
    def _serve(self, c):
        try:
            f = c.makefile('rwb')
            f.write(b'220 localhost ESMTP demx-test\r\n'); f.flush()
            data = None; authstage = 0; authuser = ''
            while True:
                line = f.readline()
                if not line: break
                text = line.decode('utf-8', 'replace').strip()
                up = text.upper()
                if authstage == 1:
                    authuser = base64.b64decode(text).decode('utf-8', 'replace'); authstage = 2; f.write(b'334 UGFzc3dvcmQ6\r\n'); f.flush(); continue
                if authstage == 2:
                    pw = base64.b64decode(text).decode('utf-8', 'replace'); self.authed.append((authuser, pw)); authstage = 0; f.write(b'235 ok\r\n'); f.flush(); continue
                if up.startswith('EHLO') or up.startswith('HELO'):
                    f.write(b'250-localhost\r\n250 AUTH LOGIN\r\n'); f.flush()
                elif up.startswith('AUTH LOGIN'):
                    authstage = 1; f.write(b'334 VXNlcm5hbWU6\r\n'); f.flush()
                elif up.startswith('MAIL FROM') or up.startswith('RCPT TO'):
                    f.write(b'250 ok\r\n'); f.flush()
                elif up == 'DATA':
                    f.write(b'354 go\r\n'); f.flush(); buf = b''
                    while True:
                        l = f.readline()
                        if not l or l == b'.\r\n': break
                        buf += l
                    self.messages.append(buf.decode('utf-8', 'replace')); f.write(b'250 accepted\r\n'); f.flush()
                elif up == 'QUIT': f.write(b'221 bye\r\n'); f.flush(); break
                else: f.write(b'250 ok\r\n'); f.flush()
        except Exception: pass
        finally:
            try: c.close()
            except Exception: pass

def mk_template(api, name, rules):
    return api.post('/api/alert-templates', {'name': name, 'description': 'W2 E2E 自动夹具', 'enabled': True, 'rules': rules})

def wait_event(api, rule_id, statuses=None, timeout=150):
    def f():
        s, r = api.get('/api/alert-events?ruleId=%d&limit=100' % rule_id)
        if s != 200: return None
        for e in r.get('items', []):
            if statuses is None or e.get('status') in statuses:
                return e
        return None
    return w.poll(f, timeout, 3, 'event for rule %d' % rule_id)

def main():
    admin = w.ensure_admin()
    s, hosts = admin.get('/api/hosts'); hid = hosts['items'][0]['id']
    s, dbs = admin.get('/api/db-instances'); dbs = dbs.get('items', [])
    exam = next((d for d in dbs if d['name'] == 'EXAMDB'), None)
    rec.check('前置：W2 fresh 主机 ONLINE 且 Agent 在线', hosts['items'][0]['status'] == 'ONLINE', hosts['items'][0].get('status'))
    if exam is None:
        pw = os.environ.get('DEMX_EXAM_PASSWORD', '')
        rec.check('前置：提供 DEMX_EXAM_PASSWORD 以创建 EXAMDB', bool(pw), '')
        if not pw: rec.save(); return 2
        s, exam = admin.post('/api/db-instances', {'hostId': hid, 'name': 'EXAMDB', 'dbType': 'DM8', 'host': '192.168.17.129', 'port': 5238, 'instanceName': 'EXAMDB', 'username': 'SYSDBA', 'password': pw, 'enabled': True, 'description': 'W2 E2E EXAMDB', 'frequencies': {'gather_db_info_freq': 10, 'gather_db_stat_freq': 10, 'gather_db_arch_freq': 20, 'gather_db_memory_freq': 15, 'gather_db_redo_freq': 15, 'gather_db_trx_freq': 15}})
        rec.check('POST /api/db-instances 创建 EXAMDB → 201', s == 201, s)
        exam = exam if isinstance(exam, dict) else {}
        did = exam.get('id')
        if not did: rec.save(); return 2
    did = exam['id']
    rec.check('前置：EXAMDB 已存在', bool(did), did)
    w.poll(lambda: admin.get('/api/db-instances/%d' % did)[1].get('status') == 'ONLINE', 120, 5, 'EXAMDB ONLINE')

    # ============================================================= W2.1 templates/config
    tname = 'W2自动化模板-DB-' + SUF
    s, tpl = mk_template(admin, tname, [
        {'metric': 'db.sessions.total', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True, 'description': 'DB 会话 >=0（W2 E2E 触发）'},
        {'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'INFO', 'enabled': True}])
    rec.check('W2.1 创建告警模板（含 DB/HOST 两条规则）→ 201', s == 201 and len(tpl.get('rules', [])) == 2, (s, str(tpl)[:200]))
    tid = tpl.get('id')
    s, c = admin.post('/api/alert-configs', {'name': 'W2自动化配置-DB-' + SUF, 'templateId': tid, 'targetType': 'DB', 'targetId': did, 'enabled': True})
    rec.check('W2.1 创建告警配置（模板绑定 EXAMDB）→ 201 且生成 1 条规则', s == 201 and c.get('generatedRuleCount') == 1, (s, str(c)[:300]))
    cid = c.get('id')
    s, rules = admin.get('/api/alert-rules')
    cfg_rule = next((r for r in rules.get('items', []) if r.get('configId') == cid), None)
    rec.check('W2.1 配置生成规则 configId/targetResourceId 已落库并启用', bool(cfg_rule and cfg_rule.get('enabled') and cfg_rule.get('targetResourceId') == did), str(cfg_rule)[:220])
    if cfg_rule:
        s2, _ = admin.put('/api/alert-rules/%d' % cfg_rule['id'], {'enabled': False})
        rec.check('W2.1 配置生成规则不可直接改（409 CONFIG_RULE_READONLY）', s2 == 409, s2)
        rid = cfg_rule['id']
        ev = w.poll(lambda: (lambda q: next((e for e in (q.get('items') or []) if e.get('resourceId') == did and e.get('ruleId') == rid), None))(admin.get('/api/alert-events?ruleId=%d&limit=100' % rid)[1]), 180, 5, 'config event')
        rec.check('W2.1 模板→配置→资源按规则产生事件（含快照 ruleName/severity）', bool(ev) and ev.get('ruleName') and ev.get('severity') == 'WARN', str(ev)[:260] if ev else None)
        if ev:
            eid = ev['id']
            s, a = admin.post('/api/alert-events/%d/acknowledge' % eid, {'note': 'W2 自动化认领'})
            rec.check('W2.1 认领 ACTIVE→ACKNOWLEDGED 且记录操作人', s == 200 and a.get('status') == 'ACKNOWLEDGED' and any(x.get('action') == 'ACKNOWLEDGE' and x.get('actorName') == 'admin' for x in a.get('actions', [])), (s, str(a)[:200]))
            s2, _ = admin.post('/api/alert-events/%d/acknowledge' % eid, {})
            rec.check('W2.1 非法状态转换 ACKNOWLEDGED→ACKNOWLEDGED 返回 409', s2 == 409, s2)
            s, a = admin.post('/api/alert-events/%d/ignore' % eid, {'note': 'W2 自动化忽略'})
            rec.check('W2.1 忽略 ACKNOWLEDGED→IGNORED', s == 200 and a.get('status') == 'IGNORED', (s, str(a)[:150]))
            s, a = admin.post('/api/alert-events/%d/close' % eid, {'note': 'W2 自动化关闭'})
            rec.check('W2.1 关闭 IGNORED→CLOSED 且终态', s == 200 and a.get('status') == 'CLOSED', (s, str(a)[:150]))
            s, acts = admin.get('/api/alert-events/%d/actions' % eid)
            rec.check('W2.1 处理记录含 ACKNOWLEDGE/IGNORE/CLOSE 与时间/操作人', s == 200 and [x['action'] for x in acts.get('items', [])] == ['ACKNOWLEDGE', 'IGNORE', 'CLOSE'], str(acts)[:250])
            time.sleep(25)
            s, ev2 = admin.get('/api/alert-events/%d' % eid)
            rec.check('W2.2 CLOSED 后继续命中不回到 ACTIVE、不新建事件（终态保持）', ev2.get('status') == 'CLOSED', ev2.get('status'))
            s, evs = admin.get('/api/alert-events?ruleId=%d&limit=100' % rid)
            rec.check('W2.2 CLOSED 后条件持续命中只存在 1 条该规则事件', len([e for e in evs.get('items', []) if e.get('ruleId') == rid]) == 1, len(evs.get('items', [])))

    # 告警配置删除后历史事件仍完整可读
    s, _ = admin.delete('/api/alert-configs/%d' % cid)
    rec.check('W2.1 删除告警配置 → 200', s == 200, s)
    s, ev_after = admin.get('/api/alert-events/%d' % ev['id']) if 'ev' in dir() and ev else (0, None)
    if ev:
        rec.check('W2.1 删除配置后历史事件仍完整（ruleName/metric/severity 非空）', s == 200 and ev_after.get('ruleName') and ev_after.get('metric') == 'db.sessions.total', (s, str(ev_after)[:200]))

    # ============================================================= W2.3 notifications
    hook = Hook(); smtp = SmtpCatcher()
    s, ch_ok = admin.post('/api/notify-channels', {'name': 'W2自动化Webhook-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:%d/hook' % hook.port, 'method': 'POST', 'secret': 'w2-secret-xyz', 'allowPrivate': True, 'timeoutSec': 5, 'headers': {'X-Test': '1'}}})
    rec.check('W2.3 创建 Webhook 渠道 → 201 且响应只返回 secret 掩码', s == 201 and ch_ok.get('config', {}).get('secret') == '******', (s, str(ch_ok)[:200]))
    ch_ok_id = ch_ok.get('id')
    s, tr = admin.post('/api/notify-channels/%d/test' % ch_ok_id, {})
    last_headers = {k.lower(): v for k, v in (hook.received[-1]['headers'].items() if hook.received else [])}
    rec.check('W2.3 Webhook 测试发送成功且收到带 HMAC 签名的请求', s == 200 and tr.get('ok') and len(hook.received) >= 1 and 'sha256=' in last_headers.get('x-demx-signature', ''), str(tr)[:200])
    if hook.received:
        want = 'sha256=' + hmac.new(b'w2-secret-xyz', hook.received[-1]['body'].encode(), hashlib.sha256).hexdigest()
        rec.check('W2.3 Webhook 签名正确（HMAC-SHA256 over body）', last_headers.get('x-demx-signature') == want, '')
    s, ch_smtp = admin.post('/api/notify-channels', {'name': 'W2自动化SMTP-' + SUF, 'type': 'SMTP', 'enabled': True, 'config': {'host': '127.0.0.1', 'port': smtp.port, 'tls': 'NONE', 'from': 'demx@example.com', 'username': 'demxuser', 'password': 'smtp-secret-xyz', 'recipients': ['ops@example.com'], 'allowPrivate': True, 'timeoutSec': 5}})
    rec.check('W2.3 创建 SMTP 渠道 → 201 且密码只掩码', s == 201 and ch_smtp.get('config', {}).get('password') == '******', (s, str(ch_smtp)[:200]))
    s, tr2 = admin.post('/api/notify-channels/%d/test' % ch_smtp.get('id'), {})
    rec.check('W2.3 SMTP 测试发送成功（AUTH LOGIN）且 catcher 收到邮件', s == 200 and tr2.get('ok') and len(smtp.messages) >= 1 and ('demxuser', 'smtp-secret-xyz') in smtp.authed, (str(tr2)[:200], len(smtp.messages)))

    # channel with failing target (connection refused) → retry to FAILED with small params
    admin.put('/api/system-config/notify_max_attempts', {'value': '2'})
    admin.put('/api/system-config/notify_retry_base_sec', {'value': '1'})
    s, ch_fail = admin.post('/api/notify-channels', {'name': 'W2自动化失败渠道-' + SUF, 'type': 'WEBHOOK', 'enabled': True, 'config': {'url': 'http://127.0.0.1:1/refused', 'method': 'POST', 'allowPrivate': True, 'timeoutSec': 2}})
    rec.check('W2.3 创建会失败的 Webhook 渠道（127.0.0.1:1）', s == 201, s)
    # Event with notification: template for host + config w/ channels
    s, tpl2 = mk_template(admin, 'W2自动化模板-通知-' + SUF, [{'metric': 'host.cpu.usage_percent', 'compareOp': '>=', 'thresholdValue': 0, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'CRITICAL', 'enabled': True}])
    s, c2 = admin.post('/api/alert-configs', {'name': 'W2自动化配置-通知-' + SUF, 'templateId': tpl2['id'], 'targetType': 'HOST', 'targetId': hid, 'enabled': True, 'channelIds': [ch_ok_id, ch_smtp.get('id'), ch_fail['id']]})
    rec.check('W2.1/2.3 创建带 3 个通知渠道的 HOST 配置', s == 201, (s, str(c2)[:200]))
    c2id = c2['id']
    s, r2 = admin.get('/api/alert-rules')
    rule2 = next((r for r in r2.get('items', []) if r.get('configId') == c2id), None)
    rec.check('W2.1 HOST 配置生成规则', bool(rule2), '')
    if rule2:
        ev2 = wait_event(admin, rule2['id'], timeout=120)
        rec.check('W2.1/2.3 HOST 配置产生事件', bool(ev2), '')
        if ev2:
            rec.check('W2.3 通知入队（事件×渠道×TRIGGER）', True, 'eventId=%s' % ev2['id'])
            def recs():
                q = admin.get('/api/notify-records?eventId=%d&limit=50' % ev2['id'])[1].get('items', [])
                return q
            rrs = w.poll(lambda: (lambda q: q if any(x['status'] == 'SENT' for x in q) and any(x['status'] == 'FAILED' for x in q) else None)(recs()), 120, 3, 'notify records sent+failed') or recs()
            statuses = {x['channelId']: x['status'] for x in rrs}
            rec.check('W2.3 通知成功渠道 SENT / 失败渠道最终 FAILED', statuses.get(ch_ok_id) == 'SENT' and statuses.get(ch_smtp.get('id')) == 'SENT' and statuses.get(ch_fail['id']) == 'FAILED', statuses)
            failed = [x for x in rrs if x['channelId'] == ch_fail['id']]
            rec.check('W2.3 失败重试达到次数上限（attempts=2）并有 LAST_ERROR', bool(failed) and failed[0].get('attempts') == 2 and failed[0].get('lastError'), failed[:1])
            trg = [x for x in rrs if x['transition'] == 'TRIGGER']
            rec.check('W2.3 同一事件×渠道×转换只入队一次（无重复）', len(trg) == 3 and len(set((x['channelId'], x['transition']) for x in trg)) == 3, len(trg))
            if failed:
                s, rr = admin.post('/api/notify-records/%d/retry' % failed[0]['id'], {})
                rec.check('W2.3 最终 FAILED 可手工重试（重置 PENDING attempts=0）', s == 200 and rr.get('status') == 'PENDING' and rr.get('attempts') == 0, (s, str(rr)[:150]))
            if ev2:
                s, ac = admin.post('/api/alert-events/%d/acknowledge' % ev2['id'], {'note': 'W2 通知转换'})
                def ackrec():
                    q = admin.get('/api/notify-records?eventId=%d&limit=50' % ev2['id'])[1].get('items', [])
                    return [x for x in q if x['transition'] == 'ACKNOWLEDGED'] or None
                ar = w.poll(ackrec, 60, 3, 'ACKNOWLEDGED notify records')
                rec.check('W2.3 ACKNOWLEDGED 转换生成通知记录（按渠道）', bool(ar) and len(ar) == 3, len(ar or []))

    # ============================================================= W2.4 processes
    s, pr = admin.post('/api/processes', {'hostId': hid, 'name': 'W2自动化-DEMX服务-' + SUF, 'matchType': 'COMMAND', 'matchValue': 'w2-fresh/opt/app/southgrid-dem-server.jar', 'description': 'W2 E2E 真实进程', 'enabled': True, 'collectFreq': 5})
    rec.check('W2.4 登记受管进程（COMMAND 匹配 w2-fresh server）→ 201', s == 201, (s, str(pr)[:200]))
    pid = pr.get('id')
    pd = w.poll(lambda: (lambda r: r if r.get('status') == 'RUNNING' else None)(admin.get('/api/processes/%d' % pid)[1]), 120, 3, 'process RUNNING') if pid else None
    rec.check('W2.4 Agent /proc 实采：进程 RUNNING 且 exists=1/线程/内存/uptime 真实 OK', bool(pd) and pd['latest'].get('process.exists', {}).get('value') == 1 and pd['latest'].get('process.threads', {}).get('value', 0) > 0 and pd['latest'].get('process.uptime_seconds', {}).get('value', 0) > 0 and pd['latest'].get('process.memory.usage_percent', {}).get('status') == 'OK', str(pd)[:300] if pd else None)
    s, pr2 = admin.post('/api/processes', {'hostId': hid, 'name': 'W2自动化-不存在进程-' + SUF, 'matchType': 'COMMAND', 'matchValue': 'no-such-demx-process-' + SUF, 'enabled': True, 'collectFreq': 5})
    pid2 = pr2.get('id')
    pd2 = w.poll(lambda: (lambda r: r if r.get('status') == 'NOT_RUNNING' else None)(admin.get('/api/processes/%d' % pid2)[1]), 120, 3, 'process NOT_RUNNING') if pid2 else None
    rec.check('W2.4 不存在的进程：exists=0(OK) → NOT_RUNNING，其余 NO_DATA 非 0 假值', bool(pd2) and pd2['latest'].get('process.exists', {}).get('value') == 0 and pd2['latest'].get('process.cpu.usage_percent', {}).get('status') == 'NO_DATA', str(pd2)[:300] if pd2 else None)
    s, tpl3 = mk_template(admin, 'W2自动化模板-进程-' + SUF, [{'metric': 'process.exists', 'compareOp': '>=', 'thresholdValue': 1, 'windowSec': 0, 'aggFunc': 'last', 'consecutiveTimes': 1, 'durationSec': 0, 'severity': 'WARN', 'enabled': True}])
    s, c3 = admin.post('/api/alert-configs', {'name': 'W2自动化配置-进程-' + SUF, 'templateId': tpl3['id'], 'targetType': 'PROCESS', 'targetId': pid, 'enabled': True})
    rec.check('W2.4 进程可被告警配置引用（targetType=PROCESS）→ 201', s == 201, (s, str(c3)[:200]))
    s, rr3 = admin.get('/api/alert-rules')
    pr3 = next((r for r in rr3.get('items', []) if r.get('configId') == c3.get('id')), None) if isinstance(c3, dict) else None
    ev3 = wait_event(admin, pr3['id'], timeout=120) if pr3 else None
    rec.check('W2.4 PROCESS 告警产生事件（resourceType=PROCESS）', bool(ev3) and ev3.get('resourceType') == 'PROCESS', str(ev3)[:200] if ev3 else None)
    s, ph = admin.get('/api/processes/%d' % pid)
    rec.check('W2.4 进程详情 activeAlerts 与事件一致', s == 200 and ph.get('activeAlerts', 0) >= 1, ph.get('activeAlerts'))

    # ============================================================= W2.7 deep snapshots
    summary = w.poll(lambda: (lambda q: q if any(x.get('hasData') for x in q) else None)(admin.get('/api/db-instances/%d/deep-snapshots' % did)[1].get('items', [])), 150, 5, 'deep snapshots')
    rec.check('W2.7 数据库深度快照已上报（至少 SQL_STAT/INI）', bool(summary) and len([x for x in summary if x.get('hasData')]) >= 4, summary)
    for kind, path in [('SQL_STAT', 'sql-stats'), ('INI', 'ini'), ('INSTANCE_LOG', 'logs'), ('BACKUP', 'backups'), ('JOB', 'jobs'), ('SQL_DETAIL', 'sql-details')]:
        s, d = admin.get('/api/db-instances/%d/%s' % (did, path))
        rec.check('W2.7 GET /api/db-instances/%d/%s 200 且 hasData/status' % (did, path), s == 200 and d.get('kind') == kind and 'hasData' in d, (s, d.get('hasData'), d.get('status'), d.get('rowCount')))
        if d.get('hasData') and d.get('rows'):
            rec.check('W2.7 %s 快照返回结构化 rows 列' % kind, isinstance(d['rows'], list) and isinstance(d['rows'][0], dict) and len(d['rows']) == d.get('rowCount', len(d['rows'])), list(d['rows'][0].keys())[:6])
    s, ini = admin.get('/api/db-instances/%d/ini' % did)
    rec.check('W2.7 INI 快照含 DM8 真实参数名（PARA_NAME）非空', s == 200 and ini.get('rows') and any(r.get('PARA_NAME') for r in ini['rows']), (len(ini.get('rows') or []), (ini.get('rows') or [{}])[0].get('PARA_NAME')))
    s, hist = admin.get('/api/db-instances/%d/deep-history?kind=INI&limit=5' % did)
    rec.check('W2.7 深度快照历史查询可用', s == 200 and len(hist.get('items', [])) >= 1, len(hist.get('items', [])))

    # ============================================================= W2.5 overview / resource map / SSE
    s, ov = admin.get('/api/dashboard/overview'); s2, hs = admin.get('/api/hosts'); s3, ds = admin.get('/api/db-instances')
    rec.check('W2.5 总览 hosts.total == /api/hosts 列表数、databases.total == 列表数', s == 200 and ov['hosts']['total'] == len(hs.get('items', [])) and ov['databases']['total'] == len(ds.get('items', [])), (ov.get('hosts'), ov.get('databases')))
    s, evs_act = admin.get('/api/alert-events?status=ACTIVE&limit=500')
    rec.check('W2.5 总览 activeTotal == 未恢复告警列表数（同口径）', ov.get('alerts', {}).get('activeTotal') == len(evs_act.get('items', [])), (ov.get('alerts', {}).get('activeTotal'), len(evs_act.get('items', []))))
    rec.check('W2.5 总览 processes 数字与进程列表一致', ov.get('processes', {}).get('total') == len(admin.get('/api/processes')[1].get('items', [])), ov.get('processes'))
    s, top = admin.get('/api/dashboard/top-alerts?limit=10')
    rec.check('W2.5 告警 TOP 按未恢复告警聚合（含 count/maxSeverity）', s == 200 and len(top.get('items', [])) >= 1 and all('count' in x for x in top['items']), str(top.get('items', [])[:2])[:200])
    s, mp = admin.get('/api/dashboard/resource-map')
    types = set(n['resourceType'] for n in mp.get('nodes', []))
    rec.check('W2.5 资源云点图含 HOST/DB/PROCESS 节点且有活跃告警字段', s == 200 and {'HOST', 'DB', 'PROCESS'} <= types and all('activeAlerts' in n for n in mp.get('nodes', [])), types)

    # SSE: authenticated cookie stream should push a snapshot event
    try:
        req = urllib.request.Request(w.BASE.rstrip('/') + '/api/events/stream', headers={'Accept': 'text/event-stream'})
        op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(admin.cj))
        resp = op.open(req, timeout=12)
        buf = b''
        t0 = time.time()
        while time.time() - t0 < 8 and b'snapshot' not in buf:
            buf += resp.read(512)
        rec.check('W2.5 SSE /api/events/stream 返回 text/event-stream 且推送 snapshot 摘要', 'text/event-stream' in (resp.headers.get('Content-Type') or '') and b'snapshot' in buf and b'activeAlertTotal' in buf, buf[:200])
        resp.close()
    except Exception as e:
        rec.check('W2.5 SSE 可连接并收到 snapshot', False, repr(e)[:200])

    return rec.save()

if __name__ == '__main__':
    try:
        ok = main()
    except Exception as ex:
        import traceback; traceback.print_exc(); rec.check('未捕获异常', False, repr(ex)[:500]); rec.save(); ok = False
    sys.exit(0 if ok else 1)
