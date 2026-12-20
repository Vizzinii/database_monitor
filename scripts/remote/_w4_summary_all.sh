python3 - <<'PY'
import json
for f in ['w4_e2e_result.json','w4_exec_e2e_result.json','w4_api_contract_result.json']:
 d=json.load(open('/home/demxdev/w4-lead/evidence/W4/'+f))
 print(f, d.get('passed'), d.get('total'), [x['name'] for x in d.get('results',d.get('checks',[])) if not x.get('pass')])
PY