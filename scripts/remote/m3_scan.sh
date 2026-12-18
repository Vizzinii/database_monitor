#!/usr/bin/env bash
# W0-B 阶段三（3.6）：零依赖 + 安全扫描证据（在测试机上以 demxdev 执行；不输出任何明文口令）。
# 用法（测试机）: bash scripts/remote/m3_scan.sh > evidence/M3/scan_vm.txt 2>&1
set -u
ROOT=/home/demxdev/m3-fresh
JDK=/opt/demx/tools/jdk-17.0.21.1+2/bin
DISQL=/dm/dmdbms/bin/disql
REPO=/home/demxdev/southgrid-dem

echo "===== 0. time/host ====="
date '+%F %T %Z'; hostname

echo; echo "===== 1. 运行态端口（主实例 18080 / fresh 18081 / DEMXDB 5237 / EXAMDB 5238 / 官方 32156,6363,6364） ====="
ss -lntp 2>/dev/null | grep -E ':(18080|18081|5237|5238|32156|6363|6364|5236) ' | awk '{print $4, $6}' | sort -u
echo "-- official DEM/dmagent processes (expect 0) --"
ps -eo args | grep -E '/opt/dmdem|dmagent' | grep -v grep | wc -l
echo "-- fresh agent listening sockets (expect 0) --"
AGPID=$(cat "$ROOT/agent/run/agent.pid" 2>/dev/null)
echo "fresh_agent_pid=$AGPID listening=$(ss -lntup 2>/dev/null | grep -c "pid=$AGPID," || true)"
echo "-- main agent listening sockets (expect 0) --"
AGPID2=$(cat /home/demxdev/demx-agent/run/agent.pid 2>/dev/null)
echo "main_agent_pid=$AGPID2 listening=$(ss -lntup 2>/dev/null | grep -c "pid=$AGPID2," || true)"
echo "-- platform listen addresses --"
ss -lntp 2>/dev/null | grep -E ':(18080|18081) ' | awk '{print $4}' | sort -u

echo; echo "===== 2. 文件权限（expect 600） ====="
stat -c '%a %n' /opt/demx/config/server.env /home/demxdev/demx-agent/conf/agent.properties \
  "$ROOT/opt/config/server.env" "$ROOT/agent/conf/agent.properties" "$ROOT/agent/data/state.properties" \
  "$ROOT/secrets/master.key" "$ROOT/secrets/enroll.key" "$ROOT/secrets/admin.pass" "$ROOT/secrets/meta.pass" 2>/dev/null

echo; echo "===== 3. 发布物 jar / Agent 包：官方内容扫描（禁止项） ====="
SERVER_JAR=/opt/demx/app/southgrid-dem-server.jar
echo "server_jar_sha256=$(sha256sum "$SERVER_JAR" | awk '{print $1}')"
echo "installed_fresh_jar_equals_release=$(sha256sum "$ROOT/opt/app/southgrid-dem-server.jar" | awk '{print $1}')"
echo "-- entries total --"
"$JDK/jar" tf "$SERVER_JAR" | wc -l
echo "-- forbidden official entries (dem.war|dmagent|dmdem|DMAgent|com/dameng/dem) expect 0 --"
"$JDK/jar" tf "$SERVER_JAR" | grep -Ei '(dem\.war|dmagent|dmdem|com/dameng/dem|DEM[0-9])' | wc -l
echo "-- server static resources (own frontend) --"
"$JDK/jar" tf "$SERVER_JAR" | grep -E '^BOOT-INF/classes/static/' | head -10
echo "-- server bundled libs (BOOT-INF/lib) --"
"$JDK/jar" tf "$SERVER_JAR" | grep -E '^BOOT-INF/lib/' | sed 's#BOOT-INF/lib/##' | sort
echo "-- server jar entries suspicious official jar names in libs (expect 0) --"
"$JDK/jar" tf "$SERVER_JAR" | grep -Ei '^BOOT-INF/lib/.*(dem|dmagent|dmdem|dma).*\.jar$' | grep -viE 'DmJdbcDriver8' | wc -l
echo "-- DM JDBC driver (third-party, registered) --"
"$JDK/jar" tf "$SERVER_JAR" | grep -Ei 'DmJdbcDriver|dm\.jdbc' | head -3
sha256sum "$SERVER_JAR" 2>/dev/null | awk '{print "server:", $1}'
unzip -l "$SERVER_JAR" 2>/dev/null | grep -Ei 'DmJdbcDriver8.*\.jar' | awk '{print $4, $1}' | head -3
echo "-- agent jar / package --"
AGENT_JAR="$ROOT/artifacts/agent-pkg/demx-agent.jar"
echo "agent_jar_sha256=$(sha256sum "$AGENT_JAR" | awk '{print $1}')"
echo "agent_jar_entries=$("$JDK/jar" tf "$AGENT_JAR" | wc -l)"
echo "-- forbidden official entries in agent jar (expect 0) --"
"$JDK/jar" tf "$AGENT_JAR" | grep -Ei '(dem\.war|dmdem|com/dameng/dem|com/southgrid/demx/agent)' | grep -v '^com/southgrid/demx/agent/' | wc -l
echo "-- agent jar top-level packages (own) --"
"$JDK/jar" tf "$AGENT_JAR" | grep -E '^com/southgrid/demx/agent/' | head -25
echo "-- offline package listing --"
tar -tzf "$ROOT/artifacts/demx-agent-0.1.0.tar.gz" | sort
echo "offline_pkg_sha256=$(sha256sum "$ROOT/artifacts/demx-agent-0.1.0.tar.gz" | awk '{print $1}')"

echo; echo "===== 4. 仓库/脚本/依赖清单中官方产物引用（只检查文件路径与二进制文件名，不扫文档叙述） ====="
cd "$REPO"
echo "-- tracked/working files with official artifact filenames (expect only docs/scripts text) --"
find apps agents deploy libs scripts tests -type f \( -name '*.war' -o -name 'dmagent*' -o -name 'dmdem*' \) 2>/dev/null | wc -l
echo "-- deployed dirs for official war/dmagent jar (expect 0) --"
find /opt/demx "$ROOT/opt" "$ROOT/agent" -type f \( -name '*.war' -o -name '*dmagent*' \) 2>/dev/null | wc -l

echo; echo "===== 5. 凭据/密钥泄漏扫描（只输出模式名与命中数，不输出值） ====="
python3 - <<'PYEOF'
import os, re
ROOT = '/home/demxdev/m3-fresh'
REPO = '/home/demxdev/southgrid-dem'
secrets = []
def add(name, val):
    if val and len(val) >= 8:
        secrets.append((name, val))
try:
    for line in open('/opt/demx/config/server.env', encoding='utf-8'):
        m = re.match(r"export\s+(DEMX_MASTER_KEY|DEMX_ENROLL_KEY|DEMX_META_PASSWORD|DEMX_AUTH_PASSWORD)=['\"]?([^'\"\n]+)", line)
        if m: add('main.' + m.group(1), m.group(2))
    for line in open('/home/demxdev/demx-agent/conf/agent.properties', encoding='utf-8'):
        if '=' in line and not line.strip().startswith('#'):
            k, v = line.strip().split('=', 1)
            if k.strip() in ('agent.key', 'agent.enroll.key', 'enroll.key'): add('main.agent.' + k.strip(), v.strip())
    for line in open(ROOT + '/opt/config/server.env', encoding='utf-8'):
        m = re.match(r"export\s+(DEMX_MASTER_KEY|DEMX_ENROLL_KEY|DEMX_META_PASSWORD|DEMX_AUTH_PASSWORD)=['\"]?([^'\"\n]+)", line)
        if m: add('fresh.' + m.group(1), m.group(2))
    for line in open(ROOT + '/agent/conf/agent.properties', encoding='utf-8'):
        if '=' in line and not line.strip().startswith('#'):
            k, v = line.strip().split('=', 1)
            if k.strip() in ('agent.key', 'agent.enroll.key', 'enroll.key'): add('fresh.agent.' + k.strip(), v.strip())
    for n in ('master.key', 'enroll.key', 'admin.pass', 'meta.pass'):
        add('fresh.secretfile.' + n, open(ROOT + '/secrets/' + n, encoding='utf-8').read().strip())
    # EXAMDB password pattern comes from the environment only (never stored in this script/repo)
    add('examdb.password', os.environ.get('M3_EXAM_PW', ''))
except Exception as e:
    print('scan setup error:', e)
paths = ['/opt/demx/logs', ROOT + '/opt/logs', ROOT + '/agent/logs', '/home/demxdev/demx-agent/logs',
         REPO + '/evidence', REPO + '/docs', REPO + '/apps', REPO + '/tests', REPO + '/scripts', REPO + '/agents', REPO + '/deploy', REPO + '/README.md']
hits = {}
files_scanned = 0
for p in paths:
    if os.path.isfile(p):
        walk = [(os.path.dirname(p), [], [os.path.basename(p)])]
    else:
        walk = os.walk(p)
    for root, _, files in walk:
        if 'node_modules' in root or '/target/' in root: continue
        for f in files:
            fp = os.path.join(root, f)
            try:
                if os.path.getsize(fp) > 12_000_000: continue
                data = open(fp, 'rb').read(); files_scanned += 1
            except Exception: continue
            for name, val in secrets:
                if val.encode() in data:
                    hits[name] = hits.get(name, 0) + 1
print('secret_patterns=%d files_scanned=%d hits=%s' % (len(secrets), files_scanned, hits if hits else 'NONE'))
PYEOF

echo; echo "===== 6. 数据库内凭据为密文 / service_key 掩码（不输出值） ====="
set -a; . "$ROOT/opt/config/server.env"; set +a
printf "set linesize 200 pagesize 50\nselect 'ENC_LEN='||LENGTH(PASSWORD_ENC)||' PIN_PLAIN='||CASE WHEN PASSWORD_ENC LIKE '%%Dameng%%' THEN 1 ELSE 0 END from DB_CREDENTIAL;\nselect CONFIG_KEY, MASKED, CASE WHEN MASKED=1 THEN '******' ELSE CONFIG_VALUE END V from SYSTEM_CONFIG where CONFIG_KEY='service_key';\n" | \
  $DISQL "$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237" 2>&1 | grep -E 'ENC_LEN=|service_key|\*\*\*\*\*\*' | head -3

echo; echo "===== 7. 内存 ====="
free -m | head -2
echo "===== END ====="
