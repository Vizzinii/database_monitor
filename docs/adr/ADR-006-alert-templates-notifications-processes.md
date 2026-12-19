# ADR-006：W2 告警模板/配置、通知 outbox 与进程监控

- 日期：2026-12-19
- 状态：已采纳（W2）
- 关联：[W2 实体映射](../analysis/w2-alert-entity-mapping.md)、[W2 深度指标规格](../metrics/w2-deep-metric-spec.md)、ADR-004（租约/汇总）、ADR-005（命令通道）

## 决策 1：模板规则用「生成受控 ALERT_RULE」实现，而非另建评估引擎

**选择**：`ALERT_TEMPLATE → ALERT_TEMPLATE_RULE` 定义条件；`ALERT_CONFIG` 绑定 (模板, targetType, targetId)；
服务端在同一事务内把适用的模板规则同步为 `ALERT_RULE` 行（新增 `CONFIG_ID / TARGET_RESOURCE_ID / TEMPLATE_RULE_ID`）。
`AlertEngine` 的评估、ALERT_STATE 连续计数、ALERT_EVENT 快照、ALERT_RULE 行锁继续复用；生成规则只评估 `TARGET_RESOURCE_ID` 对应资源。

**理由**：W1.5 已对行锁/快照/重启计数做过审计；新引擎会双倍风险。保留 `CONFIG_ID IS NULL` 的独立规则即完全向后兼容旧规则和旧事件。
**代价**：模板/配置变更需同步（`AlertPlatformService.syncConfigRules` 幂等：按 TEMPLATE_RULE_ID+TARGET_RESOURCE_ID 匹配）；生成规则不可由 `/api/alert-rules` 直接改（409），只能经配置。
**兼容**：旧规则 API/告警页面语义不变（新增只读标识 `source=CONFIG`、configId 等字段，JSON 增加键不影响旧客户端）。

## 决策 2：事件处置状态机 & CLOSED 语义

- 开放状态（计入总和）= ACTIVE、ACKNOWLEDGED、IGNORED；`GET /api/alert-events?status=ACTIVE` 沿用为“未恢复”筛选（含后两者），与页面“未恢复”同口径。
- 处置：认领/忽略/关闭均需 `alert.manage` + 对象范围；`SELECT ... FOR UPDATE` 锁事件行，非法转换 409 `ILLEGAL_TRANSITION`；每次转换写 `ALERT_EVENT_ACTION`（操作人/时间/备注/前后状态）+ 审计。
- CLOSED 是终态：条件持续命中只更新同一事件；条件恢复时**清零连续计数但状态保持 CLOSED**；之后新一轮连续命中可产生新的 ACTIVE 事件（不会永久静音）。
- **理由**：避免“关了又报”刷屏，同时不让关闭变成无法解除的永久抑制。`ERROR/NO_DATA` 不参与评估，不清零。
- 未做：窗口聚合 / AND-OR 复合条件（P1）；模板 `windowSec=0` 且 `aggFunc=last`，否则 400 `WINDOW_AGG_UNSUPPORTED`，页面不宣称支持。

## 决策 3：通知走 DB outbox + JobLease 调度，同步事务里只入队

- 告警评估/处置的**同一事务**中写入 `NOTIFY_RECORD(PENDING)`，唯一键 `DEDUP_KEY= e:<eventId>:c:<channelId>:<transition>`；重复命中/重试事务不得重复入队。
- `W2Scheduler.dispatchNotifications` 每 5s 抢 `notification_dispatch` JobLease → 条件 UPDATE 领取到期记录（PENDING 或租约到期的 SENDING，ATTEMPTS+1）→ 发送 → SENT / 退避后 PENDING / 达上限 FAILED。SENDING 租约 90s，重启后可续发。
- 退避：`notify_retry_base_sec × 2^(attempts-1)`（上限 3600s）；`notify_max_attempts` 默认 5；最终 FAILED 可手工重试（reset PENDING/attempts=0）。
- **理由**：网络 SMTP/Webhook 慢或失败不能阻塞样本入库/告警评估（W2 Gate 3）；不引入 MQ。至少一次投递；不承诺跨机器 exactly-once，但唯一去重 + 状态机避免刷屏/重复记录；发送超时为每通道 1–60s。
- 加密：渠道 JSON 用主密钥 AES-256-GCM + AAD 用途 `notify-channel`（已加进 `CryptoService.PURPOSES` 与 `CryptoDomainMigrator`）；GET 只返回掩码，审计脱敏，日志不打印。
- SSRF：默认阻止 loopback/私网/link-local/CGNAT/ULA；管理员可在渠道显式 `allowPrivate=true`（测试夹具需要；生产默认禁）。
- **限制**：`SENDING` 后进程崩溃且 90s 未到期前无法重领；若已实际送达但回执前崩溃，退避重试可能造成重复发送（at-least-once）。这是可接受的 W2 口径（计划明确不要求跨机器 exactly-once）。

## 决策 4：静默只抑制通知

- 静默记录 `ALERT_SILENCE`（GLOBAL / CONFIG / RESOURCE），区间 `[START_AT, END_AT)`，可提前取消。
- 语义：在通知入队时判断静默：命中则不写 `NOTIFY_RECORD`；**事件仍按状态机生成/更新**并在告警列表可见（不隐藏、不丢事件）。
- 这是 W2 先写规格后实现的选项（计划 §2.2 要求先定语义）；不声称官方 DEM 同样如此。

## 决策 5：进程监控使用 Linux /proc 只读采集，无启停

- 资源模型 `PROCESS`（V012）：HOST_ID、NAME（主机内唯一）、MATCH_TYPE(NAME/COMMAND/PID)、MATCH_VALUE、ARGS_FILTER、ENABLED、COLLECT_FREQ。
- 资源 ID 就是 PROCESS.ID；权限沿用主机对象范围（HOST 授权/主机所属资源组自动覆盖其进程）+ 支持显式 PROCESS 授权。
- Agent 按 `/agent/config.processes` 建 `PROC:<id>` 槽（PROCESS 组独立线程池），进程定义变更 bump `CONFIG_VERSION`；与主机/DB 槽互不阻塞。
- 指标见 W2 深度规格 §1；`exists=0` 为真实不存在，主机失联/读取失败为 UNKNOWN/ERROR，不混淆；多匹配取最早启动。
- 只读，不提供启停；W3/W4 如需扩展走命令白名单另行交付。

## 决策 6：深度快照用独立结构化表而非塞入 valueText

- `DB_DEEP_SNAPSHOT`（V013）：DB_INSTANCE_ID、KIND、COLLECTED_AT、STATUS、ROW_COUNT、DATA_JSON(CLOB)、ERROR_TEXT；
  由 Agent 独立线程每 60s（`deep.collect.interval.ms`）采集并经 `POST /agent/deep-snapshots` 上报；查询 API 按实例/KIND。
- **理由**：长列表（INI 857 参数、日志 10000 行）不适合 `METRIC_SAMPLE.valueText`；独立表 + 保留期（`snapshot_retention_days`，租约清理）满足计划要求。
- 数据来源为 DM8 实机视图（SQL_STAT/V$LONG_EXEC_SQLS/V$DM_INI/V$INSTANCE_LOG_HISTORY/V$BACKUP_HISTORY/V$JOBS_RUNNING）；JOB 仅当前运行作业视图（DM8 无 DBA_JOBS 等），不编造历史作业。
- 未定义的数据库级 CPU/内存/IO/QPS(IN PL/SQL)/健康度继续 `—`，不编公式。

## 后果与后续

- 新增迁移 V010–V013；W1 的 V001–V009 未改（V010 不重复建 W1 已有同列索引——DM8 报“此列列表已索引”）。
- 新配置键：`notify_max_attempts`(1–20, 默认5)、`notify_retry_base_sec`(1–3600, 默认30)、`snapshot_retention_days`(1–3650, 默认30)，经 `/api/system-config` 可编辑并审计。
- 后续：通知用户/角色级接收人、渠道级告警类别过滤、聚合窗口 DSL、SSE 权限快照的长期订阅审计可在 W3/W4 做；多节点发送仍靠 JobLease 单实例推进（不做分布式 exactly-once）。
