#!/usr/bin/env bash
# DEMX 平台（Spring Boot 3 / Java 17）启动脚本 —— 测试机内存受限，显式限制堆。
set -euo pipefail
# 安装根目录只认调用者显式设置的 DEMX_HOME（默认 /opt/demx）；server.env 里的 DEMX_HOME 不会移动根目录。
APP_HOME="${DEMX_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
ENV_FILE="$APP_HOME/config/server.env"
if [ -f "$ENV_FILE" ]; then
  set -a
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set +a
fi
export DEMX_HOME="$APP_HOME"
export DEMX_LOG_DIR="${DEMX_LOG_DIR:-$APP_HOME/logs}"
JAVA_HOME="${DEMX_JAVA_HOME:-$APP_HOME/tools/jdk-17.0.21.1+2}"
JAR="$APP_HOME/app/southgrid-dem-server.jar"
PID_FILE="$APP_HOME/run/server.pid"
LOG="${DEMX_LOG_DIR:-$APP_HOME/logs}/server.out"
PORT="${DEMX_PORT:-18080}"
# 2026-12-18 复审二轮：健康检查地址跟随 DEMX_BIND_ADDRESS（只监听非回环地址时不能硬连 127.0.0.1）
BIND="${DEMX_BIND_ADDRESS:-127.0.0.1}"
case "$BIND" in
  0.0.0.0|127.0.0.1|localhost) HEALTH_HOST="127.0.0.1" ;;
  ::|::0) HEALTH_HOST="[::1]" ;;
  *:*) HEALTH_HOST="[$BIND]" ;;
  *) HEALTH_HOST="$BIND" ;;
esac
# W1.2：TLS 开启时健康检查走 https（自签测试证书需 -k）；默认 http。
if [ "${DEMX_TLS_ENABLED:-false}" = "true" ]; then HEALTH_SCHEME="https"; else HEALTH_SCHEME="http"; fi
HEALTH_URL="${HEALTH_SCHEME}://${HEALTH_HOST}:${PORT}/api/health"
CURL_TLS=()
if [ "$HEALTH_SCHEME" = "https" ]; then CURL_TLS=(-k); fi
mkdir -p "$APP_HOME/run" "$APP_HOME/logs" "$DEMX_LOG_DIR"
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX platform already running (pid $(cat "$PID_FILE"))"
  exit 0
fi
if [ ! -f "$JAR" ]; then
  echo "Missing application jar: $JAR" >&2
  exit 1
fi
# 2026-12-18 复审二轮：先检查 JDK 17 可执行文件再启动，给出可诊断的错误
if [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "JDK 17 executable not found: $JAVA_HOME/bin/java (set DEMX_JAVA_HOME or install JDK 17)" >&2
  exit 1
fi
if ss -lntp 2>/dev/null | grep -q ":${PORT} "; then
  echo "Port ${PORT} is already in use" >&2
  exit 1
fi
export JAVA_HOME
# R4.3：支持 DEMX_JAVA_OPTS 覆盖（字按空白切分为数组；默认值与旧版一致）。
DEFAULT_JAVA_OPTS="-Xms128m -Xmx320m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -XX:+UseSerialGC"
read -r -a DEMX_JAVA_OPTS_ARR <<< "${DEMX_JAVA_OPTS:-$DEFAULT_JAVA_OPTS}"
nohup setsid "$JAVA_HOME/bin/java" \
  "${DEMX_JAVA_OPTS_ARR[@]}" \
  -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai \
  -jar "$JAR" > "$LOG" 2>&1 < /dev/null &
echo $! > "$PID_FILE"
for _ in $(seq 1 90); do
  if curl -fsS "${CURL_TLS[@]}" --max-time 2 "$HEALTH_URL" >/dev/null 2>&1; then
    echo "DEMX platform started (pid $(cat "$PID_FILE")) at ${HEALTH_SCHEME}://${HEALTH_HOST}:${PORT}/"
    exit 0
  fi
  if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "DEMX platform process exited during startup" >&2
    tail -n 80 "$LOG" >&2 || true
    exit 1
  fi
  sleep 1
done
echo "DEMX platform start timed out; see $LOG" >&2
tail -n 80 "$LOG" >&2 || true
exit 1
