python3 - <<'PY'
import os
secrets={}
for n in ('master.key','admin-init.pass','meta.pass','enroll.key'):
    p='/home/demxdev/w4-secrets/'+n
    if os.path.exists(p): secrets[n]=open(p).read().strip()
for dp,dn,fn in os.walk('/home/demxdev/w4-lead'):
    if '/.git' in dp: continue
    for f in fn:
        if f.endswith(('.png','.jpg','.gif','.jar','.zip','.tgz','.gz','.class')): continue
        path=os.path.join(dp,f)
        try: t=open(path,'rb').read().decode('utf-8','ignore')
        except Exception: continue
        hit=[n for n,s in secrets.items() if s and len(s)>=8 and s in t]
        if hit: print('LEAK_FILE', path, hit)
PY