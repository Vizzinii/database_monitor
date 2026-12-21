#!/usr/bin/env bash
# G1：把 HEAD 1e39447 构建的 jar 指向全新 8KB 页 DEMX_W8 空库启动一次服务，触发 SchemaMigrator。
# 运行于测试机 demxdev；口令/密钥只写 600 文件，不入证据。
set -u
G1=/home/demxdev/g1-w8; EV=$G1/evidence; OPT=$G1/opt; TMP=$G1/tmp
JDK=/opt/demx/tools/jdk-17.0.21.1+2
JAR_SRC=/home/demxdev/w4-g1w8/apps/server/target/southgrid-dem-server.jar
umask 077
mkdir -p "$OPT"/{app,config,logs,run,data} "$EV" "$TMP"; chmod 700 "$G1" "$OPT" "$OPT/config"
if [ -f "$OPT/run/server.pid" ] && kill -0 "$(cat "$OPT/run/server.pid")" 2>/dev/null; then
  echo "ALREADY RUNNING pid=$(cat "$OPT/run/server.pid")"; exit 4
fi
echo "== source jar =="
sha256sum "$JAR_SRC" | tee "$EV/06_source_jar_sha256.txt"
cp "$JAR_SRC" "$OPT/app/southgrid-dem-server.jar"
echo "started_at=$(date '+%F %T %Z')" | tee "$EV/06_server_start_meta.txt"
echo "jdk=$("$JDK/bin/java" -version 2>&1 | head -n 1)" | tee -a "$EV/06_server_start_meta.txt"
echo "heap=-Xms96m -Xmx224m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=32m -XX:+UseSerialGC" | tee -a "$EV/06_server_start_meta.txt"

gen_hex() { python3 -c 'import secrets;print(secrets.token_hex(24))'; }
if [ ! -f "$G1/secrets/master.key" ]; then
  python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())' > "$G1/secrets/master.key"
  gen_hex > "$G1/secrets/enroll.key"
  printf 'G1admin%s' "$(gen_hex)" > "$G1/secrets/admin.pass"
fi
chmod 600 "$G1/secrets/"*
META_PW=$(cat "$G1/secrets/demx_w8.pass")
cat > "$OPT/config/server.env" <<ENVEOF
export DEMX_HOME=$OPT
export DEMX_LOG_DIR=$OPT/logs
export DEMX_META_URL=jdbc:dm://127.0.0.1:5248
export DEMX_META_USER=DEMX_W8
export DEMX_META_PASSWORD=$META_PW
export DEMX_PORT=18088
export DEMX_BIND_ADDRESS=127.0.0.1
export DEMX_TIMEZONE=Asia/Shanghai
export DEMX_MASTER_KEY=$(cat "$G1/secrets/master.key")
export DEMX_ENROLL_KEY=$(cat "$G1/secrets/enroll.key")
export DEMX_AUTH_ENABLED=true
export DEMX_AUTH_USER=admin
export DEMX_AUTH_PASSWORD=$(cat "$G1/secrets/admin.pass")
export DEMX_JAVA_HOME=$JDK
ENVEOF
chmod 600 "$OPT/config/server.env"
set -a; . "$OPT/config/server.env"; set +a
"$JDK/bin/java" -Xms96m -Xmx224m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=32m -XX:+UseSerialGC \
  -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai \
  -jar "$OPT/app/southgrid-dem-server.jar" > "$OPT/logs/server.out" 2>&1 < /dev/null &
echo $! > "$OPT/run/server.pid"
echo "pid=$(cat "$OPT/run/server.pid")"
echo "launch returned"
