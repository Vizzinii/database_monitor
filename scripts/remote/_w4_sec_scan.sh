set -uo pipefail
cd /home/demxdev/w4-lead
OUT=evidence/W4/security_scan.txt
exec > >(tee $OUT) 2>&1
echo '=== W4.7 security & zero-dependency scan ==='; date '+%F %T %Z'; hostname
echo '--- 1. listening ports (platform 18087 loopback; DM 5237/5238; Agents must not listen)'
ss -lntp 2>/dev/null | grep -E ':(18087|5237|5238) ' | awk '{print $4}' | sort -u
for d in /home/demxdev/w4-fresh/agent /home/demxdev/w4-fresh/opt; do p=$(cat $d/run/*.pid 2>/dev/null | head -1); echo "pidfile $d -> ${p:-none} listening=$(ss -lntup 2>/dev/null | grep -c "pid=$p,") "; done
echo '--- 2. official DEM/dmagent processes / files (expect 0)'
ps -eo args | grep -E '/opt/dmdem|dmagent|dem\.war' | grep -v grep | wc -l
find /home/demxdev/w4-fresh -type f \( -name '*.war' -o -name 'dmagent*' -o -name '*dmdem*' \) 2>/dev/null | wc -l
echo '--- 3. jar entries: forbidden official entries (expect 0)'
unzip -l /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar | grep -Ei '(dem\.war|dmagent|dmdem|com/dameng/dem)' | wc -l
unzip -l /home/demxdev/w4-lead/artifacts/demx-agent.jar | grep -Ei '(dem\.war|dmagent|dmdem|com/dameng/dem|com/dameng/dm)' | wc -l
echo '--- 4. server jar bundled libs (SBOM basis)'
unzip -l /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar | grep -E 'BOOT-INF/lib/' | awk '{print $4}' | sed 's#BOOT-INF/lib/##' | sort > evidence/W4/sbom_server_libs.txt
unzip -l /home/demxdev/w4-lead/artifacts/demx-agent.jar | grep -E '\.jar$' | awk '{print $4}' | sort > evidence/W4/sbom_agent_libs.txt
wc -l evidence/W4/sbom_server_libs.txt evidence/W4/sbom_agent_libs.txt
echo '--- 5. file modes (expect 600 for secret/config)'
stat -c '%a %n' /home/demxdev/w4-fresh/config/server.env /home/demxdev/w4-fresh/agent/conf/agent.properties /home/demxdev/w4-fresh/agent/data/state.properties /home/demxdev/w4-secrets/master.key /home/demxdev/w4-secrets/admin.pass /home/demxdev/w4-secrets/meta.pass /home/demxdev/w4-secrets/enroll.key 2>/dev/null
echo '--- 6. secret literal scan in tracked repo & evidence (counts only)'
python3 - <<'PY'
import os,glob
secrets={}
for n in ('master.key','admin.pass','admin-init.pass','meta.pass','enroll.key','sysdba.pass'):
    p='/home/demxdev/w4-secrets/'+n
    if os.path.exists(p): secrets[n]=open(p).read().strip()
try:
    for n in ('agent.key','agent.key'):
        v={}
        for l in open('/home/demxdev/w4-fresh/agent/conf/agent.properties'):
            if l.startswith('agent.key='): v=l.split('=',1)[1].strip()
        if v: secrets['agent.key']=v
except Exception: pass
hits={n:0 for n in secrets}
files=[]
for root in ('/home/demxdev/w4-lead',):
    for dp,dn,fn in os.walk(root):
        if '/.git' in dp: continue
        for f in fn:
            if f.endswith(('.png','.jpg','.gif','.jar','.zip','.tgz','.gz','.class')): continue
            files.append(os.path.join(dp,f))
for path in files:
    try: t=open(path,'rb').read().decode('utf-8','ignore')
    except Exception: continue
    for n,s in secrets.items():
        if s and len(s)>=8 and s in t: hits[n]+=1
print('scanned_files=',len(files),'secret_hits=',hits)
print('NOTE: values never printed; only counts')
PY
echo '--- 7. logs contain no agent.key/master/admin password literals (counts)'
python3 - <<'PY'
import os
vals=[]
for n in ('master.key','admin.pass','admin-init.pass','meta.pass','enroll.key'):
    p='/home/demxdev/w4-secrets/'+n
    if os.path.exists(p): vals.append(open(p).read().strip())
v=''
for l in open('/home/demxdev/w4-fresh/agent/conf/agent.properties'):
    if l.startswith('agent.key='): v=l.split('=',1)[1].strip()
if v: vals.append(v)
hits={}
for p in ['/home/demxdev/w4-fresh/logs/server.log','/home/demxdev/w4-fresh/logs/server.out','/home/demxdev/w4-fresh/agent/logs/agent.log']:
    try: t=open(p,'rb').read().decode('utf-8','ignore')
    except Exception: continue
    hits[os.path.basename(p)]=sum(1 for s in vals if s and s in t)
print('log_secret_hits=',hits)
PY
echo '--- 8. upload/read path traversal / forbidden file copy smoke (see JUnit W4RetentionTest/W4ApiContractTest)'
echo '--- DONE'