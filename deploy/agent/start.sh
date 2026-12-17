#!/usr/bin/env bash
# 启动 DEMX Agent（仅主动出站；不监听任何入站端口；显式限制堆）。
set -euo pipefail
APP_HOME="${DEMX_AGENT_HOME:-$(cd "$(dirname "$0")/.." && pwd)}"
JAVA_HOME="${DEMX_JAVA_HOME:-/opt/demx/tools/jdk-17.0.21.1+2}"
PID_FILE="$APP_HOME/run/agent.pid"
LOG="$APP_HOME/logs/agent.log"
CONF="$APP_HOME/conf/agent.properties"
mkdir -p "$APP_HOME/run" "$APP_HOME/logs" "$APP_HOME/data"
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX agent already running (pid $(cat "$PID_FILE"))"
  exit 0
fi
if [ ! -f "$CONF" ]; then
  echo "Missing config: $CONF (run install.sh first)" >&2
  exit 1
fi
if [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "JDK 17 not found at $JAVA_HOME (set DEMX_JAVA_HOME)" >&2
  exit 1
fi
export JAVA_HOME
nohup setsid "$JAVA_HOME/bin/java" \
  -Xms64m -Xmx128m -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:+UseSerialGC \
  -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai \
  -Ddemx.agent.home="$APP_HOME" \
  -cp "$APP_HOME/demx-agent.jar:$APP_HOME/lib/DmJdbcDriver.jar" \
  com.southgrid.demx.agent.AgentMain >> "$LOG" 2>&1 < /dev/null &
echo $! > "$PID_FILE"
sleep 2
if kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "DEMX agent started (pid $(cat "$PID_FILE")); log: $LOG"
else
  echo "DEMX agent exited during startup; see $LOG" >&2
  tail -n 40 "$LOG" >&2 || true
  exit 1
fi
