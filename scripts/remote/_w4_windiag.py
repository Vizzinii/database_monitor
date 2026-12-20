import json,urllib.request,http.cookiejar,urllib.error,os,time
base='http://127.0.0.1:18187'; pw=open(os.path.expanduser('~/.dem-lab/w4/admin.pass')).read().strip()
op=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())); csrf=[None]
def req(p,m='GET',b=None):
 h={'Content-Type':'application/json'}
 if m not in ('GET',) and csrf[0]: h.update({'X-CSRF-Token':csrf[0],'Origin':base})
 try:
  x=op.open(urllib.request.Request(base+p,data=None if b is None else json.dumps(b).encode(),headers=h,method=m),timeout=30); st=x.status; raw=x.read()
 except urllib.error.HTTPError as e: st=e.code; raw=e.read()
 try: j=json.loads(raw.decode())
 except Exception: j=raw.decode('utf-8','replace')[:500]
 if isinstance(j,dict) and p.startswith('/api/auth/') and j.get('csrfToken'): csrf[0]=j['csrfToken']
 return st,j
s,r=req('/api/auth/login','POST',{'username':'admin','password':pw}); print('login',s)
s,p=req('/api/processes?hostId=2081'); print('list',s,[(x.get('id'),x.get('name')) for x in (p.get('items',[]) if isinstance(p,dict) else [])])
s,pd=req('/api/processes','POST',{'hostId':2081,'name':'w4-diag-java','matchType':'NAME','matchValue':'java','enabled':True,'collectFreq':5,'description':'diag'})
print('create',s, {k:pd.get(k) for k in ('id','hostId','name','enabled','collectFreq','matchType')} if isinstance(pd,dict) else pd)
pid=pd.get('id') if isinstance(pd,dict) else None
for i in range(6):
 time.sleep(5)
 s,sm=req('/api/samples?resourceType=PROCESS&resourceId=%s&limit=20'%pid); arr=sm.get('items',[]) if isinstance(sm,dict) else []
 print('t',i,'samples',s,len(arr),[(x.get('metric'),x.get('status'),x.get('value')) for x in arr[:5]])
 if any(x.get('metric')=='process.exists' for x in arr): break
print('agents', [(a.get('agentId','')[:8],a.get('status'),a.get('version')) for a in req('/api/agents')[1].get('items',[])])
logs=os.path.expanduser('~/.dem-lab/w4/winagent/logs/agent.log')
for l in open(logs,encoding='utf-8',errors='replace').read().splitlines()[-15:]: print(l[:240])
req('/api/processes/%s'%pid,'DELETE') if pid else None