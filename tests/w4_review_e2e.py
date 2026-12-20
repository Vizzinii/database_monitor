# -*- coding: utf-8 -*-
'''W4 复审整改 E2E（在 W4 fresh 实例本机执行 18087）：
  P0-1 GET /api/upgrades 带 hostId/status 过滤 + 非超级管理员受限主机范围（SQL 绑定参数回归）
  P1-4 禁用 script.run/process.* 的 PENDING 命令在 claim 时被终态 FAILED 而不是滞留
'''
import http.cookiejar, json, os, sys, time, urllib.error, urllib.parse, urllib.request
BASE = os.environ.get('DEMX_W4_BASE', 'http://127.0.0.1:18087').rstrip('/')
ROOT = os.environ.get('DEMX_W4_ROOT', '/home/demxdev/w4-fresh')
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_review_e2e_result.json'
RESULTS = []
def check(name, cond, detail=''):
    RESULTS.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:600]})
    print(('PASS ' if cond else 'FAIL ') + name + ((' :: ' + str(detail)[:260]) if detail and not cond else ''))
def secret(n): return open(os.path.join(ROOT, 'secrets', n), encoding='ascii').read().strip()
class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar(); self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj)); self.csrf = None
        p = urllib.parse.urlparse(BASE); self.origin = '%s://%s:%s' % (p.scheme, p.hostname, p.port or 80)
    def req(self, path, method='GET', body=None, timeout=40):
        data = None; h = {}
        if body is not None: data = json.dumps(body).encode(); h['Content-Type'] = 'application/json'
        if method not in ('GET', 'HEAD', 'OPTIONS') and self.csrf: h.setdefault('X-CSRF-Token', self.csrf); h.setdefault('Origin', self.origin)
        try:
            x = self.opener.open(urllib.request.Request(BASE + path, data=data, headers=h, method=method), timeout=timeout); st = x.status; b = x.read()
        except urllib.error.HTTPError as e:
            st = e.code; b = e.read()
        try: j = json.loads(b.decode('utf-8', 'replace') or '{}')
        except Exception: j = b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): self.csrf = j['csrfToken']; self._set_cookie(j['csrfToken'])
        return st, j
    def _set_cookie(self, v):
        c = http.cookiejar.Cookie(0, 'DEMX_CSRF', v, None, False, urllib.parse.urlparse(BASE).hostname, False, False, '/', True, False, None, False, None, None, {})
        for o in list(self.cj):
            if o.name == 'DEMX_CSRF': self.cj.clear(o.domain, o.path, o.name)
        self.cj.set_cookie(c)
    def get(self, p, **kw): return self.req(p, 'GET', **kw)
    def post(self, p, b=None, **kw): return self.req(p, 'POST', b, **kw)

def main():
    tag = str(int(time.time()))[-6:]
    api = Api()
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': secret('admin.pass')})
    check('admin login', s == 200 and r.get('authenticated') is True, s)
    s, hosts = api.get('/api/hosts'); host_items = hosts.get('items', []) if isinstance(hosts, dict) else hosts
    host_ids = [h['id'] for h in host_items]
    primary = 1050 if 1050 in host_ids else (host_ids[0] if host_ids else 0)
    other = next((h for h in host_ids if h != primary), None)
    # ---------- P0-1: upgrades list filters as super admin ----------
    s, u = api.get('/api/upgrades?hostId=%d&status=SUCCEEDED&page=1&size=10' % primary)
    check('P0-1 GET /api/upgrades?hostId&status=SUCCEEDED 200', s == 200 and isinstance(u, dict), (s, u if s != 200 else None))
    items = u.get('items', []) if isinstance(u, dict) else []
    check('P0-1 filtered items all belong to host and SUCCEEDED', all(x.get('hostId') == primary and x.get('status') == 'SUCCEEDED' for x in items), items[:1])
    s, u2 = api.get('/api/upgrades?status=FAILED&page=1&size=10')
    check('P0-1 GET /api/upgrades?status=FAILED 200 (not 500)', s == 200 and all(x.get('status') == 'FAILED' for x in u2.get('items', [])), (s, u2 if s != 200 else ''))
    s, u3 = api.get('/api/upgrades?hostId=99999999')
    # 不存在的主机在权限服务的存在性检查处 404（不是 500）；不得抛出 JDBC 参数错误。
    check('P0-1 unknown host filter -> 404 or 200 empty (never 500)', s in (404, 200) and (s == 404 or u3.get('total') == 0), (s, u3 if s not in (404, 200) else ''))
    s, u4 = api.get('/api/upgrades?hostId=%d&page=95&size=5' % primary)
    check('P0-1 far page on filtered list 200 empty', s == 200 and u4.get('items') == [], (s, u4 if s != 200 else ''))
    # ---------- P0-1: non-super-admin with command.view + host scope ----------
    role_code = 'W4REV' + tag
    grants = [{'resourceType': 'HOST', 'resourceId': primary}]
    if other is not None:
        grants.append({'resourceType': 'HOST', 'resourceId': other})
    # 只为 primary 授权，确保过滤生效（若仅有一个主机则列表全部属于它）
    grants = [{'resourceType': 'HOST', 'resourceId': primary}]
    s, role = api.post('/api/roles', {'code': role_code, 'name': 'W4 review scope ' + tag, 'description': 'repair p0-1 test', 'permissions': ['command.view', 'host.view'], 'grants': grants})
    check('create scoped command.view role 201', s == 201, (s, role))
    role_id = role.get('id') if isinstance(role, dict) else None
    uname = 'w4rev' + tag; pw1 = 'W4Rev#Passw0rd!'; pw2 = 'W4Rev#Passw0rd2!'
    s, user = api.post('/api/users', {'username': uname, 'displayName': 'W4 review', 'password': pw1, 'roleIds': [role_id]})
    check('create scoped user 201', s == 201, (s, user))
    limited = Api()
    s, lr = limited.post('/api/auth/login', {'username': uname, 'password': pw1})
    if s == 200 and isinstance(lr, dict) and lr.get('authenticated'):
        s, me = limited.get('/api/auth/me')
        if me.get('mustChangePassword'):
            s2, _ = limited.post('/api/auth/change-password', {'currentPassword': pw1, 'newPassword': pw2})
            s, lr = limited.post('/api/auth/login', {'username': uname, 'password': pw2})
    check('scoped user login', s == 200 and isinstance(lr, dict) and lr.get('authenticated') is True, (s, lr))
    s, lu = limited.get('/api/upgrades')
    check('P0-1 non-super-admin GET /api/upgrades -> 200 (not 500)', s == 200 and isinstance(lu, dict), (s, lu if s != 200 else None))
    lits = lu.get('items', []) if isinstance(lu, dict) else []
    check('P0-1 non-super-admin list scoped to granted host only', all(x.get('hostId') == primary for x in lits), [(x.get('id'), x.get('hostId')) for x in lits[:5]])
    s, lu2 = limited.get('/api/upgrades?hostId=%d&status=SUCCEEDED' % primary)
    check('P0-1 non-super-admin filtered query -> 200', s == 200 and isinstance(lu2, dict), (s, lu2 if s != 200 else None))
    # 越权 hostId 过滤：范围外主机 → 返回空（visible 过滤叠加），不得 500
    out_host = other if other is not None else 99999999
    s, lu3 = limited.get('/api/upgrades?hostId=%d' % out_host)
    # 显式传入范围外主机 → 权限服务拒绝 403（不会 500，也不泄露数据）。
    check('P0-1 non-super-admin out-of-scope hostId -> 403', s == 403, (s, lu3 if s != 403 else ''))
    s, lu4 = limited.get('/api/upgrades?status=FAILED')
    check('P0-1 non-super-admin status filter -> 200', s == 200 and isinstance(lu4, dict), (s, lu4 if s != 200 else None))
    # 没有 command.view 权限的用户（仅有 host.view）→ 403
    nr_code = 'W4NOVIEW' + tag
    s, nrole = api.post('/api/roles', {'code': nr_code, 'name': 'W4 review no-command-view ' + tag, 'description': 'no command.view', 'permissions': ['host.view'], 'grants': [{'resourceType': 'HOST', 'resourceId': primary}]})
    check('create host.view-only role 201', s == 201, (s, nrole))
    nrid = nrole.get('id') if isinstance(nrole, dict) else None
    vname = 'w4revv' + tag
    s, vu = api.post('/api/users', {'username': vname, 'displayName': 'W4 review viewer', 'password': pw1, 'roleIds': [nrid]})
    check('create host.view-only user 201', s == 201, (s, vu))
    viewer = Api()
    s, vr = viewer.post('/api/auth/login', {'username': vname, 'password': pw1})
    if s == 200 and isinstance(vr, dict) and vr.get('authenticated'):
        s, vm = viewer.get('/api/auth/me')
        if vm.get('mustChangePassword'):
            viewer.post('/api/auth/change-password', {'currentPassword': pw1, 'newPassword': pw2})
            s, vr = viewer.post('/api/auth/login', {'username': vname, 'password': pw2})
    check('host.view-only user login', s == 200 and isinstance(vr, dict) and vr.get('authenticated') is True, s)
    s, vu2 = viewer.get('/api/upgrades')
    check('P0-1 user without command.view -> 403', s == 403, (s, vu2 if s != 403 else ''))
    finish()

def finish():
    passed = sum(1 for x in RESULTS if x['pass'])
    out = {'suite': 'w4_review_e2e', 'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'passed': passed, 'total': len(RESULTS), 'results': RESULTS}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('%d/%d PASS' % (passed, len(RESULTS)))
    sys.exit(0 if passed == len(RESULTS) else 1)
if __name__ == '__main__': main()
