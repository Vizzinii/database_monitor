#!/usr/bin/env bash
# DEMX W4 平台离线安装器（非交互；幂等/可重试；失败清理仅限本脚本新建的安装目录）。
# 不依赖公网/Docker；只用 JDK17、DM8 disql/dexp（可选）与系统自带工具。
set -euo pipefail
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
. "$SCRIPT_DIR/lib.sh"
usage() {
  cat <<'EOF'
用法: install-platform.sh --install-dir DIR --port PORT --jdbc-url URL --meta-user USER \
        --meta-password-file FILE --master-key-file FILE --enroll-key-file FILE \
        --admin-init-password-file FILE --java-home DIR --jar FILE [选项]

必填:
  --install-dir DIR            安装根目录（新建；如 /srv/demx 或 /home/demxdev/w4-fresh）
  --port N                     平台监听端口（默认 18090；必须未被占用）
  --jdbc-url URL               元数据库 JDBC URL（默认 jdbc:dm://127.0.0.1:5237）
  --meta-user USER             元数据库 schema 用户
  --meta-password-file FILE    该 schema 口令（600 权限、非同步目录；不从命令行传口令）
  --master-key-file FILE       32 字节主密钥 base64（600）
  --enroll-key-file FILE       Agent 首次注册安装密钥（600）
  --admin-init-password-file FILE  初始管理员口令文件（600；仅首次引导用，首次改密后失效）
  --java-home DIR              JDK17 安装目录
  --jar FILE                   平台可执行 jar（southgrid-dem-server.jar）

可选:
  --bind ADDR                  监听地址（默认 127.0.0.1）
  --admin-user NAME            初始管理员名（默认 admin）
  --data-dir DIR               数据目录（报告/资源包；默认 INSTALL_DIR/data）
  --log-dir DIR                日志目录（默认 INSTALL_DIR/logs）
  --backup-dir DIR             备份根目录（默认 INSTALL_DIR/backups）
  --create-schema --sysdba-password-file FILE   首次自动建 DM8 schema（需要 SYSDBA 口令文件）
  --disql PATH                 disql 路径（默认 /dm/dmdbms/bin/disql）
  --systemd [--service-name N] 安装并启动 systemd 单元（需要 root 或免密 sudo；默认名 demx-platform）
  --server-scripts-dir DIR     start/stop/status/run-foreground 脚本来源目录（默认发布包 deploy/server）
  --allow-nonempty-dir         允许安装到已有内容的非本产品目录（不删除其中任何文件）
  --skip-db-check              跳过 DB 连通预检查（仅离线演练；不推荐）
  -h|--help

退出码: 0 成功；非 0 失败。失败时仅当安装目录由本次新建才清理它；外部 data/log 目录不删。
EOF
}
INSTALL_DIR='' PORT=18090 BIND='127.0.0.1' JDBC_URL='jdbc:dm://127.0.0.1:5237' META_USER='' META_PW_FILE=''
MASTER_FILE='' ENROLL_FILE='' ADMIN_USER='admin' ADMIN_INIT_FILE='' JAVA_HOME_ARG='' JAR='' DISQL='/dm/dmdbms/bin/disql'
SYS_PW_FILE='' CREATE_SCHEMA=0 USE_SYSTEMD=0 SERVICE_NAME='demx-platform' DATA_DIR='' LOG_DIR='' BACKUP_DIR=''
SERVER_SCRIPTS_DIR='' ALLOW_NONEMPTY=0 SKIP_DB_CHECK=0
MODE=process
INSTALL_UNIT_CREATED=0
while [ $# -gt 0 ]; do
  case "$1" in
    --install-dir) INSTALL_DIR=${2:?}; shift 2 ;;
    --port) PORT=${2:?}; shift 2 ;;
    --bind) BIND=${2:?}; shift 2 ;;
    --jdbc-url) JDBC_URL=${2:?}; shift 2 ;;
    --meta-user) META_USER=${2:?}; shift 2 ;;
    --meta-password-file) META_PW_FILE=${2:?}; shift 2 ;;
    --master-key-file) MASTER_FILE=${2:?}; shift 2 ;;
    --enroll-key-file) ENROLL_FILE=${2:?}; shift 2 ;;
    --admin-user) ADMIN_USER=${2:?}; shift 2 ;;
    --admin-init-password-file) ADMIN_INIT_FILE=${2:?}; shift 2 ;;
    --java-home) JAVA_HOME_ARG=${2:?}; shift 2 ;;
    --jar) JAR=${2:?}; shift 2 ;;
    --disql) DISQL=${2:?}; shift 2 ;;
    --sysdba-password-file) SYS_PW_FILE=${2:?}; shift 2 ;;
    --create-schema) CREATE_SCHEMA=1; shift ;;
    --systemd) USE_SYSTEMD=1; shift ;;
    --service-name) SERVICE_NAME=${2:?}; shift 2 ;;
    --data-dir) DATA_DIR=${2:?}; shift 2 ;;
    --log-dir) LOG_DIR=${2:?}; shift 2 ;;
    --backup-dir) BACKUP_DIR=${2:?}; shift 2 ;;
    --server-scripts-dir) SERVER_SCRIPTS_DIR=${2:?}; shift 2 ;;
    --allow-nonempty-dir) ALLOW_NONEMPTY=1; shift ;;
    --skip-db-check) SKIP_DB_CHECK=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;;
  esac
done
for req in INSTALL_DIR META_USER META_PW_FILE MASTER_FILE ENROLL_FILE ADMIN_INIT_FILE JAVA_HOME_ARG JAR; do
  [ -n "${!req}" ] || { echo "缺少必填参数: $req" >&2; usage >&2; exit 2; }
done
case "$PORT" in ''|*[!0-9]*) demx_die "--port 必须为数字" ;; esac
[ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] || demx_die '--port 范围 1-65535'
[[ "$META_USER" =~ ^[A-Za-z][A-Za-z0-9_]{0,20}$ ]] || demx_die '--meta-user 仅允许字母开头、字母数字下划线、<=21 字符'
[[ "$ADMIN_USER" =~ ^[A-Za-z0-9_.-]{2,40}$ ]] || demx_die '--admin-user 仅允许字母数字_.-、2-40 字符'
[[ "$SERVICE_NAME" =~ ^[A-Za-z0-9_.-]{1,60}$ ]] || demx_die '--service-name 非法'
INSTALL_DIR=$(readlink -m "$INSTALL_DIR")
JAR=$(readlink -f "$JAR" 2>/dev/null || true)
[ -f "$JAR" ] || demx_die "平台 jar 不存在: $JAR"
JAVA_HOME_ARG=$(readlink -f "$JAVA_HOME_ARG" 2>/dev/null || true)
[ -x "$JAVA_HOME_ARG/bin/java" ] || demx_die "JDK17 java 不存在: $JAVA_HOME_ARG/bin/java"
[ -d "$INSTALL_DIR" ] && INITIAL_EXISTED=1 || INITIAL_EXISTED=0
demx_log '== 1/6 预检查 =='
OS_NAME=$(uname -s 2>/dev/null || echo unknown)
[ "$OS_NAME" = Linux ] || demx_die "平台服务端仅支持 Linux 部署（当前 $OS_NAME）"
for c in sha256sum curl ss timeout awk sed grep tar; do command -v "$c" >/dev/null 2>&1 || demx_die "缺少命令: $c"; done
JMAJOR=$(demx_java_major "$JAVA_HOME_ARG" || true)
[ -n "$JMAJOR" ] || demx_die '无法读取 java 版本'
[ "$JMAJOR" -ge 17 ] || demx_die "需要 JDK 17+（当前 $JMAJOR）"
[ "$JMAJOR" = 17 ] || demx_log "WARN: 检测到 JDK $JMAJOR（建议 17）"
if demx_port_listening "$PORT"; then demx_die "端口 $PORT 已被占用"; fi
mkdir -p "$(dirname "$INSTALL_DIR")" 2>/dev/null || true
[ -d "$(dirname "$INSTALL_DIR")" ] || demx_die "安装父目录不存在: $(dirname "$INSTALL_DIR")"
AVAIL_MB=$(df -Pm "$(dirname "$INSTALL_DIR")" | awk 'NR==2{print $4}')
[ "${AVAIL_MB:-0}" -ge 200 ] || demx_die "磁盘剩余不足 200MB（当前 ${AVAIL_MB}MB）"
if [ -f "$INSTALL_DIR/.demx-installed" ]; then demx_die "$INSTALL_DIR 已安装（upgrade 请用 upgrade-platform.sh）"; fi
if [ "$INITIAL_EXISTED" = 1 ] && [ "$ALLOW_NONEMPTY" != 1 ] && [ -n "$(ls -A "$INSTALL_DIR" 2>/dev/null | head -1)" ]; then demx_die "安装目录非空且不是本产品安装：$INSTALL_DIR（确认后用 --allow-nonempty-dir）"; fi
if [ "$USE_SYSTEMD" = 1 ]; then
  if [ "$(id -u)" != 0 ]; then sudo -n true 2>/dev/null || demx_die '--systemd 需要 root 或免密 sudo'; fi
  command -v systemctl >/dev/null 2>&1 || demx_die '--systemd 需要 systemctl'
  [ "$(systemctl --version 2>/dev/null | head -1 | awk '{print $2}' | cut -d. -f1)" -ge 200 ] || demx_die 'systemd 不可用'
fi
META_PW=$(demx_read_secret "$META_PW_FILE" 'meta-password' )
MASTER=$(demx_read_secret "$MASTER_FILE" 'master-key' )
ENROLL=$(demx_read_secret "$ENROLL_FILE" 'enroll-key' )
ADMIN_INIT=$(demx_read_secret "$ADMIN_INIT_FILE" 'admin-init-password' )
HP=$(demx_jdbc_hostport "$JDBC_URL") || demx_die "无法解析 JDBC URL: $JDBC_URL"
db_probe() {
  # W4 复审 P1-5：disql 以 /nolog 启动，CONN 凭据只经 600 临时文件的 stdin 输入，不进 argv（ps 不可见）。
  local tf out
  tf=$(mktemp); chmod 600 "$tf"
  printf 'SELECT 20261220 AS DEMX_PROBE FROM DUAL;\nEXIT\n' > "$tf"
  out=$(demx_disql_stdin "$DISQL" "$META_USER" "$1" "$HP" "$tf" 20 2>&1) || true
  rm -f "$tf"
  case "$out" in *20261220*) return 0 ;; *) return 1 ;; esac
}
DB_OK=0
if [ "$SKIP_DB_CHECK" != 1 ]; then
  [ -x "$DISQL" ] || demx_die "找不到 disql: $DISQL（用 --disql 指定，或 --skip-db-check 跳过）"
  if db_probe "$META_PW"; then DB_OK=1; demx_log "DB 连通预检查通过（schema $META_USER）"
  elif [ "$CREATE_SCHEMA" = 1 ]; then
    [ -n "$SYS_PW_FILE" ] || demx_die '--create-schema 需要 --sysdba-password-file'
    [[ "$META_PW" =~ ^[A-Za-z][A-Za-z0-9_]{7,63}$ ]] || demx_die '自动建 schema 时 meta 口令仅允许字母开头的字母/数字/下划线（8-64，避免 SQL 元字符）'
    SYS_PW=$(demx_read_secret "$SYS_PW_FILE" 'sysdba-password')
    # R4.3：不再覆盖/清除 install_cleanup 的 EXIT trap；临时 SQL 由 install_cleanup 统一清理。
    TMP_SQL=$(mktemp)
    printf 'CREATE USER %s IDENTIFIED BY %s DEFAULT TABLESPACE MAIN;\nGRANT RESOURCE TO %s;\nCOMMIT;\nEXIT\n' "$META_USER" "$META_PW" "$META_USER" > "$TMP_SQL"
    chmod 600 "$TMP_SQL"
    if ! demx_disql_stdin "$DISQL" SYSDBA "$SYS_PW" "$HP" "$TMP_SQL" 60 >/dev/null 2>&1; then
      demx_die '创建 schema 失败（检查 SYSDBA 口令/权限/DM 服务；未打印敏感输出）'
    fi
    rm -f "$TMP_SQL"; TMP_SQL=''
    if db_probe "$META_PW"; then DB_OK=1; demx_log "已创建 schema $META_USER 且连通";
    else demx_die 'schema 创建后仍无法登录（可能已存在且口令不同）'; fi
  else demx_die 'DB 连通预检查失败（schema 不存在/口令错误/DM 不可达；首次可加 --create-schema --sysdba-password-file）'; fi
else demx_log 'WARN: 已按要求跳过 DB 连通预检查'; fi
DATA_DIR=${DATA_DIR:-$INSTALL_DIR/data}; LOG_DIR=${LOG_DIR:-$INSTALL_DIR/logs}; BACKUP_DIR=${BACKUP_DIR:-$INSTALL_DIR/backups}
DATA_DIR=$(readlink -m "$DATA_DIR"); LOG_DIR=$(readlink -m "$LOG_DIR"); BACKUP_DIR=$(readlink -m "$BACKUP_DIR")
[ -n "$SERVER_SCRIPTS_DIR" ] || SERVER_SCRIPTS_DIR="$SCRIPT_DIR/../../deploy/server"
[ -f "$SERVER_SCRIPTS_DIR/start.sh" ] && [ -f "$SERVER_SCRIPTS_DIR/run-foreground.sh" ] || demx_die "服务端脚本目录缺 start.sh/run-foreground.sh: $SERVER_SCRIPTS_DIR"
demx_log "参数摘要（不含口令/密钥）: installDir=$INSTALL_DIR port=$PORT bind=$BIND jdbc=$JDBC_URL metaUser=$META_USER"
demx_log "  javaHome=$JAVA_HOME_ARG jar=$(sha256sum "$JAR" | awk '{print $1}') dataDir=$DATA_DIR logDir=$LOG_DIR backupDir=$BACKUP_DIR systemd=$USE_SYSTEMD service=$SERVICE_NAME"
demx_log '== 2/6 创建目录与复制二进制 =='
CREATED_NOW=0; [ -d "$INSTALL_DIR" ] || CREATED_NOW=1
# R4.3：安装失败清理必须先停掉本次拉起的服务（进程模式 stop.sh / systemd 模式 disable --now 并删本次 unit），
# 再按需删本次新建的安装目录；否则会留下占端口的僵尸 JVM 或让 systemd 每 5 秒重启一个已删的程序。
install_cleanup() {
  local rc=$?
  [ -n "${TMP_SQL:-}" ] && rm -f -- "$TMP_SQL"
  [ "$rc" -eq 0 ] && return 0
  [ -f "$INSTALL_DIR/.demx-installing" ] || return 0
  if [ "$MODE" = systemd ] && [ "$INSTALL_UNIT_CREATED" = 1 ]; then
    demx_log "安装失败：停止并删除本次创建的 systemd 单元 $SERVICE_NAME"
    if [ "$(id -u)" = 0 ]; then
      systemctl disable --now "$SERVICE_NAME" >/dev/null 2>&1 || true
      rm -f "/etc/systemd/system/$SERVICE_NAME.service"
      systemctl daemon-reload >/dev/null 2>&1 || true
    else
      sudo -n systemctl disable --now "$SERVICE_NAME" >/dev/null 2>&1 || true
      sudo -n rm -f "/etc/systemd/system/$SERVICE_NAME.service"
      sudo -n systemctl daemon-reload >/dev/null 2>&1 || true
    fi
  elif [ -f "$INSTALL_DIR/bin/stop.sh" ]; then
    demx_log "安装失败：停止本次启动的平台进程"
    DEMX_HOME="$INSTALL_DIR" bash "$INSTALL_DIR/bin/stop.sh" >/dev/null 2>&1 || true
  fi
  if [ "$CREATED_NOW" = 1 ]; then demx_log "清理本次新建的安装目录 $INSTALL_DIR"; rm -rf -- "$INSTALL_DIR"; fi
}
trap install_cleanup EXIT
umask 077
mkdir -p "$INSTALL_DIR"/{app,bin,config,logs,run,backups,tmp} "$INSTALL_DIR"
mkdir -p "$DATA_DIR" "$LOG_DIR" "$BACKUP_DIR"
chmod 700 "$INSTALL_DIR" "$INSTALL_DIR/config" "$INSTALL_DIR/backups" "$DATA_DIR" "$LOG_DIR" "$BACKUP_DIR"
touch "$INSTALL_DIR/.demx-installing"
install -m 644 "$JAR" "$INSTALL_DIR/app/southgrid-dem-server.jar"
for s in start.sh stop.sh status.sh run-foreground.sh; do install -m 755 "$SERVER_SCRIPTS_DIR/$s" "$INSTALL_DIR/bin/$s"; done
if [ -f "$SCRIPT_DIR/upgrade-platform.sh" ]; then install -m 755 "$SCRIPT_DIR/upgrade-platform.sh" "$INSTALL_DIR/bin/upgrade-platform.sh"; install -m 755 "$SCRIPT_DIR/lib.sh" "$INSTALL_DIR/bin/lib.sh"; fi
# R4.3：安装器此前漏复制 restore/uninstall，安装后端到端恢复/卸载入口缺失。
for s in restore-platform.sh uninstall-platform.sh; do [ -f "$SCRIPT_DIR/$s" ] && install -m 755 "$SCRIPT_DIR/$s" "$INSTALL_DIR/bin/$s"; done
demx_log '== 3/6 写配置（600，原子替换） =='
ENV_TMP=$(mktemp "$INSTALL_DIR/config/.server.env.XXXXXX"); chmod 600 "$ENV_TMP"
{
  printf '# DEMX W4 platform env (generated; chmod 600; DO NOT commit/copy to repo)\n'
  printf 'export DEMX_LOG_DIR=%s\n' "$(demx_sq "$LOG_DIR")"
  printf 'export DEMX_DATA_DIR=%s\n' "$(demx_sq "$DATA_DIR")"
  printf 'export DEMX_META_URL=%s\n' "$(demx_sq "$JDBC_URL")"
  printf 'export DEMX_META_USER=%s\n' "$(demx_sq "$META_USER")"
  printf 'export DEMX_META_PASSWORD=%s\n' "$(demx_sq "$META_PW")"
  printf 'export DEMX_PORT=%s\n' "$(demx_sq "$PORT")"
  printf 'export DEMX_BIND_ADDRESS=%s\n' "$(demx_sq "$BIND")"
  printf 'export DEMX_TIMEZONE=%s\n' "$(demx_sq 'Asia/Shanghai')"
  printf 'export DEMX_MASTER_KEY=%s\n' "$(demx_sq "$MASTER")"
  printf 'export DEMX_ENROLL_KEY=%s\n' "$(demx_sq "$ENROLL")"
  printf 'export DEMX_AUTH_ENABLED=%s\n' "$(demx_sq 'true')"
  printf 'export DEMX_AUTH_USER=%s\n' "$(demx_sq "$ADMIN_USER")"
  printf 'export DEMX_AUTH_PASSWORD=%s\n' "$(demx_sq "$ADMIN_INIT")"
  printf 'export DEMX_JAVA_HOME=%s\n' "$(demx_sq "$JAVA_HOME_ARG")"
} > "$ENV_TMP"
mv -f "$ENV_TMP" "$INSTALL_DIR/config/server.env"; chmod 600 "$INSTALL_DIR/config/server.env"
MODE=process
if [ "$USE_SYSTEMD" = 1 ]; then
  demx_log '== 4/6 安装 systemd 单元 =='
  UNIT_TMP=$(mktemp); chmod 600 "$UNIT_TMP"
  {
    printf '[Unit]\nDescription=DEMX database monitoring platform (W4)\nAfter=network-online.target\nWants=network-online.target\n\n'
    printf '[Service]\nType=simple\nUser=%s\nGroup=%s\nEnvironment=DEMX_HOME=%s\nExecStart=%s/bin/run-foreground.sh\nRestart=on-failure\nRestartSec=5\nTimeoutStopSec=30\nLimitNOFILE=65535\nStandardOutput=journal\nStandardError=journal\n\n' "$(id -un)" "$(id -gn)" "$INSTALL_DIR" "$INSTALL_DIR"
    printf '[Install]\nWantedBy=multi-user.target\n'
  } > "$UNIT_TMP"
  if [ "$(id -u)" = 0 ]; then install -m 644 "$UNIT_TMP" "/etc/systemd/system/$SERVICE_NAME.service"; systemctl daemon-reload; systemctl enable "$SERVICE_NAME.service" >/dev/null; systemctl start "$SERVICE_NAME.service"
  else sudo -n install -m 644 "$UNIT_TMP" "/etc/systemd/system/$SERVICE_NAME.service"; sudo -n systemctl daemon-reload; sudo -n systemctl enable "$SERVICE_NAME.service" >/dev/null; sudo -n systemctl start "$SERVICE_NAME.service"; fi
  rm -f "$UNIT_TMP"; MODE=systemd
  INSTALL_UNIT_CREATED=1
  demx_wait_health "$INSTALL_DIR/config/server.env" 100 || { [ "$(id -u)" = 0 ] && systemctl status --no-pager "$SERVICE_NAME" | tail -15 || sudo -n systemctl status --no-pager "$SERVICE_NAME" | tail -15; demx_die 'systemd 启动后健康检查超时'; }
else
  demx_log '== 4/6 启动平台（后台进程模式） =='
  DEMX_HOME="$INSTALL_DIR" bash "$INSTALL_DIR/bin/start.sh" || { tail -40 "$INSTALL_DIR/logs/server.out" 2>/dev/null || true; demx_die '平台启动失败'; }
  demx_wait_health "$INSTALL_DIR/config/server.env" 60 || demx_die '启动后健康检查超时'
fi
demx_log '== 5/6 记录安装元数据 =='
INFO_TMP=$(mktemp "$INSTALL_DIR/config/.install-info.XXXXXX")
{
  printf "INSTALLED_AT=%s\n" "$(demx_sq "$(date '+%F %T')")"
  printf 'INSTALLER_VERSION=%s\n' "$(demx_sq 'w4')"
  printf 'JAR_SHA256=%s\n' "$(demx_sq "$(sha256sum "$INSTALL_DIR/app/southgrid-dem-server.jar" | awk '{print $1}')")"
  printf 'SERVICE_MODE=%s\n' "$(demx_sq "$MODE")"
  printf 'SERVICE_NAME=%s\n' "$(demx_sq "$([ "$MODE" = systemd ] && echo "$SERVICE_NAME" || echo '')")"
  printf 'ADMIN_USER=%s\n' "$(demx_sq "$ADMIN_USER")"
  printf 'DATA_DIR=%s\n' "$(demx_sq "$DATA_DIR")"
  printf 'LOG_DIR=%s\n' "$(demx_sq "$LOG_DIR")"
  printf 'BACKUP_DIR=%s\n' "$(demx_sq "$BACKUP_DIR")"
  printf 'META_USER=%s\n' "$(demx_sq "$META_USER")"
  printf 'JDBC_URL=%s\n' "$(demx_sq "$JDBC_URL")"
} > "$INFO_TMP"
mv -f "$INFO_TMP" "$INSTALL_DIR/.demx-install-info"; chmod 600 "$INSTALL_DIR/.demx-install-info"
demx_log '== 6/6 完成 =='
trap - EXIT
rm -f "$INSTALL_DIR/.demx-installing"; date '+%F %T' > "$INSTALL_DIR/.demx-installed"
PARTS=$(demx_health_parts "$INSTALL_DIR/config/server.env"); read -r SCHEME HOST PORT2 <<< "$PARTS"
if [ "$SCHEME" = https ]; then HEALTH=$(curl -k -fsS --max-time 3 "https://${HOST}:${PORT2}/api/health" 2>/dev/null || true); else HEALTH=$(curl -fsS --max-time 3 "http://${HOST}:${PORT2}/api/health" 2>/dev/null || true); fi
echo "INSTALL_OK installDir=$INSTALL_DIR port=$PORT mode=$MODE jarSha256=$(sha256sum "$INSTALL_DIR/app/southgrid-dem-server.jar" | awk '{print $1}')"
echo "HEALTH: $HEALTH"
echo "NEXT: 前端入口 ${SCHEME}://${HOST}:${PORT2}/ ；首次登录用 $ADMIN_USER + 初始口令文件，登录后强制改密。"
echo "      systemd 模式启停: systemctl [status|start|stop|restart] $SERVICE_NAME ；进程模式: DEMX_HOME=$INSTALL_DIR bin/start.sh|stop.sh|status.sh"
exit 0
