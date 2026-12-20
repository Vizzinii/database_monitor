# 自研 Agent ↔ 平台 协议 v1.1（W0-B）

- 日期：2026-12-17
- 状态：v1.1（阶段二增补：管理 API 登录会话、告警规则/事件、系统配置、直连测试、首页/详情视图；`/agent/**` 端点与 v1.0 相同，无破坏性变化）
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
- **W0-B 原始语义（历史，部分由 W4.1 取代）**：`collectedAt` 与平台接收时间偏差 `abs(serverNow - collectedAt) > 180s` → 整批拒绝 `400 TIME_OUT_OF_WINDOW`，并在 `INGEST_BATCH` 留 `REJECTED_TIME` 记录。
- **W4.1 更新（见 §12.1）**：`abs` 拆为窗口：`collectedAt` 超前平台时间超过 180s 仍严格拒绝 `TIME_OUT_OF_WINDOW`；过去样本延迟在 180s–`max-replay-age-sec`（默认 7 天）内按迟到接收（`LATE_FLAG=1`，按原 `collectedAt` 入库）；超过补传时限拒绝 `400 TIME_TOO_OLD` 并记 `REJECTED_TOO_OLD`。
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
| `GET /api/samples?resourceType=&resourceId=&metric=&limit=` | 最近样本（默认 limit 100，最大 1000）；实现按样本自增 ID 倒序（SEQ_DEMX 单调，与 received_at 同序） |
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

- 2026-12-18 v1.1：阶段二增补 §8（登录会话/告警规则与事件/系统配置/直连测试/首页详情视图/失联后台判定）；明确 `/api/samples` 实现排序键；Agent 协议端点不变。
- 2026-12-17 v1.0：定稿。确定 `X-Agent-Id`+`X-Agent-Key`+首次 `X-Agent-Enroll-Key`；`config` 拉取由 heartbeat/report 响应 `configVersion` 触发；`INGEST_BATCH(agent_id,batch_id)` 幂等 + 拒收隔离记录；档案口令主密钥落库 + Agent 派生密钥下发；探针短轮询领取、平台同步等待 12s；阶段一内部 API 清单。

## 8. 阶段二增补：管理 API 登录会话与告警/配置/视图接口（v1.1）

> 以下为 2026-12-18 阶段二实现新增；`/agent/**` 端点与 §4 完全不变。

### 8.1 最小登录（仅保护 `/api/**`，`/agent/**`、静态前端资源不受影响）

- 开关：环境变量 `DEMX_AUTH_ENABLED`（默认 false；测试环境 true）、`DEMX_AUTH_USER`、`DEMX_AUTH_PASSWORD`；单管理员，RBAC/多用户/持久会话/W1。
- `POST /api/auth/login` body `{username,password}` → 200 `{authenticated:true,authEnabled:true,username}` 并 `Set-Cookie: DEMX_SESSION=<256bit base64url>; Path=/; Max-Age=28800; HttpOnly; SameSite=Strict`；错误 → 401 `BAD_CREDENTIALS`（不区分账号/口令）。开关关闭时直接返回 authenticated=true。
- `POST /api/auth/logout` → 200，服务端立即删除会话 + 清 Cookie（Max-Age=0）。
- `GET /api/auth/me` → 200 `{authEnabled,authenticated,username}`（未登录不报 401）。
- 鉴权失败（未带/伪造/过期 Cookie）：401 `{code:"UNAUTHENTICATED",message,timestamp}`；前端收到 401 广播回登录页。
- 白名单：`/api/health`、`/api/auth/login`、`/api/auth/logout`、`/api/auth/me`。会话保存在平台内存（8h 滑动过期）；平台重启后需重新登录。

### 8.2 首页 / 详情视图（全部来自真实表数据）

| 方法/路径 | 说明 |
|---|---|
| `GET /api/dashboard` | `{generatedAt,hosts:{total,normal,warning,unknown},databases:{total,normal,warning,stopped,disabled,unknown},alerts:{activeTotal,bySeverity:{CRITICAL,WARN,INFO},hostActive,dbActive},recentAlerts:[...],recentAlertTotal}`。主机：ONLINE 且无活动告警=normal，ONLINE 且有活动告警=warning，其余 unknown；数据库：enabled=false=disabled；ONLINE 无活动=normal / 有活动=warning；ERROR=stopped；其余 unknown。**无数据时 total=0，不伪造条数** |
| `GET /api/hosts`（列表项扩展） | 每项新增 `latest`（各指标最新一条样本摘要 `{value,valueText,unit,status,error,collectedAt,receivedAt}`）、`activeAlerts`（活动告警条数）、`uptimeSeconds`；原有字段不变 |
| `GET /api/db-instances` / `{id}`（扩展） | 每项新增 `latest`、`activeAlerts`；原有字段不变 |
| `GET /api/hosts/{id}/overview` | `{host,health:[...],history:{<metric>:[{value,status,collectedAt}]},agent:{...同 /api/agents 项},alerts:[...最近 50 条 HOST 告警]}` |
| `GET /api/db-instances/{id}/overview` | `{database,health:[...],history:{db.tps,db.qps,db.sessions.total,db.sessions.active,db.tablespace.usage_percent,db.uptime_seconds},alerts:[...最近 50 条 DB 告警],host:{...}}` |
| `GET /api/metric-catalog` | 32 项已采指标目录 `{items:[{metric,label,unit,targetType,family}]}`（告警规则表单下拉数据源） |

### 8.3 告警规则（`ALERT_RULE` + V002 `ALERT_STATE`）

- `GET /api/alert-rules` → `{items:[rule],total}`；`GET/PUT/DELETE /api/alert-rules/{id}`；`POST /api/alert-rules` → 201。
- 请求体：`{name,targetType:"HOST"|"DB",metric,compareOp:">"|">="|"<"|"<="|"=="|"!=",thresholdValue,consecutiveTimes(1-1000),durationSec(0-86400),severity:"CRITICAL"|"WARN"|"INFO",enabled,description}`；PUT 可只传需修改字段（其余沿用原值）。
- 校验（400 `INVALID_REQUEST`）：name 必填≤200；metric 必须在候选目录且 targetType 与指标归属匹配（HOST 仅 host.*，DB 仅 db.*）；比较符/级别枚举；阈值有限数值；consecutiveTimes 1–1000；durationSec 0–86400。
- 状态机（每次 `/agent/report` 入库提交后同步评估，串行化；只评估 `status=OK` 且 `value` 非空样本）：
  - 命中：`ALERT_STATE.consecutiveCount+1`（首次命中记 firstHitAt、不报警）；达到 `consecutiveTimes` 且 `durationSec=0` 或 `collectedAt-firstHitAt ≥ durationSec` → 若不存在 ACTIVE 则创建唯一一条 ACTIVE（triggerValue=首次触发值、startedAt=该样本 collectedAt、message 含对象/指标/条件/次数）；已有 ACTIVE → 仅更新 lastValue/lastEvaluatedAt/consecutiveCount，不新建（去重合并）。
  - 非命中：连续计数清零；若有 ACTIVE → 自动 `RESOLVED`（resolvedAt=该样本 collectedAt、lastValue=该值、consecutiveCount=0、message 追加“已恢复正常…”）；无 ACTIVE → 不产生事件。
  - `ERROR` / `NO_DATA` 样本**完全忽略**：不推进计数、不创建事件、不解决已有事件（采集失败不消警、无数据不误报）。
  - 连续计数持久化在 `ALERT_STATE`（V002，唯一 rule×resource），平台重启不丢；`ALERT_EVENT` 历史持久化。
  - 修改规则定义（PUT）→ 清空该规则连续计数；若 enabled 由 true→false → 该规则 ACTIVE 事件 RESOLVED（消息注明规则已停用）；DELETE → 先 RESOLVED 活动事件再删规则与状态（历史事件保留）。
  - 评估异常只写平台日志，不影响样本入库（入库事务已提交）。

### 8.4 告警事件

- `GET /api/alert-events?status=&ruleId=&resourceType=&resourceId=&limit=` → `{items:[event],total}`，默认按最后评估时间倒序；`GET /api/alert-events/{id}`。
- 事件字段：`{id,ruleId,ruleName,severity,metric,compareOp,thresholdValue,resourceType,resourceId,resourceName,status:"ACTIVE"|"RESOLVED",startedAt,resolvedAt,triggerValue,lastValue,consecutiveCount,lastEvaluatedAt,message}`。
- W0-B 告警事件只读（不提供手动认领/忽略/关闭；W1/W2 完整处置）。

### 8.5 系统配置最小页（`SYSTEM_CONFIG`）

- `GET /api/system-config` → `{items:[{configKey,configValue,masked,defaultValue,description,group,editable,updatedAt}],total}`；`masked=1` 的项（`service_key`）`configValue`/`defaultValue` 永远 `"******"`。
- `PUT /api/system-config/{key}` body `{value}`：
  - `service_key`：8–128 字符，落库明文只写不读；响应仅 `{configKey,masked:true,saved:true,updatedAt}`，不回显新值/旧值，日志不记录值；启动时若为占位/空则生成 32–48 hex 随机值（`SystemConfigService` ApplicationRunner）。
  - 数值项：`mf_invalid_time`、`db_invalid_time`、`process_invalid_time` 10–86400（秒，process 仅记录不实现）；`dem_page_refresh_freq`、`dashboard_refresh_freq` 5–3600（秒）；非法 → 400；未知 key → 404。写入后立即生效（`LivenessService` 与前端每次读取 `SYSTEM_CONFIG`）。
- 迁移 V002 新增 `service_key`（masked=1）+ `ALERT_STATE` 表（4 条语句：建表、唯一索引、事件资源索引、插入 service_key 占位）。

### 8.6 直连测试与前端静态包

- `POST /api/db-instances/test-connection` body `{dbInstanceId?}` 或 `{host,port,username,password,connectParams?}`；编辑已有实例时 `password` 留空可复用已保存凭据（传 `dbInstanceId`）。平台进程 JDBC 直连 DM8（`jdbc:dm://host:port[?connectParams]`），返回 `{mode:"direct",success:boolean,message,latencyMs,host,port,username,serverTime}`；成功消息取 `V$INSTANCE.SVR_VERSION`（失败原因截断≤500、口令打码）。连接失败返回 HTTP 200 + success=false（与代理测试一致）。密码/连接串只用于本次连接，不落日志。
- 平台将 `apps/web/dist` 作为 classpath:`/static` 打入 jar；SPA 路由 `/`、`/login`、`/hosts`、`/hosts/{id}`、`/databases`、`/databases/{id}`、`/alerts/rules`、`/system` 由 `WebRoutesController` forward 到 `index.html`。

### 8.7 失联判定（后台任务）

- `LivenessService`：`@Scheduled(fixedDelay=5000)`；`now-last_heartbeat_at > mf_invalid_time`(默认180s) → `AGENT_NODE.STATUS=OFFLINE`、`HOST.STATUS=UNKNOWN`；`DB_INSTANCE.UPDATED_AT`（每次上报刷新）早于 `now-db_invalid_time`(默认300s)且 enabled 且状态 ONLINE/ERROR → `STATUS=UNKNOWN`。
- 恢复：心跳/上报把 AGENT/HOST 写回 ONLINE；DB 收到 OK 样本写回 ONLINE、收到 ERROR 写回 ERROR（且 lastError 有值）。判定期望边界：阈值后首个 5s tick 内翻转（实测主机 180–205s、数据库 300–325s）。
- 页面展示口径：非 ONLINE/启用状态 → 连接状态“未知/—/禁用”；数值列显示“—”而非缓存值/0；首页计数与列表同源一致。

## 9. 协议 v1.2（W1.6）：并发采集与最小远程命令

- 日期：2026-12-18
- 状态：**v1.2 定稿**（W1 验收实测通过，2026-12-19；向后兼容 v1.1：旧 v1.1 Agent 仍可注册/心跳/上报，平台不要求其轮询命令、不下发命令）。
- 边界不变：**全部请求仍是 Agent 主动出站**；不监听任何入站端口。新增的命令通道只承载 W1 白名单命令
  `agent.ping` / `agent.sync_config` / `collect.now`，**不开放任意 shell、脚本、文件写、进程启停**。

### 9.1 版本与能力宣告

- `POST /agent/register` 请求体新增：
  - `protocolVersion`: `"1.2"`（可选；旧服务端忽略未知字段，仍可注册）。
  - `capabilities`: 在旧 `host`/`db`/`probe` 基础上追加 `commands.v1`、`agent.ping`、`agent.sync_config`、`collect.now`：
    `["host","db","probe","commands.v1","agent.ping","agent.sync_config","collect.now"]`。
- 平台以已注册 `AGENT_NODE.CAPABILITIES`（逗号分隔）是否含 `commands.v1` 判断该 Agent 是否支持远程命令；
  `agent.ping` 等能力项仅用于能力协商，W1 只有这三个类型在白名单内。
- 旧 v1.1 Agent（`capabilities` 无 `commands.v1`）：继续注册/心跳/上报；平台不要求其轮询命令；
  管理端创建命令 → `409 AGENT_UPGRADE_REQUIRED`（“Agent 协议版本不支持远程命令，请升级至 v1.2”）；
  旧 Agent 调用 `POST /agent/commands/claim` → `200 {"command":null}`，不进入命令路径；
  旧 Agent 调用 `POST /agent/commands/{commandId}/result` → `403 AGENT_UPGRADE_REQUIRED`。
  管理端可按 `GET /api/agents` 返回的 `capabilities`（数组）是否含 `commands.v1` 在页面显示“待升级”。

### 9.2 Agent 并发采集（实现约束，不改变样本协议）

- Agent 内部并发模型（`AgentMain` + `AgentLoops` + `CollectionScheduler`）：
  - 心跳、配置拉取、上报补发、探针轮询、命令轮询各占一条独立 daemon 线程；任一 HTTP 慢/阻塞不拖累其它线程。
  - 采集由显式调度器按“槽位”调度：主机 1 槽（独占 1 线程），每个已启用 DB 的每个指标族各 1 槽；
    每个 DB 一个独立有界线程池（默认 2 线程 + 32 队列），不同 DB 之间不串行阻塞；主机与探针线程池完全隔离。
  - 同一槽位上一次执行未结束时再次到期 → **跳过并计数/日志**（`skippedCount`，`lastOutcome=SKIPPED_BUSY`），
    不重叠执行、不重复写样本；队列满 → 同样跳过并计数 `queueRejectedCount`，不阻塞调度线程。
  - 周期为 0 的槽位不自动执行（保持“0=关闭”语义）；`collect.now` 只把槽位置为立即到期，由同一槽位执行一次，
    仍遵守同族不重叠；命令响应不等待 JDBC 完成。
  - 线程均为 daemon；Agent 停机时 shutdownNow 全部线程池并等待短超时，不泄漏线程（被慢 JDBC 卡住的工作线程由超时兜底）。
  - 采样/上报语义保持 W0-B：仍是一批一个 `batchId`、幂等重试复用同一 `batchId`；每个槽位一次完成生成一个独立批次
    （同批内 `(resourceType, resourceId, metric)` 唯一）；族内采集失败仍为该族每个指标写 `ERROR`（`value=null`，绝不写 0）；
    `NO_DATA` 语义不变。新族（`db.memory`/`db.redo`/`db.trx`）与旧族使用同一 `Metrics.DB_FAMILIES` 调度路径。
- JDBC 超时：`DbTarget.jdbcUrl()` 未显式配置时注入 `connectTimeout=5000`、`socketTimeout=30000`（毫秒）；
  查询 `setQueryTimeout(5s)`；探针在 `connectParams` 上额外按本次 `timeoutMs` 补齐 `connectTimeout`/`socketTimeout`
  （上下限 500ms–3600000ms），并通过独立的 2 线程有界探针线程池执行（超时 `future.cancel(true)` 并回传失败）。
- 可观测：`CollectionScheduler.health()` 返回每槽 `running/runCount/successCount/errorCount/consecutiveFailures/
  skippedCount/queueRejectedCount/lastDurationMs/lastOutcome/lastError`；`agent.ping` 命令结果带槽位汇总
  （`collector.slots/running/skipped/errors/queueRejected`）。`COLLECT_HEALTH` 字段语义未变（不因调度重复写样本）。
- 新增配置项（`conf/agent.properties`，可选）：`command.poll.interval.ms`（默认 5000，范围 500–60000）。

### 9.3 命令状态机

状态：`PENDING` → `CLAIMED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `TIMEOUT`；任意非终态可被管理员置 `CANCELLED`；
`expiresAt` 到期置 `EXPIRED`。终态：`SUCCEEDED/FAILED/TIMEOUT/CANCELLED/EXPIRED`（终态不被任何回执/取消覆盖）。

| 当前状态 | 事件 | 下一状态 | 条件（数据库条件 UPDATE，affected rows 判定） |
|---|---|---|---|
| PENDING | Agent claim | CLAIMED | `STATUS='PENDING' AND FINISHED_AT IS NULL AND EXPIRES_AT > now`；`ATTEMPTS+1`、写 `CLAIMED_AT/LEASE_UNTIL` |
| CLAIMED/RUNNING | Agent 租约到期后重领 | CLAIMED | `LEASE_UNTIL < now AND ATTEMPTS < 3`；`ATTEMPTS+1`、清 `STARTED_AT` |
| CLAIMED | Agent 回执 | RUNNING→终态 | 仅当前 `attempt`：`STATUS='CLAIMED' AND ATTEMPTS=?` 才能置 RUNNING/终态 |
| RUNNING | Agent 回执 | SUCCEEDED/FAILED/TIMEOUT | 仅当前 `attempt` 且未终态 |
| 非终态 | 管理员取消 | CANCELLED | 仅 `PENDING/CLAIMED/RUNNING`；终态再取消 → `409 COMMAND_ALREADY_FINISHED` |
| 非终态 | 后台扫描 `expiresAt <= now` | EXPIRED | 条件 `EXPIRES_AT <= now` |
| RUNNING | 后台扫描 `startedAt <= now - timeoutSec` | TIMEOUT | 服务端判定执行超时，`resultCode=EXECUTION_TIMEOUT` |
| CLAIMED/RUNNING | 后台扫描 `LEASE_UNTIL < now AND ATTEMPTS >= 3` | TIMEOUT | 重试耗尽，`resultCode=LEASE_EXHAUSTED` |

- 原子 claim：先按 `CREATED_AT, ID` 升序查候选（PENDING 且未过期，或 CLAIMED/RUNNING 且租约过期且 attempts<3），
  再逐条条件 UPDATE，`affected rows == 1` 才算赢家；并发 claim 同一条命令只有一个请求能拿到（不使用 RETURNING/CTE）。
- 租约：`leaseUntil = claim 时刻 + max(30, timeoutSec + 15)` 秒；`MAX_ATTEMPTS = 3`（每次 claim 或重领 +1）。
- `RUNNING` 由 Agent 回执中的 `startedAt` 触发记录（`CLAIMED→RUNNING`）；`RUNNING` 后台超时按
  `startedAt + timeoutSec <= 服务器当前时间` 判定。
- 后台扫描由独立 `@Scheduled(fixedDelay=5000)`（`AgentCommandScheduler`）执行，本地锁避免重叠；每条迁移仍是条件 UPDATE，
  并发 result/cancel 抢先时 affected rows=0，不覆盖终态、不重复审计。多实例下不会出现两个赢家（重复扫描仅做 0 行更新）。

### 9.4 Agent API：claim / result

#### POST /agent/commands/claim

鉴权同 `/agent/**`：`X-Agent-Id` + `X-Agent-Key`。请求体可空：

```json
{"capabilities": ["commands.v1", "agent.ping", "agent.sync_config", "collect.now"]}
```

（`capabilities` 仅作协商留档；服务端以注册时保存的能力为准。）

响应 200（有命令）：

```json
{"command": {"id": 1001, "commandId": "8f0c...uuid", "type": "agent.ping", "params": {},
             "timeoutSec": 30, "leaseUntil": "2026-12-18T22:01:15.000+08:00", "attempt": 1},
 "serverTime": "2026-12-18T22:00:00.000+08:00"}
```

无命令：`{"command": null, "serverTime": "..."}`。

- `params` 是已解析的 JSON 对象（不是字符串）；`params` 可能省略/为 `{}`，Agent 按命令类型校验。
- Agent 收到后应在 `timeoutSec` 内执行并回传；W1 三类命令都是幂等的本地动作（ping 返回时间/版本、sync_config 触发重取配置、
  collect.now 触发一次主机/已启用 DB 采集）。
- 同一 Agent 一次 claim 只返回一条命令；Agent 轮询周期默认 5s（`command.poll.interval.ms`），仍是主动出站。

#### POST /agent/commands/{commandId}/result

请求体：

```json
{"status": "SUCCEEDED", "resultCode": "PONG", "message": "pong",
 "result": {"pong": true, "agentId": "...", "hostId": 1, "version": "0.2.0", "protocolVersion": "1.2",
            "agentTime": "2026-12-18T22:00:02.500+08:00"},
 "startedAt": "2026-12-18T22:00:02.000+08:00", "finishedAt": "2026-12-18T22:00:02.500+08:00",
 "durationMs": 500, "attempt": 1}
```

| 字段 | 必填 | 约束 |
|---|---|---|
| `status` | 是 | 仅 `SUCCEEDED` / `FAILED` / `TIMEOUT` |
| `resultCode` | 否 | 缺省 `OK`（SUCCEEDED）或同 status；仅字母数字 `_ . : -`，≤64 |
| `message` | 否 | ≤1000 字符（超长截断） |
| `result` | 否 | 任意 JSON（序列化后 ≤4000 字符）；`null` 不落 `RESULT_JSON` |
| `startedAt` / `finishedAt` | 否 | 带时区偏移的 ISO-8601；缺省 `finishedAt=服务器 now`、`startedAt=CLAIMED_AT`；`finishedAt` 不得早于 `startedAt` |
| `durationMs` | 否 | ≥0（仅审计/摘要，不参与状态判定） |
| `attempt` | 建议 | 必须等于当前 `ATTEMPTS`；不一致且命令未终态 → `409 STALE_COMMAND_ATTEMPT` |

响应 200：

```json
{"id": 1001, "commandId": "8f0c...uuid", "status": "SUCCEEDED", "duplicate": false,
 "serverTime": "2026-12-18T22:00:03.000+08:00"}
```

- **幂等**：命令已终态时，任何重复/迟到的 result 一律 200 `duplicate=true`，不覆盖终态、结果文本与 `finishedAt`，
  不重复写审计、不重复产生副作用；重复投递可能来自网络重试或 Agent 暂存重发（Agent 在 5xx/网络失败时保留同一
  `commandId`/`attempt` 的 result 直到收到 2xx/4xx）。
- 其他错误：未知 commandId 或不属于本 Agent → `404 NOT_FOUND`；非法 status/字段 → `400 INVALID_REQUEST`；
  当前 attempt 已被重领（旧 attempt 迟到回执，命令未终态）→ `409 STALE_COMMAND_ATTEMPT`。
- 并发 result / cancel / 超时竞争：先到者生效；失败方返回当前（多为终态）状态且 `duplicate=true`，不报错、不覆盖。

### 9.5 白名单与参数校验（平台 + Agent 双重）

| type | params（JSON 对象） | 说明 |
|---|---|---|
| `agent.ping` | `{}`（不接受任何参数） | 返回 Agent 时间、版本、协议版本、configVersion、采集调度健康摘要 |
| `agent.sync_config` | `{}`（不接受任何参数） | 立即强制重取 `GET /agent/config`（不依赖版本比较；失败保留重试） |
| `collect.now` | 可空、`{}` 或 `{"target":"ALL"}` / `{"target":"HOST"}` | 立即触发主机（`HOST`）或主机+全部已启用 DB 所有族（`ALL`）各一次采集；只置槽位到期，不同步等待 JDBC；周期 0 的族也会执行一次；同族不重叠 |

- 其他类型（`shell.run`/`script.run`/`file.write`/`process.start` 等）一律 `400 INVALID_REQUEST`（平台）/ `UNSUPPORTED_COMMAND`（Agent）；
  额外参数、非对象 params、非法 target → `400`（平台）/ `FAILED resultCode=INVALID_PARAMS`（Agent，且不执行动作）。
- 平台参数上限：`timeoutSec` 1–300（默认 30）；`expiresInSec` 10–86400（默认 300）且 `>= timeoutSec`；
  `idempotencyKey` ≤128 且 `[A-Za-z0-9_.:-]`；`params` 序列化 ≤1000 字符。

### 9.6 管理 API（浏览器会话；权限 + 主机范围 + 审计）

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/hosts/{hostId}/commands` | `command.execute` + HOST 对象范围 | 201，body 直接是 command 对象 |
| GET | `/api/commands?hostId&status&type&page&size` | `command.view`（带 hostId 时再校验 HOST 范围） | `{items,total,page,size}`，按 `CREATED_AT DESC, ID DESC` |
| GET | `/api/commands/{id}` | `command.view` + HOST 范围 | 200 直接 command 对象；`{id}` 可为数字 ID 或 commandId(UUID) |
| POST | `/api/commands/{id}/cancel` | `command.execute` + HOST 范围 | 200 更新后 command；仅 `PENDING/CLAIMED/RUNNING`；终态 `409 COMMAND_ALREADY_FINISHED` |

- `page` 1-based（默认 1）；`size` 默认 20、1–100；`status` 枚举过滤、`type` 白名单过滤（非法 400）；无权限/越权由 `PermissionService` 抛 403。
- 创建 body：`{type, params?, timeoutSec?, expiresInSec?, idempotencyKey?}`；成功返回的 command 字段（camelCase）：
  `id, commandId, hostId, agentId, type, params(对象), status, idempotencyKey, createdBy, createdAt, expiresAt,
  claimedAt, leaseUntil, startedAt, finishedAt, timeoutSec, attempts, resultCode, resultMessage, resultJson(JSON 值)`；
  时间为带偏移 ISO-8601（`TimeService.iso`），未发生为 `null`；`createdBy` 为创建用户数字 id（认证关闭时 0 / 无上下文 null）。
- `idempotencyKey` 同 Agent 唯一：重复创建（同 type）返回已有命令（不新增、不重复审计）；同键不同 type → `409 IDEMPOTENCY_KEY_REUSED`。
- 命令行（`AGENT_COMMAND`）由 `V008__w1_agent_commands.sql` 新建；所有时间由服务端 `TimeService` 生成，**不信任 Agent 时钟做超时/过期判断**
  （Agent 回传的 `startedAt/finishedAt` 仅用于 RUNNING 超时判定与审计展示，按平台时区落库）。
- 审计（`AuditService`）：创建成功 `success(command.create, HOST, hostId)`，校验失败/旧 Agent `failure(command.create, …)`；
  领取 `success(command.claim, COMMAND, commandId)`；回执 `success(command.result, …)`（FAILED/TIMEOUT 结果记 `failure`）；
  取消 `success(command.cancel, COMMAND, commandId)`；后台过期 `failure(command.expire, …)`、超时 `failure(command.timeout, …)`。
  审计 detail 含 commandId/agentId/hostId/type/attempt/resultCode/时间等，不含任何密钥/口令。越权由 `PermissionService.require` 写拒绝审计。
- 主机关联 Agent 不存在 → 404；目标 Agent 不是 `commands.v1` → 409 `AGENT_UPGRADE_REQUIRED`。

### 9.7 错误码（v1.2 新增）

| HTTP | code | 场景 |
|---|---|---|
| 400 | `INVALID_REQUEST` | 非法类型/参数/范围/分页/时间格式；result 字段非法 |
| 403 | `FORBIDDEN` | 无 `command.*` 权限或超出主机范围（`PermissionService`） |
| 403 | `AGENT_UPGRADE_REQUIRED` | 旧 v1.1 Agent 调用 result |
| 404 | `NOT_FOUND` | 主机/命令不存在，或命令不属于本 Agent |
| 409 | `AGENT_UPGRADE_REQUIRED` | 对旧 v1.1 Agent 创建命令 |
| 409 | `COMMAND_ALREADY_FINISHED` | 取消终态命令 |
| 409 | `IDEMPOTENCY_KEY_REUSED` | 同幂等键不同 type |
| 409 | `STALE_COMMAND_ATTEMPT` | 旧 attempt 的非终态回执 |
| 401 | `UNAUTHORIZED` | Agent 鉴权失败（沿用） |

### 9.8 兼容性与边界

- `/agent/commands/**` 走 Agent 密钥鉴权，不走浏览器 Cookie/CSRF（`/agent/**` 整体豁免由认证过滤规则保证）；
  管理端 `/api/commands/**` 走现有会话 + CSRF 规则。
- 旧 v1.1 服务端（无 `/agent/commands/claim`）返回 404/405 时，v1.2 Agent 自动停用命令轮询（仅停用该线程的轮询，
  注册/心跳/上报/探针不受影响），日志记录一次。
- 不实现：任意 shell/脚本、文件读写、进程启停、服务控制、SQL 执行、命令执行结果流式输出。W3/W4 如需扩展按新 type 白名单另加
  JSON Schema 与权限，不复用 `params` 的自由字段。
- Agent 不上报/不存储命令执行历史；审计与命令状态全部在平台 `AGENT_COMMAND`/`AUDIT_LOG`。

## 10. W2 增补（协议 v1.2 向后兼容）：进程配置与深度快照

### 10.1 GET /agent/config 的 processes 数组（可选字段）

W2 起 `GET /agent/config` 响应新增 `processes` 数组（旧 Agent 忽略未知字段）：

```json
{ "processes": [ { "id": 2015, "name": "demx-server", "matchType": "COMMAND",
  "matchValue": "southgrid-dem-server.jar", "argsFilter": null, "collectFreq": 30 } ] }
```

- 只有 `enabled=1` 的进程定义下发；`matchType` ∈ NAME | COMMAND | PID；collectFreq 5–3600 秒。
- Agent 为每个进程建独立调度槽（组 PROCESS，独立线程池）；槽 key `PROC:<processId>`。
  采集失败回调生成 family=`process.stat`、resourceType=`PROCESS`、resourceId=processId 的 ERROR 样本；
  `process.exists=0` 为真实不存在（OK），不是采集失败。
- 新增指标：`process.exists`、`process.cpu.usage_percent`、`process.memory.usage_percent`、`process.threads`、`process.uptime_seconds`。
- 注册 capabilities 追加 `process.v1`、`deep.v1`（W1.2 能力集不变，旧能力仍保留）。
- 进程定义增删改会 bump CONFIG_VERSION，Agent 下一轮拉取配置并替换槽；`collect.now` 的 ALL 也会触发 PROCESS 组。

### 10.2 POST /agent/deep-snapshots（W2.7）

```json
{ "snapshots": [ { "dbInstanceId": 1072, "kind": "SQL_STAT", "collectedAt": "2026-12-19T15:20:00+08:00",
   "status": "OK", "rows": [ { "SQL_ID": 22195, "SQL_TXT": "select ...", "EXEC_TIME": 0 } ] } ] }
```

- 鉴权同其他 `/agent/**`：`X-Agent-Id` + `X-Agent-Key`；dbInstanceId 必须属于本 Agent 主机，否则 400 INVALID_RESOURCE。
- kind ∈ SQL_STAT | SQL_DETAIL | INI | INSTANCE_LOG | BACKUP | JOB；status ∈ OK | ERROR；
  ERROR 时 rows 必须为空且 error 必填（最多 1900 字）；OK 且 rows=[] 表示查询成功但无记录（真实空结果）。
- 单批 ≤60 条快照；每类行数上限（服务端硬限：SQL 50/INI 1000/LOG 200/BACKUP 100/JOB 100）；
  超限服务端截断；DATA_JSON 上限 4MB；collectedAt 必须为带偏移 ISO-8601。
- 响应 `{accepted, serverTime}`。失败/解析错误返回结构化 400；不因一条坏快照拖垮其它已采集指标（Agent 每类独立 try/catch）。


---

## 11. 协议 v1.3（W3 增量）：自定义监控与受控 script.run

> 2026-12-19 追加；v1.1/v1.2 的注册、心跳、上报、探针、命令、深度快照协议全部保持兼容。

### 11.1 能力声明

Agent 注册时 `capabilities` 在原有 `host,db,probe,commands.v1,agent.ping,agent.sync_config,collect.now` 之外
新增 **`script.v1`**；平台只对声明该能力的 Agent 接受 `script.run` 命令。旧 v1.2 Agent 仍可注册/心跳/上报，
仅不支持 `script.run`（平台返回 409 AGENT_UPGRADE_REQUIRED，不会静默丢弃）。

### 11.2 GET /agent/config 新增 customMonitors

`configVersion` 变化时，`GET /agent/config` 响应新增：

```json
{
  "customMonitors": [
    {"id": 1001, "name": "会话数", "type": "SQL|SCRIPT", "targetType": "DB|HOST", "targetId": 42,
     "definition": "SELECT COUNT(*) FROM V$SESSIONS", "intervalSec": 60, "timeoutMs": 10000, "version": 1}
  ]
}
```

- 只下发本 Agent 主机及其 DB 的启用定义；`intervalSec` 10–86400，`timeoutMs` 500–30000。
- Agent 本地调度（不通过 AGENT_COMMAND 每周期建行）；SQL 使用本 Agent 的数据库凭据（既有二次加密段）。
- 定义变更通过全局 `configVersion` bump 触发重取；Agent 版本变化会重置首次执行时间。

### 11.3 POST /agent/custom-results（专用结果端点）

鉴权：`X-Agent-Id` / `X-Agent-Key`（与 /agent/** 相同；不使用浏览器 Cookie/CSRF）。

```json
{"results": [
  {"monitorId": "1001", "version": 1, "executionId": "1001-1-1760000000000-abcd1234",
   "status": "SUCCESS|FAILED|TIMEOUT|ERROR", "startedAt": 1760000000000, "finishedAt": 1760000005000,
   "value": 42, "resultText": "COUNT\n42", "errorText": null, "elapsedMs": 5000}
]}
```

- 幂等：`(monitorId, executionId)` 唯一；重复回传返回 `duplicate=true` 且不覆盖原记录。
- 校验：monitorId 必存在且目标属于本 Agent 主机范围（否则 rejected）；status 在四态内；单批 ≤50。
- 响应 `{accepted, duplicate, rejected, items[{monitorId,executionId,duplicate|error}]}`；单条坏结果不影响其它条。

### 11.4 script.run 受控命令（平台侧开关默认关）

`POST /api/hosts/{hostId}/commands` 的 type 新增 `script.run`，前提：

- 系统配置 `agent_script_enabled=1`（默认 0，需管理员显式开启并审计）；
- Agent 声明 `script.v1`；
- params 仅允许 `{script, sha256, interpreter:"sh", label}`；
  `script` ≤4000 字符，`sha256` = SHA-256(script) 的 64 位十六进制（平台与 Agent 双重校验）；
- `timeoutSec` 1–120；Agent 以 `/bin/sh -c script` 在受控执行器执行，超时/输出上限（约 3000 字符）。

结果体：`SUCCEEDED`+resultCode=SCRIPT_OK 或 FAILED(`SCRIPT_FAILED`)/TIMEOUT(`SCRIPT_TIMEOUT`)。
仍不开放任意交互式 shell 会话、文件写 API 或进程控制命令。

## 12. 协议 W4.1 增量：Agent 离线 spool、补传与迟到数据

> 2026-12-20 追加；v1.1/v1.2/v1.3 的注册、心跳、上报、探针、命令、深度快照、自定义监控协议保持兼容。
> 详细规格：`docs/design/W4-离线补传与迟到数据规格.md`；迁移：`V017__w4_late_ingest.sql`。

### 12.1 时间窗（服务端，按平台时间 `receivedAt`）

- 配置（`demx.agent.*` / application.yml）：`max-clock-skew-sec`（既有，默认 180，未来偏差上限）；
  `max-replay-age-sec`（新，默认 604800 = 7 天，过去可补传时限）；`late-alert-horizon-sec`（新，默认 300，迟到告警评估时限）。
- 分类（`TimeWindow.classify`）：
  - `collectedAt` 超前平台时间 ≤180s → REALTIME；>180s → **严格拒绝** `400 TIME_OUT_OF_WINDOW`，记 `INGEST_BATCH.STATUS='REJECTED_TIME'`、`INGEST_MODE='REJECTED'`（原有安全断言保留）。
  - 过去延迟 0–180s → REALTIME；180s–`max-replay-age-sec` → **LATE，接收**（`LATE_FLAG=1`、`INGEST_MODE='LATE'`）；请求 `replay=true` 时 `INGEST_MODE='REPLAY'`（无论是否迟到）；> `max-replay-age-sec` → 拒绝 `400 TIME_TOO_OLD`，记 `REJECTED_TOO_OLD`（`INGEST_MODE='REJECTED'`）。
- 迟到样本按**原 `collectedAt`** 入库；`receivedAt` 保留真实入库时间；提交后调用 `RollupService.markDirty(collectedAt)` 置脏 5m/1h/12h 桶（实时不置脏）。
- 迟到告警语义：`receivedAt - collectedAt > late-alert-horizon-sec` 的批次不参与实时告警评估、不产生通知（`INGEST_BATCH.ALERT_SKIPPED=1`，日志计数）；阈值内按原 `collectedAt` 正常评估。同一 batchId 重复回执不重复评估。
- 健康度单调：迟到批次不改 `COLLECT_HEALTH` 的 `lastError/consecutiveFailures`（不把历史 ERROR 当新故障/历史 OK 当恢复），只单调推进 `lastSuccessAt`；`DB_INSTANCE` 的 `STATUS/LAST_ERROR/VERSION` 也不被迟到批次改动。所有时间只在新值更晚时推进。
- 新增表列（V017）：`INGEST_BATCH.LATE_FLAG/INGEST_DELAY_MS/INGEST_MODE/ALERT_SKIPPED`、`METRIC_SAMPLE.LATE_FLAG`；旧行默认 0/`REALTIME`。

### 12.2 `POST /agent/report` 增量

请求可选字段（旧 Agent 不发等价 false/null）：

```json
{"batchId":"...","collectedAt":"...","configVersion":7,"samples":[...],
 "replay":true,"originalCollectedAt":"2026-12-20T10:00:00+08:00"}
```

- `replay=true`：Agent 本地 spool 重放（同 batchId 重试/重启恢复）；`originalCollectedAt` 为首采时间（仅标识，入库时间仍为 `collectedAt`）。
- 成功响应在原字段（batchId/status/duplicate/sampleCount/acceptedCount/errorCount/noDataCount/configVersion/processMs/serverTime）外新增：
  `late`（boolean）、`lateFlag`（0/1）、`ingestDelayMs`（毫秒）、`ingestMode`（REALTIME|LATE|REPLAY）、`alertSkipped`（boolean）。
- 重复 `(agentId,batchId)`：`duplicate=true`、`status=DUPLICATE`，回原批次结果（含 late 字段），不重复写样本/不重复评估告警。原批次被拒则仍抛首次相同错误码（`TIME_OUT_OF_WINDOW`/`TIME_TOO_OLD`/`INVALID_BATCH`）。
- 新错误码：`400 TIME_TOO_OLD`（过去样本超过可补传时限，未入库但留 `REJECTED_TOO_OLD` 隔离记录）。`400 TIME_OUT_OF_WINDOW` 仅用于未来偏差。
- 4xx（校验/版本/资源归属/权限等，408/429 除外）仍不重试；Agent 收到后把批次移入本地 `quarantined/`（不无限重试）。网络错误/超时/408/429/5xx → Agent 保留并指数退避重试（同 batchId）。

### 12.3 `POST /agent/heartbeat` 增量（可选诊断）

```json
{"status":"ONLINE","version":"0.4.0","spooled":3,"dropped":1,"quarantined":2,"corrupt":0,
 "spoolBytes":1234,"lastError":"HTTP 500 code=..."}
```

- 仅计数/截断后的错误摘要，**绝不包含样本 payload**；旧 Agent 不发这些字段等价全部 null（心跳语义不变）。
---

## 13. 协议 v1.4（W4.2 增量）：完整远程执行引擎——增强 script.run、受管服务启停、租约续期、取消下发

> 2026-12-20 追加；v1.1–v1.3 的注册、心跳、上报、探针、深度快照、自定义监控与旧 `script.run` 参数全部保持兼容。
> 实现：`agents/demx-agent/.../{AgentCommandHandler,ScriptExecutor,CommandLedger,AgentConfig,AgentProtocol,PlatformClient,CustomMonitorExecutor}.java`；
> `apps/server/.../{AgentCommandService,AgentCommandStore,JdbcAgentCommandStore,AgentCommandAgentController,SystemConfigService}.java`；`V018__w4_remote_exec.sql`。

### 13.1 版本与能力

- Agent 注册 `protocolVersion="1.4"`；`capabilities` 在原有基础上追加 **`exec.v2`**（script.run 增强参数）与 **`proc.v1`**（process.*）。
- 平台只对声明对应能力的 Agent 接受：`script.v1`（旧 script.run）是 `exec.v2` 的前提；`process.*` 需要 `proc.v1`；
  所有命令类型仍需要 `commands.v1`。缺能力 → `409 AGENT_UPGRADE_REQUIRED`，不会静默降级。
- 旧 v1.3 Agent 仍可用旧 `script.run` 参数；旧 v1.2 Agent 行为不变；旧 v1.1 Agent 不进入命令路径。

### 13.2 script.run 参数扩展（需要 `exec.v2`）

基础参数及语义与 §11.4 一致（`script`、`sha256`、`interpreter="sh"`、`label`；`script` ≤4000，sha256 必须与内容匹配；
`timeoutSec` 1–120）。v1.4 新增（出现任意一项即要求 `exec.v2`）：

| 参数 | 类型/约束 | 说明 |
|---|---|---|
| `args` | string[]，≤32 项；单项 ≤512 字符；合计 ≤2000；不得含控制字符（<0x20 或 0x7f） | 作为独立 argv 传给脚本（`$1..$N`），**不经过 shell 再解析**；`a b`、`$(id)` 均为字面量 |
| `cwd` | 绝对路径，≤512，不得含 `..` 或控制字符 | Agent 必须配置 `agent.exec.cwd.roots` 根目录白名单，并以 realpath 判定在根内（防符号链接逃逸）；未配置→`INVALID_PARAMS` |
| `env` | JSON 对象，≤8 键；键仅 `LANG`/`LC_ALL`/`TZ`；值 ≤64，`[A-Za-z0-9_./:+-]*` | 叠加在最小环境（固定 PATH、LANG=C.UTF-8、HOME=Agent 用户 home）上；**不透传 Agent 进程环境**（无 agent.key/凭据） |
| `outputLimit` | 整数 256–3000（默认 3000） | stdout/stderr 各自的字符上限（按 Unicode 码点截断，附 `stdoutTruncated`/`stderrTruncated`） |

平台参数 JSON 序列化上限 `MAX_SCRIPT_PARAMS_JSON_CHARS = 10000`（V018 将 `AGENT_COMMAND.PARAMS_JSON` 扩为 VARCHAR(16000)，修复 W3 平台允许 7000 而列只有 2000 的存量缺陷）。

**执行方式**：`["/bin/sh", "-c", <script>, "demx-script", <args...>]` —— script 原样作为 `-c` 的单个 argv，
args 依次为 `$1..$N`（`$0=demx-script`）。平台/Agent 都不把 args 拼进 shell 字符串；因此参数注入（`;`、`$()`、反引号、换行）只能作为字面量。
`interpreter` 仍仅支持 `sh`。Agent 本地仍要求 `agent.exec.allowScripts=true`（默认 false）且平台 `agent_script_enabled=1`。

`result` 结构（成功/失败/超时均带）：`{output, stderr, exitStatus, exitCode, timedOut, stdoutTruncated, stderrTruncated}`；
`exitStatus` 保持 W3 的 `SUCCESS|FAILED|TIMEOUT|CANCELLED` 字符串，`exitCode` 为数值（未正常退出 -1）。
结果码：`SCRIPT_OK` / `SCRIPT_FAILED` / `SCRIPT_TIMEOUT` / `CANCELLED`；本地参数错误 `INVALID_PARAMS`，脚本开关关闭 `SCRIPT_DISABLED`。

### 13.3 process.start / process.stop / process.restart（需要 `proc.v1`）

受管 **systemd 服务**控制，不是任意进程/命令执行：

```json
{"type": "process.restart", "params": {"service": "demx-agent.service"}, "timeoutSec": 30}
```

- 唯一参数 `service`，必须匹配 `^[A-Za-z0-9][A-Za-z0-9_.@-]{0,79}$`（首字符必须字母/数字，杜绝 `-` 选项注入；不允许 `/`、空白、`;`、`$()` 等）。未知参数→400。
- `timeoutSec` 1–60；平台参数 JSON ≤1000 字符。
- **平台门禁**：系统配置 `agent_process_enabled=1`（默认 0）且 `service` 在 `agent_process_services`（逗号分隔，默认空；每项按同一正则校验，≤32 项；空=不允许任何服务）。
- **Agent 门禁**：`agent.process.enabled=true`（默认 false）且 `service` 在 `agent.process.services`（本地逗号分隔白名单，默认空）。
- Agent 只以 argv 数组 `[<systemctl 绝对路径>, "start|stop|restart", <service>]` 执行（PATH 中查找 systemctl 或 `/usr/bin/systemctl` 等绝对路径），
  **不经 shell**；最小环境；以 Agent 安装账号权限运行（无 sudo/提权）。
- 结果：`SUCCEEDED`+`PROCESS_OK`；`TIMEOUT`+`PROCESS_TIMEOUT`；`FAILED`+`PROCESS_FAILED`/`SERVICE_NOT_ALLOWED`/`PROCESS_DISABLED`/`SYSTEMCTL_NOT_FOUND`/`CANCELLED`。
  `result` 含 `{service, action, exitStatus, exitCode, output, stderr, timedOut, stdoutTruncated, stderrTruncated}`（systemctl 非 0 退出 → FAILED，不伪造成功）。
- 平台错误：`400 PROCESS_DISABLED` / `400 SERVICE_NOT_ALLOWED` / `400 INVALID_REQUEST` / `409 AGENT_UPGRADE_REQUIRED`。
- 审计仍走既有 `command.create/claim/result/cancel`；`agent_process_enabled` / `agent_process_services` 的修改写 `system.config.update` 审计。
  默认 0 的开关键不会通过配置导入被改写（`ExportService.SECURITY_SENSITIVE_CONFIG_KEYS`）。

### 13.4 租约续期 `POST /agent/commands/{commandId}/lease`

请求（Agent 密钥鉴权，同其他 `/agent/**`）：

```json
{"attempt": 2}
```

响应 200：

```json
{"id": 1001, "commandId": "8f0c...", "status": "RUNNING", "attempt": 2,
 "leaseUntil": "2026-12-20T22:01:30.000+08:00", "leaseRenewals": 3, "duplicate": false,
 "serverTime": "2026-12-20T22:00:50.000+08:00"}
```

- 条件 UPDATE：仅当 **当前 attempt**、`STATUS IN ('CLAIMED','RUNNING')`、`FINISHED_AT IS NULL`、`EXPIRES_AT > now`。
  `leaseUntil = now + max(30, timeoutSec + 15)`，`LEASE_RENEWALS = LEASE_RENEWALS + 1`。
- 冲突：终态→`409 COMMAND_ALREADY_FINISHED`；attempt 不等于当前尝试（含缺省）→`409 STALE_COMMAND_ATTEMPT`；
  未领取 PENDING→`409 COMMAND_NOT_CLAIMED`；已过有效期→`409 COMMAND_EXPIRED`；条件更新失败→`409 COMMAND_LEASE_RENEW_FAILED`；
  未知 commandId 或非本 Agent→`404 NOT_FOUND`。
- **sweep 语义调整**：`RUNNING && startedAt <= now-timeoutSec` 只在 `LEASE_RENEWALS = 0` 时判定 `TIMEOUT/EXECUTION_TIMEOUT`；
  已续期的 attempt 不再按 startedAt 误判，而按租约：`leaseUntil < now && attempts < 3` 仍可被重领（新 attempt，计数清零），
  `attempts >= 3` 时 sweep 置 `TIMEOUT/LEASE_EXHAUSTED`。`EXPIRES_AT` 到期的 `EXPIRED` 语义不变（优先）。
  `attempts` 上限 3 与“到期重领”既有语义保留。
- Agent：独立 watchdog 线程（`demx-command-watchdog`，与心跳/采集/命令轮询线程分离）按 `max(1s, min(10s, timeoutSec/3))` 周期续租；
  续租请求失败（网络）时下个 tick 重试；`409` → 判定 attempt 已被重领或已终态，立即终止本地执行（杀进程树）并回 `FAILED/LEASE_LOST`；
  旧服务端 404/405 → 停止续租（退化为旧租约语义，不阻断执行）。

### 13.5 取消下发（claim 响应 + `GET /agent/commands/cancelled`）

管理员取消语义不变（`PENDING/CLAIMED/RUNNING → CANCELLED`，终态 409 `COMMAND_ALREADY_FINISHED`）。为了让 Agent 尽快终止本地进程树：

- `POST /agent/commands/claim` 响应新增 `cancelled` 数组（无命令时也带）；同时新增 `GET /agent/commands/cancelled`（Agent 密钥鉴权），
  返回同一个数组：本 Agent 已领取过（`ATTEMPTS > 0`）、`STATUS='CANCELLED'` 且尚未确认（`CANCEL_ACK_AT IS NULL`）的命令，新→旧，最多 20 条：
  `[{"commandId":"...","attempt":1,"type":"script.run","cancelledAt":"...","resultCode":"CANCELLED"}]`。
  未领取的 PENDING 取消、其他 Agent 的取消永远不出现（仅本 Agent 范围）。
- Agent 正在执行 `commandId+attempt` 时，watchdog 约每 1s 调 `/cancelled`：命中 → 中断执行并**杀整棵进程树**，随后照常 POST result
  （`FAILED`+`resultCode=CANCELLED`）。服务端已是终态 → `200 duplicate=true`，不覆盖 CANCELLED。
- 非当前执行中的取消通知（例如执行完才看到）：Agent 立即回一条确认回执 `FAILED/CANCELLED`（无任何副作用）；服务端按 `200 duplicate` 确认。
- 服务端收到 CANCELLED 命令的任何 result（含迟到/确认）都会首次置 `CANCEL_ACK_AT = now`，之后不再下发（幂等）。
- 管理端 command 视图新增 `leaseRenewals`（租约续期次数）与 `cancelAckAt`（取消确认时间，未确认为 null）。
- 尽力而为：取消后服务端状态立即 CANCELLED；进程树终止/回执取决于 Agent 下一次轮询（默认 watchdog 1s + 命令轮询 ≤5s）。

### 13.6 Agent 本地持久化与去重（同一 commandId/attempt 不重复执行副作用）

- 台账目录 `command.state.dir`（默认 `data/command-state/`，目录权限 0700、文件 0600）；每条 `(commandId, attempt)` 一个 JSON：
  `commandId, attempt, type, paramsHash（参数 JSON 的 SHA-256，不存明文参数）, state( STARTED | DONE ), pending, updatedAt, resultBody`。
  写入为临时文件 + 原子 rename。
- 执行前先落 `STARTED`；终态后写 `DONE` + 完整回执体并 `pending=true`，在收到 2xx 或非重试 4xx 前持续重试，**重启后继续补发**（同一 body/attempt）。
- 同一 `(commandId, attempt)` 再次被领取：`DONE` → 只重发已存回执，不再执行；`STARTED`（进程崩溃、结果未知）→ 不重放，回
  `FAILED`+`resultCode=AGENT_RESTARTED`。**新的 attempt**（服务端租约到期重领，≤3）是新键，允许再次执行（服务端授权的重试；副作用需脚本自身幂等）。
- 上限 `command.state.max.entries`（默认 200）：超限优先淘汰最早已送达的 DONE，其次最旧 pending；STARTED 不淘汰。
  待补发回执另有上限（默认 20，超限最旧标记为已送达并记日志）。
- 新增 Agent 配置：`command.state.dir`、`command.state.max.entries`、`agent.exec.cwd.roots`、`agent.process.enabled`、`agent.process.services`。

### 13.7 超时 / 取消 / 输出边界

- 超时（`timeoutSec` 到达）、取消、租约失效：Agent 中断执行线程，对进程树先 `destroyForcibly` 后代再父进程（最多 3 轮），等待 ≤2s 回收；
  stdout/stderr 由独立线程分别泵入有界缓冲（不阻塞主流程），先到结果先返回。
- `outputLimit` 对 stdout/stderr **各自**生效并按 Unicode 码点截断；结果对象再经总长度保护：
  `result` 序列化必须 ≤3500 字符（服务端 `MAX_RESULT_JSON_CHARS=4000` 内）且**始终为合法 JSON**（按字段收缩 output/stderr 并置截断标识，绝不截断 JSON 字符串）。
  截断标识：`stdoutTruncated` / `stderrTruncated`；超时：`timedOut`。
- 结果全部 JSON 转义（引号/反斜杠/控制字符/中文/emoji 安全）；`message` ≤500，`resultCode` 仅 `[A-Za-z0-9_.:-]` ≤64。
- 并发：每个 Agent 只有一个命令执行线程（`demx-command-exec`）→ 命令串行执行（有界，不积压）；watchdog 为独立线程，
  心跳 `demx-heartbeat`、采集、上报、探针线程不受命令执行阻塞。

### 13.8 错误码/结果码新增（v1.4）

| HTTP | code | 场景 |
|---|---|---|
| 400 | `PROCESS_DISABLED` | `agent_process_enabled` 未开启 |
| 400 | `SERVICE_NOT_ALLOWED` | `service` 不在平台 `agent_process_services` 白名单 |
| 409 | `COMMAND_EXPIRED` | 租约续期时命令已过有效期 |
| 409 | `COMMAND_LEASE_RENEW_FAILED` | 续期条件更新未赢得竞争（状态已变，非终态） |
| 409 | `STALE_COMMAND_ATTEMPT` | 续期/回执 attempt 非当前尝试（既有） |
| 409 | `COMMAND_ALREADY_FINISHED` | 续期时命令已终态（既有） |

Agent 结果码新增：`CANCELLED`、`LEASE_LOST`、`AGENT_RESTARTED`、`PROCESS_OK`、`PROCESS_FAILED`、`PROCESS_TIMEOUT`、
`PROCESS_DISABLED`、`SERVICE_NOT_ALLOWED`、`SYSTEMCTL_NOT_FOUND`、`INVALID_PARAMS`（cwd 根不命中）。

### 13.9 兼容性与边界

- 旧 `script.run` 参数（script/sha256/interpreter/label）在 v1.3 Agent 上语义不变；W3 `BatchService` 批量 Script 与
  `CustomMonitorExecutor` 的 SCRIPT 监控继续走同一受控执行器（`CustomMonitorExecutor.executeScript` 已委托 `ScriptExecutor`，结果/状态码不变）。
- 审计沿用 `command.create/claim/result/cancel/timeout/expire`；租约续期是高频心跳类动作，不写审计（避免日志膨胀）。
- **不实现**：任意 shell/argv 命令（`shell.run`）、文件写、`agent.upgrade`（W4.3 负责；`AgentCommandHandler.execute` 的 switch 与
  `validateParams` 为扩展点）、任意 env/cwd（仅白名单）、sudo/提权、流式实时输出。
- 仍保持“Agent 只主动出站”：新增的 lease/cancelled 都是 Agent 出站调用；服务端不连接 Agent。
- 租约续期端点对旧服务端不存在（404/405）时 Agent 自动退化为旧租约语义，不重试刷请求。


## 14. W4 复审整改补充（2026-12-20 晚）

- **Windows 能力过滤**：`AgentProtocol.capabilitiesFor(windows=true)` 去掉 Linux-only 能力 `script.v1`、`exec.v2`、`proc.v1`、`upgrade.v1`；Windows 注册/心跳宣告不含这些能力（保留 commands.v1、agent.ping、agent.sync_config、collect.now、host/db/probe、process.v1、deep.v1、os.windows）。平台据此不向 Windows 下发脚本/服务控制/自升级。
- **claim 时策略复核**：script.run 在 claim 时若 `agent_script_enabled != 1` → PENDING 直接 FAILED/`SCRIPT_DISABLED`；process.* 若 `agent_process_enabled != 1` → FAILED/`PROCESS_DISABLED`，service 不在 `agent_process_services` → FAILED/`SERVICE_NOT_ALLOWED`（旧 CLAIMED/RUNNING 仍用按 attempt 的 complete）。
- **升级包校验**：Agent 用 `tar -tvzf` 逐行只允许 `-`（普通文件）与 `d`（目录），拒绝 symlink/hardlink/设备；SHA-256 必须与平台登记一致。
- **升级结果**：超长 result 由平台转为合法 JSON 摘要（`truncated:true, originalLength, originalType`），不再截断产生非法 JSON。
- **升级/回滚 lib 清理**：新包带 lib/*.jar 时先清旧 jar 再拷贝；回滚整目录还原备份 lib；helper 启动新 Agent 时关闭 flock fd 9（连续升级必需）。
