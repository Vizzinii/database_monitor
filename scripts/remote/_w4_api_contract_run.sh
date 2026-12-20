set -euo pipefail
cd /home/demxdev/w4-lead
mkdir -p evidence/W4
export DEMX_W3_BASE=http://127.0.0.1:18087 DEMX_W3_ROOT=/home/demxdev/w4-fresh DEMX_W4_RESULT_JSON=evidence/W4/w4_api_contract_result.json
python3 tests/w4_api_contract.py 2>&1 | tail -70 || true