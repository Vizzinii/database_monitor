set -euo pipefail
cd /home/demxdev/w4-lead
mkdir -p evidence/W4
export DEMX_W4_BASE=http://127.0.0.1:18087 DEMX_W4_ROOT=/home/demxdev/w4-fresh
python3 tests/w4_exec_e2e.py evidence/W4/w4_exec_e2e_result.json || true
tail -c 900 evidence/W4/w4_exec_e2e_result.json