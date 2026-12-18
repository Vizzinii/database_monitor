#!/usr/bin/env bash
# 查看 DEMX 平台状态。
set -uo pipefail
APP_HOME="${DEMX_HOME:-/opt/demx}"
ENV_FILE="$APP_HOME/config/server.env"
if [ -f "$ENV_FILE" ]; then
  # 读取 server.env 中的 DEMX_PORT 等（不打印）；不改变已确定的安装根目录。
  set -a
  . "$ENV_FILE" 2>/dev/null || true
  set +a
fi
PORT="${DEMX_PORT:-18080}"
PID_FILE="$APP_HOME/run/server.pid"
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX platform RUNNING (pid $(cat "$PID_FILE"))"
  curl -fsS --max-time 3 "http://127.0.0.1:${PORT}/api/health" || true
  echo
else
  echo "DEMX platform NOT RUNNING"
  exit 1
fi
