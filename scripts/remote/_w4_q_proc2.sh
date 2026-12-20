pw=$(cat /home/demxdev/w4-secrets/meta.pass)
cat > /tmp/w4q.sql <<'SQL'
SELECT RESOURCE_TYPE, RESOURCE_ID, METRIC, STATUS, VALUE, COLLECTED_AT FROM METRIC_SAMPLE WHERE RESOURCE_TYPE='PROCESS' ORDER BY ID DESC FETCH FIRST 8 ROWS ONLY;
SELECT COUNT(*) FROM METRIC_SAMPLE WHERE RESOURCE_TYPE='PROCESS';
EXIT
SQL
timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" < /tmp/w4q.sql 2>&1 | tr -d '\r' | tail -25
rm -f /tmp/w4q.sql