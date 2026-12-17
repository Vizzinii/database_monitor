#!/usr/bin/env bash
# W0-B 阶段二：最终 SQL/端口/内存/权限/明文扫描证据（在测试机上以 demxdev 执行；不输出明文口令）
# 用法（测试机）: bash scripts/remote/m2_sql_evidence.sh > evidence/M2/20_sql_evidence.txt 2>&1
set -u
. /opt/demx/config/server.env
cd /tmp
DISQL=/dm/dmdbms/bin/disql
META="$DEMX_META_USER/$DEMX_META_PASSWORD@127.0.0.1:5237"

echo "===== 0. 时间 / 主机 ====="
date '+%F %T %Z'
hostname

echo
echo "===== 1. 进程与监听（平台仅 127.0.0.1:18080；Agent 无 TCP/UDP 监听） ====="
ss -lntp 2>/dev/null | grep -E ':(18080|5237|5238|32156|6363|6364|5236|4236) ' || true
echo "-- java/dmserver/dmap processes --"
ps -eo pid,rss,comm,args --sort=-rss | grep -E 'java|dmserver|dmap' | grep -v grep | awk '{printf "%s rss_kb=%s ", $1, $2; for(i=3;i<=NF && i<=8;i++) printf "%s ", $i; print ""}' | cut -c1-220
echo "-- official DEM/dmagent processes (expect 0) --"
ps -eo args | grep -E '/opt/dmdem|dmagent' | grep -v grep | wc -l
echo "-- demx-agent listening sockets (expect none) --"
AGPID=$(pgrep -f 'demx-agent.jar' | head -1)
if [ -n "$AGPID" ]; then ss -lntup 2>/dev/null | grep "pid=$AGPID," | wc -l; else echo "AGENT_NOT_RUNNING"; fi

echo
echo "===== 2. 内存 / 文件权限 ====="
free -m | head -2
stat -c '%a %n' /opt/demx/config/server.env /home/demxdev/demx-agent/conf/agent.properties /home/demxdev/demx-agent/data/state.properties /home/demxdev/.demx-auth.pass 2>/dev/null

echo
echo "===== 3. 迁移历史 SCHEMA_VERSION（V001、V002） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 240 pagesize 100
select VERSION, DESCRIPTION, SUBSTR(CHECKSUM,1,24) CK, TO_CHAR(APPLIED_AT,'YYYY-MM-DD HH24:MI:SS') APPLIED from SCHEMA_VERSION order by VERSION;
select TABLE_NAME from USER_TABLES where TABLE_NAME not like 'OLD_DEMX_%' order by TABLE_NAME;
select 'TABLES' K, COUNT(*) V from USER_TABLES where TABLE_NAME not like 'OLD_DEMX_%'
union all select 'AGENT_NODE', COUNT(*) from AGENT_NODE
union all select 'HOST', COUNT(*) from HOST
union all select 'DB_INSTANCE', COUNT(*) from DB_INSTANCE
union all select 'COLLECT_CONFIG', COUNT(*) from COLLECT_CONFIG
union all select 'DB_CREDENTIAL', COUNT(*) from DB_CREDENTIAL
union all select 'INGEST_BATCH', COUNT(*) from INGEST_BATCH
union all select 'METRIC_SAMPLE', COUNT(*) from METRIC_SAMPLE
union all select 'COLLECT_HEALTH', COUNT(*) from COLLECT_HEALTH
union all select 'PROBE_TASK', COUNT(*) from PROBE_TASK
union all select 'SYSTEM_CONFIG', COUNT(*) from SYSTEM_CONFIG
union all select 'ALERT_RULE', COUNT(*) from ALERT_RULE
union all select 'ALERT_EVENT', COUNT(*) from ALERT_EVENT
union all select 'ALERT_STATE', COUNT(*) from ALERT_STATE
union all select 'CONFIG_VERSION', CONFIG_VERSION from CONFIG_STATE;
SQLEOF

echo
echo "===== 4. 资源运行态（主机 / 数据库 / Agent） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 240 pagesize 100
select ID, NAME, STATUS, INNER_IP, OUTER_IP, TO_CHAR(LAST_HEARTBEAT_AT,'HH24:MI:SS') HB, TO_CHAR(LAST_REPORT_AT,'HH24:MI:SS') RPT from HOST;
select ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, ENABLED, STATUS, VERSION, SUBSTR(LAST_ERROR,1,60) ERR from DB_INSTANCE order by ID;
select AGENT_ID, HOSTNAME, VERSION, STATUS, AGENT_KEY_MASKED, TO_CHAR(LAST_HEARTBEAT_AT,'HH24:MI:SS') HB from AGENT_NODE;
select DB_INSTANCE_ID, USERNAME, LENGTH(PASSWORD_ENC) ENC_LEN, KEY_ID from DB_CREDENTIAL;
select SCOPE_TYPE, SCOPE_ID, CONFIG_KEY, CONFIG_VALUE from COLLECT_CONFIG order by SCOPE_TYPE, SCOPE_ID, CONFIG_KEY;
SQLEOF

echo
echo "===== 5. 告警规则 / 事件 / 连续状态（阶段二 2.6 真实链路留痕） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 260 pagesize 100
select ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE THR, CONSECUTIVE_TIMES N, DURATION_SEC DUR, SEVERITY, ENABLED from ALERT_RULE order by ID;
select ID, RULE_ID, RESOURCE_TYPE RT, RESOURCE_ID RID, STATUS, TO_CHAR(STARTED_AT,'YYYY-MM-DD HH24:MI:SS') STARTED, TO_CHAR(RESOLVED_AT,'YYYY-MM-DD HH24:MI:SS') RESOLVED, TRIGGER_VALUE TV, LAST_VALUE LV, CONSECUTIVE_COUNT CNT from ALERT_EVENT order by ID;
select RULE_ID, RESOURCE_TYPE RT, RESOURCE_ID RID, CONSECUTIVE_COUNT CNT, TO_CHAR(FIRST_HIT_AT,'HH24:MI:SS') FIRST_HIT, TO_CHAR(LAST_EVALUATED_AT,'HH24:MI:SS') LAST_EVAL, LAST_VALUE LV from ALERT_STATE order by RULE_ID, RESOURCE_ID;
select RULE_ID, RESOURCE_TYPE RT, RESOURCE_ID RID, STATUS, COUNT(*) N from ALERT_EVENT GROUP BY RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS order by RULE_ID, STATUS;
SQLEOF

echo
echo "===== 6. 系统配置（掩码项不输出明文：只输出长度/是否掩码） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 240 pagesize 100
select CONFIG_KEY, MASKED, CASE WHEN MASKED=1 THEN '****** (len='||LENGTH(CONFIG_VALUE)||')' ELSE CONFIG_VALUE END VAL, SUBSTR(DESCRIPTION,1,50) DESCR from SYSTEM_CONFIG order by CONFIG_KEY;
SQLEOF

echo
echo "===== 7. 样本现状（ERROR 样本 value 非空计数应为 0） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 200 pagesize 100
select STATUS, COUNT(*) N from METRIC_SAMPLE GROUP BY STATUS order by STATUS;
select 'ERROR_with_value' K, COUNT(*) V from METRIC_SAMPLE where STATUS='ERROR' and VALUE is not null
union all select 'NO_DATA_with_value', COUNT(*) from METRIC_SAMPLE where STATUS='NO_DATA' and VALUE is not null
union all select 'ERROR_without_text', COUNT(*) from METRIC_SAMPLE where STATUS='ERROR' and (ERROR_TEXT is null or LENGTH(TRIM(ERROR_TEXT))=0);
select RESOURCE_TYPE RT, METRIC_FAMILY FAM, COUNT(DISTINCT METRIC) METRICS, COUNT(*) ROWS_ from METRIC_SAMPLE where STATUS='OK' group by RESOURCE_TYPE, METRIC_FAMILY order by RT, FAM;
select B.STATUS, COUNT(*) N, SUM(B.SAMPLE_COUNT) SAMPLES, SUM(B.ERROR_COUNT) ERRS, SUM(B.NO_DATA_COUNT) NODATA, SUM(B.DUPLICATE_COUNT) DUP from INGEST_BATCH B group by B.STATUS order by B.STATUS;
select RESOURCE_TYPE RT, RESOURCE_ID RID, METRIC, VALUE, STATUS, TO_CHAR(COLLECTED_AT,'YYYY-MM-DD HH24:MI:SS') COLLECTED from METRIC_SAMPLE S where ID in (select MAX(ID) from METRIC_SAMPLE group by RESOURCE_TYPE, RESOURCE_ID, METRIC) and ((RESOURCE_TYPE='HOST' and METRIC in ('host.cpu.usage_percent','host.memory.usage_percent','host.uptime_seconds')) or (RESOURCE_TYPE='DB' and METRIC in ('db.instance.open','db.tps','db.qps','db.sessions.total','db.license.days_remaining','db.tablespace.usage_percent'))) order by RESOURCE_TYPE, METRIC;
SQLEOF

echo
echo "===== 8. 探针状态统计（含阶段二真实 Agent 领取回传） ====="
$DISQL "$META" <<'SQLEOF' 2>&1 | grep -v -E '^(DIsql|服务器|DISQL|version)' | grep -v '^SQL>$'
set linesize 200 pagesize 100
select STATUS, COUNT(*) N from PROBE_TASK group by STATUS order by STATUS;
SQLEOF

echo
echo "===== 9. 明文扫描（日志/证据/仓库目录：口令、密钥模式命中应为 0；脚本不打印命中值） ====="
python3 - <<'PYEOF'
import os, re
secrets = []
try:
    for line in open('/opt/demx/config/server.env', encoding='utf-8'):
        m = re.match(r"export\s+(DEMX_MASTER_KEY|DEMX_ENROLL_KEY|DEMX_META_PASSWORD|DEMX_AUTH_PASSWORD)=['\"]?([^'\"\n]+)", line)
        if m: secrets.append((m.group(1), m.group(2)))
    for line in open('/home/demxdev/demx-agent/conf/agent.properties', encoding='utf-8'):
        if '=' in line and not line.strip().startswith('#'):
            k, v = line.strip().split('=', 1)
            if k.strip() in ('agent.key', 'enroll.key', 'enrollKey', 'agentKey'): secrets.append((k.strip(), v.strip()))
except Exception as e:
    print('scan setup error:', e)
paths = ['/opt/demx/logs', '/home/demxdev/demx-agent/logs', '/home/demxdev/southgrid-dem/evidence', '/home/demxdev/southgrid-dem/docs', '/home/demxdev/southgrid-dem/apps', '/home/demxdev/southgrid-dem/tests']
hits = {}
files_scanned = 0
for p in paths:
    for root, _, files in os.walk(p):
        if 'node_modules' in root or '/target/' in root: continue
        for f in files:
            fp = os.path.join(root, f)
            try:
                if os.path.getsize(fp) > 8_000_000: continue
                data = open(fp, 'rb').read()
                files_scanned += 1
            except Exception: continue
            for name, val in secrets:
                if len(val) >= 8 and val.encode() in data:
                    hits[name] = hits.get(name, 0) + 1
print('secret_patterns=%d files_scanned=%d hits=%s' % (len(secrets), files_scanned, hits if hits else 'NONE'))
PYEOF

echo
echo "===== 10. 阶段二前端静态包（jar 内 classpath:/static） ====="
/opt/demx/tools/jdk-17.0.21.1+2/bin/jar tf /opt/demx/app/southgrid-dem-server.jar | grep -E 'BOOT-INF/classes/static/' | head -20
echo "-- jar sha256 --"
sha256sum /opt/demx/app/southgrid-dem-server.jar /home/demxdev/southgrid-dem/apps/server/target/southgrid-dem-server.jar | awk '{print $1, $2}'
echo
echo "===== END ====="
