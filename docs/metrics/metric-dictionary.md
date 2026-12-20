# W0-B 指标字典（阶段一实测版）

- 日期：2026-12-17
- 适用范围：W0-B 阶段一（数据通道打通）已实现的**主机 12 项 + 数据库 20 项**；指标名与平台 `MetricCatalog`、Agent `Metrics` 枚举一致。
- 口径依据：W0-A 的 `behavior-record.md` §3/§5、`ui-field-checklist.md`、DM8 `V$` 视图实测（EXAMDB 5238，2026-12-17）。
- 通用约定：
  - 样本 `status` ∈ `OK` / `ERROR` / `NO_DATA`；**ERROR 与 NO_DATA 的 `value` 必须为 null，绝不写 0**；ERROR 必带 `error` 文本。
  - `OK` 数值指标有 `value`（DOUBLE）；文本型指标（mode/version/archive.mode）有 `valueText`、`value=null`；`open`/`archive.enabled` 同时给数值 0/1 与文本。
  - 时间：`collectedAt` 为一次采样快照时刻（主机/数据库各指标族共用同一批次 `collectedAt`），`receivedAt` 由平台在入库时打点；平台时间窗 180s。
  - 单位：`%` 为 0–100；`kbit/s` = 字节差×8/1000/秒；`KB/s` = 512 字节扇区×512/1024/秒；load 为 `count`；时长 `s`；容量 `MB`。
  - 频率键（`COLLECT_CONFIG`）：主机 `gather_mf_stat_freq`（默认 60s）；数据库 `gather_db_info_freq` 60、`gather_db_stat_freq` 60、`gather_db_tablespace_freq` 600、`gather_db_arch_freq` 60；0 表示关闭（Agent 不采集该族）。

## 1. 主机指标（family `host.stat`，resourceType `HOST`，12 项）

来源：`/proc` 与 `FileStore("/")`，采样窗口默认 1000ms（两次快照差分），CPU/内存/磁盘/load 取自第二次快照。

| 指标名 | 中文/含义 | 单位 | 来源与口径 | 错误语义 | 无数据（NO_DATA）语义 | W0-A 对照 |
|---|---|---|---|---|---|---|
| `host.cpu.usage_percent` | CPU 使用率 | % | `/proc/stat` 首行 `cpu`：`busy = 1 - Δ(idle+iowait)/Δtotal`，其中 total=user+nice+system+idle+iowait+irq+softirq+steal（前 8 列） | 读 `/proc/stat` 失败/缺 cpu 行 → 整族 ERROR | Δtotal ≤ 0（计数器无变化）→ NO_DATA | 主机列表“CPU使用率” |
| `host.memory.usage_percent` | 内存使用率 | % | `/proc/meminfo`：`(MemTotal - MemAvailable)/MemTotal×100`；无 MemAvailable 时用 MemFree+Buffers+Cached | 读取失败 → ERROR | MemTotal ≤ 0 → NO_DATA | “内存使用率” |
| `host.swap.usage_percent` | 交换区使用率 | % | `/proc/meminfo`：`(SwapTotal - SwapFree)/SwapTotal×100` | 读取失败 → ERROR | SwapTotal = 0 → NO_DATA | “交换区使用率” |
| `host.disk.usage_percent` | 根文件系统使用率 | % | `FileStore("/")`：`(total - usable)/total×100`（rootFs 可配，默认 `/`） | IOException → ERROR | total ≤ 0 → NO_DATA | “文件系统使用率” |
| `host.load.1m` | 1 分钟平均负载 | count | `/proc/loadavg` 第 1 列 | 读取/格式错误 → 整族 ERROR | — | “负载/负载分析” |
| `host.load.5m` | 5 分钟平均负载 | count | `/proc/loadavg` 第 2 列 | 同上 | — | 同上 |
| `host.load.15m` | 15 分钟平均负载 | count | `/proc/loadavg` 第 3 列 | 同上 | — | 同上 |
| `host.net.rx_kbps` | 网络接收速率 | kbit/s | `/proc/net/dev` 所有非 `lo` 接口 `rx bytes` 合计，按采样区间差分：`Δbytes×8/1000/Δsec` | 读取失败 → 整族 ERROR | Δsec ≤ 0.05s → NO_DATA | “网络读” |
| `host.net.tx_kbps` | 网络发送速率 | kbit/s | `/proc/net/dev` 非 `lo` 接口 `tx bytes` 合计差分 | 同上 | 同上 | “网络写” |
| `host.disk.read_kbps` | 磁盘读速率 | KB/s | `/proc/diskstats` 整盘（`sd*`/`vd*`/`xdv*`/`hd*`/`nvme*n*`/`mmcblk*`，排除分区、loop、ram）`sectors read`（第 6 列）合计差分：`Δsectors×512/1024/Δsec` | 读取失败 → 整族 ERROR | Δsec ≤ 0.05s → NO_DATA | “磁盘读” |
| `host.disk.write_kbps` | 磁盘写速率 | KB/s | 同上，`sectors written`（第 10 列） | 同上 | 同上 | “磁盘写” |
| `host.uptime_seconds` | 主机运行时长 | s | `/proc/uptime` 第 1 列 | 读取/格式错误 → 整族 ERROR | — | “运行时长” |

- 主机信息（hostname/os/os_version/arch/cpu_cores/memTotalMb/diskTotalMb/ipList）来自 Agent 注册/重注册消息，落 `AGENT_NODE/HOST`，不算指标样本。
- 已知限制：CPU/内存/交换区/文件系统/磁盘/网络/load 为 W0-B 最小集（W0-A 页面“磁盘读写等待”等未采项阶段二不显示假数据）；`diskstats` 读取需要内核 ≥2.6，本机 Kylin 4.19 实测正常。

## 2. 数据库信息（family `db.info`，resourceType `DB`，5 项）

连接：JDBC `jdbc:dm://<host>:<port>[?connectParams]`，W0-B EXAMDB 用 `SYSDBA`（与 W0-A 添加方式同账号；需 `V$`/`DBA_*` 视图可见）。任何连接失败（错误口令、端口不可达、实例名错）→ 该族全部指标 ERROR（value=null + 错误文本，如 `DMException: 用户名或密码错误`、`Communication error | ConnectException: Connection refused`）。

| 指标名 | 含义 | 单位 | SQL / 来源 | 错误语义 | NO_DATA 语义 |
|---|---|---|---|---|---|
| `db.instance.open` | 实例是否 OPEN | bool（+valueText=STATUS$） | `SELECT INSTANCE_NAME, STATUS$, MODE$, SVR_VERSION, START_TIME FROM V$INSTANCE`；`STATUS$='OPEN'`→1 否则 0；`valueText=STATUS$` | 连接/查询失败 → ERROR | 查询无返回行 → ERROR（`V$INSTANCE 无返回行`） |
| `db.instance.mode` | 实例模式 | 文本 | 同上 `MODE$` → `valueText` | 同上 | 同上（值为文本，null 数值不算 NO_DATA） |
| `db.instance.version` | 数据库版本 | 文本 | 同上 `SVR_VERSION` → `valueText`（同时平台写入 `DB_INSTANCE.version`） | 同上 | 同上 |
| `db.uptime_seconds` | 实例运行时长 | s | 同上 `START_TIME` → `now - START_TIME` | 同上 | `START_TIME` 为空 → NO_DATA |
| `db.license.days_remaining` | 许可证到期剩余天数 | day | `SELECT EXPIRED_DATE FROM V$LICENSE` → `EXPIRED_DATE - today`（LocalDate） | 查询失败 → ERROR | `EXPIRED_DATE` 为空 → NO_DATA |

实测（2026-12-17）：`db.instance.open=1`（valueText OPEN）、`mode=NORMAL`、`version=DM Database Server x64 V8`、`uptime≈178589s`、`license.days_remaining=12`。

## 3. 数据库状态/会话/吞吐（family `db.stat`，6 项）

| 指标名 | 含义 | 单位 | SQL / 来源 | 错误语义 | NO_DATA 语义 |
|---|---|---|---|---|---|
| `db.sessions.total` | 会话总数 | count | `SELECT STATE, COUNT(*) CNT FROM V$SESSIONS GROUP BY STATE` 求和 | 连接/查询失败 → 整族 ERROR | — |
| `db.sessions.active` | 活跃会话数 | count | 同上，`STATE='ACTIVE'` 计数 | 同上 | — |
| `db.locks.total` | 锁总数 | count | `SELECT COUNT(*) FROM V$LOCK` | 同上 | — |
| `db.trx.wait_count` | 等待事务数（阻塞/等待） | count | `SELECT COUNT(*) FROM V$TRXWAIT` | 同上 | — |
| `db.tps` | 每秒事务数 | /s | `SELECT NAME, STAT_VAL FROM V$SYSSTAT WHERE NAME IN ('select statements','transaction commit count','transaction rollback count')`；`((Δcommit + Δrollback) / Δsec)` | 同上 → ERROR | **首次采集无基线**、两次采集间隔 <100ms、或任一计数器回退（实例重启）→ NO_DATA，附原因到 `error` |
| `db.qps` | 每秒查询数 | /s | 同上，`Δselect statements / Δsec` | 同上 → ERROR | 同上 |

- 说明：DM8 `V$SYSSTAT` 列名为 `STAT_VAL`（不是 VALUE）；`V$SESSIONS` 仅显示当前登录用户可见的会话（`SYSDBA` 可看全部）；因此 W0-B 用 `SYSDBA` 口径与 W0-A 页面“会话 6 / TPS 3 / QPS 2”同源。实测 2026-12-17 21:07：会话 total=2 / active=2、locks=11、trx.wait=0、tps=0.25、qps=0.18（空闲环境）；`db.tps/qps` 首次为 NO_DATA，下一周期起为 OK。
- 速率单位为以两次采集为窗口的瞬时值，不是 5m/1h 汇总（多级汇总 W1）。

## 4. 表空间（family `db.tablespace`，6 项）

SQL：
```sql
SELECT NAME, TYPE$ FROM V$TABLESPACE;                                            -- 排除 TYPE$=2（TEMP）
SELECT TABLESPACE_NAME, SUM(BYTES)/1024/1024 MB FROM DBA_DATA_FILES GROUP BY TABLESPACE_NAME;
SELECT TABLESPACE_NAME, SUM(BYTES)/1024/1024 MB FROM DBA_FREE_SPACE GROUP BY TABLESPACE_NAME;
```
对每个非 TEMP 且有数据文件的表空间：`used = total - free`；`pct = clamp(used/total×100, 0, 100)`。
整体：`usage_percent = Σused/Σtotal×100`；`max_usage_percent = max(pct)`；`total_mb/used_mb/free_mb` 求和；`count` 表空间数；`valueText` 为逐表空间 `NAME xx%` 摘要（≤480 字）。

| 指标名 | 含义 | 单位 | 错误语义 | NO_DATA 语义 |
|---|---|---|---|---|
| `db.tablespace.usage_percent` | 表空间总体使用率 | % | 连接/查询失败 → 整族 ERROR | 无非临时表空间可用数据 → 整族 NO_DATA |
| `db.tablespace.max_usage_percent` | 单表空间最高使用率 | % | 同上 | 同上 |
| `db.tablespace.total_mb` | 非临时表空间总容量 | MB | 同上 | 同上 |
| `db.tablespace.used_mb` | 已用容量 | MB | 同上 | 同上 |
| `db.tablespace.free_mb` | 空闲容量 | MB | 同上 | 同上 |
| `db.tablespace.count` | 表空间数（非 TEMP） | count | 同上 | 同上 |

实测：SYSTEM/ROLL/MAIN/EXDATA/EXIDX 5 个，total 704 MB、used 249.5 MB、free 454.5 MB、overall 35.44%、max 85.55%（SYSTEM）。

## 5. 归档（family `db.arch`，3 项）

| 指标名 | 含义 | 单位 | SQL / 来源 | 错误语义 | NO_DATA 语义 |
|---|---|---|---|---|---|
| `db.archive.mode` | 归档模式 | 文本 | `SELECT ARCH_MODE FROM V$DATABASE` → `valueText`（EXAMDB 实测 `N`） | 连接/查询失败 → 整族 ERROR | 无返回行 → ERROR |
| `db.archive.enabled` | 是否开启归档 | bool | `ARCH_MODE='Y'`→1 否则 0 | 同上 | — |
| `db.archived_log.count` | 归档日志记录数 | count | `SELECT COUNT(*) FROM V$ARCHIVED_LOG` | 同上 | — |

实测 EXAMDB 为 `N`（未开归档），`archived_log.count=0` 为真实计数（OK，非假 0）；不把“未开归档”误记为采集失败。

## 6. 数据库级未采指标（阶段二页面不放假数据）

W0-A 页面列头中的 数据库级 `CPU使用率 / 内存使用率 / 磁盘读 / 磁盘写 / 网络读 / 网络写 / QPS(IN PL/SQL) / 运行时长（已由 db.uptime_seconds 提供） / 健康度 / 告警数` 等，W0-B 阶段一**未采集**（数据库级 CPU/IO 类需 `V$SYSTEM_EVENT`/OS 级换算，超出 W0-B 最小集）；阶段二列表/详情按“已采指标展示，未采项不显示或显示 `--`，不显示假 0/假正常”的原则实现，差异登记在核对记录并转入 W1。`PROCESS`（进程监控）W0-B 不做；多级汇总（5m/1h/12h）W1。

## 7. 指标 ↔ 采集频率键

| family | 频率键 | 默认秒 | 说明 |
|---|---|---|---|
| host.stat | `gather_mf_stat_freq` | 60 | 主机 12 项一起采集 |
| db.info | `gather_db_info_freq` | 60 | `V$INSTANCE`/`V$LICENSE` |
| db.stat | `gather_db_stat_freq` | 60 | `V$SESSIONS/V$LOCK/V$TRXWAIT/V$SYSSTAT` |
| db.tablespace | `gather_db_tablespace_freq` | 600 | `V$TABLESPACE/DBA_DATA_FILES/DBA_FREE_SPACE` |
| db.arch | `gather_db_arch_freq` | 60 | `V$DATABASE/V$ARCHIVED_LOG` |

频率改值（`PUT /api/collect-config`）立即 `configVersion+1`；Agent 在下一次 heartbeat/report 响应看到版本变化后拉取、按新频率调度（实测 60→30s：`db.stat` 相邻样本间隔从 60.49s 变为稳定的 30.16–30.25s；未改的 `db.arch` 保持 60.3–60.4s；配置生效延迟 14.65s，落在 1 个心跳周期内）。

## 8. W1.4 第一批新增指标（2026-12-18，14 项）

> 完整依据、SQL、实机实测值与 NO_DATA/ERROR 负例见 [w1-metric-spec.md](w1-metric-spec.md)。原有 32 项的指标名/单位/语义不变；W1 总数为 **46 项（主机 14 + 数据库 32）**，`MetricCatalog`/Agent `Metrics` 同步登记，可用于告警规则并按 `METRIC_ROLLUP` 自动汇总。

### 8.1 主机 `host.stat` 新增 2 项（12 → 14）

| 指标名 | 中文 | 单位 | 口径 | 无数据 |
|---|---|---|---|---|
| `host.disk.read_wait_ms_per_op` | 磁盘平均读等待 | ms/op | `/proc/diskstats` 整盘：Δ第7列(ms read)/Δ第4列(reads completed)，含排队与服务时间，不是利用率 | 无读完成（Δ次数=0）/计数器回退 → NO_DATA |
| `host.disk.write_wait_ms_per_op` | 磁盘平均写等待 | ms/op | 同上：Δ第11列(ms write)/Δ第8列(writes completed) | 同上（写） |

### 8.2 数据库新增 3 族 12 项

| 指标名 | 中文 | 单位 | 口径（EXAMDB 5238 实测） |
|---|---|---|---|
| `db.memory.buffer_pool_mb` | 缓冲池总大小 | MB | `V$BUFFERPOOL` 按 NAME 去重后 Σ(MAX(N_TOTAL_PAGES)×PAGE_SIZE)/1048576（实机 313 MB） |
| `db.memory.buffer_pool_free_mb` | 缓冲池空闲页容量 | MB | 同去重口径 Σ(FREE×PAGE_SIZE)/1048576（实机约 268.8 MB） |
| `db.memory.buffer_pool_hit_percent` | 缓冲池命中率 | % | 100×(1−ΣN_PHY_READS64/ΣN_LOGIC_READS)，仅逻辑读>0 的 NAME，裁剪 [0,100]（实机约 99.74%） |
| `db.memory.pool_used_mb` | 内存池数据区已用 | MB | Σ`V$MEM_POOL.DATA_SIZE`/1048576（不是 OS RSS；实机约 197 MB） |
| `db.memory.pool_total_mb` | 内存池总大小 | MB | Σ`V$MEM_POOL.TOTAL_SIZE`/1048576（实机约 827 MB） |
| `db.memory.pool_used_percent` | 内存池数据区占用率 | % | 100×pool_used_mb/pool_total_mb（实机约 23.8%） |
| `db.redo.total_mb` | 重做日志总空间 | MB | `V$RLOG.TOTAL_SPACE`/1048576（实机 768 MB） |
| `db.redo.used_mb` | 重做日志已用空间 | MB | (TOTAL_SPACE−FREE_SPACE)/1048576（FREE_SPACE 钳制[0,total]；实测写入后可用减少） |
| `db.redo.free_mb` | 重做日志可用空间 | MB | FREE_SPACE 钳制[0,total]/1048576 |
| `db.redo.usage_percent` | 重做日志使用率 | % | 100×used_mb/total_mb |
| `db.trx.active_count` | 活跃事务数 | count | `SELECT COUNT(*) FROM V$TRX WHERE STATUS='ACTIVE'`（实机空闲 1） |
| `db.trx.deadlock_count` | 死锁累计次数 | count | `V$SYSSTAT` NAME=`transaction deadlock count` 的 STAT_VAL（实例启动以来累计，不是速率） |

- 未新增“redo 切换次数”：实机 `V$SYSSTAT` 无该计数（NEXT_SEQ 不是切换次数），按计划“切换次数或使用率”采用使用率口径。
- 未新增等待事务指标：沿用既有 `db.trx.wait_count`（V$TRXWAIT），避免重复口径。
- 新增频率键：`gather_db_memory_freq`、`gather_db_redo_freq`、`gather_db_trx_freq`，默认 60s、0 关闭；主机磁盘等待随 `gather_mf_stat_freq`。
- ERROR/NO_DATA 语义：连接失败/权限错误/视图不存在→整族 ERROR（value=null）；视图无行、分母为 0、无逻辑读、无 I/O 完成→对应指标 NO_DATA（value=null，不写 0）。单族失败不影响其他族。

## 9. W2.4 新增：进程指标（family `process.stat`，targetType=PROCESS）

口径详见 [w2-deep-metric-spec.md](w2-deep-metric-spec.md) §1。Linux Agent 只读 `/proc`；受管进程定义 `PROCESS` 归属 HOST，主机授权自动覆盖其进程。

| 指标 | 中文 | 单位 | 口径 |
|---|---|---|---|
| `process.exists` | 受管进程是否存在 | bool | 匹配成功=1；不匹配=0（OK，真实不存在） |
| `process.cpu.usage_percent` | 进程 CPU 使用率 | % | 100 × Δ(utime+stime)/CLK_TCK / Δt秒；首次/间隔过短/计数回退 → NO_DATA |
| `process.memory.usage_percent` | 进程内存占用率 | % | RSS 页数×4096 / 主机 MemTotal ×100 |
| `process.threads` | 进程线程数 | count | /proc/<pid>/stat threads |
| `process.uptime_seconds` | 进程运行时长 | s | /proc/uptime − starttime/CLK_TCK |

- 匹配：NAME（comm 精确）/ COMMAND（cmdline 子串）/ PID；argsFilter 可选；多个匹配选启动最早（starttime 最小，同值取 PID 最小）。
- 进程不存在：exists=0(OK)，其余指标 NO_DATA（value=null），不是 ERROR、不是 0。`/proc` 读取异常或主机失联：整族 ERROR / 状态 UNKNOWN。
- 该族频率由 `PROCESS.COLLECT_FREQ`（5–3600 秒）控制；进程定义写入后 `CONFIG_VERSION` 递增，Agent 重新拉取配置。
- 仅监控，不提供进程启停；历史趋势走 `/api/metrics/query?resourceType=PROCESS`（W2 已扩展汇总查询支持 PROCESS）。

## 10. W4.4 Windows Agent 口径（同一指标名/单位/状态语义，不按 OS 分叉业务）

> 本节仅补充 **Windows 数据来源**，不改任何既有指标名、单位、OK/ERROR/NO_DATA 语义。平台 `MetricCatalog` 与查询/告警/汇总不分 OS。
> 实现：`WindowsHostCollector`、`WindowsProcessCollector`（OSHI core 6.9.3，MIT）与 `HostFacts` Windows 分支；Linux 继续 `HostCollector`、`ProcessCollector`（`/proc`）不变。
> 真实 Windows 11 主机实测见 `docs/acceptance/W4-Windows实测记录.md`；选型/许可/SBOM 见 `docs/adr/ADR-008-windows-os-adapter.md`。

### 10.1 主机 `host.stat`（14 项，指标名/单位/顺序不变）

| 指标 | Windows 数据来源（OSHI 6.9.3） | 口径 / 差异 |
|---|---|---|
| `host.cpu.usage_percent` | `CentralProcessor.getSystemCpuLoadTicks()` 采样窗前/后两次；`getSystemCpuLoadBetweenTicks(before, after) × 100` | 同义：1 − idle/total（OSHI 把 idle 计入空闲；Windows 无 iowait 列）。`ticks` 无变化/不可用 → NO_DATA。范围 0–100。 |
| `host.memory.usage_percent` | `GlobalMemory.getTotal()`、`getAvailable()`：`(total − available)/total × 100` | 与 Linux `(MemTotal−MemAvailable)/MemTotal` 同义；`total≤0` → NO_DATA。 |
| `host.swap.usage_percent` | `VirtualMemory.getSwapTotal()`、`getSwapUsed()`：`swapUsed/swapTotal × 100` | Windows 为**页面文件**（PF）口径；`swapTotal≤0`（未配置页面文件）→ NO_DATA。 |
| `host.disk.usage_percent` | Agent 系统盘根（`HostFacts.diskRoot()` = `SystemDrive`，默认 `C:\`）的 `FileStore`：`(total−usable)/total × 100` | 与 `HostFacts.diskTotalMb()` 同口径；`total≤0` → NO_DATA；读失败 → ERROR。 |
| `host.load.1m` / `host.load.5m` / `host.load.15m` | **不可得** | Windows 无 POSIX load average → 三条均 `NO_DATA`（value=null，error 写明原因），**不写 0**。 |
| `host.net.rx_kbps` / `host.net.tx_kbps` | `NetworkIF.getBytesRecv()/getBytesSent()` 采样窗前后差分 ×8/1000/Δsec | kbit/s；OSHI `getNetworkIFs(false)` 含所有接口（不排除 lo 类 0 流量虚拟口，无影响）。Δsec≤0.05s → NO_DATA。 |
| `host.disk.read_kbps` / `host.disk.write_kbps` | `HWDiskStore.getReadBytes()/getWriteBytes()` 采样窗前后差分 /1024/Δsec | KB/s，整盘合计（`getDiskStores()`）。Δsec≤0.05s → NO_DATA。 |
| `host.uptime_seconds` | `OperatingSystem.getSystemUptime()` | s。 |
| `host.disk.read_wait_ms_per_op` / `host.disk.write_wait_ms_per_op` | **不可得** | Windows 没有 `/proc/diskstats` 的 `ms_read/ms_write` 等价计数器（OSHI `TransferTime` 是占用时间、非等待，且无逐操作完成次数）→ 两条 `NO_DATA`（value=null，带原因），**不写 0**。 |

- 采样窗口：`host.sample.window.ms`（默认 1000ms）与 Linux 相同；CPU/网络/磁盘吞吐都按窗口前后差分，`windowMs=0` 或 Δsec≤0.05s → 对应速率 NO_DATA。
- 不可得指标：load×3、disk read/write wait×2 在 Windows 上恒为 NO_DATA（`undefined` → 平台显示 `—`/未知）；**不是 0，也不是 ERROR**。
- 其余 9 项为 OK 真实数值（CPU、内存、swap、disk 使用率、网络 rx/tx、磁盘读写速率、uptime）。
- 平台端不按 OS 分叉：仍按 `MetricCatalog`/`HOST_METRICS` 14 项登记；NO_DATA 的 value=null。

### 10.2 进程 `process.stat`（5 项，指标名/单位不变）

| 指标 | Windows 口径（OSHI `OSProcess`） |
|---|---|
| `process.exists` | 匹配成功=1；不匹配=0（OK，真实不存在）；其余指标在不存在时 NO_DATA。 |
| `process.cpu.usage_percent` | `100 × Δ(userTime+kernelTime 毫秒) / Δt 毫秒`（`OSProcess.getUserTime()/getKernelTime()`）；首次无基线/间隔≤100ms/计数回退 → NO_DATA；基线绑定 PID + `getStartTime()`，匹配进程变化/重启后重新 NO_DATA。多线程可 >100（与 Linux 同语义：单核 100% 折算）。 |
| `process.memory.usage_percent` | `OSProcess.getResidentSetSize()`（RSS 字节）/ `GlobalMemory.getTotal()` × 100。 |
| `process.threads` | `OSProcess.getThreadCount()`。 |
| `process.uptime_seconds` | `OSProcess.getUpTime()` 毫秒 / 1000。 |

- 匹配语义：`NAME` 在 Windows 上**不区分大小写**，`.exe` 后缀可省略（`java` ≡ `java.exe`，`JAVA` ≡ `java`）；`COMMAND` 为完整命令行（`getCommandLine()`）子串，区分大小写；`PID` 为进程 ID；`argsFilter` 仍要求命令行包含该子串。多个匹配取启动最早（`getStartTime()` 最小，同值取 PID 最小）。
- 采集实现：`getProcesses()` 列表按条件筛选（兼容 Windows 非管理员只能看到本用户命令行的情况）；`COMMAND`/`argsFilter` 依赖 OSHI 的批量 WMI 命令行缓存（`oshi.os.windows.commandline.batch=true`，Agent 启动早期设置；否则逐进程 WMI 查询 250 进程约 20s/次，已实测，开启后 ~50ms）。
- 监控频率/`PROCESS.COLLECT_FREQ`、平台授权与查询/汇总方式与 Linux 一致，无 OS 分叉。
