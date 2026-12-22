# R3（调度/连接池/审计异步/SSE/OOM/SSRF）验收证据索引

- 仓库基线：`southgrid-dem` HEAD `13594b2`（R2 主提交 `2c83fd7` 及哈希回填 `13594b2` 之后），`main`，开工前工作树干净。
- 执行日期：2026-12-22（Asia/Shanghai）。
- 测试机：Kylin `kylin10`，JDK `17.0.21.1+2`，Maven `3.9.16`，工作区 `/home/demxdev/w4-lead`；8K 页隔离 DM8 实例 `DEMXW8@5248`（G1 建立）。
- 口令/密钥只在测试机 600 文件与临时环境变量中，未入仓库或证据。
- 本批只改 `apps/server`（14 个生产文件 + 1 个 application.yml + 测试）；未改迁移（V001–V021 原样）、未改 Agent、未改 Web 前端、未改 `database-monitor/`。

## 1. 自动化测试（server）

| 项 | 命令 | 结果 | 证据 |
|---|---|---|---|
| 修复后全量 | `mvn -B -f apps/server/pom.xml test`（`/home/demxdev/w4-lead`） | **Tests run: 344, Failures: 0, Errors: 0, Skipped: 0**；BUILD SUCCESS（基线 305 → 344） | `mvn_server_test_summary.txt`、`mvn_server_test_tail.txt`、`mvn_server_full.log` |
| 基线红测（仅放新测试） | `git archive 13594b2` → `/home/demxdev/w4-r3base`，仅复制 `R3BaselineRedTest.java`；`mvn -B -o -f apps/server/pom.xml -Dtest=R3BaselineRedTest test` | **8 个 / 8 失败**（0 Errors） | `baseline_red_summary.txt`、`baseline_red_full.log` |
| 修复后同一红测 | 当前源码 `-Dtest=R3BaselineRedTest`（在全量中） | 8/8 通过 | `mvn_server_test_summary.txt` |

基线红测（只用基线 13594b2 已存在的公开 API，编译可过、行为断言失败）：

- `notifyStoreWritesMustBeGuardedBySendingStatus`：旧 `markSent/markRetry` SQL 无 `STATUS='SENDING'`，`resetForRetry` 只判 `<>'SENT'`；
- `findDuePlanIdsMustApplyLimit`：旧 SQL 无 `ROWNUM`/limit；
- `ssrfGuardMustBlockNewlyListedReservedRanges`：旧 guard 放行 `0.1.2.3` 等新列保留网段；
- `deepSnapshotBatchOver16MbMustBeRejected`：旧 `/agent/deep-snapshots` 无批量总字节上限；
- `summaryMustUseMetadataOnlyQuery`：旧 `summarize()` 调 `store.latest()`（SELECT DATA_JSON CLOB）；
- `maskUrlMustNotExposePathToken`：旧输出 `https://hooks.example.com/hook/secret-token-123?***`；
- `testRecordsMustBeInvisibleToNonSuperAdmin`：旧 `recordVisible(eventId==null)` 对普通用户返回 true；
- `successAuditInsideTransactionMustNotWriteSynchronously`：旧实现事务内直接 `store.insert`（REQUIRES_NEW），未注册 afterCompletion。

新增/修改测试（本批 +39 个用例）：新增 `R3SchedulerNotificationTest`(8)、`R3EventStreamTest`(5)、`R3HardeningTest`(10)、`R3OverviewBatchTest`(3)、`R3BaselineRedTest`(8)；`AuditServiceTest` 4→9（+5）。

## 2. R3.1–R3.4 实现核对点

- **R3.1**：`spring.task.scheduling.pool.size` 2→6；`W2Scheduler`/`W3Scheduler` 调度方法只做轻量触发，通知发送/快照保留/巡检/W3 保留清理提交专用有界 `ThreadPoolExecutor(1,1,ArrayBlockingQueue(8),AbortPolicy)`（notifyExecutor / snapshotRetentionExecutor / inspectExecutor / w3RetentionExecutor），in-flight `AtomicBoolean` 防重入，`@PreDestroy` 20s 优雅关闭；`InspectStore.findDuePlanIds` 补 `ROWNUM <= ?`（先排序 ID 并列稳定）；`InspectionService.runScheduledPlan` 槽位忙返回 null 不记 FAILURE（拆出 `runAcquired` 保持 finally 释放）；`NotificationService.dispatchDue(max, BooleanSupplier)` 每条 finally 续租 notify_dispatch，续租失败停止本轮；租约到期且 `ATTEMPTS>=maxAttempts` 的 SENDING 经 `failExpiredSending` 直接 FAILED 不再 claim；`retryRecord` 仅 FAILED 可重试（SENDING/PENDING→409 NOTIFY_RETRY_CONFLICT），`NotifyStore.resetForRetry` 只允许 FAILED，`markSent`/`markRetry` 的 WHERE 加 `STATUS='SENDING'`。
- **R3.2**：`OverviewService.overview()` 注入 JdbcTemplate 时走 `overviewLight`：1 次 HOST 状态列 + 1 次 DB 状态列 + 1 次 PROCESS 基本列 + 1 次 PROCESS 最新样本时间 group by + 1 次 PROCESS process.exists 最新样本 + 1 次 process_invalid_time 配置 + 1 次活动告警批量计数（`AlertEngine.activeCountsByResource`，与 countActive 同样 canViewEvent 过滤）+ 1 次 activeSummary；SQL 次数不随主机/库/进程数量放大；字段结构与旧路径一致（hosts/databases/processes/alerts/activeAlertTotal/canView*/inspection7d/processesSupported）。原 `listHosts()/listDbInstances()/processes.list()` 路径保留给未注入 JdbcTemplate 的旧单测（构造器兼容）。`EventStreamService`：同步块+perSessionCounters 原子占位全局 200/单会话 16；subscribe 先注册回调、发送 hello+初始快照成功后才 `subs.add`；初始发送失败 `releaseConnection` + `complete()`；`lastSig` volatile；tick `IOException` 与 `RuntimeException` 都移除订阅并 complete；会话复验保留。
- **R3.3**：`AuditService` 内置 `ArrayBlockingQueue(4096)` + 单线程 `audit-writer`（@PostConstruct 启动，独立线程里调 `AuditStore.insert`，其 `REQUIRES_NEW` 在无外层事务线程上创建独立事务）；存在实际事务且同步激活时用 `TransactionSynchronization.afterCompletion`：SUCCESS 仅 `STATUS_COMMITTED` 入队，FAILURE/DENIED 提交/回滚都入队；无事务直接入队；队列满 `offer` 失败→ ERROR 日志 + `dropped` 计数；`statistics()`（capacity/queueDepth/enqueued/written/dropped/failed/writerAlive）由 `SystemStatusService.status()` 的 `auditQueue` 返回；`@PreDestroy shutdown()` 等队列排空最多 5s，再 join/中断，不无限阻塞。`hikari.maximum-pool-size: ${DEMX_DB_POOL_MAX:16}`（默认 16）。
- **R3.4**：`DeepSnapshotStore.latestMeta()/historyMeta()` 查询列不含 `DATA_JSON`（`META_COLS`），`DeepSnapshotService.summarize()/history()` 改用；`/agent/deep-snapshots` 在事务/写库前预校验整批序列化后 UTF-8 总字节（≤16MB，`SNAPSHOT_BATCH_TOO_LARGE`）；`NotificationSender.sendWebhook` 改 `BodyHandlers.ofInputStream()`，最多读 8192 字节即关闭（成功/失败都限），非 2xx 截 200 字符；`assertHostAllowed` 增加 `isReservedForSsrf` 字节位判定：0.0.0.0/8、198.18.0.0/15、240.0.0.0/4、IPv4-compatible ::/96、IPv4-translated ::ffff:0:0:0/96、NAT64 64:ff9b::/96；通知错误信息经 `sanitizeError` 对 http(s) URL 做 `maskUrl` 后再落库（`NotificationSender.send`、`testChannel`、dispatchDue 的 markRetry 都过）；`maskUrl` 只留 `scheme://host[:port]/第一段/***`（第一段最长 24 字符，无 query）；`recordVisible(eventId==null)` 仅 `permissions.isSuperAdmin()`；`sealForStore` 在加密后 `configEnc.length()>3900` 抛 400 `NOTIFY_CONFIG_TOO_LARGE`；`normalizeConfig` 支持显式 `config.clearHeaders=true` 清空 headers，而未提供 headers 继续保留旧值；`payloadJson` 结构化二分截断 `message`（按 code point）后序列化，再检查 UTF-8 字节 ≤7800（全字段过长时回退最小合法 JSON）。

## 3. 8K 页 DM8 真服务烟测（附加，非 Gate 必需）

- 临时重启 G1 的 8K 页隔离实例 `/dm/data/G1W8/DEMXW8/dm.ini`（端口 5248，`V$BUFFERPOOL` 8K），复用 R2 测试 schema `DEMX_W8R2`（启动日志：`20 migrations already applied, 0 newly applied`）。
- 用本批 `mvn -B -o -f apps/server/pom.xml -DskipTests package` 的 jar（sha256 `080cc9b3b48dcd23e495330755cecafb56fedb23bf5dffc752f517bca2d185d3`）在 `127.0.0.1:18090` 启动，`Started DemxApplication in 18.808 seconds`，`/api/health` 200。
- 初始管理员 `mustChangePassword=true`：带 `Origin` 与 `X-CSRF-Token` 调 `/api/auth/change-password` 200 → 重新登录 200 → `mustChangePassword=false`；随后 `/api/dashboard/overview` 200（hosts/databases/processes 全 0 且字段与 canView* 齐全）、`/api/hosts`/`/api/db-instances`/`/api/processes` 200 空、`/api/dashboard/resource-map` 200、`/api/system/status` 200。
- `/api/system/status` 的 `auditQueue`：`{"capacity":4096,"queueDepth":0,"enqueued":7,"written":7,"dropped":0,"failed":0,"writerAlive":true}`（两次一致）；`/api/audit-logs?action=auth.login` 200 total 5。
- 烟测后把管理员口令恢复为原值（两次 change-password 均 200，原口令重新登录 200），停掉 server（端口 18090）与 DM8（端口 5248），`ss -ltn` 确认两端口已关闭。测试 schema 仍保留 `mustChangePassword=false` 与烟测产生的审计行（测试数据，非生产）。
- 局限：该 schema 无业务资源行，所以真库烟测只验证了 Spring 装配、启动、SQL 能执行与审计队列真库落库；数字口径与聚合正确性由 `R3OverviewBatchTest` 的 mock 断言覆盖。

## 4. 证据文件

| 文件 | 用途 |
|---|---|
| `environment.txt` | 日期/内核/JDK/Maven/命令摘要 |
| `mvn_server_test_summary.txt` / `mvn_server_test_tail.txt` / `mvn_server_full.log` | 修复后全量 344 结果（逐类 + 尾部） |
| `baseline_red_summary.txt` / `baseline_red_full.log` | 基线 13594b2 + R3BaselineRedTest 的 8/8 失败 |
| `focused_tests_first_pass.txt` | 首次定向运行的失败摘录（测试 mock 漏桩等已在随后修正，最终全量通过） |
| `live_smoke.txt` / `live_smoke_meta.txt` / `live_smoke_startup.txt` | 8K 页真服务启动、登录改密、overview、system/status auditQueue |
| `SHA256SUMS.txt` | 本目录证据文件校验和 |

## 5. 残余 / 未验证

- 未改前端、未改 Agent：未运行 `npm run build` 与 Agent 测试（无相关改动）。
- 未重跑旧 E2E / Playwright（按计划留 R6）；未测 Webhook 大响应在真实代理后的端到端时延。
- 并发验证为 `AuditServiceTest.concurrentTransactionalWritesNeverWriteAuditOnBusinessThreads`：8 线程并发事务提交后只由 `audit-writer` 线程写 mock AuditStore，未在真库做 >6 线程 Hikari 压测（计划 Gate 的“并发压测”以该 JUnit 并发用例+真库 auditQueue 烟测替代，结果见上）。
- 真库烟测的 overview 只有空资源（0 主机/0 库/0 进程），聚合分类数字由 `R3OverviewBatchTest` mock 覆盖，未做带真实资源的 live 对比。
- `clearHeaders` 为后端显式标志（`config.clearHeaders=true`）；前端表单未加清空按钮（不属 R3 前端 UI 范围）。
- `maskUrl` 会保留第一段路径（按计划）；若业务把 token 放在第一段，需另配更严厉策略（超出本批口径，建议登记）。
- 未修改 `V001–V021` / `database-monitor/`；未进入 R4。
