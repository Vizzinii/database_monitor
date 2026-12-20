# -*- coding: utf-8 -*-
'''W4.2 远程执行引擎 E2E（在 W4 fresh 实例本机执行，18087）：脚本增强参数/超时/取消/审计/进程控制关闭负例。'''
import datetime, hashlib, http.cookiejar, json, os, sys, time, urllib.error, urllib.parse, urllib.request
BASE = os.environ.get('DEMX_W4_BASE', 'http://127.0.0.1:18087').rstrip('/')
ROOT = os.environ.get('DEMX_W4_ROOT', '/home/demxdev/w4-fresh')
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_exec_e2e_result.json'
HOST_ID = 1050
RESULTS = []
def check(name, cond, detail=''):
    RESULTS.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:600]})
    print(('PASS ' if cond else 'FAIL ') + name + ((' :: ' + str(detail)[:260]) if detail and not cond else ''))
def secret(n):
    return open(os.path.join(ROOT, 'secrets', n), encoding='ascii').read().strip()
class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar(); self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj)); self.csrf = None
        p = urllib.parse.urlparse(BASE); self.origin = '%s://%s:%s' % (p.scheme, p.hostname, p.port or 80)
    def req(self, path, method='GET', body=None, timeout=60):
        data = None; h = {}
        if body is not None: data = json.dumps(body).encode(); h['Content-Type'] = 'application/json'
        if method not in ('GET', 'HEAD', 'OPTIONS') and self.csrf: h.setdefault('X-CSRF-Token', self.csrf); h.setdefault('Origin', self.origin)
        try:
            x = self.opener.open(urllib.request.Request(BASE + path, data=data, headers=h, method=method), timeout=timeout)
            st = x.status; b = x.read()
        except urllib.error.HTTPError as e:
            st = e.code; b = e.read()
        try: j = json.loads(b.decode() or '{}')
        except Exception: j = b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): self.csrf = j['csrfToken']
        return st, j
    def get(self, p, **kw): return self.req(p, 'GET', **kw)
    def post(self, p, b=None, **kw): return self.req(p, 'POST', b, **kw)
    def put(self, p, b=None, **kw): return self.req(p, 'PUT', b, **kw)

def sha(s): return hashlib.sha256(s.encode('utf-8')).hexdigest()

def wait_cmd(api, cid, timeout=90, until=('SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED', 'EXPIRED')):
    t0 = time.time(); last = None
    while time.time() - t0 < timeout:
        s, c = api.get('/api/commands/%s' % cid); last = c
        if isinstance(c, dict) and c.get('status') in until: return c
        time.sleep(1.5)
    return last

def main():
    api = Api()
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': secret('admin.pass')})
    check('login admin', s == 200 and r.get('authenticated') is True, s)
    s, h = api.get('/api/hosts'); items = h.get('items', []) if isinstance(h, dict) else h
    ids = [x['id'] for x in items if x.get('id')]; print('hosts', ids)
    host = HOST_ID if HOST_ID in ids else (ids[0] if ids else None)
    if host is None: check('host exists', False, items); finish(); return
    s, me = api.get('/api/auth/me');
    # enable script switch on platform
    s, cfg = api.put('/api/system-config/agent_script_enabled', {'value': '1'}); check('enable agent_script_enabled', s == 200, (s, cfg))

    script = 'printf "arg1=%s\\n" "$1"; printf "errline\\n" >&2; pwd; echo EXIT_OK'
    params = {'script': script, 'sha256': sha(script), 'interpreter': 'sh', 'label': 'w4-e2e', 'args': ['hello w4'], 'cwd': '/home/demxdev/w4-fresh/agent/data', 'outputLimit': 2000}
    s, c = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': params, 'timeoutSec': 30, 'expiresInSec': 120})
    print('create', s, c.get('code'), c.get('status'))
    check('create enhanced script.run 201', s == 201 and c.get('status') == 'PENDING', (s, c))
    if s == 201:
        done = wait_cmd(api, c['id'], 90)
        check('script.run with args/cwd SUCCEEDED', done.get('status') == 'SUCCEEDED', {k: done.get(k) for k in ('status', 'resultCode', 'resultMessage', 'resultJson')})
        rj = done.get('resultJson') or {}
        out = (rj.get('output') or '') if isinstance(rj, dict) else ''
        check('script args passed as argv ($1 = hello w4)', 'arg1=hello w4' in out, out[:300])
        check('script stdout/stderr separated and exitCode 0', 'errline' in (rj.get('stderr') or '') and rj.get('exitCode') == 0, rj)
        check('script cwd honored', '/home/demxdev/w4-fresh/agent/data' in out, out[:300])
        check('leaseRenewals/cancelAckAt view fields present', 'leaseRenewals' in done and 'cancelAckAt' in done, list(done)[:30])

    # invalid sha -> 400
    s, bad = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': dict(params, sha256='0' * 64), 'timeoutSec': 30, 'expiresInSec': 120})
    check('script.run bad sha256 rejected 400', s == 400, (s, bad.get('code')))
    s, bad = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': dict(params, args=[1, 2]), 'timeoutSec': 30, 'expiresInSec': 120})
    check('script.run non-string args rejected 400', s == 400, (s, bad.get('code')))
    s, bad = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': dict(params, env={'HOME': '/evil'}), 'timeoutSec': 30, 'expiresInSec': 120})
    check('script.run env key whitelist rejects HOME', s == 400, (s, bad.get('code')))

    # cwd outside roots -> agent must refuse execution
    p2 = {'script': script, 'sha256': sha(script), 'interpreter': 'sh', 'args': ['x'], 'cwd': '/etc', 'label': 'w4-e2e-cwd'}; p2.pop('outputLimit', None)
    s, c2 = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': p2, 'timeoutSec': 15, 'expiresInSec': 120})
    if s == 201:
        d2 = wait_cmd(api, c2['id'], 60)
        check('cwd outside allowed roots is refused by Agent (not executed)', d2.get('status') == 'FAILED', {k: d2.get(k) for k in ('status', 'resultCode', 'resultMessage')})
    else:
        check('cwd outside allowed roots rejected by platform', s == 400, (s, c2.get('code')))

    # timeout
    st = 'echo begin; sleep 20; echo never'
    s, ct = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': {'script': st, 'sha256': sha(st), 'interpreter': 'sh'}, 'timeoutSec': 2, 'expiresInSec': 60})
    if s == 201:
        dt_out = wait_cmd(api, ct['id'], 60)
        check('script.run timeout declared TIMEOUT within limits', dt_out.get('status') == 'TIMEOUT', {k: dt_out.get(k) for k in ('status', 'resultCode', 'resultMessage')})
    else: check('timeout command create', False, (s, ct))

    # cancel a long running command after RUNNING
    sc = 'echo start; sleep 40; echo finished'
    s, cc = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': {'script': sc, 'sha256': sha(sc), 'interpreter': 'sh'}, 'timeoutSec': 60, 'expiresInSec': 180})
    if s == 201:
        t0 = time.time(); cur = None
        while time.time() - t0 < 25:
            s2, cur = api.get('/api/commands/%s' % cc['id'])
            if cur.get('status') in ('CLAIMED', 'RUNNING'): break
            time.sleep(0.5)
        check('long command is claimed by Agent (CLAIMED/RUNNING)', cur.get('status') in ('CLAIMED', 'RUNNING'), cur.get('status'))
        s3, cx = api.post('/api/commands/%s/cancel' % cc['id'])
        check('cancel running command 200 CANCELLED', s3 == 200 and cx.get('status') == 'CANCELLED', (s3, cx.get('status')))
        time.sleep(8)
        s4, after = api.get('/api/commands/%s' % cc['id'])
        check('cancelled command stays CANCELLED (no overwrite by late agent result)', after.get('status') == 'CANCELLED', after.get('status'))
        check('cancel ack visible after agent polls cancellation', after.get('cancelAckAt') is not None, after.get('cancelAckAt'))
    else: check('cancel command create', False, (s, cc))

    # process control is disabled by default => 400 PROCESS_CONTROL_DISABLED-like
    s, pc = api.post('/api/hosts/%s/commands' % host, {'type': 'process.start', 'params': {'service': 'crond'}, 'timeoutSec': 20, 'expiresInSec': 60})
    check('process.start blocked while platform switch disabled', s == 400, (s, pc.get('code'), pc.get('message')))

    # restore script switch to default 0 (do not leave enabled)
    s, cfg = api.put('/api/system-config/agent_script_enabled', {'value': '0'}); check('restore agent_script_enabled=0', s == 200, s)
    # audit trail
    s, au = api.get('/api/audit-logs?action=command.result&size=20')
    au = au.get('items', []) if isinstance(au, dict) else []
    check('audit contains command.result entries', s == 200 and len(au) >= 1, len(au))
    s, au2 = api.get('/api/audit-logs?action=command.cancel&size=10')
    check('audit contains command.cancel entry', s == 200 and isinstance(au2, dict) and au2.get('total', 0) >= 1, au2.get('total') if isinstance(au2, dict) else au2)
    finish()

def finish():
    passed = sum(1 for x in RESULTS if x['pass'])
    out = {'suite': 'w4_exec_e2e', 'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'passed': passed, 'total': len(RESULTS), 'results': RESULTS}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('%d/%d PASS' % (passed, len(RESULTS)))
    sys.exit(0 if passed == len(RESULTS) else 1)
if __name__ == '__main__': main()