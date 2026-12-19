#!/usr/bin/env bash
# W3 全新隔离实例安装：新 schema DEMX_W3 / 新目录 /home/demxdev/w3-fresh / 新端口 18086 / 新密钥。
set -euo pipefail
ROOT=/home/demxdev/w3-fresh
PORT=18086
REPO=/home/demxdev/southgrid-dem
JDK=/opt/demx/tools/jdk-17.0.21.1+2
DISQL=/dm/dmdbms/bin/disql
META_USER=DEMX_W3
JAR="$REPO/apps/server/target/southgrid-dem-server.jar"
AGENT_JAR="$REPO/agents/demx-agent/target/demx-agent.jar"
SYSDBA_PW="${SYSDBA_PASSWORD:-}"

if [ -z "$SYSDBA_PW" ]; then echo "WARN: SYSDBA_PASSWORD not set (only needed for first schema creation)"; fi
umask 077
mkdir -p "$ROOT"/{opt/{app,bin,config,logs,run,data},agent,secrets,tmp,artifacts/agent/lib}
chmod 700 "$ROOT"

if [ ! -f "$ROOT/secrets/meta.pass" ]; then
  gen() { python3 -c 'import secrets,string; print("".join(secrets.choice(string.ascii_letters+string.digits) for _ in range(20)))'; }
  printf 'W3%s' "$(gen)" > "$ROOT/secrets/meta.pass"
  printf 'W3a%s' "$(gen)" > "$ROOT/secrets/admin.pass"
  printf 'W3i%s' "$(gen)" > "$ROOT/secrets/admin-init.pass"
  python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())' > "$ROOT/secrets/master.key"
  python3 -c 'import secrets;print("w3enr"+secrets.token_hex(12))' > "$ROOT/secrets/enroll.key"
fi
chmod 600 "$ROOT/secrets/"*
META_PW="$(cat "$ROOT/secrets/meta.pass")"
ADMIN_PW="$(cat "$ROOT/secrets/admin.pass")"
ADMIN_INIT="$(cat "$ROOT/secrets/admin-init.pass")"
MASTER="$(cat "$ROOT/secrets/master.key")"
ENROLL="$(cat "$ROOT/secrets/enroll.key")"

# ---- schema ----
printf "select 'W3READY' from dual;\n" > "$ROOT/tmp/check.sql"
if ! timeout 30 "$DISQL" "$META_USER/$META_PW@127.0.0.1:5237" < "$ROOT/tmp/check.sql" 2>&1 | grep -q W3READY; then
  printf 'CREATE USER %s IDENTIFIED BY %s DEFAULT TABLESPACE MAIN;\nGRANT RESOURCE TO %s;\nCOMMIT;\n' \
    "$META_USER" "$META_PW" "$META_USER" > "$ROOT/tmp/create.sql"
  timeout 60 "$DISQL" "SYSDBA/$SYSDBA_PW@127.0.0.1:5237" < "$ROOT/tmp/create.sql" > "$ROOT/tmp/create.out" 2>&1 || true
  if ! timeout 30 "$DISQL" "$META_USER/$META_PW@127.0.0.1:5237" < "$ROOT/tmp/check.sql" 2>&1 | grep -q W3READY; then
    echo 'FATAL: DEMX_W3 schema not connectable'; tail -3 "$ROOT/tmp/create.out" | sed "s/$META_PW/***/g"; exit 1
  fi
fi
rm -f "$ROOT/tmp/create.sql" "$ROOT/tmp/create.out" "$ROOT/tmp/check.sql"

# ---- platform ----
if [ ! -f "$JAR" ]; then echo 'FATAL: server jar missing'; exit 1; fi
if [ ! -f "$AGENT_JAR" ]; then echo 'FATAL: agent jar missing'; exit 1; fi
cp "$JAR" "$ROOT/opt/app/southgrid-dem-server.jar"
cp "$REPO/deploy/server/start.sh" "$REPO/deploy/server/stop.sh" "$REPO/deploy/server/status.sh" "$ROOT/opt/bin/"
chmod 755 "$ROOT/opt/bin/"*.sh
cat > "$ROOT/opt/config/server.env" <<ENVEOF
# W3 fresh isolated instance env (600; generated; NOT in repo/evidence)
export DEMX_HOME=$ROOT/opt
export DEMX_LOG_DIR=$ROOT/opt/logs
export DEMX_DATA_DIR=$ROOT/opt/data
export DEMX_META_URL='jdbc:dm://127.0.0.1:5237'
export DEMX_META_USER='$META_USER'
export DEMX_META_PASSWORD='$META_PW'
export DEMX_PORT='$PORT'
export DEMX_BIND_ADDRESS='127.0.0.1'
export DEMX_TIMEZONE='Asia/Shanghai'
export DEMX_MASTER_KEY='$MASTER'
export DEMX_ENROLL_KEY='$ENROLL'
export DEMX_AUTH_ENABLED='true'
export DEMX_AUTH_USER='admin'
export DEMX_AUTH_PASSWORD='$ADMIN_INIT'
export DEMX_JAVA_HOME='$JDK'
ENVEOF
chmod 600 "$ROOT/opt/config/server.env"
chmod 755 "$ROOT/opt/bin/"*.sh

if ss -lntp 2>/dev/null | grep -q ":$PORT "; then
  echo "platform already running on $PORT; skip start"
else
  DEMX_HOME="$ROOT/opt" bash "$ROOT/opt/bin/start.sh" > "$ROOT/install-platform-start.log" 2>&1 || {
    echo 'FATAL: platform start failed'; tail -40 "$ROOT/opt/logs/server.out" || true; exit 1; }
  tail -2 "$ROOT/install-platform-start.log"
fi

# ---- agent ----
PKG="$ROOT/artifacts/agent"
mkdir -p "$PKG/bin" "$PKG/conf" "$PKG/lib"
cp "$AGENT_JAR" "$PKG/demx-agent.jar"
cp "$REPO/libs/DmJdbcDriver.jar" "$PKG/lib/"
cp "$REPO/deploy/agent/install.sh" "$PKG/install.sh"
cp "$REPO/deploy/agent/"*.sh "$PKG/bin/" 2>/dev/null || true
cp "$REPO/deploy/agent/agent.properties.template" "$PKG/conf/" 2>/dev/null || true
cp "$REPO/THIRD_PARTY_NOTICES.txt" "$PKG/" 2>/dev/null || true
chmod 755 "$PKG/install.sh" "$PKG/bin/"*.sh 2>/dev/null || true
bash "$PKG/install.sh" --server-url "http://127.0.0.1:$PORT" --enroll-key "$ENROLL" --install-dir "$ROOT/agent" > "$ROOT/install-agent.log" 2>&1 || {
  echo 'FATAL: agent install failed'; tail -20 "$ROOT/install-agent.log"; exit 1; }
bash "$ROOT/agent/bin/start.sh" > "$ROOT/install-agent-start.log" 2>&1 || {
  echo 'FATAL: agent start failed'; tail -20 "$ROOT/agent/logs/agent.log" || true; exit 1; }
echo 'W3_FRESH_INSTALL_OK'
ls "$ROOT"/secrets