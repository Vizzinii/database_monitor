set -uo pipefail
cd /home/demxdev/w4-lead
R=/home/demxdev/w4-fresh; S=/home/demxdev/w4-secrets
mkdir -p evidence/W4
echo '=== pre counts'
python3 scripts/remote/_w4_counts.py | tee evidence/W4/upgrade_counts.txt
chmod 777 $R/backups 2>/dev/null || true
echo '=== upgrade with real dexp backup'
bash deploy/install/upgrade-platform.sh --install-dir $R --jar /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar --server-scripts-dir /home/demxdev/w4-lead/deploy/server --backup-root /home/demxdev/w4-secrets/upgrade-backups > evidence/W4/upgrade_success.log 2>&1
rc=$?; echo "upgrade_rc=$rc" | tee -a evidence/W4/upgrade_success.log
tail -8 evidence/W4/upgrade_success.log
echo "$(date '+%F %T') after_success" >> evidence/W4/upgrade_counts.txt
python3 scripts/remote/_w4_counts.py | tee -a evidence/W4/upgrade_counts.txt
echo '=== simulate failure after swap -> auto rollback'
bash deploy/install/upgrade-platform.sh --install-dir $R --jar /home/demxdev/w4-lead/artifacts/southgrid-dem-server.jar --server-scripts-dir /home/demxdev/w4-lead/deploy/server --backup-root /home/demxdev/w4-lead/evidence/W4/upgrade-backups --skip-db-backup --no-data-backup --simulate-fail-after-swap > evidence/W4/upgrade_rollback.log 2>&1
rc2=$?; echo "rollback_rc=$rc2" | tee -a evidence/W4/upgrade_rollback.log
tail -6 evidence/W4/upgrade_rollback.log
echo '=== after rollback' | tee -a evidence/W4/upgrade_counts.txt
python3 scripts/remote/_w4_counts.py | tee -a evidence/W4/upgrade_counts.txt
curl -sS --max-time 3 http://127.0.0.1:18087/api/health | tee -a evidence/W4/upgrade_counts.txt; echo
echo DRILL_DONE