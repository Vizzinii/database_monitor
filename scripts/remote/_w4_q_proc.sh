pw=$(cat /home/demxdev/w4-secrets/meta.pass)
cat > /tmp/w4q.sql <<'SQL'
SELECT ID, HOST_ID, NAME, MATCH_TYPE, MATCH_VALUE, ENABLED, COLLECT_FREQ FROM PROCESS;
SELECT CONFIG_VERSION FROM CONFIG_STATE WHERE ID=1;
EXIT
SQL
timeout 30 /dm/dmdbms/bin/disql "DEMX_W4/$pw@127.0.0.1:5237" < /tmp/w4q.sql 2>&1 | tr -d '\r' | grep -E '^ *[0-9]+ ' | tail -8
rm -f /tmp/w4q.sql
grep -E 'PROCESS' /home/demxdev/w4-fresh/logs/server.out | grep -E 'ERROR|WARN|reject|INVALID' | tail -5 | cut -c1-260