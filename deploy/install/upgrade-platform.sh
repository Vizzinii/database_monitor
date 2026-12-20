#!/usr/bin/env bash
# DEMX W4 平台升级（备份→停服→替换 jar→启动→健康检查→失败自动回滚 jar/配置）。
# 数据库迁移只向前：升级前先 dexp 备份 schema。若迁移失败，需用 restore-platform.sh --restore-db 还原升级前数据库备份。
set -euo pipefail
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
. "$SCRIPT_DIR/lib.sh"
usage() {
  cat <<'EOF'
用法: upgrade-platform.sh [--install-dir DIR] --jar NEW.jar [选项]
  --install-dir DIR      已安装根目录（默认: 本脚本所在 bin/ 的上一级）
  --jar FILE             新版本平台 jar
  --backup-root DIR      备份根目录（默认 INSTALL_DIR/backups）
  --server-scripts-dir DIR  新版本 deploy/server 脚本（默认: 相对本脚本 ../../deploy/server）
  --disql PATH           disql 路径（默认 /dm/dmdbms/bin/disql）
  --skip-db-backup       跳过 dexp 数据库备份（不推荐；仅演示）
  --no-data-backup       不打包 data 目录
  --simulate-fail-after-swap  测试用：替换后强制失败，验证自动回滚路径
  --skip-schema-precheck 跳过数据库连通/版本预检查
  -h|--help
EOF
}
ROOT=''; NEWJAR=''; BACKUP_ROOT=''; SCRIPTS_DIR='' DISQL='/dm/dmdbms/bin/disql' SKIP_DB_BACKUP=0 DATA_BACKUP=1 SIM_FAIL=0 SKIP_PRECHECK=0
if [ -f "$SCRIPT_DIR/../config/server.env" ] && [ -d "$SCRIPT_DIR/../app" ]; then ROOT=$(cd "$SCRIPT_DIR/.." && pwd); fi
while [ $# -gt 0 ]; do case "$1" in
  --install-dir) ROOT=${2:?}; shift 2 ;; --jar) NEWJAR=${2:?}; shift 2 ;; --backup-root) BACKUP_ROOT=${2:?}; shift 2 ;;
  --server-scripts-dir) SCRIPTS_DIR=${2:?}; shift 2 ;; --disql) DISQL=${2:?}; shift 2 ;;
  --skip-db-backup) SKIP_DB_BACKUP=1; shift ;; --no-data-backup) DATA_BACKUP=0; shift ;;
  --simulate-fail-after-swap) SIM_FAIL=1; shift ;; --skip-schema-precheck) SKIP_PRECHECK=1; shift ;;
  -h|--help) usage; exit 0 ;; *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;; esac; done
[ -n "$ROOT" ] || demx_die '找不到已安装目录（用 --install-dir 指定）'
ROOT=$(readlink -m "$ROOT")
[ -f "$ROOT/config/server.env" ] && [ -f "$ROOT/app/southgrid-dem-server.jar" ] || demx_die "$ROOT 不是 DEMX 平台安装目录（缺 config/server.env 或 app jar）"
[ -n "$NEWJAR" ] || demx_die '缺少 --jar NEW.jar'
NEWJAR=$(readlink -f "$NEWJAR" 2>/dev/null || true); [ -f "$NEWJAR" ] || demx_die "新 jar 不存在: $NEWJAR"
[ -n "$SCRIPTS_DIR" ] || SCRIPTS_DIR="$SCRIPT_DIR/../../deploy/server"
if [ -d "$SCRIPTS_DIR" ] && [ -f "$SCRIPTS_DIR/start.sh" ]; then HAVE_SCRIPTS=1; else HAVE_SCRIPTS=0; fi
ENV_FILE="$ROOT/config/server.env"
META_USER=$(demx_env_value "$ENV_FILE" DEMX_META_USER)
META_PW=$(demx_env_value "$ENV_FILE" DEMX_META_PASSWORD)
META_URL=$(demx_env_value "$ENV_FILE" DEMX_META_URL)
HP=$(demx_jdbc_hostport "$META_URL") || demx_die '无法解析 DEMX_META_URL'
BACKUP_ROOT=${BACKUP_ROOT:-$ROOT/backups}; mkdir -p "$BACKUP_ROOT"
STAMP=$(date '+%Y%m%d-%H%M%S')
B="$BACKUP_ROOT/upgrade-$STAMP"; mkdir -p "$B"; chmod 700 "$B"
CUR_JAR=$(sha256sum "$ROOT/app/southgrid-dem-server.jar" | awk '{print $1}')
NEW_JAR=$(sha256sum "$NEWJAR" | awk '{print $1}')
demx_log "升级: root=$ROOT 旧jar=$CUR_JAR 新jar=$NEW_JAR backup=$B"
if [ "$CUR_JAR" = "$NEW_JAR" ]; then demx_log '新旧 jar 相同（继续：可能仅更新脚本/重跑检查）'; fi
demx_log '== 1/6 升级前备份（jar/config/bin） =='
cp -p "$ROOT/app/southgrid-dem-server.jar" "$B/server.jar.prev"
cp -p "$ENV_FILE" "$B/server.env.prev"; chmod 600 "$B/server.env.prev"
cp -a "$ROOT/bin" "$B/bin-prev"
[ -f "$ROOT/.demx-install-info" ] && cp -p "$ROOT/.demx-install-info" "$B/install-info.prev" || true
echo "$CUR_JAR" > "$B/pre-jar.sha256"
if [ "$DATA_BACKUP" = 1 ]; then
  DATA_DIR=$(demx_env_value "$ENV_FILE" DEMX_DATA_DIR); DATA_DIR=${DATA_DIR:-$ROOT/data}
  if [ -d "$DATA_DIR" ]; then
    tar czf "$B/data.tar.gz" -C "$(dirname "$DATA_DIR")" "$(basename "$DATA_DIR")" 2>/dev/null || demx_log 'WARN: data 目录打包失败（继续；不会影响数据库备份）'
    printf '%s\n' "$DATA_DIR" > "$B/data-dir.txt"
  fi
fi
if [ "$SKIP_DB_BACKUP" != 1 ]; then
  [ -x "$DISQL" ] || demx_die "找不到 disql: $DISQL（用 --disql 指定或 --skip-db-backup）"
  demx_log '== 2/6 升级前 dexp 数据库备份 =='
  SB_SQL=$(mktemp); chmod 600 "$SB_SQL"
  printf 'SELECT COUNT(*) AS DEMX_TABLE_COUNT FROM USER_TABLES;\nSELECT COUNT(*) AS DEMX_SCHEMA_VERSIONS FROM SCHEMA_VERSION;\nEXIT\n' > "$SB_SQL"
  if ! demx_disql_stdin "$DISQL" "$META_USER" "$META_PW" "$HP" "$SB_SQL" 300 >"$B/schema-before.txt" 2>&1
  then demx_log 'WARN: schema 前置查询失败（继续尝试 dexp 备份）'; fi
  rm -f "$SB_SQL"
  DEXP="${DISQL%/*}/dexp"; [ -x "$DEXP" ] || DEXP=/dm/dmdbms/bin/dexp
  # W4 复审 P1-5：dexp 的 USERID 只给用户名+地址，口令经 stdin 提示输入（argv/ps 不可见）。
  if ! ( cd "$B" && printf '%s\n' "$META_PW" | timeout 600 "$DEXP" "USERID=$META_USER@$HP" FILE=demx-schema.dmp DIRECTORY="$B" LOG=dexp.log SCHEMAS="$META_USER" >/dev/null 2>&1 ); then
    demx_log "dexp 失败：见 $B/dexp.log（不打印含口令的命令）；升级中止，未改动任何文件"; exit 5
  fi
  [ -s "$B/demx-schema.dmp" ] || demx_die 'dexp 未生成非空备份文件（升级中止，未改动任何文件）'
  echo "$(sha256sum "$B/demx-schema.dmp" | awk '{print $1}')  demx-schema.dmp" > "$B/db-backup.sha256"
  demx_log "DB 备份完成: $(stat -c %s "$B/demx-schema.dmp") bytes, sha256=$(cut -d' ' -f1 "$B/db-backup.sha256")"
else demx_log 'WARN: 跳过 DB 备份（--skip-db-backup）'; fi
( cd "$B" && sha256sum server.jar.prev server.env.prev demx-schema.dmp data.tar.gz 2>/dev/null > all-backup.sha256 || true )
if [ "$SKIP_PRECHECK" != 1 ] && [ -x "$DISQL" ]; then
  PC_SQL=$(mktemp); chmod 600 "$PC_SQL"
  printf 'SELECT 20261220 AS DEMX_PROBE FROM DUAL;\nEXIT\n' > "$PC_SQL"
  PC_OUT=$(demx_disql_stdin "$DISQL" "$META_USER" "$META_PW" "$HP" "$PC_SQL" 20 2>&1) || true
  rm -f "$PC_SQL"
  case "$PC_OUT" in *20261220*) ;; *) demx_die '升级前 DB 连通检查失败（未改动安装目录）' ;; esac
fi
demx_log '== 3/6 停止平台 =='
demx_stop_platform "$ROOT"
__port=$(demx_env_value "$ENV_FILE" DEMX_PORT); __port=${__port:-18080}
for i in $(seq 1 30); do demx_port_listening "$__port" || break; sleep 1; done
if demx_port_listening "$__port"; then demx_die "停止后端口 $__port 仍被占用，升级中止（未替换任何文件）"; fi
demx_log '== 4/6 替换 jar/脚本（保留旧版本备份） =='
install -m 644 "$NEWJAR" "$ROOT/app/.southgrid-dem-server.jar.new" && mv -f "$ROOT/app/.southgrid-dem-server.jar.new" "$ROOT/app/southgrid-dem-server.jar"
if [ "$HAVE_SCRIPTS" = 1 ]; then for s in start.sh stop.sh status.sh run-foreground.sh; do [ -f "$SCRIPTS_DIR/$s" ] && install -m 755 "$SCRIPTS_DIR/$s" "$ROOT/bin/$s"; done; fi
FAIL=''
if [ "$SIM_FAIL" = 1 ]; then FAIL='simulated failure after swap'; else
  demx_log '== 5/6 启动并等待健康检查 =='
  if ! demx_start_platform "$ROOT"; then FAIL='启动失败（可能迁移失败或进程退出）'; fi
  if [ -z "$FAIL" ] && ! demx_wait_health "$ENV_FILE" 90; then FAIL='健康检查超时'; fi
fi
if [ -n "$FAIL" ]; then
  demx_log "升级失败: $FAIL ；开始回滚 jar/脚本并重启旧版本"
  tail -40 "$ROOT/logs/server.out" 2>/dev/null | tail -20 || true
  demx_stop_platform "$ROOT" || true
  cp -p "$B/server.jar.prev" "$ROOT/app/southgrid-dem-server.jar"
  if [ -d "$B/bin-prev" ]; then rm -rf "$ROOT/bin.new" "$ROOT/bin.failed"; cp -a "$ROOT/bin" "$ROOT/bin.failed"; cp -a "$B/bin-prev/." "$ROOT/bin/"; chmod 755 "$ROOT/bin/"*.sh; fi
  cp -p "$B/server.env.prev" "$ENV_FILE"; chmod 600 "$ENV_FILE"
  if demx_start_platform "$ROOT" && demx_wait_health "$ENV_FILE" 90; then
    echo "ROLLBACK_OK backupDir=$B restoredJarSha256=$(sha256sum "$ROOT/app/southgrid-dem-server.jar" | awk '{print $1}')"
    echo "NOTE: 旧版本已恢复并健康。数据库如已部分迁移/损坏，请用 restore-platform.sh --backup $B --restore-db --sysdba-password-file FILE 还原升级前数据库备份。"
    exit 3
  else
    echo "ROLLBACK_FAILED backupDir=$B — 需要人工恢复：检查 $ROOT/logs/server.out 或执行 restore-platform.sh" >&2
    exit 4
  fi
fi
demx_log '== 6/6 升级后检查 =='
if [ -x "$DISQL" ] && [ "$SKIP_DB_BACKUP" != 1 ]; then
  SA_SQL=$(mktemp); chmod 600 "$SA_SQL"
  printf 'SELECT COUNT(*) AS DEMX_TABLE_COUNT FROM USER_TABLES;\nSELECT COUNT(*) AS DEMX_SCHEMA_VERSIONS FROM SCHEMA_VERSION;\nEXIT\n' > "$SA_SQL"
  ( demx_disql_stdin "$DISQL" "$META_USER" "$META_PW" "$HP" "$SA_SQL" 30 2>&1 ) | tr -d '\r' | grep -E '^[0-9]+|行号' | head -6 > "$B/schema-after.txt" || true
  rm -f "$SA_SQL"
  cat "$B/schema-after.txt" 2>/dev/null || true
fi
printf '%s\n' "$(sha256sum "$ROOT/app/southgrid-dem-server.jar" | awk '{print $1}')" > "$B/post-jar.sha256"
echo "$(date '+%F %T') upgrade OK: $CUR_JAR -> $NEW_JAR backup=$B" >> "$ROOT/backups/upgrade-history.log"
echo "UPGRADE_OK installDir=$ROOT newJarSha256=$NEW_JAR backupDir=$B"
exit 0
