#!/usr/bin/env bash
# G1：迁移完成后以 DEMX_W8 只读查询 SCHEMA_VERSION / 表 / 目标列定义，留证为文本。
set -u
G1=/home/demxdev/g1-w8; EV=$G1/evidence; TMP=$G1/tmp
HP=127.0.0.1:5248; DISQL=/dm/dmdbms/bin/disql
PW=$(cat "$G1/secrets/demx_w8.pass")
umask 077; mkdir -p "$EV" "$TMP"
cat > "$TMP/mig_verify.sql" <<'SQL'
set linesize 400 pagesize 200
col VERSION for a8
col DESCRIPTION for a48
col CHECKSUM for a68
col APPLIED_AT for a22
SELECT VERSION, DESCRIPTION, CHECKSUM, TO_CHAR(APPLIED_AT,'YYYY-MM-DD HH24:MI:SS') AS APPLIED_AT FROM SCHEMA_VERSION ORDER BY VERSION;
SELECT 'MIGRATIONS=' || COUNT(*) AS CHK FROM SCHEMA_VERSION;
SELECT 'USER_TABLES=' || COUNT(*) AS CHK FROM USER_TABLES;
SELECT TABLE_NAME FROM USER_TABLES ORDER BY TABLE_NAME;
SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, NULLABLE, DATA_DEFAULT FROM USER_TAB_COLUMNS WHERE TABLE_NAME IN ('AGENT_COMMAND','NOTIFY_RECORD','NOTIFY_CHANNEL','CUSTOM_MONITOR_RUN','BATCH_RUN_ITEM','AGENT_UPGRADE') ORDER BY TABLE_NAME, COLUMN_ID;
EXIT;
SQL
echo "== schema version / tables / target column definitions =="
timeout 90 "$DISQL" "DEMX_W8/\"$PW\"@$HP" < "$TMP/mig_verify.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee "$EV/07_schema_version_and_columns.txt"
echo "disql_rc=${PIPESTATUS[0]}"

cat > "$TMP/nn_verify.sql" <<'SQL'
set linesize 300 pagesize 100
SELECT TABLE_NAME, CONSTRAINT_NAME, CONSTRAINT_TYPE FROM USER_CONSTRAINTS WHERE TABLE_NAME IN ('AGENT_COMMAND','NOTIFY_RECORD','NOTIFY_CHANNEL','CUSTOM_MONITOR_RUN','BATCH_RUN_ITEM','AGENT_UPGRADE') ORDER BY TABLE_NAME, CONSTRAINT_TYPE, CONSTRAINT_NAME;
SELECT 'ROW_SAMPLE_COUNTS' AS CHK, 'AGENT_NODE=' || (SELECT COUNT(*) FROM AGENT_NODE) || ',METRIC_SAMPLE=' || (SELECT COUNT(*) FROM METRIC_SAMPLE) || ',INGEST_BATCH=' || (SELECT COUNT(*) FROM INGEST_BATCH) AS COUNTS FROM DUAL;
EXIT;
SQL
echo "== constraints and business-data counts =="
timeout 90 "$DISQL" "DEMX_W8/\"$PW\"@$HP" < "$TMP/nn_verify.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee "$EV/08_constraints_and_counts.txt"
echo done
