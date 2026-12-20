#!/usr/bin/env bash
# DEMX W4 备份恢复工具：从 upgrade-platform.sh 的备份目录恢复平台文件/数据；可选还原 DM8 数据库备份（dimp）。
# 仅支持备份目录中含 server.jar.prev 与 server.env.prev 的 DEMX 升级备份；不删除任何非平台文件。
set -euo pipefail
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
. "$SCRIPT_DIR/lib.sh"
usage() { cat <<'EOF'
用法: restore-platform.sh --backup DIR [选项]
  --backup DIR              upgrade-platform.sh 生成的备份目录（如 backups/upgrade-YYYYMMDD-HHMMSS）
  --install-dir DIR         安装根目录（默认: 本脚本所在 bin/ 的上一级，否则按备份旁 install 记录）
  --restore-db             同时用 dimp 还原数据库备份（会覆盖同名对象；默认不还原）
  --sysdba-password-file F  还原数据库所需 SYSDBA 口令文件（600）
  --disql PATH              disql 路径（默认 /dm/dmdbms/bin/disql）
  --files-only              只恢复 jar/config（不碰 data/DB）
  --yes                     非交互确认
  -h|--help
说明：数据库迁移只向前。若升级已改动 schema，仅回退 jar 可能不兼容；应使用升级前 dexp 备份配合 --restore-db。
EOF
}
BACKUP=''; ROOT=''; RESTORE_DB=0; SYS_PW_FILE='' DISQL='/dm/dmdbms/bin/disql'; FILES_ONLY=0; YES=0
if [ -f "$SCRIPT_DIR/../config/server.env" ] && [ -d "$SCRIPT_DIR/../app" ]; then ROOT=$(cd "$SCRIPT_DIR/.." && pwd); fi
while [ $# -gt 0 ]; do case "$1" in
  --backup) BACKUP=${2:?}; shift 2 ;; --install-dir) ROOT=${2:?}; shift 2 ;; --restore-db) RESTORE_DB=1; shift ;;
  --sysdba-password-file) SYS_PW_FILE=${2:?}; shift 2 ;; --disql) DISQL=${2:?}; shift 2 ;;
  --files-only) FILES_ONLY=1; shift ;; --yes) YES=1; shift ;; -h|--help) usage; exit 0 ;;
  *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;; esac; done
[ -n "$BACKUP" ] || demx_die '缺少 --backup DIR'
BACKUP=$(readlink -f "$BACKUP")
[ -d "$BACKUP" ] || demx_die "备份目录不存在: $BACKUP"
[ -f "$BACKUP/server.jar.prev" ] || demx_die '备份目录缺 server.jar.prev'
[ -f "$BACKUP/server.env.prev" ] || demx_die '备份目录缺 server.env.prev'
[ -n "$ROOT" ] || demx_die '找不到安装目录（用 --install-dir 指定）'
ROOT=$(readlink -m "$ROOT"); [ -f "$ROOT/config/server.env" ] || demx_die "$ROOT 不是平台安装目录"
if [ "$YES" != 1 ]; then echo "将停止平台并从 $BACKUP 恢复 jar/config$( [ "$RESTORE_DB" = 1 ] && echo ' 并还原数据库备份' )，是否继续？再次加 --yes 确认" >&2; exit 2; fi
ENV_FILE="$ROOT/config/server.env"
META_USER=$(demx_env_value "$ENV_FILE" DEMX_META_USER); META_PW=$(demx_env_value "$ENV_FILE" DEMX_META_PASSWORD); META_URL=$(demx_env_value "$ENV_FILE" DEMX_META_URL)
HP=$(demx_jdbc_hostport "$META_URL") || demx_die '无法解析 DEMX_META_URL'
demx_log '停止平台 ...'; demx_stop_platform "$ROOT"
__port=$(demx_env_value "$ENV_FILE" DEMX_PORT); __port=${__port:-18080}
for i in $(seq 1 30); do demx_port_listening "$__port" || break; sleep 1; done
demx_port_listening "$__port" && demx_die "停止后端口 $__port 仍被占用" || true
demx_log '恢复 jar/config/bin ...'
cp -p "$BACKUP/server.jar.prev" "$ROOT/app/southgrid-dem-server.jar"
cp -p "$BACKUP/server.env.prev" "$ENV_FILE"; chmod 600 "$ENV_FILE"
if [ -d "$BACKUP/bin-prev" ]; then rm -rf "$ROOT/bin.pre-restore"; cp -a "$ROOT/bin" "$ROOT/bin.pre-restore"; cp -a "$BACKUP/bin-prev/." "$ROOT/bin/"; chmod 755 "$ROOT/bin/"*.sh 2>/dev/null || true; fi
if [ -f "$BACKUP/data.tar.gz" ] && [ "$FILES_ONLY" != 1 ]; then
  DATA_DIR=$(demx_env_value "$ENV_FILE" DEMX_DATA_DIR); DATA_DIR=${DATA_DIR:-$ROOT/data}
  demx_log "恢复数据目录 $DATA_DIR（仅当为空或缺失时；已有文件不覆盖）"
  if [ ! -d "$DATA_DIR" ] || [ -z "$(ls -A "$DATA_DIR" 2>/dev/null | head -1)" ]; then mkdir -p "$(dirname "$DATA_DIR")"; tar xzf "$BACKUP/data.tar.gz" -C "$(dirname "$DATA_DIR")"; else demx_log 'data 目录非空：保留现有数据，跳过 tar 覆盖（如需还原请人工处理）'; fi
fi
if [ "$RESTORE_DB" = 1 ] && [ "$FILES_ONLY" != 1 ]; then
  [ -f "$BACKUP/demx-schema.dmp" ] || demx_die "备份不含 demx-schema.dmp（可能升级时用了 --skip-db-backup）；只恢复了 jar/config"
  [ -n "$SYS_PW_FILE" ] || demx_die '--restore-db 需要 --sysdba-password-file'
  SYS_PW=$(demx_read_secret "$SYS_PW_FILE" sysdba-password)
  DIMP="${DISQL%/*}/dimp"
  demx_log '使用 dimp 还原数据库备份（覆盖同名对象） ...'
  # DM8 dimp: 用 SYSDBA 账号，TABLE_EXISTS_ACTION=REPLACE 覆盖已有表；以 schema 为粒度还原。
  DIMP_LOG="$BACKUP/dimp-restore-$(date '+%Y%m%d-%H%M%S').log"
  # W4 复审 P1-5：dimp 的 USERID 只给用户名+地址，口令经 stdin 提示输入（argv/ps 不可见）。
  if ! printf '%s\n' "$SYS_PW" | timeout 900 "$DIMP" "USERID=SYSDBA@$HP" FILE=demx-schema.dmp DIRECTORY="$BACKUP" LOG="$DIMP_LOG" SCHEMAS="$META_USER" TABLE_EXISTS_ACTION=REPLACE IGNORE=N >/dev/null 2>&1; then demx_log "dimp 失败：见 $DIMP_LOG"; exit 5; fi
  demx_log "dimp 完成：$DIMP_LOG"
fi
demx_log '启动并等待健康检查 ...'
if demx_start_platform "$ROOT" && demx_wait_health "$ENV_FILE" 90; then echo "RESTORE_OK backup=$BACKUP jarSha256=$(sha256sum "$ROOT/app/southgrid-dem-server.jar" | awk '{print $1}')"; else echo "RESTORE_FAILED backup=$BACKUP — 检查 $ROOT/logs/server.out" >&2; exit 4; fi
