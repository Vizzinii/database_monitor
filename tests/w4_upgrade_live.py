# -*- coding: utf-8 -*-
'''W4.3 Agent 升级现场验证（在部署机本机执行）：上传新版 Agent 离线包 → 创建升级任务 → Agent 主动领取/下载/校验/替换/健康检查 → 结果可见。
用法: python3 tests/w4_upgrade_live.py <result.json> <hostId>
环境: DEMX_W4_BASE(默认 http://127.0.0.1:18087) DEMX_W4_ROOT(默认 /home/demxdev/w4-fresh) DEMX_W4_PKG (可选：包路径，默认 build/w4-upgrade-agent.tar.gz)'''
import hashlib, json, os, sys, time, urllib.request, urllib.error, http.cookiejar, uuid

BASE = os.environ.get('DEMX_W4_BASE', 'http://127.0.0.1:18087').rstrip('/')
ROOT = os.environ.get('DEMX_W4_ROOT', '/home/demxdev/w4-fresh')
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), '..'))
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_upgrade_live_result.json'
HOST_ID = int(sys.argv[2]) if len(sys.argv) > 2 else None
RESULTS = []

def check(name, cond, detail=''):
    RESULTS.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:500]})
    print(('PASS ' if cond else 'FAIL ') + name + ((' :: ' + str(detail)[:200]) if detail and not cond else ''))

def secret(name):
    return open(os.path.join(ROOT, 'secrets', name), encoding='ascii').read().strip()

class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))
        self.csrf = None
        p = urllib.parse.urlparse(BASE)
        self.origin = '%s://%s:%s' % (p.scheme, p.hostname, p.port or 80)
    def req(self, path, method='GET', body=None, raw=False, headers=None, timeout=60):
        data = None; h = dict(headers or {})
        if body is not None:
            if isinstance(body, (bytes, bytearray)): data = body
            else: data = json.dumps(body).encode('utf-8'); h['Content-Type'] = 'application/json'
        if method not in ('GET', 'HEAD', 'OPTIONS') and self.csrf:
            h.setdefault('X-CSRF-Token', self.csrf); h.setdefault('Origin', self.origin)
        r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
        try:
            x = self.opener.open(r, timeout=timeout); st = x.status; b = x.read(); hd = dict(x.headers)
        except urllib.error.HTTPError as e:
            st = e.code; b = e.read(); hd = dict(e.headers)
        if raw: return st, b, hd
        try: j = json.loads(b.decode('utf-8', 'replace')) if b else {}
        except Exception: j = b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): self.csrf = j['csrfToken']
        return st, j
    def get(self, p, **kw): return self.req(p, 'GET', **kw)
    def post(self, p, body=None, **kw): return self.req(p, 'POST', body, **kw)

import urllib.parse

def build_package(target_version):
    '''从当前部署的 Agent 制作一个版本标签为 target_version 的新离线包（测试夹具）。'''
    import tarfile
    src = os.path.join(ROOT, 'agent')
    out = os.environ.get('DEMX_W4_PKG') or os.path.join(REPO, 'build', 'w4-upgrade-agent.tar.gz')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    names = ['demx-agent.jar', 'bin/start.sh', 'bin/stop.sh', 'bin/status.sh', 'bin/upgrade-helper.sh', 'conf/agent.properties.template', 'THIRD_PARTY_NOTICES.txt']
    with tarfile.open(out, 'w:gz') as tf:
        for n in names:
            p = os.path.join(src, n)
            if os.path.exists(p): tf.add(p, arcname=n)
        for n in os.listdir(os.path.join(src, 'lib')):
            tf.add(os.path.join(src, 'lib', n), arcname='lib/' + n)
    return out

def upload_package(api, path, name, version):
    boundary = '----demxw4' + uuid.uuid4().hex
    fname = os.path.basename(path)
    data = open(path, 'rb').read()
    body = bytearray()
    for k, v in [('name', name), ('version', version), ('platform', 'LINUX'), ('arch', 'X86_64'), ('description', 'W4.3 upgrade drill fixture')]:
        body += ('--%s\r\nContent-Disposition: form-data; name="%s"\r\n\r\n%s\r\n' % (boundary, k, v)).encode()
    body += ('--%s\r\nContent-Disposition: form-data; name="file"; filename="%s"\r\nContent-Type: application/gzip\r\n\r\n' % (boundary, fname)).encode()
    body += data + ('\r\n--%s--\r\n' % boundary).encode()
    return api.req('/api/resource-packages', 'POST', bytes(body), headers={'Content-Type': 'multipart/form-data; boundary=' + boundary})

def main():
    api = Api()
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': secret('admin.pass')})
    check('login admin', s == 200 and r.get('authenticated') is True, (s, r))
    host = HOST_ID
    if host is None:
        s, hs = api.get('/api/hosts'); arr = hs.get('items', []) if isinstance(hs, dict) else hs
        host = arr[0]['id'] if arr else None
    check('host exists', bool(host), host)
    s, before = api.get('/api/upgrades?hostId=%s&size=10' % host)
    tag = str(int(time.time()))
    ver = os.environ.get('DEMX_W4_UPGRADE_VERSION', '0.2.1')
    pkg = build_package(ver)
    sha = hashlib.sha256(open(pkg, 'rb').read()).hexdigest()
    s, uploaded = upload_package(api, pkg, 'demx-agent', ver)
    check('upload upgrade package', s in (200, 201) and uploaded.get('sha256') == sha, (s, uploaded if s not in (200, 201) else {'id': uploaded.get('id'), 'version': uploaded.get('version')}))
    if s not in (200, 201):
        return finish()
    pid = uploaded.get('id')
    s, up = api.post('/api/hosts/%s/upgrade' % host, {'packageId': pid, 'expiresInSec': 600})
    check('create upgrade 201', s == 201 and up.get('status') == 'PENDING', (s, up))
    if s != 201:
        return finish()
    uid = up.get('upgradeId')
    final = None; t0 = time.time()
    while time.time() - t0 < 150:
        s, cur = api.get('/api/upgrades/%s' % uid)
        if isinstance(cur, dict) and cur.get('status') in ('SUCCEEDED', 'FAILED', 'ROLLED_BACK', 'EXPIRED'):
            final = cur; break
        time.sleep(2)
    check('upgrade reached SUCCEEDED', final is not None and final.get('status') == 'SUCCEEDED', cur)
    # 新版本由下一次心跳上报；版本字段在 /api/agents（/api/hosts 不返回 version）。
    seen_version = None; waited_until = time.time() + 60
    while time.time() < waited_until:
        s, agents = api.get('/api/agents')
        arr = agents.get('items', []) if isinstance(agents, dict) else agents
        mine = [x for x in arr if x.get('hostId') == host] if isinstance(arr, list) else []
        if mine:
            seen_version = mine[0].get('version')
            if seen_version == ver:
                break
        time.sleep(2)
    s, agents = api.get('/api/agents')
    arr = agents.get('items', []) if isinstance(agents, dict) else agents
    h = [x for x in arr if x.get('hostId') == host] if isinstance(arr, list) else h
    check('agent api lists upgraded agent', bool(h), '')
    check('agent version reported after upgrade heartbeat', seen_version == ver, {'seen': seen_version, 'want': ver})
    s, audits = api.get('/api/audit-logs?action=agent.upgrade.result&size=10')
    check('upgrade audit recorded', s == 200 and isinstance(audits, dict) and audits.get('total', 0) >= 1, audits if s != 200 else {'total': audits.get('total')})
    s, again = api.get('/api/upgrades/%s' % uid)
    check('upgrade readable', s == 200 and again.get('targetVersion') == ver, s)
    finish()

def finish():
    passed = sum(1 for x in RESULTS if x['pass'])
    out = {'suite': 'w4_upgrade_live', 'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'passed': passed, 'total': len(RESULTS), 'results': RESULTS}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('%d/%d PASS' % (passed, len(RESULTS)))
    sys.exit(0 if passed == len(RESULTS) else 1)

if __name__ == '__main__':
    main()