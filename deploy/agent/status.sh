#!/usr/bin/env bash
# 查看 DEMX Agent 状态。
set -uo pipefail
APP_HOME="${DEMX_AGENT_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
PID_FILE="$APP_HOME/run/agent.pid"
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX agent RUNNING (pid $(cat "$PID_FILE")); home=$APP_HOME"
else
  echo "DEMX agent NOT RUNNING; home=$APP_HOME"
  exit 1
fi
