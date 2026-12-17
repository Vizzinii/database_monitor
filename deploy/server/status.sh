#!/usr/bin/env bash
# 查看 DEMX 平台状态。
set -uo pipefail
APP_HOME="${DEMX_HOME:-/opt/demx}"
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
