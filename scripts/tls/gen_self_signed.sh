#!/usr/bin/env bash
# W1.2 仅测试用：为 DEMX 生成 PKCS12 自签证书（浏览器入口与 Agent 出站使用同一 keystore）。
# 用法： bash scripts/tls/gen_self_signed.sh <输出目录（应在非同步路径，chmod 700）> [SAN_HOST]
# 默认 SAN_HOST=127.0.0.1,localhost；远程 Agent 需把 SAN 写成测试机可达的 IP/DNS 并在 Agent
# trustStore 中显式信任该证书（Agent 默认校验主机名/证书，不默认信任全部证书）。
# 证书、私钥、口令都是测试材料，不入仓库/同步盘；生产请使用正式 CA 证书。
set -euo pipefail
OUT="${1:?usage: gen_self_signed.sh <out-dir> [san-host]}"
SAN_HOST="${2:-127.0.0.1}"
JAVA_HOME="${DEMX_JAVA_HOME:-${JAVA_HOME:-/opt/demx/tools/jdk-17.0.21.1+2}}"
KEYTOOL="$JAVA_HOME/bin/keytool"
[ -x "$KEYTOOL" ] || { echo "keytool not found: $KEYTOOL" >&2; exit 1; }
mkdir -p "$OUT"; chmod 700 "$OUT"
STORE="$OUT/demx-server.p12"
PASS_FILE="$OUT/keystore.pass"
if [ -f "$STORE" ]; then echo "refusing to overwrite existing $STORE" >&2; exit 2; fi
# 随机口令（仅写入 600 文件，不打印）
umask 077
python3 - "$PASS_FILE" <<'PY'
import secrets, sys
open(sys.argv[1], "w").write(secrets.token_urlsafe(24))
PY
PASS="$(cat "$PASS_FILE")"
SAN="dns:localhost,ip:127.0.0.1${SAN_HOST:+,dns:${SAN_HOST}}"
if [ "$SAN_HOST" != "127.0.0.1" ] && [ "$SAN_HOST" != "localhost" ]; then
  case "$SAN_HOST" in
    *[a-zA-Z]*) SAN="$SAN,dns:${SAN_HOST}" ;;
    *) SAN="$SAN,ip:${SAN_HOST}" ;;
  esac
fi
"$KEYTOOL" -genkeypair -alias demx -keyalg RSA -keysize 2048 -validity 90 \
  -dname "CN=${SAN_HOST},O=DEMX-Test,OU=Lab" -storetype PKCS12 -keystore "$STORE" \
  -storepass "$PASS" -keypass "$PASS" -ext "SAN=${SAN}" >/dev/null 2>&1
# 导出公钥证书供 Agent trustStore 显式信任（不含私钥）
"$KEYTOOL" -exportcert -rfc -alias demx -keystore "$STORE" -storepass "$PASS" -file "$OUT/demx-server.crt" >/dev/null 2>&1
"$KEYTOOL" -importcert -noprompt -alias demx-platform -file "$OUT/demx-server.crt" \
  -keystore "$OUT/demx-truststore.p12" -storetype PKCS12 -storepass "$PASS" >/dev/null 2>&1
chmod 600 "$STORE" "$OUT/demx-server.crt" "$OUT/demx-truststore.p12" "$PASS_FILE"
echo "created keystore: $STORE"
echo "server.env TLS lines (口令请从 $PASS_FILE 取，不在此输出):"
echo "export DEMX_TLS_ENABLED=true"
echo "export DEMX_TLS_KEYSTORE='$STORE'"
echo "export DEMX_TLS_KEYSTORE_PASSWORD='<from keystore.pass>'"
echo "export DEMX_TLS_KEYSTORE_TYPE='PKCS12'"
echo "export DEMX_TLS_KEY_ALIAS='demx'"
echo "Agent trustStore: $OUT/demx-truststore.p12 (password from keystore.pass)"
