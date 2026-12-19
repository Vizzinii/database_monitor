# W2.7 深度监控指标与结构化快照规格

- 日期：2026-12-19（Asia/Shanghai）
- 依据：W1–W4 计划 §2.8；DM8 EXAMDB（127.0.0.1:5238，SYSDBA）2026-12-19 实机视图查询
- 原则：每个字段标明来源视图与 SQL；没有官方/实机口径依据的（数据库级 CPU/内存/IO/QPS(IN PL/SQL)/健康度分数）**不做数值指标、不编算法**，页面显示 `—`，差异登记在已知问题/对照清单。

## 1. 进程指标（W2.4，targetType=PROCESS，family=`process.stat`）

| 指标 | 中文 | 单位 | 公式 / 来源 | NO_DATA / ERROR |
|---|---|---|---|---|
| `process.exists` | 受管进程是否存在 | bool | 匹配成功=1，不匹配=0（OK，真实“不存在”） | /proc 读取异常 → 整族 ERROR；不写成 exists=0 |
| `process.cpu.usage_percent` | 进程 CPU 使用率 | % | (Δ(utime+stime) ticks / Δt 秒 / CLK_TCK=100) × 100；首次/间隔过短/计数回退 → NO_DATA | 首次无基线 NO_DATA；pid 复用计数回退 NO_DATA |
| `process.memory.usage_percent` | 进程内存占用率 | % | RSS 页数×4096 / 主机 MemTotal(KB) × 100（RSS/主机内存，不是 cgroup 限制占比） | MemTotal 不可用 NO_DATA |
| `process.threads` | 线程数 | count | /proc/<pid>/stat 字段 20（threads） | — |
| `process.uptime_seconds` | 运行时长 | s | /proc/uptime - starttime/CLK_TCK（starttime 为 /proc/<pid>/stat 字段 22） | 无法读 /proc/uptime NO_DATA |

匹配规则：`NAME` = /proc/<pid>/comm 精确相等；`COMMAND` = cmdline（NUL 换成空格）包含 matchValue；`PID` = 精确 pid；`argsFilter` 非空时要求 cmdline 也包含该子串。**多个匹配选 starttime 最小（启动最早），相同取 PID 最小**。受管进程定义存 `PROCESS`（V012），主机授权/主机资源组授权自动覆盖其进程（`PermissionService.visibleProcessIds`）。

## 2. 数据库深度结构化快照（W2.7，DB_DEEP_SNAPSHOT，V013）

Agent `AgentDeepCollector` 每 `deep.collect.interval.ms`（默认 60000ms）对每个启用的 DB 采集 6 类；每类独立 try/catch，失败只让该 KIND 记 ERROR。上报端点 `POST /agent/deep-snapshots`（Agent 密钥鉴权，校验 dbInstanceId 属于本 Agent 主机）。表存 `DATA_JSON`（行数组）与 `STATUS`/`ROW_COUNT`/`ERROR_TEXT`；查询 API 在服务端，页面不拼多条 `/samples`。

| KIND | 实机视图（EXAMDB 2026-12-19） | SQL 摘要 / 列上限 | 无数据语义 |
|---|---|---|---|
| SQL_STAT | `V$SQL_STAT` | `SELECT SQL_ID, SQL_TXT, EXEC_TIME, PARSE_CNT, EXEC_CPU, LOGIC_READ_CNT, PHY_READ_CNT, START_TIME, END_TIME ... ORDER BY EXEC_TIME DESC`，ROWNUM ≤ 50 | 实机当时仅看到短时窗口内 1 行（以实际查询为准）；空数组=查询成功无记录 |
| SQL_DETAIL | `V$LONG_EXEC_SQLS` | `SESS_ID, SQL_ID, SQL_TEXT, EXEC_TIME, N_RUNS, FINISH_TIME ... ORDER BY EXEC_TIME DESC` ROWNUM ≤ 50 | 无长时 SQL → 空 OK |
| INI | `V$DM_INI` | `PARA_NAME, PARA_VALUE, DEFAULT_VALUE, DESCRIPTION` ROWNUM ≤ 1000（实机 857 个参数） | 空视图 → 空 OK |
| INSTANCE_LOG | `V$INSTANCE_LOG_HISTORY` | `SEQNO, LOG_TIME, LEVEL$, THREAD_NAME, TXT` 按 SEQNO DESC ≤ 200（实机 10000 行） | 空 OK |
| BACKUP | `V$BACKUP_HISTORY` | `BACKUP_NAME, PATH, START_TIME, END_TIME, TYPE, STATUS, ERROR` 按 START_TIME DESC ≤ 100（实机 0 行） | 0 行 = 查询成功的真实空结果，不写 0 假数据 |
| JOB | `V$JOBS_RUNNING` 当前运行作业 | `JOBID, SID, FAILURES, LAST_DATE, THIS_DATE, INSTANCE` ≤ 100；DM8 无 DBA_JOBS/USER_JOBS/V$SCHEDULER_JOBS，本机确认 **仅运行时视图可用** | 0 行 = 当前无运行作业；历史作业状态未定义（不编造） |

- 字符串截断：SQL/日志 2000 字符、INI 1000 字符；JSON DATA_JSON 最大 4MB；每批 ≤60 条快照。保留期 `snapshot_retention_days`（默认 30 天），W2Scheduler 每 5min 以租约 `snapshot_retention` 小批量删除（每次 ≤500 行 × 20 批）。
- 未做/不承诺：数据库级 CPU%、内存%、磁盘读/写、网络读/写、QPS(IN PL/SQL)、健康度分数。DM8 没有单实例级可直接读的“数据库 CPU%”视图，使用 OS 级数字冒充数据库级会误导，保持 `—` 并登记已知问题。
- 主机的 OS 日志/核心转储/进程数：本阶段未纳入（范围由实测取值决定，未做不在页面承诺）。

## 3. 权限

- DB 深度快照读取要求 `db.view` + DB 对象范围（`PermissionService.require("db.view","DB",id)`）。
- 进程列表/详情要求 `host.view`；对象范围由主机授权/资源组授权解析（含直接 PROCESS 授权）。
- 深度快照里的 SQL 文本/日志 ERROR 字段按 React 文本节点渲染（自动转义），不使用 innerHTML。
