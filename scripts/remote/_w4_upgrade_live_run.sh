set -euo pipefail
cd /home/demxdev/w4-lead
mkdir -p evidence/W4
export DEMX_W4_BASE=http://127.0.0.1:18087 DEMX_W4_ROOT=/home/demxdev/w4-fresh
python3 tests/w4_upgrade_live.py evidence/W4/w4_upgrade_live_result.json 1050 || true
echo '--- agent log upgrade'; grep -E 'Upgrade|upgrade|DEMX agent starting' /home/demxdev/w4-fresh/agent/logs/agent.log | tail -15 | cut -c1-260
echo '--- helper log'; tail -25 /home/demxdev/w4-fresh/agent/data/upgrade/*/helper.log 2>/dev/null | cut -c1-240 | tail -25
echo '--- result'; tail -c 1500 evidence/W4/w4_upgrade_live_result.json