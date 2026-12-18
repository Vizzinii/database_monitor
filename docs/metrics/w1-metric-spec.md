# W1 指标族第一批规格（w1-metric-spec）

- 日期：2026-12-18（Asia/Shanghai）
- 基线：`southgrid-dem` 提交 `352a234`（tag `w1-baseline`）
- 范围：W1.4 第一批指标：主机磁盘读/写平均等待 2 项 + 数据库内存/缓冲池 6 项 + 数据库重做日志 4 项 + 数据库事务 2 项；合计新增 14 项。W0-B 既有 32 项（主机 12 + 数据库 20）保持不变，总计 46 项。
- 依据：W1-W4 计划 §1.6；W0-A 页面取证 D2–D4（主机“磁盘读等待/写等待”，数据库内存/重做/事务字段）；DM8 实机 EXAMDB（127.0.0.1:5238）在 2026-12-18 的视图实测（见下“实机取证”）。**未能取得官方 DEM 页面/手册对该列分子分母的原文**（本轮 web 检索不可用），因此下列口径是本平台自定的、可由实机 SQL 复算的公式，并明确单位；不得对外宣称为官方 DEM 的同一计算。
- 通用语义（与指标字典一致）：
  - 样本 `status` ∈ `OK/ERROR/NO_DATA`；ERROR/NO_DATA 必须 `value=null`，绝不写 0。连接失败/权限不足/视图不存在 → 该族全部指标 ERROR（`AgentSample.error`/异常信息），单族失败不影响其它族。
  - 视图为空或分母为 0/计数器回退/无完成 I/O → 对应指标 `NO_DATA`（`value=null` + 原因），不造 0 点；数值保留两位小数（`round2`）。
  - 采集频率键（`COLLECT_CONFIG` 与 `GET /agent/config` 同机制）：主机沿用 `gather_mf_stat_freq`；数据库新增 `gather_db_memory_freq`、`gather_db_redo_freq`、`gather_db_trx_freq`，默认 **60s**（采集周期与既有 `db.stat` 一致，作为本次工程默认，不是官方默认），0 表示关闭；对应族 `db.memory`/`db.redo`/`db.trx`。
  - 告警可用性：所有新指标登记 `MetricCatalog` 并带 label/unit，可用于告警规则（数值型）；文本类不新增。

## 1. 主机磁盘平均读/写等待（family `host.stat`，2 项）

来源：Linux `/proc/diskstats`（Kylin 10 SP3 / kernel 4.19 实机存在 14 列）。整盘筛选与原 `host.disk.read_kbps/write_kbps` 相同（`sd*`、`vd*`、`xvd*`、`hd*`、`nvme*n*`、`mmcblk*` 整盘，排除分区/loop/ram）。每次采集取两个快照（间隔默认 1000ms）做差分，对合格整盘求和后再相除（先合计后比值，不是逐盘平均）。

`/proc/diskstats` 列（1-based）：1 major、2 minor、3 device、4 reads completed、5 merged reads、6 sectors read、7 ms read、8 writes completed、9 merged writes、10 sectors written、11 ms write、12 I/O in progress、13 ms doing I/O、14 weighted ms。

| 指标名 | 单位 | 公式 | OK 条件 | NO_DATA 条件 | ERROR 条件 |
|---|---|---|---|---|---|
| `host.disk.read_wait_ms_per_op` | ms/op | ΔΣ(第7列 ms read) / ΔΣ(第4列 reads completed) | 有合格整盘且 Δ读次数 > 0，计数器不回退 | 无合格整盘（0 个读完成）、Δ次数=0 或任一累计计数回退（磁盘热插拔/重排） | 读 `/proc/diskstats` 或其它 `/proc` 必需文件失败 → 由 HostCollector 抛错，调用方生成整族 ERROR |
| `host.disk.write_wait_ms_per_op` | ms/op | ΔΣ(第11列 ms write) / ΔΣ(第8列 writes completed) | 同上，Δ写次数 > 0 | 同上（写） | 同上 |

- 语义：“每次完成的读/写 I/O 平均花费的毫秒数”（包含排队与服务时间，由内核字段直接给出），**不是**利用率/占用率，不做 0–100 裁剪。
- 为什么不用第13列：第13列 `ms doing I/O` 是 I/O 在设备上实际花费的时间，不含排队；D2 的“等待”选第7/11列（含排队）。两者不是同一口径，本平台没有把它命名为“占用率”。
- 实机（2026-12-18 测试机 EXAMDB宿主 Kylin）：`/proc/diskstats` 有整盘 `sda`，字段 4/7/8/11 可读；端到端真实采样值见 evidence/W1。

## 2. 数据库内存/缓冲池（family `db.memory`，6 项）

SQL（每条由 `DbCollector.collectMemory` 用 JDBC 在目标 EXAMDB 执行，不依赖 Agent 本地文件；需 SYSDBA 或可读 `V$`）：

```sql
SELECT NAME, N_TOTAL_PAGES, PAGE_SIZE, FREE, N_LOGIC_READS, N_PHY_READS64 FROM V$BUFFERPOOL;
SELECT TOTAL_SIZE, DATA_SIZE FROM V$MEM_POOL;
```

**实机观察（EXAMDB 5238，2026-12-18 约 21:2x）**：`V$BUFFERPOOL` 返回 28 行、`NAME` 只有 5 类（KEEP 512 页、RECYCLE 3200 页、FAST 3000 页、NORMAL 19 行均为 13315 页、ROLL 64 页），`PAGE_SIZE` 均为 16384；同一 NAME 多行共享同一逻辑读计数（NORMAL 19 行均 856217）而物理读列每行略不同。`RAT_HIT` 是 0~1 小数（FAST 0.999997、NORMAL 约 0.9944；KEEP/RECYCLE/ROLL 为 NULL）。`V$MEM_POOL` 56 行，合计 TOTAL_SIZE≈827MB、RESERVED_SIZE≈200MB、DATA_SIZE≈197MB（各池（如前 `SHARE POOL 000` 500MB/111MB）明细）。

由于同一 `NAME` 的多行共享页数/逻辑读，**逐行 SUM 会重复计数**（会把 208MB 的 NORMAL 算成 19 倍）。因此口径按 NAME 去重（每条 SQL 只读一次，Java 中聚合；不同实机若每 NAME 仅一行同样适用）：

| 指标名 | 中文 | 单位 | 公式（定义在 NAME 去重结果上） | NO_DATA 条件 |
|---|---|---|---|---|
| `db.memory.buffer_pool_mb` | 缓冲池总大小 | MB | 对每个 NAME 取 `MAX(N_TOTAL_PAGES)`，Σ(该值×对应 PAGE_SIZE)/1048576；实机 = (512+3200+3000+13315+64)×16384/1048576 = 313 MB | `V$BUFFERPOOL` 无有效行（页数或页大小≤0） |
| `db.memory.buffer_pool_free_mb` | 缓冲池空闲页容量 | MB | 同 GROUP BY NAME，Σ(MIN(FREE,N_TOTAL_PAGES)×PAGE_SIZE)/1048576；实机 ≈ 268.8 MB | 同上 |
| `db.memory.buffer_pool_hit_percent` | 缓冲池命中率 | % | 对每个 NAME 取最大逻辑读及该行物理读，只计逻辑读>0 的池：`100×(1−Σ物理读/Σ逻辑读)`，结果裁剪到 [0,100]；实机 (FAST 1180133/27, NORMAL 856251/≈4800) ≈ 99.74% | 无任何 NAME 的逻辑读>0（如首次启动全为 0/NULL）或 `V$BUFFERPOOL` 无有效行 |
| `db.memory.pool_used_mb` | 内存池数据区已用 | MB | Σ `V$MEM_POOL.DATA_SIZE`/1048576（注意：是视图定义的 data size，不是 OS RSS/物理常驻内存） | 无有效行 |
| `db.memory.pool_total_mb` | 内存池总大小 | MB | Σ `V$MEM_POOL.TOTAL_SIZE`/1048576；实机约 827 MB（随负载动态伸缩） | 无有效行或合计≤0 |
| `db.memory.pool_used_percent` | 内存池数据区占用率 | % | `100×pool_used_mb/pool_total_mb`，裁剪 [0,100]；实机 ≈ 23.8% | 同上 |

- 已知限制：`V$BUFFERPOOL` 的物理读列含 `N_PHY_READS` 与 `N_PHY_READS64`；本实现读 `N_PHY_READS64`（实机与 N_PHY_READS 一致，64 位避免溢出）。`RAT_HIT` 未直接平均（各行 NULL/权重不同），命中率由逻辑读/物理读汇总计算并在文档公开。

## 3. 数据库重做日志（family `db.redo`，4 项）

```sql
SELECT TOTAL_SPACE, FREE_SPACE FROM V$RLOG;   -- 字节；实机 1 行
```

实机验证：`TOTAL_SPACE=805294080`（768MB，与 `V$RLOGFILE` 单组 3 个 268435456 字节文件一致），在 EXAMDB 执行 2×2000 行临时表插入+COMMIT 后 `TOTAL_SPACE` 不变、`FREE_SPACE` 由 804855808 降至 803590144（减少约 1.2MB），随后已用空间随检查点回收。因此用 TOTAL_SPACE 为总空间、FREE_SPACE 为当前可用，差值作为已用。

| 指标名 | 中文 | 单位 | 公式 | NO_DATA 条件 |
|---|---|---|---|---|
| `db.redo.total_mb` | 重做日志总空间 | MB | `TOTAL_SPACE`/1048576 | 无行或 `TOTAL_SPACE<=0` → 整族 NO_DATA |
| `db.redo.used_mb` | 重做日志已用空间 | MB | `(TOTAL_SPACE − 钳制到[0,TOTAL_SPACE]的 FREE_SPACE)`/1048576 | 同上 |
| `db.redo.free_mb` | 重做日志可用空间 | MB | `钳制到[0,TOTAL_SPACE]的 FREE_SPACE`/1048576 | 同上 |
| `db.redo.usage_percent` | 重做日志使用率 | % | `100×used_mb/total_mb` | 同上 |

- **不提供“切换次数”指标**：实机 `V$SYSSTAT` 无 redo log switch 计数（`NEXT_SEQ` 在写入时即增长，不是日志切换次数）；按计划“切换次数**或**日志使用率”，W1 采用日志使用率口径。需要切换次数留待有可靠来源的后续阶段。

## 4. 数据库事务/锁（family `db.trx`，2 项）

```sql
SELECT COUNT(*) CNT FROM V$TRX WHERE STATUS='ACTIVE';
SELECT STAT_VAL FROM V$SYSSTAT WHERE NAME='transaction deadlock count';
```

| 指标名 | 中文 | 单位 | 公式 | NO_DATA 条件 |
|---|---|---|---|---|
| `db.trx.active_count` | 活跃事务数 | count | `V$TRX` 中 `STATUS='ACTIVE'` 的行数（实机空闲时 1 行：当前 disql 会话的只读事务） | 查询无返回行 |
| `db.trx.deadlock_count` | 死锁累计次数 | count | `V$SYSSTAT.STAT_VAL`（`transaction deadlock count`），实例启动以来累计值，非速率；实机 0 | `V$SYSSTAT` 无该行 |

- 等待事务数沿用既有 `db.stat` 族 `db.trx.wait_count`（`SELECT COUNT(*) FROM V$TRXWAIT`），W1 新族**不重复定义**；既有 `db.sessions.*`、`db.locks.total` 也不重复。
- 已检查 `V$SYSSTAT` 中的 `transaction lock waits`、`transaction duration waits` 等存在，但属累计等待计数，计划范围只要求“活跃事务、等待事务、死锁计数等”，故不额外扩展。

## 5. 错误/无数据负例与验证方式

- 正例：EXAMDB 真实采样至少一周期，全部新指标 `OK` 且数值可与上面独立 SQL 复算；W1 E2E 证据放 `evidence/W1/`。
- 负例（Agent 单元/实机）：断连/错误口令/端口不可达 → `db.memory`/`db.redo`/`db.trx` 各指标 `ERROR`（value=null）且其它族仍可采；权限不足（无 `V$` 可见性）→ 该族 ERROR；视图为空则可测的 NO_DATA 分支不写 0。
- `HostCollectorTest.diskWaitWithoutCompletedIoIsNoDataNotNullZero` 覆盖 ΔI/O 次数=0 → NO_DATA、`value=null`；原 `collectsAllHostMetricsWithDeltas` 断言 14 项全 OK 并校验 ms/op 值。
- 频率：`gather_db_memory_freq`/`gather_db_redo_freq`/`gather_db_trx_freq` 修改后下一周期生效、0 关闭（W1.4 E2E 验证，证据放 evidence/W1）。

## 6. 与 W0-B / 官方 DEM 的关系

- W0-B 32 项指标名、单位、语义、频率键全部保留；本次仅新增 14 项并把 `Metrics.DB_FAMILIES` 扩为 7 个族（`db.info/db.stat/db.tablespace/db.arch/db.memory/db.redo/db.trx`），主机 `host.stat` 12→14 项；`GET /api/agent/config` 与 `COLLECT_CONFIG` 走同一机制。
- 数据库级 CPU/内存/IO/QPS(IN PL/SQL)、健康度分数等仍属 W2（D3/D4 未定义项）不在此批实现；页面继续显示 `—` 并登记。
