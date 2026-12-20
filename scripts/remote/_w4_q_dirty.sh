set -euo pipefail
echo '--- server log rollup'; grep -E 'metrics_rollup|dirty' /home/demxdev/w4-fresh/logs/server.out | tail -12 | cut -c1-260
pw=$(cat /home/demxdev/w4-secrets/meta.pass)
printf 'SELECT GRANULARITY, WATERMARK, DIRTY_FROM, DIRTY_TO, LAST_RUN_AT FROM METRIC_ROLLUP_WATERMARK;\nEXIT\n' | timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" 2>&1 | tr -d '\r' | tail -12
python3 - <<'PY'
import json,urllib.request,http.cookiejar,urllib.parse,urllib.error
base='http://127.0.0.1:18087'; pw=open('/home/demxdev/w4-fresh/secrets/admin.pass').read().strip()
op=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
def req(p,m='GET',b=None):
    h={'Content-Type':'application/json'}
    try:
        x=op.open(urllib.request.Request(base+p,data=None if b is None else json.dumps(b).encode(),headers=h,method=m),timeout=30); return x.status,json.loads(x.read().decode())
    except urllib.error.HTTPError as e: return e.code,json.loads(e.read().decode() or '{}')
req('/api/auth/login','POST',{'username':'admin','password':pw})
import datetime
now=datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8)))
frm=(now-datetime.timedelta(minutes=50)).isoformat(timespec='seconds'); to=now.isoformat(timespec='seconds')
s,h=req('/api/hosts'); host=[x for x in h['items'] if x.get('id')==1050][0]
s,q=req('/api/metrics/query?resourceType=HOST&resourceId=1050&metric=host.cpu.usage_percent&from=%s&to=%s&step=5m'%(urllib.parse.quote(frm),urllib.parse.quote(to)))
print([(p['t'][11:16],p.get('max'),p.get('count')) for p in q.get('points',[])])
PY