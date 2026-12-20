python3 - <<'PY'
import json
d=json.load(open('/home/demxdev/w4-lead/evidence/W4/w4_api_contract_result.json'))
print({k:d.get(k) for k in ('passed','total','failed') if k in d})
print(list(d)[:10])
PY