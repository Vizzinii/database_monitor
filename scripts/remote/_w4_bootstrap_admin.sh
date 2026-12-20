set -euo pipefail
R=/home/demxdev/w4-fresh; S=/home/demxdev/w4-secrets
ln -sfn $S $R/secrets
[ -f $S/admin.pass ] || { python3 -c "import secrets,string;print('W4p'+''.join(secrets.choice(string.ascii_letters+string.digits) for _ in range(20)),end='')" > $S/admin.pass; chmod 600 $S/admin.pass; }
python3 - <<'PY'
import json,http.cookiejar,urllib.request,urllib.error,urllib.parse
R='/home/demxdev/w4-fresh/secrets/'
init=open(R+'admin-init.pass').read().strip(); new=open(R+'admin.pass').read().strip()
base='http://127.0.0.1:18087'
cj=http.cookiejar.CookieJar(); op=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
def req(path,method='GET',body=None,csrf=None):
    h={'Content-Type':'application/json'}
    if csrf: h.update({'X-CSRF-Token':csrf,'Origin':base})
    r=urllib.request.Request(base+path,data=None if body is None else json.dumps(body).encode(),headers=h,method=method)
    try:
        x=op.open(r,timeout=30); return x.status,json.loads(x.read().decode() or '{}')
    except urllib.error.HTTPError as e:
        return e.code,json.loads(e.read().decode() or '{}')
s,r=req('/api/auth/login','POST',{'username':'admin','password':new})
print('login_new',s)
if not (s==200 and r.get('authenticated')):
    s,r=req('/api/auth/login','POST',{'username':'admin','password':init}); print('login_init',s, 'mustChange', r.get('mustChangePassword') or r.get('user',{}).get('mustChangePassword'))
    csrf=r.get('csrfToken'); print('csrf',bool(csrf))
    s2,r2=req('/api/auth/change-password','POST',{'currentPassword':init,'newPassword':new},csrf); print('change',s2,r2.get('code',''),r2.get('message',''))
    s,r=req('/api/auth/login','POST',{'username':'admin','password':new}); print('login_after',s,r.get('authenticated'))
    csrf=r.get('csrfToken')
else: csrf=r.get('csrfToken')
s,me=req('/api/auth/me'); print('me',s,'superAdmin',me.get('superAdmin'),'perms',len(me.get('permissions') or []))
s,h=req('/api/hosts'); items=h.get('items') if isinstance(h,dict) else h
print('hosts',s,type(h).__name__, (len(items) if isinstance(items,list) else list(h)[:6]))
if isinstance(items,list):
    for x in items[:3]: print('host', x.get('id'), x.get('name'), x.get('agent',{}).get('version') if isinstance(x.get('agent'),dict) else x.get('agentVersion'), x.get('agentStatus') or x.get('status'))
PY
echo '--- agent log'; tail -15 $R/agent/logs/agent.log | cut -c1-220