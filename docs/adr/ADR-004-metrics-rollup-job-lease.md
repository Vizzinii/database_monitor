# ADR-004 时序汇总、查询与命名租约（W1.3）

- 状态：**已接受（Accepted）**（2026-12-18 实现；2026-12-19 W1 验收实测通过后定稿）
- 关联：`docs/design/W1-实现契约_20261218.md` §4/§7；`W1-W4_代码编写计划_20261218.md` §1.5
- 实现：`V006__w1_metrics_rollup.sql`、`service/Rollup*`、`service/MetricQuery*`、`service/JobLeaseService`、`store/RollupStore`、`store/JobLeaseStore`、`web/MetricQueryController`

## 1. 背景

`METRIC_SAMPLE` 只有原始样本：没有 5m/1h/12h 汇总、没有清理、没有历史趋势查询，后台任务也没有统一的互斥机制。
W1.3 要补齐 raw → 5m → 1h → 12h 的可重复链路、查询 API、保留期清理与命名租约，并要求：

- 只用 `STATUS='OK'` 且数值非空的样本算 avg/min/max/last；ERROR / NO_DATA 只计数；空档不造点；
- 桶边界按 `TimeService` 平台时区的**本地时间轴** floor，只按 `COLLECTED_AT` 归桶；
- 上层 avg 用下层 `OK_COUNT` 加权（不是等权）；min/max 取极值；last 取最新非空桶；文本只保留最新非空 `LAST_TEXT`；
- 周期任务最近窗口重算 + upsert，水位/脏区间支持断点续跑与迟到重算；
- 查询自动/显式粒度，权限走 `PermissionService`；
- 保留期可配置、按时间小批量清理；
- DM8 语法保守。

## 2. 决策

### 2.1 数据模型（V006）

| 表 | 关键列 | 说明 |
|---|---|---|
| `METRIC_ROLLUP` | PK `(RESOURCE_TYPE, RESOURCE_ID, METRIC, GRANULARITY, BUCKET_START)`；`AVG_VALUE/MIN_VALUE/MAX_VALUE/LAST_VALUE/LAST_TEXT/OK_COUNT/ERROR_COUNT/NO_DATA_COUNT/SAMPLE_COUNT/UPDATED_AT` | 单表 + 粒度列；`GRANULARITY` 仅 `5m/1h/12h`，raw 不落表；附加索引 `(GRANULARITY, BUCKET_START)` 供保留期与范围扫描 |
| `METRIC_ROLLUP_WATERMARK` | PK `GRANULARITY`；`WATERMARK, DIRTY_FROM, DIRTY_TO, LAST_RUN_AT, UPDATED_AT` | 每个粒度一行：断点水位 + 迟到脏区间（桶起点，两端都含） |
| `JOB_LEASE` | PK `JOB_NAME`；`OWNER, LEASE_UNTIL, UPDATED_AT` | 命名租约；附加索引 `LEASE_UNTIL` |

`SYSTEM_CONFIG` 由 V006 用普通 `INSERT` 写入 4 个保留期配置：
`metric_raw_retention_days=7`、`metric_5m_retention_days=30`、`metric_1h_retention_days=365`、`metric_12h_retention_days=1095`
（W1 **建议值，非官方默认**，可在系统配置中修改）。

不采用分区：DM8 分区语法未经实机验证，W1 先做最小可行单表；保留期靠按时间索引删除。不采用三张同构表（避免迁移/查询重复，粒度列足够）。

### 2.2 桶边界（平台时区本地时间轴 floor）

- `5m`：分钟向下取 5；`1h`：整点；`12h`：00:00 / 12:00。
- 归桶只看 `COLLECTED_AT`（库内已是平台本地时间），与 `RECEIVED_AT` 无关；`TimeService.zone()` 决定平台时区，查询 `from/to` 的带偏移时间经 `TimeService.toLocal` 换算。
- 当前未结束桶也会被计算出“截至当前的桶值”（并由 recent 窗口每轮重算），但不计入水位。

### 2.3 汇总口径（`RollupMath`，纯函数）

1. **raw → 5m**（按 `(resourceType,resourceId,metric,bucket)` 分组后聚合）：
   - `STATUS='OK'` 且 `VALUE != null`：计入 `OK_COUNT`、avg 的分子分母、min、max、last（按 `COLLECTED_AT` 最新，相同时间取 `ID` 大者）、`LAST_TEXT`（非空 `VALUE_TEXT`，按时间最新；仅 OK 样本）。
   - `STATUS='ERROR'` → `ERROR_COUNT`；`STATUS='NO_DATA'` → `NO_DATA_COUNT`；两者**不**按 0 参与数值。
   - `SAMPLE_COUNT` = 桶内样本总数（含文本 OK、ERROR、NO_DATA；未知状态也计入总数）。**`OK_COUNT` 仅为“参与数值统计的 OK 数”**，因此纯文本 OK 指标 `OK_COUNT=0`、数值列全为 null，仅 `LAST_TEXT` 与 `SAMPLE_COUNT` 有值。
   - `avg = Σvalue / OK_COUNT`；`OK_COUNT=0` 时 avg/min/max/last 全为 null（该桶若只有 ERROR/NO_DATA/文本仍会有一行，用于暴露 hasError/文本）。
   - 没有任何样本的桶不写行（**空档不造点**）。
2. **5m → 1h、1h → 12h**（`aggregateLower`）：
   - 计数直接求和（`OK_COUNT/ERROR_COUNT/NO_DATA_COUNT/SAMPLE_COUNT` 均来自下层桶）；
   - `avg = Σ(下层.avg × 下层.OK_COUNT) / Σ下层.OK_COUNT`（**按 OK_COUNT 加权**；不使用下层 SAMPLE_COUNT）；
   - `min = min(非空下层.min)`；`max = max(非空下层.max)`；
   - `last = bucketStart 最大的且 last 非空的下层桶的 last`（同 bucketStart 的样本顺序不可知，以最大 bucketStart 为准）；
   - `lastText = bucketStart 最大的非空下层 lastText`；
   - 同样不产生空档行；只有 ERROR/NO_DATA 的下层桶仍使上层桶有计数行。
3. 数值使用 `double` 累加；比较时以 `1e-12` 相对误差核对测试。不修改 `METRIC_SAMPLE`，不把 ERROR/NO_DATA 当 0。

### 2.4 管道、水位、重算与续跑（`RollupService`）

每个调度周期依次执行 `5m → 1h → 12h`（上层只读本轮/此前已物化的下层桶）：

- **水位 `WATERMARK`**：已完整物化（至少算过一次）的桶起点上界（不含）。`watermark == null` 视为首轮，从“最早源数据/保留期下界”追到“已完整结束且下层连续可用”的边界；没有数据的历史区间只推进水位不产生行。
- **catch-up**：`[watermark, completeEnd)` 的桶按 `metric_rollup_catchup_buckets`（默认 **576**，可配置）分块，每轮最多一块；未追完时水位停在块尾，下一轮继续。**重启后从持久化水位续跑**；某轮异常不推进水位、不清脏，下一轮重做（全流程幂等）。
- **recent（最近窗口）**：每轮重算 `metric_rollup_recent_buckets`（默认 **2**）个完整桶 + 当前未结束桶，即 `[bucketNow − lookback·size, bucketNow + size)`，覆盖窗口内迟到数据，无需标记。
- **dirty（迟到重算）**：`RollupService.markDirty(collectedAt)` 供 ingest 在写入迟到原始样本后调用；对 5m/1h/12h 各自把 `floor(collectedAt)` 并入 `DIRTY_FROM..DIRTY_TO`（两端都含；当前未结束桶/超过保留期的桶不标记，前者由 recent 覆盖）。下一轮先按 5m→1h→12h 顺序重算脏区间；只有该区间被完整重算成功且期间标记未被扩大（`clearDirtyIfUnchanged` 乐观条件更新）才清空，否则保留到下一轮。
- **上层覆盖约束**：上层 catch-up 只追到下层“连续可用”的边界（水位 + 本轮 recent 回填；下层仍在追平且中间有缺口时只到下层水位）。1h/12h 的 recent 也只会处理下层已覆盖的目标桶，避免用缺口中的下层数据造出不完整的上层桶。
- **upsert**：执行顺序为 `5m → 1h → 12h`；`upsertAll` 先 `UPDATE`（按主键），0 行再 `INSERT`，主键冲突（`DataIntegrityViolationException`）时重试 `UPDATE`。重复执行结果一致（值相同、行数不增）。
- 首轮追平起点会被各自保留期下界截断（5m 用 `metric_5m_retention_days`，1h 用 `metric_1h_retention_days`，12h 用 `metric_12h_retention_days`）。

**实现备注（与设计取舍）**：catch-up 与 recent 区间重叠时重复 upsert（幂等）；本实现不做“源数据被删后删除空桶行”，因为保留期只删更旧的表/粒度，recent 窗口内源数据不会被提前清理。W4 若需要“整桶清空”，可另加删除策略。

### 2.5 调度与命名租约

- `JobLeaseService`（`JOB_LEASE` 条件更新，全部用 `TimeService` 本地时间并截断到毫秒）：

  ```java
  boolean tryAcquire(String jobName, String owner, long leaseMs); // 已过期或同 owner → 成功（同 owner 重入幂等并延长）
  boolean renew(String jobName, String owner, long leaseMs);     // 仅当前 owner 且未过期
  boolean release(String jobName, String owner);                 // 仅当前 owner（LEASE_UNTIL=now）
  boolean holds(String jobName, String owner);                   // 只读
  ```

  抢占 SQL：`UPDATE JOB_LEASE SET OWNER=?, LEASE_UNTIL=?, UPDATED_AT=? WHERE JOB_NAME=? AND (LEASE_UNTIL <= ? OR OWNER=?)`；
  0 行时若行不存在则 `INSERT`，并发插入冲突再重试 `UPDATE`。**不用 MERGE / SELECT FOR UPDATE**。
- 任务名：`metrics_rollup`（整条 5m→1h→12h 管道，单租约，避免多实例交叉写半成品）、`metrics_retention`（保留期清理）。租约默认 300000 ms（`metric_rollup_lease_ms` / `metric_retention_lease_ms` 可配）；每处理一个粒度前 `renew`，续租失败立即停止本轮；`finally` 中按 owner 释放。
- `RollupScheduler` 用 `@Scheduled(initialDelay=20000, fixedDelay=60000)`（`demx.rollup.*` 可配）触发：汇总与清理各自 `try/catch`，异常只记日志、不退出；抢不到租约则跳过本轮。`RollupScheduler` 不自己写表，不吞掉业务异常到无法诊断（日志带栈）。
- 各任务必须幂等：重复执行/多实例交叠最多是重复 upsert 相同结果（租约是互斥优化，不是正确性的唯一保证）。
- 其他后台任务（W1.1 会话清理、W1.6 命令超时、W2 巡检）可直接注入 `JobLeaseService` 使用同一 API；W1 不要求把 `LivenessService` 强迁（其现有 `@Scheduled` 保持，见计划“逐步接入”）。

### 2.6 查询 API（`MetricQueryService` / `GET /api/metrics/query`）

- 请求：`resourceType=HOST|DB&resourceId&metric&from&to&step=auto|raw|5m|1h|12h`。
  - `from/to`：ISO-8601；带偏移换算到平台时区，不带偏移按平台本地时间；缺省 `to=now`、`from=to−1h`；要求 `from<to` 且跨度 ≤ 3660 天。
  - 响应（契约字段）：`{resourceType,resourceId,metric,from,to,requestedStep,step,points,pointCount}`；
    point：`{t,avg,min,max,last,count,okCount,errorCount,noDataCount,lastText,hasError}`；`t`/`from`/`to` 为平台时区带偏移 ISO。
- **自动粒度阈值集中配置** 于 `MetricQueryPolicy`（`@ConfigurationProperties(prefix="demx.metric-query")`，可在 `application.yml` 覆盖）：

  | 跨度（`to−from`，含上界） | 粒度 |
  |---|---|
  | ≤ 6 小时（`raw-max-hours=6`） | `raw` |
  | ≤ 24 小时（`five-min-max-hours=24`） | `5m` |
  | ≤ 7 天（`one-hour-max-days=7`） | `1h` |
  | 更长 | `12h` |

  另 `max-points=50000` 为单次返回点数硬上限，超过返回 400 `RANGE_TOO_LARGE`。**这些默认值以本 ADR/配置为准**（不是官方默认）。
- `raw`：`COLLECTED_AT ∈ [from, to)` 的每个原始样本一点（`t=collectedAt`, `count=1`）；仅 OK 且 `value != null` 给出 avg/min/max/last 且 `okCount=1`；ERROR/NO_DATA 只计 `errorCount/noDataCount`；`lastText` 仅取 OK 非空文本；`hasError = status=ERROR`。不把 ERROR/NO_DATA 的 value 当数值（即使非空）。
- `5m/1h/12h`：从 `METRIC_ROLLUP` 读取 `BUCKET_START ∈ [floor(from, step), to)` 的桶（**包含覆盖 from 的那个桶**，不包含起点 ≥ to 的桶），按 `BUCKET_START` 升序；`t=桶起点`；`count=SAMPLE_COUNT`、`hasError = ERROR_COUNT>0`。
- 资源不存在 → **404**（`NOT_FOUND`）；存在但越权 → 调用 `PermissionService.require(permission, resourceType, resourceId)` 抛 **403**（并写拒绝审计）。权限点：`HOST → host.view`；`DB → db.view`。先判存在再判权限（所以对不存在的 id 统一 404，不触发权限调用）。
- 后台汇总/保留期任务不经过查询服务，不受当前用户范围限制（契约 §2“后台任务内部调用不受当前用户限制”）。旧 `GET /api/samples` 保留不变。

### 2.7 保留期清理（`RollupRetentionService`）

- 配置（`SYSTEM_CONFIG`，每次执行时读取，修改后下一轮生效）：`metric_raw_retention_days`（7）、`metric_5m_retention_days`（30）、`metric_1h_retention_days`（365）、`metric_12h_retention_days`（1095）；`<= 0` 视为**关闭**该表清理并记 WARN（防止误配 0 一次清空）。
- 顺序：先删 5m/1h/12h 汇总（`BUCKET_START < now − days` 的**整桶**），再删 raw（`COLLECTED_AT < now − days`）。只按时间，不做跨表级联。
- 小批量：`metric_retention_batch`（默认 1000 桶/行/批）、`metric_retention_max_batches`（默认 20 批/轮/粒度）；单轮未删完下一轮继续；每批是独立 `DELETE`（不开长事务）。
- 独立租约 `metrics_retention`；结果/数量写日志（`metrics_retention run done: ...`）。审计：本实现只写日志；若需 `AUDIT_LOG` 记录，由 lead 在接入时注入 `AuditService.record`（保留期配置修改的审计由系统配置接口负责）。

### 2.8 DM8 语法取舍

- 不使用：`MERGE`、CTE、`IF NOT EXISTS`、分区、`SELECT ... FOR UPDATE`（租约不需要）。
- 使用已验证形态：普通 `INSERT/UPDATE/DELETE`、`SELECT ... FROM (SELECT ... ORDER BY ...) T WHERE ROWNUM <= n`、`CASE WHEN`、`PRIMARY KEY (a,b,...)`、`DOUBLE/TINYINT/TIMESTAMP`。
- 汇总 upsert 与水位/脏区间更新均“先 UPDATE，0 行再 INSERT，主键冲突捕获 `DataIntegrityViolationException` 后重试 UPDATE”；不依赖 DM 特有的 MERGE 语义。

## 3. 配置项汇总

| 位置 | 键 | 默认 | 说明 |
|---|---|---|---|
| SYSTEM_CONFIG（V006） | `metric_raw_retention_days` | 7 | raw 保留天数 |
| SYSTEM_CONFIG（V006） | `metric_5m_retention_days` | 30 | 5m 保留天数 |
| SYSTEM_CONFIG（V006） | `metric_1h_retention_days` | 365 | 1h 保留天数 |
| SYSTEM_CONFIG（V006） | `metric_12h_retention_days` | 1095 | 12h 保留天数 |
| SYSTEM_CONFIG（可选，无行时取默认） | `metric_rollup_recent_buckets` | 2 | recent 重算的完整桶数（另加当前桶） |
| 同上 | `metric_rollup_catchup_buckets` | 576 | 每轮 catch-up 最大桶数 |
| 同上 | `metric_rollup_lease_ms` | 300000 | 汇总租约 ms |
| 同上 | `metric_retention_batch` | 1000 | 每批桶/行数 |
| 同上 | `metric_retention_max_batches` | 20 | 每轮每粒度最大批数 |
| 同上 | `metric_retention_lease_ms` | 300000 | 清理租约 ms |
| `application.yml` (`demx.metric-query.*`) | `raw-max-hours` / `five-min-max-hours` / `one-hour-max-days` / `max-points` | 6 / 24 / 7 / 50000 | 自动粒度阈值/点数上限 |
| `application.yml` (`demx.rollup.*`) | `initial-delay-ms` / `fixed-delay-ms` | 20000 / 60000 | 调度周期 |

## 4. 影响与风险

- **集成待办（lead）**：
  1. `SystemConfigService.DEFAULTS/NUMERIC_BOUNDS` 目前没有 4 个保留期键：`GET /api/system-config` 能列出 V006 插入的行，但 `PUT /api/system-config/{key}` 会因不在 `DEFAULTS` 被拒。需加白名单与范围校验（建议 raw/5m 1–3650、1h/12h 1–36500）。
  2. 迟到样本接入：ingest 在写入 `COLLECTED_AT` 早于当前周期的原始样本后调用 `rollupService.markDirty(collectedAt)`（当前桶无需标记；同 bucket 多批重复调用幂等）。W1 若不接，仅 recent 窗口（最近 2 桶+当前）可自动覆盖迟到；更早的迟到不会重算。
  3. 保留期清理若要进 `AUDIT_LOG`，由 lead 注入 `AuditService`（本类只写日志）。
  4. 多节点：租约使用单库条件更新，可防多实例同时跑同一任务；但任务超过租约时长且未及时续租时仍可能交叠（幂等 upsert 保证结果相同）。本 ADR 只记录，不阻断单实例 W1。
- **首轮追平耗时**：默认每轮 576 个 5m 桶（48 小时数据）；30 天 raw 积压需要多轮（分钟级调度），期间上层只追到下层连续覆盖处，查询可能暂时看到部分/旧数据，追平后一致。可通过调大 `metric_rollup_catchup_buckets` 或手工多次执行 `runAll` 缩短。
- **内存**：5m catch-up 会在 JVM 内按批读取原始样本（48h × 指标数）分区聚合；显著增大 catch-up 桶数需同时评估堆（默认 `-Xmx320m` 测试机仍按 576 设计；24h 夹具远小于上限）。
- **时钟**：租约/水位用平台本地时间；若系统时钟大幅回拨，catch-up 可能暂不推进（`watermark > completeEnd` 时跳过），recent 仍按 now 重算；时钟恢复后自愈。未引入单调时钟。
- **不改动**：`Models.java`、V001–V005/V007/V008、`Alert*`、`PlatformService`、`Stage2Controller`、`ApiController`、前端/Agent 均未触碰（V006/新增类/测试/本 ADR 除外）。

## 5. 验证

- 纯单测（不依赖 DB，内存 store + 可拨时钟）：
  - `RollupMathTest`：5m/1h/12h 桶边界（跨小时/跨 12h/跨日）、OK 数值口径、ERROR/NO_DATA 不造数值、空档、文本 LAST_TEXT、按 OK_COUNT 加权、min/max 极值、last 取最新非空桶。
  - `RollupJobTest`：raw→5m→1h→12h 端到端数值、幂等重跑、断点水位与“重启”续跑、迟到置脏重算/清脏、下层覆盖不足时保留脏、租约有效/同 owner 重入/过期抢占/续期/释放、调度异常不外抛、保留期按粒度小批量删除与 0 天保护。
  - `MetricQueryTest`：自动粒度 6h/24h/7d 边界与配置覆盖、显式粒度、时区换算、from floor、raw 每样本聚合、point 字段映射、PermissionService 调用与 403、不存在 404（不调权限）、非法参数 400、点数上限。
- 真实 DM8 / 24h 跨日夹具 / 重启后 SQL 逐桶比对：由 lead 在测试机按验收计划执行（本任务按要求不做 SSH/远程构建/部署）。

## 6. 公开 API（便于其他模块调用）

```java
// service/JobLeaseService（任何后台任务）
boolean tryAcquire(String jobName, String owner, long leaseMs);
boolean renew(String jobName, String owner, long leaseMs);
boolean release(String jobName, String owner);
boolean holds(String jobName, String owner);
JobLeaseInfo current(String jobName);
static String instanceOwner(String prefix);

// service/RollupService
static final String JOB_NAME = "metrics_rollup";
RollupRunResult runAll(LocalDateTime now);              // 使用本实例 owner
RollupRunResult runAll(LocalDateTime now, String owner);
int markDirty(LocalDateTime collectedAt);               // 迟到原始样本置脏（5m/1h/12h）
String defaultOwner();

// service/RollupRetentionService
static final String JOB_NAME = "metrics_retention";
RetentionRunResult run(LocalDateTime now);
RetentionRunResult run(LocalDateTime now, String owner);

// service/MetricQueryService
MetricQueryResponse query(String resourceType, Long resourceId, String metric,
                          String fromIso, String toIso, String step);

// service/MetricQueryPolicy（@ConfigurationProperties("demx.metric-query")）
String choose(Duration span);
```
