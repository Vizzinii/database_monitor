#!/usr/bin/env bash
# 停止南网数据库监控平台软件采集代理。
set -euo pipefail
APP_HOME="${DEMX_AGENT_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
PID_FILE="$APP_HOME/run/agent.pid"
if [ ! -f "$PID_FILE" ]; then
  echo "Monitor agent not running (no pid file)"
  exit 0
fi
PID="$(cat "$PID_FILE")"
if ! kill -0 "$PID" 2>/dev/null; then
  echo "Monitor agent not running (stale pid $PID); removing pid file"
  rm -f "$PID_FILE"
  exit 0
fi
kill -TERM "$PID"
for _ in $(seq 1 20); do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "Monitor agent stopped (pid $PID)"
    exit 0
  fi
  sleep 1
done
echo "Monitor agent did not stop in 20s; send SIGKILL to $PID manually if needed" >&2
exit 1
