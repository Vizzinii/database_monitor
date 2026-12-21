import json, secrets, sys, time
from pathlib import Path
import requests

BASE = 'http://127.0.0.1:18088'
ORIGIN = BASE
SEC = Path('/home/demxdev/r1-e2e/secrets')
EV = Path('/home/demxdev/r1-e2e/evidence')
EV.mkdir(parents=True, exist_ok=True)
checks = []
responses = {}

def check(name, cond, detail=''):
    checks.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:800]})
    print(('PASS ' if cond else 'FAIL ') + name + (' | ' + str(detail)[:800] if detail != '' else ''))

def session_headers(s, csrf, origin=ORIGIN):
    return {'X-CSRF-Token': csrf, 'Origin': origin}

def jbrief(r):
    try:
        j = r.json()
    except Exception:
        return {'status': r.status_code, 'body': r.text[:300]}
    return {'status': r.status_code, 'code': j.get('code'), 'message': j.get('message'), 'successful': j.get('successful')}

def do_login(username, password):
    s = requests.Session()
    r = s.post(BASE + '/api/auth/login', json={'username': username, 'password': password}, timeout=20)
    r.raise_for_status()
    return s, r.json()

def ready_login(username, initial, final):
    s, j = do_login(username, initial)
    if j.get('mustChangePassword'):
        r = s.post(BASE + '/api/auth/change-password', headers=session_headers(s, j['csrfToken']),
                   json={'currentPassword': initial, 'newPassword': final}, timeout=20)
        if r.status_code != 200:
            raise RuntimeError('change-password failed %s %s' % (r.status_code, r.text[:400]))
        s, j = do_login(username, final)
    return s, j

# ---- admin: initial password -> new password (idempotent for rerun)
admin_init = (SEC / 'admin-init.pass').read_text().strip()
admin_new = (SEC / 'admin.pass').read_text().strip()
try:
    admin_s, aj = do_login('admin', admin_new)
except Exception:
    admin_s, aj = ready_login('admin', admin_init, admin_new)
if not aj.get('permissions'):
    raise SystemExit('admin login did not return permissions')
check('admin.superAdmin', aj.get('superAdmin') is True)
admin_csrf = aj['csrfToken']
print('admin ready, permissions=%d' % len(aj['permissions']))

# ---- roles
roles_def = {
    'R1_DBVIEW': ('R1 仅数据库只读', ['db.view']),
    'R1_HOSTALERT': ('R1 主机告警查看', ['host.view', 'alert.view']),
    'R1_ALERTMGR': ('R1 非超管告警管理员', ['host.view', 'alert.view', 'alert.manage']),
    'R1_SYSCFG': ('R1 非超管系统配置', ['system.config']),
}
role_ids = {}
rl = admin_s.get(BASE + '/api/roles', timeout=20).json().get('items', [])
existing_roles = {x['code']: x for x in rl}
for code, (name, perms) in roles_def.items():
    if code in existing_roles:
        rid = existing_roles[code]['id']
    else:
        r = admin_s.post(BASE + '/api/roles', headers=session_headers(admin_s, admin_csrf),
                         json={'code': code, 'name': name, 'description': 'R1 验收用受限自定义角色', 'permissions': perms, 'grants': []}, timeout=20)
        if r.status_code not in (200, 201):
            raise RuntimeError('create role %s failed %s %s' % (code, r.status_code, r.text[:500]))
        rid = r.json()['id']
    role_ids[code] = rid
check('roles.createdOrFound', len(role_ids) == 4, role_ids)

# ---- users: initial password -> final password
users_def = {
    'r1db': ('R1_DBV', role_ids['R1_DBVIEW']),
    'r1host': ('R1_HOST', role_ids['R1_HOSTALERT']),
    'r1alertmgr': ('R1_AMGR', role_ids['R1_ALERTMGR']),
    'r1syscfg': ('R1_SCFG', role_ids['R1_SYSCFG']),
}
final_pw = {}
ul = admin_s.get(BASE + '/api/users?size=100', timeout=20).json().get('items', [])
existing_users = {u['username']: u for u in ul}
for uname, (display, rid) in users_def.items():
    final_pw[uname] = 'R1v!' + secrets.token_hex(8)
    if uname in existing_users:
        # reset to a known initial password through the admin API so the flow is repeatable
        r = admin_s.post(BASE + '/api/users/%s/reset-password' % existing_users[uname]['id'],
                         headers=session_headers(admin_s, admin_csrf),
                         json={'newPassword': final_pw[uname]}, timeout=20)
        if r.status_code != 200:
            raise RuntimeError('reset password %s failed %s %s' % (uname, r.status_code, r.text[:400]))
        uid = existing_users[uname]['id']
    else:
        initial = 'R1u!' + secrets.token_hex(8)
        r = admin_s.post(BASE + '/api/users', headers=session_headers(admin_s, admin_csrf),
                         json={'username': uname, 'displayName': display, 'password': initial, 'roleIds': [rid]}, timeout=20)
        if r.status_code not in (200, 201):
            raise RuntimeError('create user %s failed %s %s' % (uname, r.status_code, r.text[:500]))
        uid = r.json()['id']
        # newly created user has MUST_CHANGE_PASSWORD=1
        s, j = do_login(uname, initial)
        check('user.%s.mustChange' % uname, j.get('mustChangePassword') is True)
        r = s.post(BASE + '/api/auth/change-password', headers=session_headers(s, j['csrfToken']),
                   json={'currentPassword': initial, 'newPassword': final_pw[uname]}, timeout=20)
        if r.status_code != 200:
            raise RuntimeError('change user password %s failed %s %s' % (uname, r.status_code, r.text[:400]))
    print('user %s id=%s finalPassword=set' % (uname, uid))

# ---- logins (all final passwords)
sessions = {}
for uname in users_def:
    if uname == 'r1syscfg':
        # after reset the must-change flag may be set; use ready_login with final as initial -> rotate twice if needed
        pass
    try:
        s, j = do_login(uname, final_pw[uname])
    except Exception as e:
        raise RuntimeError('login final for %s failed: %s' % (uname, e))
    if j.get('mustChangePassword'):
        newpw = final_pw[uname] + 'x'
        r = s.post(BASE + '/api/auth/change-password', headers=session_headers(s, j['csrfToken']),
                   json={'currentPassword': final_pw[uname], 'newPassword': newpw}, timeout=20)
        if r.status_code != 200:
            raise RuntimeError('post-reset change password failed %s %s' % (uname, r.status_code, r.text[:300]))
        final_pw[uname] = newpw
        s, j = do_login(uname, newpw)
    sessions[uname] = (s, j)
    check('user.%s.superAdmin=false' % uname, j.get('superAdmin') is False)
    print('%s roles=%s perms=%s' % (uname, j.get('roles'), j.get('permissions')))

# ---- R1.4 single-domain dashboards
for uname, exp_host, exp_db, exp_alert in [
        ('r1db', False, True, False),
        ('r1host', True, False, True),
        ('r1syscfg', False, False, False)]:
    s, j = sessions[uname]
    r = s.get(BASE + '/api/dashboard', timeout=20)
    ok = r.status_code == 200
    d = r.json() if ok else {}
    responses['dashboard.' + uname] = {'status': r.status_code, 'canViewHosts': d.get('canViewHosts'),
        'canViewDatabases': d.get('canViewDatabases'), 'canViewAlerts': d.get('canViewAlerts'),
        'hostsTotal': (d.get('hosts') or {}).get('total'), 'databasesTotal': (d.get('databases') or {}).get('total'),
        'recentAlertsCount': len(d.get('recentAlerts') or []), 'alertsActiveTotal': (d.get('alerts') or {}).get('activeTotal')}
    check('dashboard.%s.status200' % uname, ok, jbrief(r))
    if ok:
        check('dashboard.%s.flags' % uname,
              (d.get('canViewHosts'), d.get('canViewDatabases'), d.get('canViewAlerts')) == (exp_host, exp_db, exp_alert),
              responses['dashboard.' + uname])
        check('dashboard.%s.unauthorizedDataEmpty' % uname,
              (exp_host or (d.get('hosts') or {}).get('total') == 0) and (exp_db or (d.get('databases') or {}).get('total') == 0))
    r2 = s.get(BASE + '/api/dashboard/overview', timeout=20)
    check('overview.%s.status200' % uname, r2.status_code == 200, jbrief(r2))
    if r2.status_code == 200:
        o = r2.json()
        responses['overview.' + uname] = {'status': 200, 'canViewHosts': o.get('canViewHosts'),
            'canViewDatabases': o.get('canViewDatabases'), 'canViewAlerts': o.get('canViewAlerts')}
        check('overview.%s.flags' % uname,
              (o.get('canViewHosts'), o.get('canViewDatabases'), o.get('canViewAlerts')) == (exp_host, exp_db, exp_alert),
              responses['overview.' + uname])

# ---- R1.1 admin creates an independent rule; limited alert manager must be 403+DENIED
rule_body = {'name': 'R1-E2E-独立规则-基础', 'targetType': 'HOST', 'metric': 'host.cpu.usage_percent',
             'compareOp': '>', 'thresholdValue': 80.0, 'consecutiveTimes': 3, 'durationSec': 0,
             'severity': 'WARN', 'enabled': True, 'description': 'R1 权限验收'}
r = admin_s.post(BASE + '/api/alert-rules', headers=session_headers(admin_s, admin_csrf), json=rule_body, timeout=20)
check('rule.adminCreate.status201', r.status_code == 201, jbrief(r))
rule_id = r.json().get('id') if r.status_code == 201 else 0
if not rule_id:
    # might already exist if rerun; find by list
    items = admin_s.get(BASE + '/api/alert-rules', timeout=20).json().get('items', [])
    for it in items:
        if it.get('name') == 'R1-E2E-独立规则-基础':
            rule_id = it['id']
            break
print('rule_id=%s' % rule_id)
am_s, am_j = sessions['r1alertmgr']
am_csrf = am_j['csrfToken']
r = am_s.post(BASE + '/api/alert-rules', headers=session_headers(am_s, am_csrf), json=rule_body, timeout=20)
responses['r11.alertmgr.create'] = jbrief(r)
check('R1.1.alertmgr.create403', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))
upd = dict(rule_body); upd['thresholdValue'] = 95.0; upd['name'] = 'R1-E2E-被篡改'
r = am_s.put(BASE + '/api/alert-rules/%s' % rule_id, headers=session_headers(am_s, am_csrf), json=upd, timeout=20)
responses['r11.alertmgr.update'] = jbrief(r)
check('R1.1.alertmgr.update403', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))
r = am_s.delete(BASE + '/api/alert-rules/%s' % rule_id, headers=session_headers(am_s, am_csrf), timeout=20)
responses['r11.alertmgr.delete'] = jbrief(r)
check('R1.1.alertmgr.delete403', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))
r = admin_s.get(BASE + '/api/alert-rules/%s' % rule_id, timeout=20)
check('R1.1.ruleUnchangedAfterDenied', r.status_code == 200 and r.json().get('name') == rule_body['name'] and float(r.json().get('thresholdValue')) == 80.0, jbrief(r))

# ---- R1.1 system config: non-superadmin with system.config must be 403 and value unchanged
sc_s, sc_j = sessions['r1syscfg']
r = sc_s.get(BASE + '/api/system-config', timeout=20)
check('R1.1.syscfg.canList', r.status_code == 200, jbrief(r))
r = sc_s.put(BASE + '/api/system-config/agent_script_enabled', headers=session_headers(sc_s, sc_j['csrfToken']),
             json={'value': '1'}, timeout=20)
responses['r11.syscfg.update'] = jbrief(r)
check('R1.1.syscfg.update403', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))
r = admin_s.get(BASE + '/api/system-config', timeout=20)
items = r.json().get('items', []) if r.status_code == 200 else []
val = next((str(it.get('configValue')) for it in items if it.get('configKey') == 'agent_script_enabled'), None)
check('R1.1.agentScriptStillZero', val == '0', 'agent_script_enabled=%s' % val)

# ---- R1.1 API v2 viewer: markAlertHistories(mark closed) -> 403 not 200; setAlertEnable -> 403 not 404
hs, hj = sessions['r1host']
r = requests.post(BASE + '/api/v2/sysconfig?action=encrypt', json={'content': final_pw['r1host']}, timeout=30)
check('R1.1.v2.encryptPwd', r.status_code == 200 and isinstance(r.json().get('data'), str), jbrief(r))
enc_pwd = r.json().get('data') if r.status_code == 200 else ''
r = requests.post(BASE + '/api/v2/sysconfig?action=getToken', json={'demUser': 'r1host', 'demPwd': enc_pwd, 'validTime': 300}, timeout=30)
check('R1.1.v2.getToken', r.status_code == 200 and isinstance(r.json().get('data'), str), jbrief(r))
token = r.json().get('data') if r.status_code == 200 else ''
r = requests.post(BASE + '/api/v2/alert?action=markAlertHistories', headers={'token': token}, json={'ids': [777]}, timeout=20)
responses['r11.v2.markAlertHistories'] = jbrief(r)
check('R1.1.v2.viewerMarkHistories403', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))
r = requests.post(BASE + '/api/v2/alert?action=setAlertEnable', headers={'token': token}, json={'id': 999, 'enable': True}, timeout=20)
responses['r11.v2.setAlertEnable'] = jbrief(r)
check('R1.1.v2.viewerSetAlertEnable403Not404', r.status_code == 403 and r.json().get('code') == 'FORBIDDEN', jbrief(r))

# ---- audit rows visible to admin
aud = admin_s.get(BASE + '/api/audit-logs?action=alert.manage&result=DENIED&size=100', timeout=20)
items = aud.json().get('items', []) if aud.status_code == 200 else []
from collections import Counter
cnt = Counter(str(it.get('resourceId')) for it in items)
responses['audit.alert_manage_denied'] = {'status': aud.status_code, 'total': aud.json().get('total') if aud.status_code == 200 else None, 'byResourceId': dict(cnt)}
check('R1.1.audit.alertManageAdminOnly>=3', cnt.get('alert.manage:admin-only', 0) >= 3, dict(cnt))
check('R1.1.audit.alertManageMissingPermission>=2', cnt.get('alert.manage', 0) >= 2, dict(cnt))
aud2 = admin_s.get(BASE + '/api/audit-logs?action=system.config&result=DENIED&size=100', timeout=20)
items2 = aud2.json().get('items', []) if aud2.status_code == 200 else []
cnt2 = Counter(str(it.get('resourceId')) for it in items2)
responses['audit.system_config_denied'] = {'status': aud2.status_code, 'total': aud2.json().get('total') if aud2.status_code == 200 else None, 'byResourceId': dict(cnt2)}
check('R1.1.audit.systemConfigAdminOnly>=1', cnt2.get('system.config:admin-only', 0) >= 1, dict(cnt2))

# ---- R1.3 real requests through trusted proxy headers (CSRF same-origin via X-Forwarded-Proto/Host)
def proxy_rule(name, xfh, origin, extra=None):
    body = dict(rule_body); body['name'] = name
    h = session_headers(admin_s, admin_csrf, origin)
    h.update({'X-Forwarded-Proto': 'https', 'X-Forwarded-Host': xfh})
    if extra: h.update(extra)
    return admin_s.post(BASE + '/api/alert-rules', headers=h, json=body, timeout=20)

r = proxy_rule('R1-E2E-标准反代-无端口', 'dem.example.com', 'https://dem.example.com')
responses['r13.nginxDefaultPortSameOrigin'] = jbrief(r)
check('R1.3.standardNginxSameOriginAccepted', r.status_code == 201, jbrief(r))
r = proxy_rule('R1-E2E-跨源-应拒', 'dem.example.com', 'https://evil.example')
responses['r13.crossOriginRejected'] = jbrief(r)
check('R1.3.crossOriginRejected', r.status_code == 403 and r.json().get('code') == 'CSRF_INVALID', jbrief(r))
r = proxy_rule('R1-E2E-显式8443', 'dem.example.com:8443', 'https://dem.example.com:8443')
responses['r13.forwardedHostPortSameOrigin'] = jbrief(r)
check('R1.3.forwardedHostPortSameOriginAccepted', r.status_code == 201, jbrief(r))
r = proxy_rule('R1-E2E-端口不符-应拒', 'dem.example.com:8443', 'https://dem.example.com:9443')
responses['r13.wrongPortRejected'] = jbrief(r)
check('R1.3.wrongPortRejected', r.status_code == 403 and r.json().get('code') == 'CSRF_INVALID', jbrief(r))
r = proxy_rule('R1-E2E-IPv6-8443', '[::1]:8443', 'https://[::1]:8443')
responses['r13.ipv6SameOrigin'] = jbrief(r)
check('R1.3.ipv6SameOriginAccepted', r.status_code == 201, jbrief(r))
r = proxy_rule('R1-E2E-IPv6跨源-应拒', '[::1]:8443', 'https://[::2]:8443')
responses['r13.ipv6CrossOriginRejected'] = jbrief(r)
check('R1.3.ipv6CrossOriginRejected', r.status_code == 403 and r.json().get('code') == 'CSRF_INVALID', jbrief(r))

# ---- final summary
passed = sum(1 for c in checks if c['pass'])
summary = {'generatedAt': time.strftime('%Y-%m-%d %H:%M:%S'), 'base': BASE,
           'passed': passed, 'total': len(checks), 'checks': checks, 'responses': responses}
(EV / 'r1_e2e_summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
print('SUMMARY passed=%d/%d' % (passed, len(checks)))
sys.exit(0 if passed == len(checks) else 1)