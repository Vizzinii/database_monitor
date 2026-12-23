#!/usr/bin/env bash
# R4.1/R4.3 升级 helper 与安装脚本函数级模拟测试（不需要真实 Agent/DM8）。
# 用法: bash evidence/R4/helper_sim_test.sh /home/demxdev/w4-lead
set -uo pipefail
REPO=${1:-/home/demxdev/w4-lead}
HELPER="$REPO/deploy/agent/upgrade-helper.sh"
LIB="$REPO/deploy/install/lib.sh"
INST="$REPO/deploy/install/install-platform.sh"
ROOT=$(mktemp -d)
export ROOT
trap 'rm -rf "$ROOT"' EXIT
PASS=0; FAIL=0
ok() { echo "PASS $*"; PASS=$((PASS+1)); }
bad() { echo "FAIL $*"; FAIL=$((FAIL+1)); }

# ---------------------------------------------------------------- extract helper function definitions only
awk '/^[a-z_]+[()][()] [{]/{infunc=1} infunc{print} /^[}]/{infunc=0}' "$HELPER" > "$ROOT/helper_funcs.sh"
head -1 "$ROOT/helper_funcs.sh" | grep -q '^finish_result' || { echo "cannot extract helper functions"; exit 1; }

A="$ROOT/agenthome"
mkdir -p "$A/conf" "$A/data" "$A/logs" "$A/run" "$A/bin"
cat > "$A/conf/agent.properties" <<'EOF'
server.url=http://127.0.0.1:1
agent.key=0123456789abcdef0123456789abcdef
agent.version=1.0.0
EOF
cat > "$A/data/state.properties" <<'EOF'
agent.id=agent-sim
agent.hostId=1
EOF
printf '2026-12-20 10:00:00 DEMX agent starting: version=1.0.0 protocol=1.4 home=/old\n' > "$A/logs/agent.log"
touch "$A/demx-agent.jar"

HOME_DIR="$A"; UID_="u-sim"; TARGET="2.0.0"; STAGE="$ROOT/stage"; FROM="1.0.0"
UPG="$A/data/upgrade"; WORK="$UPG/u-sim"; BACKUP="$UPG/backup-u-sim"; LOG="$WORK/helper.log"
mkdir -p "$UPG" "$WORK"
# shellcheck disable=SC1090
source "$ROOT/helper_funcs.sh"

# ---------------------------------------------------------------- json_escape
ESC=$(json_escape $'a"b\\c\nd\te')
if python3 -c 'import json,sys; v=json.loads("{\"m\":\""+sys.argv[1]+"\"}"); assert v["m"]==sys.argv[2]' "$ESC" $'a"b\\c\nd\te'; then
  ok "json_escape 生成合法 JSON 并保持引号/反斜杠/换行/制表符"
else
  bad "json_escape 输出非法: $ESC"
fi
if ! grep -q 'python3 - ' "$HELPER"; then ok "helper 不再用 python3 heredoc 生成 JSON"; else bad "helper 仍有 python3 硬依赖"; fi

# ---------------------------------------------------------------- wait_health old banner false positive
sleep 300 & FAKE_PID=$!
echo $FAKE_PID > "$A/run/agent.pid"
FROM_LINE=$(wc -l < "$A/logs/agent.log")
if wait_health 1.0.0 1 "" "$FROM_LINE"; then
  bad "wait_health 命中旧日志 banner（应只认新增行）"
else
  ok "wait_health 不命中旧日志中的同版本 banner"
fi
FROM_BEFORE=$(( $(wc -l < "$A/logs/agent.log") ))
printf '2026-12-23 12:00:00 DEMX agent starting: version=1.0.0 protocol=1.4 home=/new\n' >> "$A/logs/agent.log"
if wait_health 1.0.0 1 "" "$FROM_BEFORE"; then ok "wait_health 命中本次新增日志 banner"; else bad "wait_health 未命中新增 banner"; fi
kill $FAKE_PID 2>/dev/null || true

# ---------------------------------------------------------------- direct_report deletes all upgrade state on 200
printf 'upgradeId=u-sim\ntargetVersion=2.0.0\n' > "$UPG/current.properties"
printf 'version=2.0.0\n' > "$UPG/health-u-sim.ok"
printf 'status=SUCCEEDED\n' > "$UPG/result-u-sim.properties"
printf 'msg\n' > "$UPG/message-u-sim.txt"
exec 9>"$ROOT/fd9"
curl() { printf '200'; return 0; }
direct_report SUCCEEDED 'line1 "quoted" \\ back
line2' >/dev/null 2>&1
rc=$?
if [ "$rc" = 0 ] && [ ! -f "$UPG/current.properties" ] && [ ! -f "$UPG/health-u-sim.ok" ] \
   && [ ! -f "$UPG/result-u-sim.properties" ] && [ ! -f "$UPG/message-u-sim.txt" ]; then
  ok "direct_report 200 后删 current/health/result/message"
else
  bad "direct_report 200 清理不完整 rc=$rc"
fi
if python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); assert d["status"]=="SUCCEEDED"; assert "\n" in d["message"]' "$WORK/.report.json"; then
  ok "direct_report 上报 JSON 合法（含引号/反斜杠/换行消息）"
else
  bad "direct_report 上报 JSON 非法"
fi

# ---------------------------------------------------------------- finish_result ordering: message mv before result mv
ORDER="$ROOT/mv-order.log"; : > "$ORDER"
mv() {
  local dest="${@: -1}"
  if [ "$dest" = "$UPG/message-u-order.txt" ]; then echo "message-mv" >> "$ORDER"; fi
  if [ "$dest" = "$UPG/result-u-order.properties" ]; then
    echo "result-mv" >> "$ORDER"
    [ -s "$UPG/message-u-order.txt" ] && echo "message-present-at-result-mv" >> "$ORDER" || echo "message-MISSING-at-result-mv" >> "$ORDER"
  fi
  command mv "$@"
}
sleep() { :; }
UID_=u-order
finish_result FAILED "simulated failure" >/dev/null 2>&1
if [ "$(head -1 "$ORDER")" = "message-mv" ] && grep -q "message-present-at-result-mv" "$ORDER"; then
  ok "finish_result 先原子写 message 再发布 result（读 result 时 message 已存在）"
else
  bad "finish_result 写入顺序仍不对: $(tr '\n' ' ' < "$ORDER")"
fi
unset -f mv sleep curl
UID_="u-sim"

# ---------------------------------------------------------------- lib.sh disql password quoting
# shellcheck disable=SC1090
source "$LIB"
q=$(demx_disql_quote_password 'simple_Pw123'); [ "$q" = 'simple_Pw123' ] && ok "disql 普通口令原样" || bad "disql 普通口令被改写: $q"
q=$(demx_disql_quote_password 'p@ss/;word')
[ "$q" = '"p@ss/;word"' ] && ok "disql 口令 @ / ; 加双引号" || bad "disql 特殊口令未正确加引号: $q"
q=$(demx_disql_quote_password 'a"b')
[ "$q" = '"a""b"' ] && ok 'disql 口令内双引号双写' || bad "disql 双引号转义错误: $q"

FAKE="$ROOT/fake-disql.sh"
cat > "$FAKE" <<'EOF'
#!/usr/bin/env bash
if [ "${FAKE_DISQL_SLEEP:-0}" = "1" ]; then
  echo running > "$FAKE_DISQL_MARK"
  sleep 60
  exit 0
fi
echo running > "$FAKE_DISQL_MARK"
cat > "$ROOT/stored_stdin.txt"
EOF
chmod +x "$FAKE"
printf 'SELECT 1 FROM DUAL;\nEXIT\n' > "$ROOT/q.sql"
export FAKE_DISQL_MARK="$ROOT/disql.ran"
demx_disql_stdin "$FAKE" "SYSDBA" 'p@ss/;word' '127.0.0.1:5237' "$ROOT/q.sql" 20 > "$ROOT/disql.out" 2>&1
if grep -q 'CONN SYSDBA/"p@ss/;word"@127.0.0.1:5237' "$ROOT/stored_stdin.txt" && [ -f "$ROOT/disql.ran" ]; then
  ok "demx_disql_stdin 生成的 CONN 使用转义后的双引号口令"
else
  bad "demx_disql_stdin CONN 行不符合预期: $(head -1 "$ROOT/stored_stdin.txt" 2>/dev/null)"
fi
leak=$(grep -l 'p@ss/;word' /tmp/tmp.* 2>/dev/null | wc -l)
if [ "$leak" = "0" ]; then ok "demx_disql_stdin 返回后 /tmp 无明文口令临时文件残留"; else bad "发现明文口令残留文件: $(grep -l 'p@ss/;word' /tmp/tmp.* 2>/dev/null | head -3)"; fi

# interrupt path: launch a subshell that traps INT and calls demx_disql_stdin with sleeping fake disql
FAKE_DISQL_MARK="$ROOT/disql2.ran" FAKE_DISQL_SLEEP=1 bash -c '
  source "'"$LIB"'"
  printf "SELECT 1 FROM DUAL;\n" > "'"$ROOT"'/q2.sql"
  demx_disql_stdin "'"$FAKE"'" SYSDBA "p@ss/;word" 127.0.0.1:5237 "'"$ROOT"'/q2.sql" 60
' > /dev/null 2>&1 &
BGPID=$!
for _i in $(seq 1 80); do [ -f "$ROOT/disql2.ran" ] && break; sleep 0.1; done
kill -TERM $BGPID 2>/dev/null || true
wait $BGPID 2>/dev/null || true
sleep 0.5
leak2=$(grep -l 'p@ss/;word' /tmp/tmp.* 2>/dev/null | wc -l)
if [ "$leak2" = "0" ]; then ok "demx_disql_stdin 被 TERM 中断后无明文口令临时文件残留"; else bad "TERM 后仍有明文口令残留"; fi
pkill -f 'fake-disql' 2>/dev/null || true

# ---------------------------------------------------------------- install_cleanup branch simulation
CLEAN="$ROOT/cleanup.sh"
awk '/^install_cleanup[()][()] [{]/{flag=1} flag{print} flag && /^[}]/{exit}' "$INST" > "$CLEAN"
if [ -s "$CLEAN" ]; then ok "提取到 install_cleanup 函数定义"; else bad "install_cleanup 未找到"; fi
if grep -q 'DEMX_AGENT_HOME="$HOME_DIR" bash "$HOME_DIR/bin/start.sh"' "$HELPER" && grep -q 'DEMX_AGENT_HOME="$HOME_DIR" bash "$HOME_DIR/bin/stop.sh"' "$HELPER"; then ok "helper start_agent/stop_agent 传 DEMX_AGENT_HOME 而非覆写 HOME"; else bad "helper 仍用 HOME= 调用 start/stop"; fi
if grep -q 'ROLLBACK_LOG_FROM=' "$HELPER" && grep -q 'wait_health "$FROM" 60 "" "$ROLLBACK_LOG_FROM"' "$HELPER"; then ok "helper 回滚 wait_health 使用日志行号基线"; else bad "helper 回滚 wait_health 未用行号基线"; fi
if grep -q 'restore-platform.sh' "$INST" && grep -q 'uninstall-platform.sh' "$INST"; then ok "install-platform.sh 复制 restore/uninstall 到 bin"; else bad "仍缺 restore/uninstall 复制"; fi

P1="$ROOT/inst1"; mkdir -p "$P1/bin"; touch "$P1/.demx-installing"
cat > "$P1/bin/stop.sh" <<'EOF'
#!/usr/bin/env bash
echo stopped > "$STOP_MARK"
EOF
chmod +x "$P1/bin/stop.sh"
export STOP_MARK="$ROOT/stop.mark"
( set +e; TMP_SQL=''; demx_log() { echo "[demx] $*"; }; source "$CLEAN"; INSTALL_DIR="$P1"; INSTALL_UNIT_CREATED=0; MODE=process; CREATED_NOW=1; SERVICE_NAME=x; TMP_SQL=''; false; install_cleanup )
if [ -f "$ROOT/stop.mark" ] && [ ! -d "$P1" ]; then ok "process 模式失败清理：先 stop.sh 再删本次新建目录"; else bad "process 模式清理不符合预期"; fi

B="$ROOT/bin"; mkdir -p "$B"
cat > "$B/systemctl" <<'EOF'
#!/usr/bin/env bash
echo "systemctl $*" >> "$SYSCTL_LOG"
exit 0
EOF
cat > "$B/sudo" <<'EOF'
#!/usr/bin/env bash
shift
exec "$@"
EOF
chmod +x "$B/systemctl" "$B/sudo"
export SYSCTL_LOG="$ROOT/sysctl.log"
P2="$ROOT/inst2"; mkdir -p "$P2"; touch "$P2/.demx-installing"
( set +e; export PATH="$B:$PATH" SYSCTL_LOG; demx_log() { echo "[demx] $*"; }; source "$CLEAN"; INSTALL_DIR="$P2"; INSTALL_UNIT_CREATED=1; MODE=systemd; CREATED_NOW=1; SERVICE_NAME=demx-test; TMP_SQL=''; false; install_cleanup )
if grep -q 'systemctl disable --now demx-test' "$SYSCTL_LOG" && [ ! -d "$P2" ]; then ok "systemd 模式失败清理调用 disable --now 并删本次新建目录"; else bad "systemd 模式失败清理不符合预期: $(cat "$SYSCTL_LOG" 2>/dev/null)"; fi

echo ""
echo "RESULT pass=$PASS fail=$FAIL"
[ "$FAIL" = 0 ]
