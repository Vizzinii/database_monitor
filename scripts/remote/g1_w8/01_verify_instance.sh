#!/usr/bin/env bash
# G1：复核新建独立 DM8 实例（5248）的页大小/字符集/参数，并新建空 schema DEMX_W8。
# 在测试机以 demxdev 运行；敏感口令只从 600 文件读取，经 stdin 交给 disql /nolog。
set -u
G1=/home/demxdev/g1-w8; EV=$G1/evidence; TMP=$G1/tmp
HP=127.0.0.1:5248
DISQL=/dm/dmdbms/bin/disql
SYS_PW=$(cat "$G1/secrets/sysdba.pass")
umask 077
mkdir -p "$EV" "$TMP"
OUT=$EV/02_instance_params.txt
cat > "$TMP/verify.sql" <<'SQL'
set linesize 300 pagesize 100
SELECT NAME, INSTANCE_NAME, SVR_VERSION, DB_VERSION, BUILD_TIME, START_TIME, STATUS$, MODE$ FROM V$INSTANCE;
SELECT DISTINCT PAGE_SIZE FROM V$BUFFERPOOL ORDER BY 1;
SELECT NAME, N_TOTAL_PAGES, PAGE_SIZE, FREE FROM V$BUFFERPOOL ORDER BY NAME;
SELECT PARA_NAME, PARA_VALUE FROM V$DM_INI WHERE PARA_NAME IN ('PAGE_SIZE','LENGTH_IN_CHAR','CHARSET','UNICODE_FLAG','INSTANCE_NAME','PORT_NUM','NVARCHAR_LENGTH_IN_CHAR','CASE_SENSITIVE','BLANK_PAD_MODE','EXTENT_SIZE','MEMORY_POOL','BUFFER','MAX_SESSIONS','AUTO_ADJ_PARA') ORDER BY PARA_NAME;
SELECT PAGE_SIZE                       FROM V$BUFFERPOOL WHERE ROWNUM = 1;
SELECT LENGTH('中') AS LEN_CH, LENGTHB('中') AS LEN_B FROM DUAL;
SELECT SF_GET_PAGE_SIZE() AS SF_PAGE_SIZE, SF_GET_UNICODE_FLAG() AS SF_UNICODE_FLAG, SF_GET_LENGTH_IN_CHAR() AS SF_LENGTH_IN_CHAR, SF_GET_CASE_SENSITIVE_FLAG() AS SF_CASE_SENSITIVE FROM DUAL;
SELECT USERNAME, ACCOUNT_STATUS FROM DBA_USERS ORDER BY USERNAME;
EXIT;
SQL
{ printf 'CONN SYSDBA/"%s"@"%s"\n' "$SYS_PW" "$HP"; cat "$TMP/verify.sql"; } > "$TMP/verify_conn.sql"
chmod 600 "$TMP/verify_conn.sql" "$TMP/verify.sql"
echo "== instance (V\$INSTANCE / V\$BUFFERPOOL / V\$DM_INI / SF_* functions) =="
timeout 90 "$DISQL" /nolog < "$TMP/verify_conn.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee "$OUT"
RC=${PIPESTATUS[0]}
rm -f "$TMP/verify_conn.sql"
echo "disql_rc=$RC"
echo "== dm.ini raw lines mentioning PAGE_SIZE / LENGTH_IN_CHAR / CHARSET =="
sudo -n grep -nE 'PAGE_SIZE|LENGTH_IN_CHAR|UNICODE_FLAG|^\s*CHARSET\b' /dm/data/G1W8/DEMXW8/dm.ini | sed -n '1,20p' | tee "$EV/03_dmini_params.txt"

if [ -f "$G1/secrets/demx_w8.pass" ]; then
  echo 'schema password file already exists; assuming DEMX_W8 already created'
  exit 0
fi
echo "== create empty schema DEMX_W8 (new user, empty) =="
SCHEMA_PW="G1w$(python3 -c 'import secrets,string; a=string.ascii_letters+string.digits; print("".join(secrets.choice(a) for _ in range(20)))')"
printf '%s' "$SCHEMA_PW" > "$G1/secrets/demx_w8.pass"; chmod 600 "$G1/secrets/demx_w8.pass"
cat > "$TMP/create_user.sql" <<SQL
CREATE USER DEMX_W8 IDENTIFIED BY $SCHEMA_PW DEFAULT TABLESPACE MAIN;
GRANT RESOURCE TO DEMX_W8;
COMMIT;
SQL
{ printf 'CONN SYSDBA/"%s"@"%s"\n' "$SYS_PW" "$HP"; cat "$TMP/create_user.sql"; echo 'EXIT;'; } > "$TMP/create_conn.sql"
chmod 600 "$TMP/create_conn.sql" "$TMP/create_user.sql"
timeout 90 "$DISQL" /nolog < "$TMP/create_conn.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | sed "s/$SCHEMA_PW/<redacted>/g" | tee "$EV/04_create_schema.txt"
rm -f "$TMP/create_conn.sql" "$TMP/create_user.sql"

cat > "$TMP/empty_check.sql" <<'SQL'
set linesize 200 pagesize 100
SELECT 'TABLES=' || COUNT(*) AS EMPTY_CHECK FROM USER_TABLES;
SELECT 'OBJECTS=' || COUNT(*) AS EMPTY_CHECK FROM USER_OBJECTS;
SELECT 'PAGE_SIZE=' || MAX(PAGE_SIZE) AS EMPTY_CHECK FROM V$BUFFERPOOL;
EXIT;
SQL
printf 'CONN DEMX_W8/"%s"@"%s"\n' "$SCHEMA_PW" "$HP" > "$TMP/empty_conn.sql"; cat "$TMP/empty_check.sql" >> "$TMP/empty_conn.sql"; chmod 600 "$TMP/empty_conn.sql"
echo "== DEMX_W8 empty-schema check =="
timeout 60 "$DISQL" /nolog < "$TMP/empty_conn.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g; s/\x1b]0;[^\x07]*\x07//g; s/\r$//' | tee "$EV/05_empty_schema.txt"
rm -f "$TMP/empty_conn.sql"
echo done
