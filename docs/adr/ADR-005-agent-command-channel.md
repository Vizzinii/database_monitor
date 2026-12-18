# ADR-005 Agent 并发采集与最小远程命令通道（协议 v1.2，W1.6）

- 状态：**已接受（Accepted）**（2026-12-18 实现，2026-12-19 W1 验收通过）；协议文档 `docs/protocols/agent-protocol.md` §9 已定稿
- 关联：W1 计划 §1.8；`docs/design/W1-实现契约_20261218.md` §6；`V008__w1_agent_commands.sql`
- 代码：`agents/demx-agent/src/main/java/com/southgrid/demx/agent/{AgentMain,AgentLoops,CollectionScheduler,AgentProtocol,AgentCommandHandler,PlatformClient,AgentConfig,DbCollector,HostCollector,ProbeExecutor}.java`；`apps/server/.../{model/AgentCommandModels,store/AgentCommandStore,store/JdbcAgentCommandStore,service/AgentCommandService,service/AgentCommandScheduler,web/AgentCommandController,web/AgentCommandAgentController}.java`

## 1. 背景

W0-B 的 Agent 在单一主循环里串行执行心跳、探针、主机采集与所有 DB 族的 JDBC；某个数据库连接慢/挂起会阻塞心跳、其他数据库甚至主机采集。同时 W1 需要“受控最小远程命令”用于值班验证（ping/同步配置/立即采集），不能开放任意 shell。红线：Agent 只主动出站，不监听端口；命令必须白名单、可审计、可取消、幂等、有超时/过期。

## 2. 决策

### 2.1 Agent 调度

- `AgentLoops`：独立线程分别运行心跳、配置拉取、上报、探针轮询、命令轮询（默认 5s，`command.poll.interval.ms`），互不共享阻塞调用。
- `CollectionScheduler`：显式“调度槽”模型。槽 key `HOST` 与 `DB:<id>:<family>`；`group` 为 `HOST` 或 `DB:<id>`。调度线程每 tick（默认 50ms）只做有界非阻塞检查：槽到期且不在运行→提交到该 group 的线程池（HOST 1 线程；每个 DB 独立 2 线程 + 有界队列 32/64，参数见类）；同一槽上次未完成→`SKIPPED_BUSY`（skippedCount++，记日志），不重叠执行、不重复写样本。周期 0 的槽仅在 `collect.now` 手动触发时运行一次。`close()` 关闭调度器与全部池并中断；线程均为 daemon。
- JDBC 超时：Agent `DbCollector.DbTarget.jdbcUrl()` 未显式配置时默认注入 `connectTimeout=5000` 与 `socketTimeout=30000`（仅缺失时追加，不改变已有值/顺序）；Statement `queryTimeout=5s`（DbCollector 构造参数）；`DriverManager.setLoginTimeout(5)`。Probe 执行器显式按请求 timeout 补齐两超时并优先领取；探针仍在独立线程执行，不占采集槽。
- 健康度：`COLLECT_HEALTH` 既有字段/语义不变；调度器提供 `health()`（running/skippedCount/queueRejectedCount/errorCount/lastDuration/lastOutcome）并通过 `agent.ping` 的 `result.collector` 摘要暴露（slots/running/skipped/errors/queueRejected）。采集失败/ERROR 样本仍由监听器生成（value=null + 原因）。
- 收集族来自 `Metrics.DB_FAMILIES`（7 族：info/stat/tablespace/arch/memory/redo/trx）；新族未知/抛错只影响该族，`agent.ping` 不再调用 `InetAddress`（注册时缓存 hostname），避免慢 DNS 拖垮命令超时。

### 2.2 命令数据模型（V008 `AGENT_COMMAND`）

`ID`（表主键，序列）、`COMMAND_ID`（UUID 唯一，对 Agent 展示/回执）、`AGENT_ID`、`TYPE`、`PARAMS_JSON`、`STATUS`、`IDEMPOTENCY_KEY`、`CREATED_BY`、`CREATED_AT`、`EXPIRES_AT`、`CLAIMED_AT`、`LEASE_UNTIL`、`STARTED_AT`、`FINISHED_AT`、`TIMEOUT_SEC`、`ATTEMPTS`、`RESULT_CODE`、`RESULT_MESSAGE`、`RESULT_JSON`。唯一索引 `(AGENT_ID, IDEMPOTENCY_KEY)`。
- **DM8 NULL 唯一键陷阱**：Oracle/DM8 兼容模式下多个 NULL 视为相等；无 `idempotencyKey` 的多次创建会撞唯一索引。决策：服务端对未提供幂等键的命令写入 `idempotencyKey="auto:<commandId>"`（唯一、不作为用户幂等键命中）；提供幂等键时保留原键，重复创建同类型返回同一命令，不同类型 409 `IDEMPOTENCY_KEY_REUSED`。表 JOIN `HOST` 得到 `hostId` 供审计/范围/展示（表本身按契约不存 host_id）。

### 2.3 状态机与并发

`PENDING → CLAIMED → RUNNING → SUCCEEDED | FAILED | TIMEOUT | CANCELLED | EXPIRED`。所有迁移用**条件 UPDATE + affected rows**（不用 `RETURNING`/CTE/RETURNING INTO）：
- claim（`POST /agent/commands/claim`，Agent 密钥鉴权）：只选本 `agentId` 的 `PENDING` 且未过期命令；以 `WHERE ID=? AND STATUS='PENDING'` 条件更新为 CLAIMED（写 CLAIMED_AT/LEASE_UNTIL/ATTEMPTS+1）——并发 claim 只有一个赢家；租约到期未回传的 CLAIMED/RUNNING 可被重领（上限由 attempts/expires 约束），超过 `EXPIRES_AT` 不再领取；旧 v1.1 Agent（capabilities 不含 `commands.v1`）直接 `{command:null}` 不进入命令路径、不写 claim 审计。
- result（`POST /agent/commands/{commandId}/result`）：Agent 回传 `status ∈ SUCCEEDED|FAILED|TIMEOUT`、resultCode/message/result（对象，≤3500 字符）/startedAt/finishedAt/durationMs/attempt。服务端校验属主 Agent 与 attempt；终态已存在时返回 200 且不覆盖（幂等）；attempt 过期/不匹配按冲突/忽略（详见服务实现与单测），不能把 CANCELLED/EXPIRED 改回成功。
- 后台 `AgentCommandScheduler`（每 2s，独立 `@Scheduled`；W1 不依赖 JobLease）：按 `EXPIRES_AT` → EXPIRED，`TIMEOUT_SEC`/租约 → TIMEOUT（非终态且超过）；写审计。取消：`POST /api/commands/{id}/cancel`，PENDING/CLAIMED/RUNNING 且尚未终态 → CANCELLED（`resultCode=CANCELLED`，条件 UPDATE）；终态 → 409 `COMMAND_ALREADY_FINISHED`。Agent 以 DB 状态为准，取消后不会再执行（领取时已条件迁移）。
- 管理 API：`POST /api/hosts/{hostId}/commands`（201；type/params/timeoutSec/expiresInSec/idempotencyKey 校验；如旧 Agent 则 409 `AGENT_UPGRADE_REQUIRED`）、`GET /api/commands?hostId&status&type&page&size`（1-based）、`GET /api/commands/{id}`（数字 ID 或 commandId）、`POST /api/commands/{id}/cancel`。权限 `command.view`/`command.execute` + 主机对象范围 `PermissionService.require(permission,"HOST",hostId)`；`/api/agents` 列表允许 `host.view` 或 `command.view` 调用（按可见主机/Agent 过滤，仅掩码 key）以便命令页判断旧 Agent。

### 2.4 白名单与参数

- 仅 `agent.ping`（无参数）：回平台可达性/版本/agentTime/collector 摘要，`resultCode=PONG`。
- `agent.sync_config`（无参数）：触发 Agent 立即重取配置，`SYNC_REQUESTED`。
- `collect.now`：可选 `{target:"ALL"|"HOST"}`（缺省 ALL）；只让调度槽立即到期/触发，不同步阻塞等待 JDBC，`COLLECT_TRIGGERED`。未知字段/非法 target → 400；`expiresInSec<timeoutSec` → 400；timeout 范围 1–300s（服务端常量上限），params JSON ≤ 上限（见 `AgentCommandService.MAX_PARAMS_JSON_CHARS`）。
- **不开放**任意 shell、进程启停、脚本、文件读写；非白名单 `shell.run` 等直接 400。Agent 侧 `AgentCommandHandler.validateParams` 再校验一次（纵深防御），不支持的 type 回 `UNSUPPORTED_COMMAND`。

### 2.5 审计与可观测

- 管理端创建/取消写 `command.create`（成功/失败）、`command.cancel`；Agent claim/result 写 `command.claim`、`command.result`（无 Web 会话，操作人 `system`，detail 含 agentId/commandId/attempt/status/durationMs，不含参数秘密）；超时/过期写 `command.timeout`/`command.expire`。旧 Agent 创建拒绝写 FAILURE（reason=AGENT_UPGRADE_REQUIRED）。
- Agent 日志记录 `Command executed: commandId type attempt status resultCode durationMs`、`Command result accepted`；不回显命令参数中的任何敏感输入（白名单命令本身无秘密参数）。

## 3. 备选与取舍

- 共享线程池 vs 每 DB 独立有界池：选每 DB 独立池（慢库不饿死其他库；有界队列与拒绝计数便于观测）；代价是 DB 数量多时线程数上升（W1 测试环境小；上限与池参数可调，见类构造函数/默认值）。
- 长轮询/WebSocket 下发 vs Agent 主动短轮询：保持“Agent 只主动出站、无入站端口”红线，选 5s 轮询（按注册 capability 决定是否启用；旧 v1.1 不轮询）。
- 进程内 `synchronized` 命令状态 vs DB 条件更新：选 DB 条件更新（单实例下也避免锁争用/重启丢状态，多实例可扩展）；副作用是需处理 DM8 唯一 NULL 与终态重复回执。
- 独立 `@Scheduled` 后台 → 未接入 W1.3 `JobLeaseService`：命令超时/过期扫描是幂等的小事务，单实例定时器足够；多实例重复扫描也幂等（条件 UPDATE 只有一个生效）。后续可迁入命名租约，不改变状态机语义。

## 4. 后果

- 正向：慢 JDBC 不阻塞心跳/主机/其他 DB；命令通道最小、白名单、超时/过期/取消/重复回执/旧 Agent 兼容均有自动化与真实闭环证据；CMD 审计可关联 commandId。
- 限制/已知：`command.claim/result` 审计操作人为 `system`；Agent 待发命令结果仅内存（W4 离线补传范围）；`AgentCommandHandler` 命令执行单线程，长命令会串行且超时由 Future.cancel 尽力中断（JDBC 超时兜底）；DB 条件更新依赖 DM8 唯一索引对 `auto:` 占位的行为（已实机验证创建多条无幂等键命令成功）。

## 5. 2026-12-19 审批整改补充（P0/P1）

- **过期命令不得重领**：indClaimCandidates 的重领分支与 eclaimExpired 均增加 AND EXPIRES_AT > now；过期后保持/转为 EXPIRED，不再重领成功。E2E：停 Agent → 创建 expiresInSec=10 命令 → 等到过期 → 重启 Agent，终态 EXPIRED/attempts=0。
- **回执状态机校验加严**：postResult 必须带与当前 attempt 一致的 ttempt（缺省/不等 409 STALE_COMMAND_ATTEMPT）；PENDING 回执 409 COMMAND_NOT_CLAIMED；并发未到终态时 409 COMMAND_STATE_CONFLICT（不再误报 duplicate=true）；idempotencyKey 禁止客户端使用服务端保留前缀 uto:（400 IDEMPOTENCY_KEY_RESERVED）；分页 offset 用 long 计算；主机已删除（hostId=NULL）的命令仅超级管理员可读/操作（非 superAdmin 403）。
- **租约首插竞争**：JobLeaseStore.tryAcquire 在并发 INSERT 主键冲突后若条件 UPDATE 未成功且行已存在（对方有效租约），返回 false（正常竞争失败），不重抛 DataAccessException。
- **前端**：编辑数据库回显并提交 W1.4 新 3 个频率键（gather_db_memory/redo/trx_freq），不再静默重置；审计资源 ID 接受命令 UUID 等字符串；用户管理逐页取全量（>20 个用户可见）；资源组/分组按钮仅超级管理员显示；删除主机文案与语义一致。
