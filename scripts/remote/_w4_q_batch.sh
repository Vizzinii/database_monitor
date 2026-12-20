set -euo pipefail
python3 - <<'PY'
import json,urllib.request,http.cookiejar,urllib.parse,urllib.error
base='http://127.0.0.1:18087'
pw=open('/home/demxdev/w4-fresh/secrets/admin.pass').read().strip()
cj=http.cookiejar.CookieJar();op=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
def req(p,m='GET',b=None,csrf=None):
    h={'Content-Type':'application/json'}
    if csrf: h.update({'X-CSRF-Token':csrf,'Origin':base})
    try:
        x=op.open(urllib.request.Request(base+p,data=None if b is None else json.dumps(b).encode(),headers=h,method=m),timeout=30); return x.status,json.loads(x.read().decode())
    except urllib.error.HTTPError as e: return e.code,json.loads(e.read().decode() or '{}')
s,r=req('/api/auth/login','POST',{'username':'admin','password':pw});csrf=r.get('csrfToken')
s,b=req('/api/ingest-batches?limit=10')
for x in b.get('items',[])[:10]: print(x.get('batchId'),x.get('status'),x.get('late'),x.get('ingestMode'),x.get('duplicateCount'),x.get('sampleCount'),x.get('receivedAt'),x.get('collectedAt'), x.get('ingestDelayMs'))
s,st=req('/api/ingest/stats'); print({k:st.get(k) for k in ('accepted','late','realtime','duplicate','alertSkipped','rejectedFuture','rejectedTooOld')})
PY