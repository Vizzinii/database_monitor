#!/usr/bin/env bash
# G1：边界写入探针结束后的只读复核（schema 仍为 19 条迁移/58 表，临时表已删，业务行无残留）。
set -u
G1=/home/demxdev/g1-w8; EV=$G1/evidence; TMP=$G1/tmp
HP=127.0.0.1:5248; DISQL=/dm/dmdbms/bin/disql
PW=$(cat "$G1/secrets/demx_w8.pass")
umask 077; mkdir -p "$EV" "$TMP"
cat > "$TMP/post.sql" <<'SQL'
set linesize 300 pagesize 100
SELECT 'MIGRATIONS=' || COUNT(*) AS CHK FROM SCHEMA_VERSION;
SELECT 'USER_TABLES=' || COUNT(*) AS CHK FROM USER_TABLES;
SELECT 'G1_SCRATCH_TABLE_LEFT=' || COUNT(*) AS CHK FROM USER_TABLES WHERE TABLE_NAME='G1_ROW_CAP_TEST';
SELECT 'AGENT_COMMAND=' || COUNT(*) AS CHK FROM AGENT_COMMAND;
SELECT 'NOTIFY_RECORD=' || COUNT(*) AS CHK FROM NOTIFY_RECORD;
SELECT 'NOTIFY_CHANNEL=' || COUNT(*) AS CHK FROM NOTIFY_CHANNEL;
SELECT 'AGENT_UPGRADE=' || COUNT(*) AS CHK FROM AGENT_UPGRADE;
SELECT 'CUSTOM_MONITOR_RUN=' || COUNT(*) AS CHK FROM CUSTOM_MONITOR_RUN;
SELECT 'BATCH_RUN_ITEM=' || COUNT(*) AS CHK FROM BATCH_RUN_ITEM;
SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, DATA_LENGTH, NULLABLE FROM USER_TAB_COLUMNS WHERE (TABLE_NAME='AGENT_COMMAND' AND COLUMN_NAME IN ('PARAMS_JSON','RESULT_JSON')) OR (TABLE_NAME='NOTIFY_RECORD' AND COLUMN_NAME='PAYLOAD_JSON') OR (TABLE_NAME='NOTIFY_CHANNEL' AND COLUMN_NAME='CONFIG_ENC') OR (TABLE_NAME='AGENT_UPGRADE' AND COLUMN_NAME='RESULT_JSON') OR (TABLE_NAME='CUSTOM_MONITOR_RUN' AND COLUMN_NAME='RESULT_TEXT') OR (TABLE_NAME='BATCH_RUN_ITEM' AND COLUMN_NAME='RESULT_TEXT') ORDER BY TABLE_NAME, COLUMN_NAME;
EXIT;
SQL
echo "== post-probe state (as DEMX_W8) =="
timeout 90 "$DISQL" "DEMX_W8/\"$PW\"@$HP" < "$TMP/post.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee "$EV/11_post_probe_state.txt"
echo "post_check_rc=${PIPESTATUS[0]}"

SYS_PW=$(cat "$G1/secrets/sysdba.pass")
cat > "$TMP/post_sys.sql" <<'SQL'
set linesize 300 pagesize 100
SELECT DISTINCT PAGE_SIZE FROM V$BUFFERPOOL ORDER BY 1;
SELECT SF_GET_PAGE_SIZE() AS SF_PAGE_SIZE, SF_GET_UNICODE_FLAG() AS SF_UNICODE_FLAG, SF_GET_LENGTH_IN_CHAR() AS SF_LENGTH_IN_CHAR FROM DUAL;
SELECT NAME, INSTANCE_NAME, STATUS$ FROM V$INSTANCE;
EXIT;
SQL
{ printf 'CONN SYSDBA/"%s"@"%s"\n' "$SYS_PW" "$HP"; cat "$TMP/post_sys.sql"; } > "$TMP/post_sys_conn.sql"; chmod 600 "$TMP/post_sys_conn.sql"
echo "== post-probe instance page size (as SYSDBA) =="
timeout 90 "$DISQL" /nolog < "$TMP/post_sys_conn.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee -a "$EV/11_post_probe_state.txt"
rm -f "$TMP/post_sys_conn.sql"
echo done
