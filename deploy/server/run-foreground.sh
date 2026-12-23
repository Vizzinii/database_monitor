#!/usr/bin/env bash
# DEMX 平台前台启动（systemd Type=simple 或容器）；与 start.sh 相同的 JVM 参数与健康语义。
# 安装根目录：优先 DEMX_HOME，否则由脚本所在 bin/ 的上一级推导（可复制到任意目录运行）。
set -euo pipefail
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
JAVA_HOME="${DEMX_JAVA_HOME:-${JAVA_HOME:-$APP_HOME/tools/jdk-17.0.21.1+2}}"
JAR="$APP_HOME/app/southgrid-dem-server.jar"
[ -x "$JAVA_HOME/bin/java" ] || { echo "JDK 17 executable not found: $JAVA_HOME/bin/java (set DEMX_JAVA_HOME)" >&2; exit 1; }
[ -f "$JAR" ] || { echo "Missing application jar: $JAR" >&2; exit 1; }
export JAVA_HOME
# R4.3：支持 DEMX_JAVA_OPTS 覆盖；日志目录与其他 server 脚本一致（DEMX_LOG_DIR 仅影响 platform 配置，此处不改）。
DEFAULT_JAVA_OPTS="-Xms128m -Xmx320m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -XX:+UseSerialGC"
read -r -a DEMX_JAVA_OPTS_ARR <<< "${DEMX_JAVA_OPTS:-$DEFAULT_JAVA_OPTS}"
exec "$JAVA_HOME/bin/java" "${DEMX_JAVA_OPTS_ARR[@]}" -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai -jar "$JAR"
