#!/usr/bin/env bash
# 南网数据库监控平台软件采集代理安装脚本（离线包内执行）。
# 用法：sudo ./install.sh --server-url http://127.0.0.1:18080 --enroll-key <key> [--install-dir /opt/demx-agent]
# 说明：不需要 root 时可用 --install-dir 指向当前用户可写目录（如 /home/demxdev/demx-agent）。
set -euo pipefail
SRC_DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALL_DIR="/opt/demx-agent"
SERVER_URL=""
ENROLL_KEY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --server-url) SERVER_URL="${2:-}"; shift 2 ;;
    --enroll-key) ENROLL_KEY="${2:-}"; shift 2 ;;
    --install-dir) INSTALL_DIR="${2:-}"; shift 2 ;;
    -h|--help) echo "Usage: $0 --server-url URL --enroll-key KEY [--install-dir DIR]"; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done
if [ -z "$SERVER_URL" ] || [ -z "$ENROLL_KEY" ]; then
  echo "Usage: $0 --server-url URL --enroll-key KEY [--install-dir DIR]" >&2
  exit 2
fi
# 2026-12-18 复审二轮：不用 grep -q 校验（按行匹配，含换行可绕过），改用 bash 内置 case 校验全部字符；
# 生成配置也不用 sed（避免任何元字符/反斜杠转义问题）。
case "$ENROLL_KEY" in
  *[!A-Za-z0-9_-]*) echo "enroll-key 只能是 8-128 位字母、数字、下划线或连字符" >&2; exit 2 ;;
esac
if [ "${#ENROLL_KEY}" -lt 8 ] || [ "${#ENROLL_KEY}" -gt 128 ]; then
  echo "enroll-key 只能是 8-128 位字母、数字、下划线或连字符" >&2
  exit 2
fi
case "$SERVER_URL" in
  http://*|https://*) ;;
  *) echo "server-url 必须以 http:// 或 https:// 开头" >&2; exit 2 ;;
esac
case "$SERVER_URL" in
  *[!A-Za-z0-9_./:~-]*) echo "server-url 形态不合法（仅支持 http(s)://host[:port][/path]，不含空格、引号、& | \\ 或换行）" >&2; exit 2 ;;
esac
if [ "${#SERVER_URL}" -gt 300 ]; then
  echo "server-url 过长" >&2; exit 2
fi
if [ ! -f "$SRC_DIR/demx-agent.jar" ] || [ ! -f "$SRC_DIR/lib/DmJdbcDriver.jar" ]; then
  echo "离线包不完整：需要 $SRC_DIR/demx-agent.jar 与 $SRC_DIR/lib/DmJdbcDriver.jar" >&2
  exit 1
fi
mkdir -p "$INSTALL_DIR/bin" "$INSTALL_DIR/conf" "$INSTALL_DIR/data" "$INSTALL_DIR/logs" "$INSTALL_DIR/lib"
SRC_REAL="$(cd "$SRC_DIR" && pwd -P)"
DST_REAL="$(cd "$INSTALL_DIR" && pwd -P)"
if [ "$SRC_REAL" = "$DST_REAL" ]; then
  # 已把离线包解压到安装目录时直接原地配置；避免 cp 文件到自身（set -e 下会失败）
  echo "Source and install directory are the same; keeping extracted files in place"
else
  cp -f "$SRC_DIR/demx-agent.jar" "$INSTALL_DIR/demx-agent.jar"
  cp -f "$SRC_DIR/lib/DmJdbcDriver.jar" "$INSTALL_DIR/lib/DmJdbcDriver.jar"
  cp -f "$SRC_DIR/bin/"*.sh "$INSTALL_DIR/bin/"
  if [ -f "$SRC_DIR/THIRD_PARTY_NOTICES.txt" ]; then
    cp -f "$SRC_DIR/THIRD_PARTY_NOTICES.txt" "$INSTALL_DIR/THIRD_PARTY_NOTICES.txt"
  fi
fi
chmod 755 "$INSTALL_DIR/bin/"*.sh
CONF="$INSTALL_DIR/conf/agent.properties"
if [ ! -f "$CONF" ]; then
  AGENT_KEY="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
  # 先在 0700 权限的新临时文件里生成（mktemp 默认 600），写完整后再原子替换，避免以宽权限短暂落盘。
  TMP_CONF="$(mktemp "$INSTALL_DIR/conf/.agent.properties.XXXXXX")"
  chmod 600 "$TMP_CONF"
  while IFS= read -r _line || [ -n "$_line" ]; do
    _line="${_line//__ENROLL_KEY__/$ENROLL_KEY}"
    _line="${_line//__AGENT_KEY__/$AGENT_KEY}"
    case "$_line" in
      server.url=*) _line="server.url=$SERVER_URL" ;;
    esac
    printf '%s\n' "$_line"
  done < "$SRC_DIR/conf/agent.properties.template" > "$TMP_CONF"
  mv -f "$TMP_CONF" "$CONF"
  chmod 600 "$CONF"
  echo "Created $CONF (agent.key generated locally, mode 600)"
else
  chmod 600 "$CONF"
  echo "Kept existing $CONF (agent.key unchanged)"
fi
echo "Installed monitor agent to $INSTALL_DIR"
echo "Start with: $INSTALL_DIR/bin/start.sh"
