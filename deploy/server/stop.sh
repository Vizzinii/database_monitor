#!/usr/bin/env bash
# 停止 DEMX 平台（优雅关闭；pid 文件在 /opt/demx/run/server.pid）。
set -euo pipefail
APP_HOME="${DEMX_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
PID_FILE="$APP_HOME/run/server.pid"
if [ ! -f "$PID_FILE" ]; then
  echo "DEMX platform not running (no pid file)"
  exit 0
fi
PID="$(cat "$PID_FILE")"
if ! kill -0 "$PID" 2>/dev/null; then
  echo "DEMX platform not running (stale pid $PID); removing pid file"
  rm -f "$PID_FILE"
  exit 0
fi
kill -TERM "$PID"
for _ in $(seq 1 30); do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "DEMX platform stopped (pid $PID)"
    exit 0
  fi
  sleep 1
done
echo "DEMX platform did not stop in 30s; send SIGKILL to $PID manually if needed" >&2
exit 1
