# W0-B 指标字典（阶段一实测版）

- 日期：2026-12-17
- 适用范围：W0-B 阶段一（数据通道打通）已实现的**主机 12 项 + 数据库 20 项**；指标名与平台 `MetricCatalog`、Agent `Metrics` 枚举一致。
- 口径依据：W0-A 的 `behavior-record.md` §3/§5、`ui-field-checklist.md`、达梦 V8 `V$` 视图实测（EXAMDB 5238，2026-12-17）。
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

- 说明：达梦 `V$SYSSTAT` 列名为 `STAT_VAL`（不是 VALUE）；`V$SESSIONS` 仅显示当前登录用户可见的会话（`SYSDBA` 可看全部）；因此 W0-B 用 `SYSDBA` 口径与 W0-A 页面“会话 6 / TPS 3 / QPS 2”同源。实测 2026-12-17 21:07：会话 total=2 / active=2、locks=11、trx.wait=0、tps=0.25、qps=0.18（空闲环境）；`db.tps/qps` 首次为 NO_DATA，下一周期起为 OK。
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
