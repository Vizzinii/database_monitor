#!/usr/bin/env bash
# W4.3 DEMX Agent 升级助手（由旧 Agent 在完成下载/校验/暂存后启动；也可用于人工回滚同一逻辑）。
# 用法: upgrade-helper.sh <agent-home> <upgradeId> <targetVersion> <stageDir> <fromVersion>
# 流程: 备份当前 → 停旧 Agent → 原子替换 jar/lib/bin → 改 conf agent.version → 启动 → 等新版本健康标记；
#       失败: 停新 → 还原备份 → 重启旧版 → 等旧版启动日志 → 上报 ROLLED_BACK。
# 约束: 只操作 Agent 自己的 home；不删除 data/spool、data/state.properties、conf/agent.key；不打印密钥。
set -uo pipefail
umask 077
HOME_DIR=${1:?agent home}; UID_=${2:?upgradeId}; TARGET=${3:?targetVersion}; STAGE=${4:?stageDir}; FROM=${5:?fromVersion}
HOME_DIR=$(readlink -m "$HOME_DIR")
UPG="$HOME_DIR/data/upgrade"
WORK="$UPG/$UID_"
BACKUP="$UPG/backup-$UID_"
LOG="$WORK/helper.log"
mkdir -p "$WORK"; chmod 700 "$UPG" "$WORK" 2>/dev/null || true
exec >> "$LOG" 2>&1
echo "[helper] start $(date '+%F %T') home=$HOME_DIR upgradeId=$UID_ from=$FROM to=$TARGET"
[[ "$UID_" =~ ^[A-Za-z0-9_.:-]{1,64}$ ]] || { echo 'bad upgradeId'; exit 2; }
[[ "$TARGET" =~ ^[A-Za-z0-9_.+-]{1,64}$ ]] || { echo 'bad targetVersion'; exit 2; }
[[ "$FROM" =~ ^[A-Za-z0-9_.+-]{1,64}$ ]] || { echo 'bad fromVersion'; exit 2; }
[ -d "$HOME_DIR" ] && [ -f "$HOME_DIR/conf/agent.properties" ] && [ -f "$HOME_DIR/demx-agent.jar" ] || { echo 'agent home invalid'; exit 2; }
exec 9>"$UPG/helper.lock"
flock -n 9 || { echo 'another upgrade helper is running'; exit 0; }

finish_result() {
  # $1=status $2=message
  local st=$1 msg=$2 tmp
  # R4.1：先原子写 message，再原子发布 result。Agent 只在看到 result 后才读 message；
  # 旧顺序（先 mv result 后写 message）会存在“读到 result 但 message 尚未写入/是旧值”的竞态。
  tmp="$UPG/.message-$UID_.tmp"
  printf '%s\n' "$msg" > "$tmp"
  mv -f "$tmp" "$UPG/message-$UID_.txt"
  tmp="$UPG/.result-$UID_.tmp"
  printf 'status=%s\nfromVersion=%s\ntoVersion=%s\nfinishedAt=%s\n' "$st" "$FROM" "$TARGET" "$(date '+%F %T')" > "$tmp"
  mv -f "$tmp" "$UPG/result-$UID_.properties"
  echo "[helper] result written: status=$st msg=$msg"
  # 给当前 Agent 30s 自行回传（幂等）；若没有任何 Agent 在运行（回滚失败等），用 curl 直接上报一次。
  for _i in $(seq 1 30); do [ -f "$UPG/result-$UID_.properties" ] || break; sleep 1; done
  if [ -f "$UPG/result-$UID_.properties" ]; then direct_report "$st" "$msg" || true; fi
}

json_escape() {
  # R4.1：纯 bash JSON 字符串转义（不再依赖 python3）。
  local s=$1
  s=${s//\\/\\\\}
  s=${s//\"/\\\"}
  s=${s//$'\n'/\\n}
  s=${s//$'\r'/\\r}
  s=${s//$'\t'/\\t}
  printf '%s' "$s"
}

direct_report() {
  # fallback: 直接在 helper 中用 curl 以 Agent 身份回传结果（幂等；不打印 key）。
  local st=$1 msg=$2 url agentId agentKey body
  [ -f "$HOME_DIR/data/state.properties" ] || return 1
  agentId=$(awk -F= '/^agent\.id=/{print $2; exit}' "$HOME_DIR/data/state.properties" | tr -d '\r')
  [ -n "$agentId" ] || return 1
  agentKey=$(awk -F= '/^agent\.key=/{print substr($0,index($0,"=")+1); exit}' "$HOME_DIR/conf/agent.properties" | tr -d '\r')
  [ -n "$agentKey" ] || return 1
  url=$(awk -F= '/^server\.url=/{print substr($0,index($0,"=")+1); exit}' "$HOME_DIR/conf/agent.properties" | tr -d '\r')
  [ -n "$url" ] || return 1
  url=${url%/}
  local cur curj stj msgj fromj toj
  cur="$FROM"; [ "$st" = "SUCCEEDED" ] && cur="$TARGET"
  stj=$(json_escape "$st"); msgj=$(json_escape "$msg"); fromj=$(json_escape "$FROM")
  toj=$(json_escape "$TARGET"); curj=$(json_escape "$cur")
  printf '{"status":"%s","message":"%s","result":{"fromVersion":"%s","toVersion":"%s","currentVersion":"%s","helper":true}}\n' \
    "$stj" "$msgj" "$fromj" "$toj" "$curj" > "$WORK/.report.json.tmp"
  mv -f "$WORK/.report.json.tmp" "$WORK/.report.json"
  local code cfg
  # W4 复审 P1-5：凭据经 curl -K 600 临时配置文件传入（不进 argv/ps），且不再无条件 -k。
  #   TLS 行为：默认使用系统 CA 校验证书；若 agent.properties 配置了 tls.cacert（PEM）则 --cacert 使用之。
  #   Java 的 tls.truststore(PKCS12) 不用于 curl；自签环境建议配置 tls.cacert 或由运行中的 Agent 正常回传。
  cfg="$WORK/.curl.cfg"
  ( umask 077; printf 'header = "X-Agent-Id: %s"\nheader = "X-Agent-Key: %s"\nheader = "Content-Type: application/json"\n' "$agentId" "$agentKey" > "$cfg" )
  chmod 600 "$cfg"
  local cacert tlsopt=()
  cacert=$(awk -F= '/^tls\.cacert=/{print substr($0,index($0,"=")+1); exit}' "$HOME_DIR/conf/agent.properties" | tr -d '\r')
  if [ -n "$cacert" ] && [ -f "$cacert" ]; then tlsopt=(--cacert "$cacert"); fi
  code=$(curl -sS "${tlsopt[@]}" -K "$cfg" -o "$WORK/.report.out" -w '%{http_code}' --max-time 15 -X POST \
    --data-binary @"$WORK/.report.json" "$url/agent/upgrades/$UID_/result" 2>/dev/null 9>&- || echo 000)
  rm -f "$cfg"
  echo "[helper] direct report HTTP $code"
  if [ "$code" = 200 ] || [ "$code" = 201 ]; then
    # R4.1：直接上报成功后清理整套升级状态并删除旧 health marker（此前只删 result/message，
    # current.properties 残留会让 Agent 永远停在“升级进行中”）。
    rm -f "$UPG/result-$UID_.properties" "$UPG/message-$UID_.txt" "$UPG/health-$UID_.ok"
    if [ -f "$UPG/current.properties" ] && grep -q "^upgradeId=$UID_\$" "$UPG/current.properties"; then
      rm -f "$UPG/current.properties"
    fi
    return 0
  fi
  return 1
}

set_conf_version() {
  local ver=$1 conf="$HOME_DIR/conf/agent.properties" tmp
  tmp="$HOME_DIR/conf/.agent.properties.tmp"
  awk -v v="$ver" 'BEGIN{done=0} /^agent\.version=/{print "agent.version=" v; done=1; next} {print} END{if(!done) print "agent.version=" v}' "$conf" > "$tmp"
  chmod 600 "$tmp"; mv -f "$tmp" "$conf"; chmod 600 "$conf"
}

stop_agent() {
  # R4.1：传 DEMX_AGENT_HOME（与 Agent 安装脚本一致），不再覆写 HOME。
  if [ -x "$HOME_DIR/bin/stop.sh" ]; then DEMX_AGENT_HOME="$HOME_DIR" bash "$HOME_DIR/bin/stop.sh" >/dev/null 2>&1 || true; fi
  local pidf="$HOME_DIR/run/agent.pid"
  if [ -f "$pidf" ]; then
    local pid; pid=$(cat "$pidf" 2>/dev/null || true)
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      for _i in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
      if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid" 2>/dev/null || true; sleep 1; fi
    fi
  fi
  sleep 1
}

# 0. 参数/安装包完整性（helper 取回自身原始 stage 路径：stage 传参）
if [ ! -f "$STAGE/demx-agent.jar" ]; then echo 'stage missing jar'; finish_result FAILED 'PREPARE_FAILED: stage 缺少 demx-agent.jar'; exit 1; fi
echo "[helper] backup current files"
mkdir -p "$BACKUP"; chmod 700 "$BACKUP"
cp -p "$HOME_DIR/demx-agent.jar" "$BACKUP/demx-agent.jar"
rm -rf "$BACKUP/bin" "$BACKUP/conf" "$BACKUP/lib"
cp -a "$HOME_DIR/bin" "$BACKUP/bin"; [ -d "$HOME_DIR/lib" ] && cp -a "$HOME_DIR/lib" "$BACKUP/lib" || true
cp -a "$HOME_DIR/conf" "$BACKUP/conf"
for f in THIRD_PARTY_NOTICES.txt; do [ -f "$HOME_DIR/$f" ] && cp -p "$HOME_DIR/$f" "$BACKUP/$f" || true; done
echo "$FROM" > "$BACKUP/version-from.txt"
echo "[helper] stop old agent (version $FROM)"
stop_agent

install_new() {
  local tmpjar="$HOME_DIR/.demx-agent.jar.new"
  cp -f "$STAGE/demx-agent.jar" "$tmpjar" && chmod 644 "$tmpjar" && mv -f "$tmpjar" "$HOME_DIR/demx-agent.jar" || return 1
  mkdir -p "$HOME_DIR/lib"
  # W4 复审 P1-6：新包的 lib 存在时先清掉旧 jar，避免跨版本新旧依赖共存于 classpath。
  if [ -d "$STAGE/lib" ] && ls "$STAGE"/lib/*.jar >/dev/null 2>&1; then
    rm -f "$HOME_DIR/lib"/*.jar
    for f in "$STAGE"/lib/*.jar; do [ -f "$f" ] && cp -f "$f" "$HOME_DIR/lib/" || true; done
  fi
  if [ -d "$STAGE/bin" ]; then for f in "$STAGE"/bin/*; do [ -f "$f" ] || continue; b=$(basename "$f"); [ "$b" = 'upgrade-helper.sh' ] && continue; install -m 755 "$f" "$HOME_DIR/bin/$b" || return 1; done; fi
  if [ -f "$STAGE/conf/agent.properties.template" ]; then cp -f "$STAGE/conf/agent.properties.template" "$HOME_DIR/conf/agent.properties.template"; chmod 644 "$HOME_DIR/conf/agent.properties.template"; fi
  [ -f "$STAGE/THIRD_PARTY_NOTICES.txt" ] && cp -f "$STAGE/THIRD_PARTY_NOTICES.txt" "$HOME_DIR/THIRD_PARTY_NOTICES.txt" || true
  set_conf_version "$TARGET" || return 1
  return 0
}

wait_health() {
  # $1=expectedVersion  $2=timeoutSec  $3=markerFile(optional)  $4=logStartLine(optional, for rollback)
  # R4.1：回滚分支只检查本次启动之后新增的日志行（必须在 start_agent 前用 wc -l 记录行号），
  # 避免命中上次甚至去年的 “DEMX agent starting: version=$FROM” 旧 banner 造成假健康。
  local ver=$1 secs=$2 marker=${3:-} log_from=${4:-0} i pidf="$HOME_DIR/run/agent.pid" pid
  for _i in $(seq 1 "$secs"); do
    if [ -n "$marker" ] && [ -f "$marker" ]; then
      pid=$(cat "$pidf" 2>/dev/null || true)
      if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then return 0; fi
    fi
    if [ -z "$marker" ] && [ -f "$pidf" ]; then
      pid=$(cat "$pidf" 2>/dev/null || true)
      if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && [ -f "$HOME_DIR/logs/agent.log" ] \
        && tail -n +$((log_from + 1)) "$HOME_DIR/logs/agent.log" 2>/dev/null | grep -q "DEMX agent starting: version=$ver "; then return 0; fi
    fi
    sleep 1
  done
  return 1
}

start_agent() {
  [ -x "$HOME_DIR/bin/start.sh" ] || return 1
  # W4 复审（自升级回归发现）：本 helper 持有 flock fd 9；被启动的新 Agent 会继承该 fd 并把锁带到长期运行的
  # JVM 中，导致下一次升级 helper 永久报 "another upgrade helper is running"。启动子进程时显式关闭 fd 9。
  DEMX_AGENT_HOME="$HOME_DIR" bash "$HOME_DIR/bin/start.sh" > "$WORK/start.out" 2>&1 9>&- || return 1
  return 0
}

echo "[helper] install new version $TARGET"
if install_new; then
  # R4.1：新版本启动前清掉旧 marker（同版本重装时旧 Agent 可能已按旧 current.properties 写过）。
  rm -f "$UPG/health-$UID_.ok"
  if start_agent; then
    if wait_health "$TARGET" 75 "$UPG/health-$UID_.ok"; then
      echo "[helper] health ok: new version $TARGET"
      rm -rf "$STAGE" 2>/dev/null || true
      finish_result SUCCEEDED "upgraded $FROM -> $TARGET; health check ok"
      exit 0
    fi
    echo '[helper] health timeout after installing new version'
  else echo '[helper] new agent start.sh failed'; fi
else echo '[helper] install_new failed'; fi

echo '[helper] ROLLBACK start'
stop_agent
cp -p "$BACKUP/demx-agent.jar" "$HOME_DIR/demx-agent.jar" || true
rm -rf "$HOME_DIR/bin.new" 2>/dev/null || true
if [ -d "$BACKUP/bin" ]; then rm -rf "$HOME_DIR/bin.failed"; cp -a "$HOME_DIR/bin" "$HOME_DIR/bin.failed" 2>/dev/null || true; cp -a "$BACKUP/bin/." "$HOME_DIR/bin/" || true; chmod 755 "$HOME_DIR/bin/"*.sh 2>/dev/null || true; fi
if [ -d "$BACKUP/lib" ]; then rm -rf "$HOME_DIR/lib"; cp -a "$BACKUP/lib" "$HOME_DIR/lib" || true; fi
if [ -d "$BACKUP/conf" ]; then cp -a "$BACKUP/conf/." "$HOME_DIR/conf/" || true; chmod 600 "$HOME_DIR/conf/agent.properties"; fi
# R4.1：回滚前记录日志当前行号；之后只检查新增行里的 banner（旧日志可能已有同版本启动记录）。
ROLLBACK_LOG_FROM=0
if [ -f "$HOME_DIR/logs/agent.log" ]; then ROLLBACK_LOG_FROM=$(wc -l < "$HOME_DIR/logs/agent.log" 2>/dev/null || echo 0); fi
if start_agent; then
  if wait_health "$FROM" 60 "" "$ROLLBACK_LOG_FROM"; then
    echo "[helper] rollback health ok: restored $FROM"
    finish_result ROLLED_BACK "upgrade to $TARGET failed health check; rolled back to $FROM and health ok"
    exit 3
  fi
  echo '[helper] rollback start health timeout'
else echo '[helper] rollback start.sh failed'; fi
finish_result FAILED "upgrade to $TARGET failed and rollback to $FROM did not become healthy; manual recovery: backup at $BACKUP"
exit 4
