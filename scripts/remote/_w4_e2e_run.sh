set -euo pipefail
cd /home/demxdev/w4-lead
mkdir -p evidence/W4
export DEMX_W4_BASE=http://127.0.0.1:18087 DEMX_W4_ROOT=/home/demxdev/w4-fresh
python3 tests/w4_e2e.py evidence/W4/w4_e2e_result.json ${EXTRA_ARGS:-} || true
tail -c 1200 evidence/W4/w4_e2e_result.json