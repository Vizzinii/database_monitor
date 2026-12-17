# 自研 Agent ↔ 平台 协议 v1.0（W0-B）

- 日期：2026-12-17
- 状态：v1.0 定稿，W0-B 阶段一实现依据
- 依据：[W0B_技术设计方案_20261217.md](<../../../W0B_技术设计方案_20261217.md>)、[W0B_执行计划_20261217.md](<../../../W0B_执行计划_20261217.md>)、[Agent 最小接口草案](<_调研_20261216/w0a/agent-minimal-interface.md>)
- 边界：**全部为 Agent 主动出站的 HTTP 请求**；Agent 不监听任何入站端口；平台不主动连接被监控主机。探针只承载“连接测试”，不是命令/脚本通道（远程命令 W1 不做）。
- 传输：W0-B 测试环境走 HTTP `http://127.0.0.1:18080`（回环/本机），正式 TLS 留 W1。平台基地址即 `server.url`，**不带 `/dem` 后缀**。
- 字符集：UTF-8，JSON；时间用带时区偏移的 ISO-8601（如 `2026-12-17T20:30:00.123+08:00`）。

## 1. 身份、密钥与鉴权

| 项 | 说明 |
|---|---|
| Agent 安装 | 安装脚本为本机生成随机 `agent.key`（32 位十六进制），写入 `conf/agent.properties`（权限 600）；平台另下发一个安装期共享 `enroll.key`，只用于首次注册 |
| `agentId` | 首次注册由平台分配 UUID 并持久化；Agent 存在本机 `data/state.properties`，重启复用，不重复注册 |
| 首次注册 | `POST /agent/register` 带 `X-Agent-Key: <agent.key>` 与 `X-Agent-Enroll-Key: <enroll.key>`。平台校验 enroll key 后创建 `AGENT_NODE`（保存 agent.key 的 SHA-256 哈希 + 主密钥加密值 + 掩码），返回 `agentId`/`hostId` |
| 已注册请求 | 所有 `/agent/**` 请求带 `X-Agent-Id` + `X-Agent-Key`；平台常量时间比对 SHA-256 哈希，不符返回 `401 UNAUTHORIZED` |
| 注册幂等 | 带已有 `X-Agent-Id` 且 key 正确 → 返回同一 Agent，刷新主机信息；若 key 哈希已存在于某 `AGENT_NODE` 且未带/未知 agentId → 返回已有 Agent（本机 state 丢失也能恢复）；否则才新建 |
| 不回查 | 任何平台 API 不返回明文 `agent.key`、哈希或密文，只返回 `agentKeyMasked`（如 `ab12****ef34`）；DB 口令同理只返回 `hasPassword`/`******` |
| 平台主密钥 | `DEMX_MASTER_KEY` 环境变量（Base64 32 字节），只存在平台侧 `config/server.env`（600）；用于 `DB_CREDENTIAL.password_enc`、`AGENT_NODE.agent_key_enc`、`PROBE_TASK.password_enc`、系统配置掩码项的 AES-256-GCM 落库加密 |

### 1.1 下发给 Agent 的库口令二次加密

平台落库用主密钥；下发给 Agent 时不发主密钥、也不发落库密文，而是用该 Agent 的 `agent.key` 派生：

```text
deriveKey(agentId, agentKey) = SHA-256( "demx-db-cred-v1|" + agentId + "|" + agentKey )   // 32 bytes
cipherText = Base64( nonce[12 bytes] || AES-256-GCM(key=deriveKey, plaintext=UTF-8(password)) )
```

- 协议字段：`passwordAlg = "AES-256-GCM;KDF=SHA-256(demx-db-cred-v1|agentId|agentKey);nonce=12B"`、`passwordCipher = <base64>`。
- Agent 收到后用同一公式解密，仅用于 JDBC 连接，不写日志、不落盘。
- 平台永远不会把主密钥发给 Agent。

## 2. 时间口径

- 平台时间阈值：`maxClockSkewSeconds = min(5 分钟, mf_invalid_time=180s)` → **180s**（`application.yml: demx.agent.max-clock-skew-seconds`）。
- `POST /agent/report` 的 `collectedAt` 与平台接收时间（`received_at`）偏差 `abs(serverNow - collectedAt) > 180s` → 整批拒绝：HTTP 400，`code=TIME_OUT_OF_WINDOW`，并在 `INGEST_BATCH` 留 `REJECTED_TIME` 记录（隔离统计）。
- 迟到但仍落在 180s 窗口内的批次按正常入库（`received_at - collected_at` 记入 `COLLECT_HEALTH.delay_ms`）。
- 平台不信任 Agent 时钟做判断，窗口校验用平台自己的时间。

## 3. 端点总览

| 端点 | 鉴权 | 用途 |
|---|---|---|
| `POST /agent/register` | `X-Agent-Key` + 首次 `X-Agent-Enroll-Key` | 首次注册/幂等重注册 |
| `POST /agent/heartbeat` | `X-Agent-Id` + `X-Agent-Key` | 心跳，返回 configVersion 等 |
| `POST /agent/report` | 同上 | 指标批次上报，幂等入库，返回 configVersion |
| `GET /agent/config?version=N` | 同上 | 拉取采集配置（含库对象、加密凭据、频率） |
| `GET /agent/probes` | 同上 | 领取一次性连接探针任务（返回即认领） |
| `POST /agent/probes/result` | 同上 | 回传探针结果 |

错误统一格式：`{"code":"...","message":"...","timestamp":"..."}`。
通用错误码：`401 UNAUTHORIZED`（缺/错密钥）、`400 INVALID_REQUEST`（JSON/字段非法）、`400 INVALID_BATCH`（样本非法）、`400 TIME_OUT_OF_WINDOW`、`400 INVALID_RESOURCE`（资源不属于本 Agent）、`403 ENROLL_DENIED`（注册 enroll key 不符）、`404 NOT_FOUND`、`409 PROBE_ALREADY_DONE`（探针已完成且结果不同；同结果幂等返回 200）。业务失败不得静默当 0。

## 4. 端点细节

### 4.1 POST /agent/register

请求头：`X-Agent-Key: <agent.key>`；首次 `X-Agent-Enroll-Key: <enroll.key>`；`Content-Type: application/json`。

```json
{
  "agentId": "可空；本机已保存的 agentId",
  "hostname": "kylin10",
  "os": "Linux",
  "osVersion": "Kylin V10 SP3",
  "arch": "amd64",
  "ipList": ["192.168.17.129"],
  "cpuCores": 2,
  "memTotalMb": 2908,
  "diskTotalMb": 36864,
  "version": "0.1.0",
  "capabilities": ["host", "db", "probe"],
  "installTime": "2026-12-17T20:00:00+08:00"
}
```

响应 200：

```json
{
  "agentId": "0b6e...uuid",
  "hostId": 1,
  "configVersion": 1,
  "heartbeatIntervalSec": 15,
  "reportIntervalSec": 60,
  "serverTime": "2026-12-17T20:30:00.000+08:00"
}
```

- 首次注册自动建 `HOST`（`name=hostname`，`agent_id` 唯一）；`inner_ip`、`outer_ip` 默认回填 `ipList[0]`，`ip_list` 以逗号拼接（保留“配置网络”入口，可经 `PUT /api/hosts/{id}/network` 改）。
- 重复注册（已有 agentId 或 key 哈希命中）不得新增 `AGENT_NODE`/`HOST` 行；只刷新 `hostname/os/ipList/version/capabilities/last_*` 等。
- enroll key 校验失败（且非已有身份）→ `403 ENROLL_DENIED`。

### 4.2 POST /agent/heartbeat

请求体（可空对象）：

```json
{"status": "ONLINE", "version": "0.1.0"}
```

响应 200：

```json
{"serverTime":"...","heartbeatIntervalSec":15,"reportIntervalSec":60,"configVersion":2}
```

- 更新 `AGENT_NODE.last_heartbeat_at / status='ONLINE'` 与 `HOST.last_heartbeat_at / status='ONLINE'`。
- `configVersion` 与 Agent 本地不一致时，Agent 必须调用 `GET /agent/config?version=<本地>` 拉取。

### 4.3 POST /agent/report

```json
{
  "batchId": "c2b1a6e5-...（Agent 生成 UUID；重试复用同一 batchId）",
  "collectedAt": "2026-12-17T20:30:00.123+08:00",
  "configVersion": 2,
  "samples": [
    {"family":"host.stat","resourceType":"HOST","resourceId":1,"metric":"host.cpu.usage_percent","value":3.25,"unit":"%","status":"OK"},
    {"family":"db.info","resourceType":"DB","resourceId":1,"metric":"db.instance.open","value":1,"unit":"bool","status":"OK"},
    {"family":"db.stat","resourceType":"DB","resourceId":1,"metric":"db.tps","value":null,"unit":"/s","status":"NO_DATA","error":null},
    {"family":"db.info","resourceType":"DB","resourceId":1,"metric":"db.license.days_remaining","value":null,"unit":"day","status":"OK","valueText":"12"}
  ]
}
```

字段：

| 字段 | 必填 | 说明 |
|---|---|---|
| `batchId` | 是 | 1–80 字符，Agent 内唯一；重试同批复用 |
| `collectedAt` | 是 | ISO-8601 带偏移；整批采集时刻（`received_at` 由平台赋值） |
| `configVersion` | 建议 | Agent 当前使用的配置版本（落 `INGEST_BATCH.config_version`，用于配置生效取证） |
| `samples[]` | 是 | 1–500 条；字段：`family`（`host.stat`/`db.info`/`db.stat`/`db.tablespace`/`db.arch`）、`resourceType`（`HOST`/`DB`）、`resourceId`（本 Agent 的 HOST.id 或 DB_INSTANCE.id）、`metric`、`value`（数值，可空）、`valueText`（文本，可空）、`unit`、`status`（`OK`/`ERROR`/`NO_DATA`）、`error`（ERROR 时的错误文本） |
| 样本约束 | — | `OK`：`value` 与 `valueText` 至少一个非空；纯数值指标必须有有限数值。`ERROR`：`value` 必须为 null，`error` 非空；**失败不得写 0**。`NO_DATA`：`value` 必为 null（如 TPS/QPS 首次无基线、归档日志无记录）。 |
| 资源归属 | — | `HOST` 必须是本 Agent 的 HOST；`DB` 必须是该 HOST 下的 DB_INSTANCE；否则整批 `400 INVALID_RESOURCE` |

`family` 与 `metric` 的对应关系见 [指标字典](../metrics/metric-dictionary.md)；同批内 `(resourceType, resourceId, metric)` 不得重复。

处理流程（事务）：

1. 鉴权（401）。
2. 校验 JSON/样本结构与资源归属（400 INVALID_BATCH / INVALID_RESOURCE；在 `INGEST_BATCH` 记 `REJECTED_INVALID`）。
3. 时间窗口校验（400 TIME_OUT_OF_WINDOW；记 `REJECTED_TIME`，计入隔离统计）。
4. 以 `(agent_id, batch_id)` 唯一键插入 `INGEST_BATCH(status='ACCEPTED')`；唯一键冲突 = 重复批次：**不写样本**、`duplicate_count+1`、返回 200 `status=DUPLICATE`（幂等重试视为成功；即使原批次为 REJECTED 也按原结论处理：重复已拒绝批次返回 400 原错误码）。
5. 写 `METRIC_SAMPLE`（逐条，`value` 为空表示失败/无数据）、更新 `COLLECT_HEALTH`（按 `agent_id+resource_type+resource_id+family`：有 OK → `last_success_at=collectedAt`、`consecutive_failures=0`、`last_error=null`；全 ERROR → `consecutive_failures+1`、`last_error=首条 error`；NO_DATA 不算失败也不算成功）、更新 `HOST.last_report_at` / `DB_INSTANCE.last_success_at|last_error|status`。

响应 200（新批次）：

```json
{"batchId":"...","status":"ACCEPTED","duplicate":false,"sampleCount":10,"acceptedCount":10,"errorCount":0,"noDataCount":0,"configVersion":2,"serverTime":"..."}
```

响应 200（重复批次）：

```json
{"batchId":"...","status":"DUPLICATE","duplicate":true,"configVersion":2,"serverTime":"..."}
```

`errorCount` = 本次 `status=ERROR` 的样本数；`noDataCount` = `NO_DATA` 样本数。

### 4.4 GET /agent/config?version=N

- 无 `version` 或 `version` 与当前不一致 → 返回完整配置，`unchanged=false`。
- 一致 → 返回 `{"configVersion":N,"unchanged":true,"heartbeatIntervalSec":15,"reportIntervalSec":60,"serverTime":"..."}`。

完整响应：

```json
{
  "configVersion": 3,
  "unchanged": false,
  "heartbeatIntervalSec": 15,
  "reportIntervalSec": 60,
  "serverTime": "...",
  "host": {"hostId": 1, "name": "kylin10", "innerIp": "192.168.17.129", "outerIp": "192.168.17.129",
           "frequencies": {"gather_mf_stat_freq": 60}},
  "databases": [
    {"dbInstanceId": 1, "name": "EXAMDB", "dbType": "DM8", "host": "192.168.17.129", "port": 5238,
     "instanceName": "EXAMSVR", "serviceName": "", "siteType": "DB", "enabled": true, "connectParams": "",
     "username": "SYSDBA", "passwordAlg": "AES-256-GCM;KDF=SHA-256(demx-db-cred-v1|agentId|agentKey);nonce=12B",
     "passwordCipher": "<base64>",
     "frequencies": {"gather_db_info_freq": 60, "gather_db_stat_freq": 60, "gather_db_tablespace_freq": 600, "gather_db_arch_freq": 60}}
  ]
}
```

- `databases` 仅列出该 Agent 的 HOST 下的 DB 实例（`enabled=false` 也列出，由 Agent 停止采集）。
- 频率键（秒，0=关闭）：`gather_mf_stat_freq`（主机 5 项+扩展）、`gather_db_info_freq`、`gather_db_stat_freq`、`gather_db_tablespace_freq`、`gather_db_arch_freq`。默认值对齐 W0-A：主机 60、数据库状态 60、表空间 600、归档 60。
- `configVersion` 是平台全局单调号，任何影响 Agent 的变更（新增/修改/删除 DB 实例、改频率、改凭据、改主机网络）都会 +1。

### 4.5 GET /agent/probes

响应 200：

```json
{"probes":[{"probeId":"a1b2...","dbInstanceId":1,"host":"192.168.17.129","port":5238,"username":"SYSDBA",
            "passwordAlg":"AES-256-GCM;KDF=SHA-256(demx-db-cred-v1|agentId|agentKey);nonce=12B",
            "passwordCipher":"<base64>","instanceName":"EXAMSVR","connectParams":"","timeoutMs":5000,
            "expiresAt":"2026-12-17T20:31:00.000+08:00"}]}
```

- 无任务返回 `{"probes":[]}`。
- 平台把该 Agent 的 `PENDING` 且未过期探针原子认领为 `CLAIMED` 后返回；Agent 领取后立刻执行（不排队、不跨轮次重复执行；若 5xx 重试导致重复领取，按 `probeId` 去重）。
- 探针只包含“连接测试”参数：主机/端口/用户名/一次性加密口令/实例名/连接参数/超时/过期时间/任务 ID；**不含脚本、命令、SQL 文本**。

### 4.6 POST /agent/probes/result

```json
{"probeId":"a1b2...","success":true,"message":"连接成功：EXAMSVR (DM8)","latencyMs":18,"finishedAt":"2026-12-17T20:30:05.123+08:00"}
```

响应 200：`{"probeId":"...","status":"DONE","serverTime":"..."}`。
- 失败（错误口令/端口不可达/超时/实例名错误）也回传 `success=false` + 明确原因（截断 ≤500 字）。
- 仅探针归属 Agent 可回传；未知 probeId → 404；同结果重复回传幂等 200，不同结果 409。
- 平台侧：`POST /api/probes` 同步等待最多 `waitMs`（默认 12000，允许 1000–15000）；等待期间轮询 `PROBE_TASK`。Agent 离线（`AGENT_NODE.status != 'ONLINE'` 或 `last_heartbeat_at` 超过 `mf_invalid_time=180s`）→ 立即 `status=AGENT_OFFLINE`；等待超时 → `status=TIMEOUT`，DB 中记 `TIMEOUT`；Agent 回传成功/失败 → `status=SUCCESS|FAILED`。

## 5. 平台内部管理接口（W0-B 阶段一，无页面；供 curl/SQL 联调与阶段二页面复用）

阶段一不做登录（阶段二补最小登录，RBAC 留 W1）。以下接口均 `/api/**`，阶段一不鉴权；不返回任何口令/密钥明文。

| 方法/路径 | 说明 |
|---|---|
| `GET /api/health` | 存活检查 `{status:"UP",version,time,database:"UP"}`，启动脚本探活用 |
| `GET /api/agents` | Agent 列表（含 `agentKeyMasked`、`status`、`hostId`、`lastHeartbeatAt`） |
| `GET /api/hosts` / `GET /api/hosts/{id}` | 主机列表/详情（含 `innerIp`、`outerIp`、`ipList`、状态、最近心跳/上报时间） |
| `PUT /api/hosts/{id}/network` | body `{innerIp, outerIp, ipList:[...]}`；校验 IP 非空；同步该主机下 DB 实例的 `host` 为新的 `innerIp`，并如有变化 `configVersion+1` |
| `POST /api/db-instances` | 新增数据库监控对象（见下），返回 201 `{id,...}`；密码只写不读 |
| `GET /api/db-instances?hostId=` / `GET /api/db-instances/{id}` | 列表/详情（无密码，`hasPassword=true`） |
| `PUT /api/db-instances/{id}` | 修改名称/端口/主机/实例名/连接参数/启用/描述/用户名/密码（password 省略或空=不改）；频率用 `PUT /api/collect-config`；影响配置则 `configVersion+1` |
| `DELETE /api/db-instances/{id}` | 删除实例及其凭据/采集配置（样本保留），`configVersion+1` |
| `GET /api/collect-config?scopeType=DB&scopeId=1` | 查看采集频率行 |
| `PUT /api/collect-config` | body `{scopeType:"DB"|"HOST", scopeId:1, configKey:"gather_db_stat_freq", configValue:30}`；`configVersion+1`；返回新版本 |
| `POST /api/probes` | 发起代理测试（同步等待）：`{dbInstanceId:1, waitMs:12000, timeoutMs:5000}` 或 `{agentId:"...", host:"...", port:5238, username:"...", password:"...", instanceName:"...", connectParams:"", waitMs, timeoutMs}`；返回 `{probeId,status:"SUCCESS"|"FAILED"|"TIMEOUT"|"AGENT_OFFLINE",success,message,latencyMs,agentId,waitMs}` |
| `GET /api/probes/{probeId}` | 探针状态/结果 |
| `GET /api/samples?resourceType=&resourceId=&metric=&limit=` | 最近样本（按 `received_at` 倒序；默认 limit 100，最大 1000），用于联调/阶段二查询基础 |
| `GET /api/collect-health?resourceType=&resourceId=` | 采集健康度行 |

`POST /api/db-instances` 请求体：

```json
{
  "hostId": 1, "name": "EXAMDB", "dbType": "DM8", "port": 5238,
  "instanceName": "EXAMSVR", "serviceName": "", "siteType": "DB",
  "username": "SYSDBA", "password": "<EXAMDB口令；仅示例，真实值不在仓库>",
  "connectParams": "", "monitorMode": "agent", "enabled": true, "description": "",
  "host": "可空；默认取 HOST.inner_ip，必须与主机网络一致或显式给出",
  "frequencies": {"gather_db_info_freq":60,"gather_db_stat_freq":60,"gather_db_tablespace_freq":600,"gather_db_arch_freq":60}
}
```

- 校验：`hostId` 存在且 `HOST.inner_ip` 非空（否则 `400 HOST_NETWORK_NOT_CONFIGURED`）；`name` 必填（同主机内唯一）；`port` 1–65535；`username/password` 必填；`instanceName` 可空（空则用 `name`）；`frequencies` 缺省补默认；频率必须 ≥0 的整数，非允许键忽略或报 400（建议报 400）。
- 同一请求内完成：`DB_INSTANCE` + `DB_CREDENTIAL`（主密钥加密）+ `COLLECT_CONFIG` 默认行 + `CONFIG_STATE.config_version+1`。

## 6. 通用响应与错误处理

- 缺失必填、类型不符、未知枚举 → 400 `INVALID_REQUEST`。
- 数据库不可用等平台内部错误 → 500 `INTERNAL_ERROR`（不泄露 SQL/堆栈；服务端日志保留）。Agent 收到 5xx 按退避重试同一 `batchId`；收到 4xx（除 401 需检查 key）不重试，记日志。
- 平台重启后 `CONFIG_STATE`、`COLLECT_CONFIG`、`DB_CREDENTIAL`、`INGEST_BATCH`、`METRIC_SAMPLE`、`COLLECT_HEALTH`、`PROBE_TASK` 均保留（DEMXDB 持久化）。
- 探针等待与安全：`/api/probes` 同步等待不占用数据库事务；同一 Agent 的探针按创建时间顺序领取；平台重启后 `PENDING/CLAIMED` 且过期的探针可由后台/查询时惰性置 `EXPIRED/TIMEOUT`。

## 7. 版本变更记录

- 2026-12-17 v1.0：定稿。确定 `X-Agent-Id`+`X-Agent-Key`+首次 `X-Agent-Enroll-Key`；`config` 拉取由 heartbeat/report 响应 `configVersion` 触发；`INGEST_BATCH(agent_id,batch_id)` 幂等 + 拒收隔离记录；档案口令主密钥落库 + Agent 派生密钥下发；探针短轮询领取、平台同步等待 12s；阶段一内部 API 清单。
