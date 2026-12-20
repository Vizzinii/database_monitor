#!/usr/bin/env bash
# DEMX W4 安装/升级公共函数（被 deploy/install/*.sh source）
# 只做参数/路径/健康检查；不打印任何口令/密钥。
demx_log() { printf '[demx %s] %s\n' "$(date '+%F %T')" "$*"; }
demx_die() { printf '[demx ERROR] %s\n' "$*" >&2; exit 1; }
# print a value single-quoted for safe shell/env-file embedding
demx_sq() { local s=${1//\'/\'\\\'\'}; printf "'%s'" "$s"; }
demx_sha256() { sha256sum "$1" | awk '{print $1}'; }
demx_read_secret() {
  local f=$1 name=${2:-secret}
  [ -f "$f" ] || demx_die "$name 文件不存在: $f"
  [ -r "$f" ] || demx_die "$name 文件不可读: $f"
  local v; v=$(cat "$f"); v=${v%$'\r'}
  [ -n "$v" ] || demx_die "$name 文件为空: $f"
  case "$v" in *$'\n'*) demx_die "$name 文件只能包含一行" ;; esac
  printf '%s' "$v"
}
demx_port_listening() {
  local port=$1
  if command -v ss >/dev/null 2>&1; then
    ss -ltn 2>/dev/null | awk 'NR>1{print $4}' | grep -Eq "(^|:)${port}$"
  else
    (exec 3<>/dev/tcp/127.0.0.1/"$port") >/dev/null 2>&1
  fi
}
demx_jdbc_hostport() {
  local url=$1
  local hp=${url#jdbc:dm://}
  hp=${hp%%[/?#]*}
  [ -n "$hp" ] || return 1
  case "$hp" in *:*) printf '%s' "$hp" ;; *) printf '%s:5236' "$hp" ;; esac
}
demx_java_major() {
  local out; out=$("$1/bin/java" -version 2>&1 | head -1 || true)
  local v; v=$(printf '%s' "$out" | sed -n 's/.*version "\([^"]*\)".*/\1/p')
  [ -n "$v" ] || return 1
  case "$v" in 1.*) printf '%s' "${v#1.}" | cut -d. -f1 ;; *) printf '%s' "$v" | cut -d. -f1 ;; esac
}
# Load an env file in a subshell-safe way for key echo
demx_env_value() {
  local file=$1 key=$2
  ( set -a; . "$file" >/dev/null 2>&1; set +a; printf '%s' "${!key:-}" )
}
# Compute health URL parts from install env file (echo "scheme host port")
demx_health_parts() {
  local envfile=$1 port bind scheme host
  port=$(demx_env_value "$envfile" DEMX_PORT); port=${port:-18080}
  bind=$(demx_env_value "$envfile" DEMX_BIND_ADDRESS); bind=${bind:-127.0.0.1}
  case "$bind" in 0.0.0.0|127.0.0.1|localhost) host=127.0.0.1 ;; ::|::0) host='[::1]' ;; *:*) host="[$bind]" ;; *) host=$bind ;; esac
  if [ "$(demx_env_value "$envfile" DEMX_TLS_ENABLED)" = true ]; then scheme=https; else scheme=http; fi
  printf '%s %s %s\n' "$scheme" "$host" "$port"
}
demx_curl_health() {
  local envfile=$1 timeout=${2:-3} parts scheme host port
  parts=$(demx_health_parts "$envfile"); read -r scheme host port <<< "$parts"
  local url="${scheme}://${host}:${port}/api/health"
  if [ "$scheme" = https ]; then curl -k -fsS --max-time "$timeout" "$url" >/dev/null 2>&1; else curl -fsS --max-time "$timeout" "$url" >/dev/null 2>&1; fi
}
demx_wait_health() {
  local envfile=$1 secs=${2:-90} i=0
  while [ "$i" -lt "$secs" ]; do
    if demx_curl_health "$envfile" 2; then return 0; fi
    sleep 1; i=$((i+1))
  done
  return 1
}
demx_read_info() { [ -f "$1/.demx-install-info" ] && ( . "$1/.demx-install-info"; printf '%s' "${SERVICE_MODE:-process}" ) || printf process; }
demx_service_name() { [ -f "$1/.demx-install-info" ] && ( . "$1/.demx-install-info"; printf '%s' "${SERVICE_NAME:-}" ) || true; }
demx_stop_platform() {
  local root=$1
  if [ "$(demx_read_info "$root")" = systemd ]; then
    local svc; svc=$(demx_service_name "$root"); [ -n "$svc" ] || demx_die '缺少 SERVICE_NAME 安装元数据'
    if [ "$(id -u)" = 0 ]; then systemctl stop "$svc" || true; else sudo -n systemctl stop "$svc" || true; fi
  else
    DEMX_HOME="$root" bash "$root/bin/stop.sh" || true
  fi
}
demx_start_platform() {
  local root=$1
  if [ "$(demx_read_info "$root")" = systemd ]; then
    local svc; svc=$(demx_service_name "$root")
    if [ "$(id -u)" = 0 ]; then systemctl start "$svc"; else sudo -n systemctl start "$svc"; fi
  else
    DEMX_HOME="$root" bash "$root/bin/start.sh"
  fi
}
# W4 复审 P1-5：把 CONN 行 + SQL 文件经 600 临时文件喂给 'disql /nolog' 的 stdin（口令永不进 argv/ps）。
# 用法: demx_disql_stdin <disql> <user> <password> <hostport> <sql-file(不含 CONN，含 EXIT 也可)> [timeout-sec]
# stdout/stderr 原样输出；返回 disql 退出码。
demx_disql_stdin() {
  local disql=$1 user=$2 pw=$3 hp=$4 sqlfile=$5 tmo=${6:-30}
  local tf rc
  tf=$(mktemp) || return 1
  chmod 600 "$tf"
  { printf 'CONN %s/%s@%s\n' "$user" "$pw" "$hp"; cat "$sqlfile"; } > "$tf"
  timeout "$tmo" "$disql" /nolog < "$tf"
  rc=$?
  rm -f "$tf"
  return $rc
}
demx_db_query_scalar() {
  # args: disql user password hostport sql ; prints trimmed scalar from output if possible (best-effort)
  local disql=$1 user=$2 pw=$3 hp=$4 sql=$5 tf out
  tf=$(mktemp); chmod 600 "$tf"
  printf '%s\nEXIT\n' "$sql" > "$tf"
  out=$(demx_disql_stdin "$disql" "$user" "$pw" "$hp" "$tf" 30 2>&1) || true
  rm -f "$tf"
  printf '%s\n' "$out" | tr -d '\r' | grep -Ev '^$|^SQL>|^-+$|^行号|^服务器|^登录使用|^已用时间|^disql' | tail -8
}
