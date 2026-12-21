set -u
BASE=/home/demxdev/r1-e2e
OPT=$BASE/opt; SEC=$BASE/secrets; EV=$BASE/evidence; TMP=$BASE/tmp
JDK=/opt/demx/tools/jdk-17.0.21.1+2
DISQL=/dm/dmdbms/bin/disql
umask 077
mkdir -p "$OPT"/{app,config,logs,run,data} "$SEC" "$EV" "$TMP"; chmod 700 "$BASE" "$OPT" "$SEC"
if [ -f "$OPT/run/server.pid" ] && kill -0 "$(cat "$OPT/run/server.pid")" 2>/dev/null; then
  echo "ALREADY RUNNING pid=$(cat "$OPT/run/server.pid")"; exit 0
fi
gen_hex() { python3 -c 'import secrets;print(secrets.token_hex(24))'; }
if [ ! -f "$SEC/meta.pass" ]; then
  printf 'R1a%s' "$(python3 -c 'import secrets;print(secrets.token_hex(18))')" > "$SEC/meta.pass"
  python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())' > "$SEC/master.key"
  gen_hex > "$SEC/enroll.key"
  printf 'R1admin!%s' "$(python3 -c 'import secrets;print(secrets.token_hex(6))')" > "$SEC/admin-init.pass"
  printf 'R1admin2!%s' "$(python3 -c 'import secrets;print(secrets.token_hex(6))')" > "$SEC/admin.pass"
fi
chmod 600 "$SEC"/*
META_PW=$(cat "$SEC/meta.pass")
SYS_PW=$(cat /home/demxdev/w4-secrets/sysdba.pass)
printf "set linesize 200\nselect 'CNT=' || count(*) as X from DBA_USERS where USERNAME='DEMX_R1';\nexit;\n" > "$TMP/check_user.sql"
CNT=$(timeout 60 "$DISQL" "SYSDBA/\"$SYS_PW\"@127.0.0.1:5237" < "$TMP/check_user.sql" 2>&1 | sed 's/\x1b\[[0-9;]*[A-Za-z]//g' | grep -oE 'CNT=[0-9]+' | tail -1 | cut -d= -f2)
echo "user_exists_count=$CNT"
if [ "$CNT" = "0" ]; then
  printf 'CREATE USER DEMX_R1 IDENTIFIED BY "R1a%s" DEFAULT TABLESPACE MAIN;\nGRANT RESOURCE TO DEMX_R1;\nexit;\n' "$(sed 's/^R1a//' "$SEC/meta.pass")" > "$TMP/create_user.sql"
  timeout 90 "$DISQL" "SYSDBA/\"$SYS_PW\"@127.0.0.1:5237" < "$TMP/create_user.sql" 2>&1 | sed 's/R1a[0-9a-f]*/<redacted>/g' | tail -8
fi
rm -f "$TMP/check_user.sql" "$TMP/create_user.sql"
cat > "$OPT/config/server.env" <<ENVEOF
export DEMX_HOME=$OPT
export DEMX_LOG_DIR=$OPT/logs
export DEMX_META_URL=jdbc:dm://127.0.0.1:5237
export DEMX_META_USER=DEMX_R1
export DEMX_META_PASSWORD=$META_PW
export DEMX_PORT=18088
export DEMX_BIND_ADDRESS=127.0.0.1
export DEMX_TIMEZONE=Asia/Shanghai
export DEMX_MASTER_KEY=$(cat "$SEC/master.key")
export DEMX_ENROLL_KEY=$(cat "$SEC/enroll.key")
export DEMX_AUTH_ENABLED=true
export DEMX_AUTH_USER=admin
export DEMX_AUTH_PASSWORD=$(cat "$SEC/admin-init.pass")
export DEMX_TRUSTED_PROXIES=127.0.0.1
export DEMX_JAVA_HOME=$JDK
ENVEOF
chmod 600 "$OPT/config/server.env"
JAR_SRC=/home/demxdev/w4-lead/apps/server/target/southgrid-dem-server.jar
cp "$JAR_SRC" "$OPT/app/southgrid-dem-server.jar"
{
  echo "sha256=$(sha256sum "$OPT/app/southgrid-dem-server.jar" | awk '{print $1}')"
  echo "started_at=$(date '+%F %T %Z')"
  echo "jdk=$("$JDK/bin/java" -version 2>&1 | head -n 1)"
  echo "port=18088 schema=DEMX_R1 auth=true trustedProxies=127.0.0.1"
} | tee "$EV/server_meta.txt"
set -a; . "$OPT/config/server.env"; set +a
"$JDK/bin/java" -Xms96m -Xmx224m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=32m -XX:+UseSerialGC \
  -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai -jar "$OPT/app/southgrid-dem-server.jar" \
  > "$OPT/logs/server.out" 2>&1 < /dev/null &
echo $! > "$OPT/run/server.pid"
echo "pid=$(cat "$OPT/run/server.pid")"
python3 - <<'PY'
import time, urllib.request, urllib.error
ok=False
for i in range(90):
    try:
        with urllib.request.urlopen('http://127.0.0.1:18088/api/health', timeout=3) as r:
            print('health', r.status, r.read(200).decode('utf-8','replace')); ok=True; break
    except Exception as e:
        time.sleep(1)
print('health_ok', ok)
PY
tail -25 "$OPT/logs/server.out" | sed -E 's/(PASSWORD|master|key)=[^ ]+/\1=<redacted>/g'