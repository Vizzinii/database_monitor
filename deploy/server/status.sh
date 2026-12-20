#!/usr/bin/env bash
# 查看 DEMX 平台状态。
set -uo pipefail
APP_HOME="${DEMX_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
ENV_FILE="$APP_HOME/config/server.env"
if [ -f "$ENV_FILE" ]; then
  # 读取 server.env 中的 DEMX_PORT 等（不打印）；不改变已确定的安装根目录。
  set -a
  . "$ENV_FILE" 2>/dev/null || true
  set +a
fi
PORT="${DEMX_PORT:-18080}"
# 与 start.sh 相同的健康检查地址推导（DEMX_BIND_ADDRESS 改非回环地址时不能硬连 127.0.0.1）
BIND="${DEMX_BIND_ADDRESS:-127.0.0.1}"
case "$BIND" in
  0.0.0.0|127.0.0.1|localhost) HEALTH_HOST="127.0.0.1" ;;
  ::|::0) HEALTH_HOST="[::1]" ;;
  *:*) HEALTH_HOST="[$BIND]" ;;
  *) HEALTH_HOST="$BIND" ;;
esac
# W1.2：TLS 开启时状态检查走 https（自签测试证书用 curl -k）。
if [ "${DEMX_TLS_ENABLED:-false}" = "true" ]; then HEALTH_SCHEME="https"; else HEALTH_SCHEME="http"; fi
HEALTH_URL="${HEALTH_SCHEME}://${HEALTH_HOST}:${PORT}/api/health"
CURL_TLS=()
if [ "$HEALTH_SCHEME" = "https" ]; then CURL_TLS=(-k); fi
PID_FILE="$APP_HOME/run/server.pid"
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX platform RUNNING (pid $(cat "$PID_FILE"))"
  curl -fsS "${CURL_TLS[@]}" --max-time 3 "$HEALTH_URL" || true
  echo
else
  echo "DEMX platform NOT RUNNING"
  exit 1
fi
