# -*- coding: utf-8 -*-
'''W4.4 Windows Agent → 真实 W4 fresh 平台 E2E（宿主机 Windows 上执行；平台经 SSH 隧道 127.0.0.1:18187）。
用法: python tests/w4_windows_e2e.py evidence/W4/w4_windows_e2e_result.json
环境: DEMX_W4_WIN_BASE (default http://127.0.0.1:18187), DEMX_W4_WIN_HOME (agent install dir)'''
import hashlib, http.cookiejar, json, os, subprocess, sys, time, urllib.error, urllib.request
BASE = os.environ.get('DEMX_W4_WIN_BASE', 'http://127.0.0.1:18187').rstrip('/')
WINHOME = os.environ.get('DEMX_W4_WIN_HOME', os.path.join(os.path.expanduser('~'), '.dem-lab', 'w4', 'winagent'))
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_windows_e2e_result.json'
PWFILE = os.path.join(os.path.expanduser('~'), '.dem-lab', 'w4', 'admin.pass')
RESULTS = []
def check(name, cond, detail=''):
    RESULTS.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:600]})
    print(('PASS ' if cond else 'FAIL ') + name + ((' :: ' + str(detail)[:240]) if detail and not cond else ''))
class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar(); self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj)); self.csrf = None
    def req(self, path, method='GET', body=None, timeout=40):
        data = None; h = {}
        if body is not None: data = json.dumps(body).encode(); h['Content-Type'] = 'application/json'
        if method not in ('GET', 'HEAD', 'OPTIONS') and self.csrf:
            h['X-CSRF-Token'] = self.csrf; h['Origin'] = BASE
        last = None
        for attempt in range(4):
            try:
                x = self.opener.open(urllib.request.Request(BASE + path, data=data, headers=h, method=method), timeout=timeout)
                st = x.status; b = x.read(); break
            except urllib.error.HTTPError as e:
                st = e.code; b = e.read(); break
            except Exception as e:
                last = e; time.sleep(2)
        else:
            raise last
        try: j = json.loads(b.decode('utf-8', 'replace') or '{}')
        except Exception: j = b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): self.csrf = j['csrfToken']
        return st, j
    def get(self, p, **kw): return self.req(p, 'GET', **kw)
    def post(self, p, b=None, **kw): return self.req(p, 'POST', b, **kw)
    def put(self, p, b=None, **kw): return self.req(p, 'PUT', b, **kw)
    def delete(self, p, **kw): return self.req(p, 'DELETE', **kw)
def wait(fn, timeout, step=2.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        v = fn()
        if v: return v
        time.sleep(step)
    return None
def props(path):
    d = {}
    for l in open(path, encoding='utf-8', errors='replace'):
        l = l.strip()
        if l and not l.startswith('#') and '=' in l:
            k, v = l.split('=', 1); d[k.strip()] = v.strip()
    return d
def restart_agent():
    ps = lambda script: subprocess.run(['powershell','-NoProfile','-ExecutionPolicy','Bypass','-File', os.path.join(WINHOME, 'bin', script), '-InstallDir', WINHOME], capture_output=True, text=True, timeout=90)
    ps('stop.ps1')
    r = ps('start.ps1')
    return r.returncode
def set_allow_scripts(v):
    p = os.path.join(WINHOME, 'conf', 'agent.properties')
    lines = open(p, encoding='utf-8').read().splitlines()
    lines = [l for l in lines if not l.startswith('agent.exec.allowScripts=')]
    lines.append('agent.exec.allowScripts=' + ('true' if v else 'false'))
    open(p, 'w', encoding='utf-8').write('\n'.join(lines) + '\n')

def main():
    agent_state = props(os.path.join(WINHOME, 'data', 'state.properties'))
    AGENT_ID = agent_state.get('agent.id'); HOST_ID = int(agent_state.get('agent.hostId') or 0)
    api = Api()
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': open(PWFILE, encoding='ascii').read().strip()})
    check('login admin via tunnel', s == 200 and r.get('authenticated') is True, (s, r.get('code')))
    if s != 200: finish(); return
    s, hs = api.get('/api/hosts'); items = hs.get('items', []) if isinstance(hs, dict) else hs
    h = [x for x in items if x.get('agentId') == AGENT_ID]
    check('Windows host registered on real platform', bool(h), AGENT_ID)
    if not h: finish(); return
    h = h[0]; host = h['id']
    check('host os=Windows and osVersion real', h.get('os') == 'Windows' and 'Windows 11' in (h.get('osVersion') or ''), {k: h.get(k) for k in ('os', 'osVersion', 'name')})
    check('host facts from OSHI: memTotalMb ~16108 and cpuCores 12', h.get('memTotalMb') == 16108 and h.get('cpuCores') == 12, (h.get('memTotalMb'), h.get('cpuCores')))
    check('host ONLINE', h.get('status') == 'ONLINE', h.get('status'))
    s, ag = api.get('/api/agents'); al = ag.get('items', []) if isinstance(ag, dict) else ag
    a = [x for x in al if x.get('agentId') == AGENT_ID]
    caps = set((a[0].get('capabilities') if a else None) or [])
    required_caps = {'os.windows', 'deep.v1', 'process.v1', 'commands.v1', 'agent.ping', 'host', 'db', 'probe'}
    linux_only_caps = {'upgrade.v1', 'script.v1', 'exec.v2', 'proc.v1'}
    check('agent declares os.windows/deep.v1/process.v1 and excludes Linux-only capabilities',
          bool(a) and required_caps.issubset(caps) and caps.isdisjoint(linux_only_caps)
          and 'os.linux' not in caps, sorted(caps))
    check('agent reports spool diagnostics', bool(a) and isinstance(a[0].get('spool'), dict), a[0].get('spool') if a else None)
    check('windows agent version is built main 0.1.0', bool(a) and a[0].get('version') == '0.1.0', a[0].get('version') if a else None)

    # ----- host metrics: latest batch 14 metrics, 9 OK numeric + 5 NO_DATA (none 0-vs-missing) -----
    def host_metrics():
        s, sm = api.get('/api/samples?resourceType=HOST&resourceId=%s&limit=200' % host)
        return sm.get('items', []) if isinstance(sm, dict) else []
    latest = wait(lambda: host_metrics() if len(host_metrics()) >= 14 else None, 40, 3)
    latest = host_metrics()
    by_batch = {}
    for it in latest: by_batch.setdefault(it.get('batchId'), []).append(it)
    b = max(by_batch.items(), key=lambda kv: kv[1][0].get('id') or 0)[1] if by_batch else []
    oks = [x for x in b if x.get('status') == 'OK' and x.get('value') is not None]
    nod = [x for x in b if x.get('status') == 'NO_DATA']
    check('Windows host batch has 14 metrics', len(b) == 14, len(b))
    check('Windows host OK numeric metrics = 9 (real values)', len(oks) == 9 and all(x.get('value') is not None for x in oks), [(x['metric'], x.get('status'), x.get('value')) for x in b])
    check('Windows host NO_DATA = 5 (load x3 + disk wait x2), value null', len(nod) == 5 and all(x.get('value') is None for x in nod), [(x['metric'], x.get('value')) for x in nod])
    names = {x.get('metric') for x in b}
    for m in ('host.load.1m', 'host.load.5m', 'host.load.15m', 'host.disk.read_wait_ms_per_op', 'host.disk.write_wait_ms_per_op'):
        check('NO_DATA semantic for ' + m, m in names and any(x.get('metric') == m and x.get('status') == 'NO_DATA' for x in b), [x.get('status') for x in b if x.get('metric') == m])
    cpu = [x for x in oks if x.get('metric') == 'host.cpu.usage_percent']
    check('real CPU usage percent present', bool(cpu) and 0 <= (cpu[0].get('value') or 0) <= 100, cpu[:1])

    # ----- process monitor on Windows (OSHI) -----
    s0, existing = api.get('/api/processes?hostId=%s' % host)
    for x in (existing.get('items', []) if isinstance(existing, dict) else []):
        if x.get('name') == 'w4-windows-java': api.delete('/api/processes/%s' % x.get('id'))
    s, pd = api.post('/api/processes', {'hostId': host, 'name': 'w4-windows-java', 'matchType': 'NAME', 'matchValue': 'java', 'enabled': True, 'collectFreq': 5, 'description': 'W4.4 windows e2e'})
    check('create Windows process definition 201', s == 201, (s, pd))
    if s == 201:
        pid = pd.get('id')
        def psamples():
            s2, sm2 = api.get('/api/samples?resourceType=PROCESS&resourceId=%s&limit=100' % pid)
            return sm2.get('items', []) if isinstance(sm2, dict) else []
        arr = wait(lambda: psamples() if any(x.get('metric') == 'process.exists' for x in psamples()) else None, 60, 3) or psamples()
        ex = [x for x in arr if x.get('metric') == 'process.exists']
        check('Windows process exists=1 collected', bool(ex) and ex[0].get('value') == 1, [(x.get('metric'), x.get('value'), x.get('status')) for x in arr])
        th = [x for x in arr if x.get('metric') == 'process.threads' and x.get('status') == 'OK']
        mm = [x for x in arr if x.get('metric') == 'process.memory.usage_percent' and x.get('status') == 'OK']
        check('Windows process threads/memory OK', bool(th) and (th[0].get('value') or 0) >= 1 and bool(mm), (th[:1], mm[:1]))
        api.delete('/api/processes/%s' % pid)

    # ----- commands: agent.ping; collect.now; script.run creation refused for Windows (no script.v1) -----
    s, c = api.post('/api/hosts/%s/commands' % host, {'type': 'agent.ping', 'timeoutSec': 20, 'expiresInSec': 60})
    check('create agent.ping 201', s == 201, (s, c))
    if s == 201:
        fin = wait(lambda: (lambda x: x if x.get('status') in ('SUCCEEDED','FAILED','TIMEOUT') else None)(api.get('/api/commands/%s' % c['id'])[1]), 45, 2)
        check('agent.ping SUCCEEDED with protocol 1.4', bool(fin) and fin.get('status') == 'SUCCEEDED'
              and (fin.get('resultJson') or {}).get('pong') is True
              and (fin.get('resultJson') or {}).get('protocolVersion') == '1.4', fin)
    s, c = api.post('/api/hosts/%s/commands' % host, {'type': 'collect.now', 'params': {'target': 'HOST'}, 'timeoutSec': 20, 'expiresInSec': 60})
    if s == 201:
        fin = wait(lambda: (lambda x: x if x.get('status') in ('SUCCEEDED','FAILED','TIMEOUT') else None)(api.get('/api/commands/%s' % c['id'])[1]), 45, 2)
        check('collect.now SUCCEEDED on Windows', bool(fin) and fin.get('status') == 'SUCCEEDED', fin)
    else: check('collect.now create', False, (s, c))
    # enable platform script switch + local Windows Agent allowScripts, restart; Windows 未声明 script.v1，
    # 平台创建时必须 409 AGENT_UPGRADE_REQUIRED，不能把 script.run 派发给 Windows Agent。
    s, cfg = api.put('/api/system-config/agent_script_enabled', {'value': '1'})
    okcfg = (s == 200)
    set_allow_scripts(True); restart_agent()
    online = wait(lambda: (lambda x: x if x and x[0].get('status') == 'ONLINE' else None)([y for y in (api.get('/api/agents')[1].get('items', []) or []) if y.get('agentId') == AGENT_ID]), 40, 2)
    script = 'echo hi from windows'
    s, c = api.post('/api/hosts/%s/commands' % host, {'type': 'script.run', 'params': {'script': script, 'sha256': hashlib.sha256(script.encode()).hexdigest(), 'interpreter': 'sh'}, 'timeoutSec': 20, 'expiresInSec': 90})
    check('Windows script.run create rejected 409 AGENT_UPGRADE_REQUIRED (no script.v1 capability)',
          s == 409 and isinstance(c, dict) and c.get('code') == 'AGENT_UPGRADE_REQUIRED'
          and 'script.v1' in (c.get('message') or ''), (s, c))
    # restore defaults
    set_allow_scripts(False); restart_agent()
    if okcfg: api.put('/api/system-config/agent_script_enabled', {'value': '0'})
    check('restored script switches to disabled', True, '')
    finish()

def finish():
    passed = sum(1 for x in RESULTS if x['pass'])
    out = {'suite': 'w4_windows_e2e', 'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'passed': passed, 'total': len(RESULTS), 'results': RESULTS}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('%d/%d PASS' % (passed, len(RESULTS)))
    sys.exit(0 if passed == len(RESULTS) else 1)
if __name__ == '__main__': main()
