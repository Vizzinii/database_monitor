import subprocess,re,sys,os
pw=open('/home/demxdev/w4-secrets/meta.pass').read().strip()
sql='SELECT COUNT(*) FROM HOST;\nSELECT COUNT(*) FROM METRIC_SAMPLE;\nSELECT COUNT(*) FROM ALERT_RULE;\nSELECT COUNT(*) FROM AGENT_UPGRADE;\nSELECT COUNT(*) FROM SCHEMA_VERSION;\nEXIT\n'
p=subprocess.run(['/dm/dmdbms/bin/disql','DEMX_W4/%s@127.0.0.1:5237'%pw],input=sql,capture_output=True,text=True,timeout=60)
out=(p.stdout+p.stderr).replace('\r','')
vals=re.findall(r'^\s*1\s+(\d+)\s*$', out, re.M)
print('counts', vals, 'rc', p.returncode)
if len(vals)!=5: print(out[-500:])