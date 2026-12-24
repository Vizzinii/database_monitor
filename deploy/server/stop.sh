#!/usr/bin/env bash
# 停止南网数据库监控平台软件（优雅关闭）。
set -euo pipefail
APP_HOME="${DEMX_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
PID_FILE="$APP_HOME/run/server.pid"
if [ ! -f "$PID_FILE" ]; then
  echo "南网数据库监控平台软件 not running (no pid file)"
  exit 0
fi
PID="$(cat "$PID_FILE")"
if ! kill -0 "$PID" 2>/dev/null; then
  echo "南网数据库监控平台软件 not running (stale pid $PID); removing pid file"
  rm -f "$PID_FILE"
  exit 0
fi
kill -TERM "$PID"
for _ in $(seq 1 30); do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "南网数据库监控平台软件 stopped (pid $PID)"
    exit 0
  fi
  sleep 1
done
echo "南网数据库监控平台软件 did not stop in 30s; send SIGKILL to $PID manually if needed" >&2
exit 1
