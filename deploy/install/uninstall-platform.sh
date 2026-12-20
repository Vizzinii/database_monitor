#!/usr/bin/env bash
# DEMX W4 平台卸载（默认只停服；--purge 才删除安装目录，且只允许删除含 .demx-installed 标记的目录）。
set -euo pipefail
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
. "$SCRIPT_DIR/lib.sh"
ROOT=''; PURGE=0; YES=0
usage() { cat <<'EOF'
用法: uninstall-platform.sh [--install-dir DIR] [--purge] [--yes]
  --install-dir DIR  安装根目录（默认: 本脚本或所在 bin/ 的上一级）
  --purge            停止并删除安装目录（仅当存在 .demx-installed 标记；外部 data/log/backup 目录不删）
  --yes              非交互确认
  -h|--help
默认仅停止服务并保留目录；不会删除任何用户文件。
EOF
}
for a in "$SCRIPT_DIR"; do :; done
if [ -d "$SCRIPT_DIR/../config" ] && [ -d "$SCRIPT_DIR/../app" ]; then ROOT=$(cd "$SCRIPT_DIR/.." && pwd); fi
while [ $# -gt 0 ]; do case "$1" in --install-dir) ROOT=${2:?}; shift 2 ;; --purge) PURGE=1; shift ;; --yes) YES=1; shift ;; -h|--help) usage; exit 0 ;; *) echo "未知参数: $1" >&2; exit 2 ;; esac; done
[ -n "$ROOT" ] || demx_die '找不到安装目录（用 --install-dir 指定）'
ROOT=$(readlink -m "$ROOT")
[ -f "$ROOT/.demx-installed" ] || demx_die "$ROOT 没有 .demx-installed 标记，拒绝卸载（避免误删非平台目录）"
demx_stop_platform "$ROOT"
if [ "$(demx_read_info "$ROOT")" = systemd ]; then
  svc=$(demx_service_name "$ROOT")
  if [ "$(id -u)" = 0 ]; then systemctl disable "$svc" >/dev/null 2>&1 || true; rm -f "/etc/systemd/system/$svc.service"; systemctl daemon-reload; else sudo -n systemctl disable "$svc" >/dev/null 2>&1 || true; sudo -n rm -f "/etc/systemd/system/$svc.service"; sudo -n systemctl daemon-reload; fi
  echo "已停用并移除 systemd 单元 $svc"
fi
if [ "$PURGE" = 1 ]; then
  if [ "$YES" != 1 ]; then echo "将删除安装目录 $ROOT（不删外部 data/log/backup 目录）。再次以 --yes 运行确认。" >&2; exit 2; fi
  # 安全：只删确实带标记的安装目录，且拒绝删 / 、家目录等危险路径
  case "$ROOT" in /|/home|/root|/opt|/srv|/tmp|/etc|/usr) demx_die "拒绝删除系统目录: $ROOT" ;; esac
  DATA_DIR=$(demx_env_value "$ROOT/config/server.env" DEMX_DATA_DIR || true)
  if [ -n "$DATA_DIR" ]; then case "$(readlink -m "$DATA_DIR")" in "$ROOT"/*) ;; *) demx_log "外部 data 目录保留不删: $DATA_DIR" ;; esac; fi
  rm -rf -- "$ROOT"; echo "UNINSTALLED $ROOT"
else echo "平台已停止；目录保留 $ROOT（如需删除用 --purge --yes）"; fi
