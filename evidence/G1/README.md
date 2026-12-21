# G1 实测证据索引（2026-12-21）

原始采集位置：Kylin 测试机 `/home/demxdev/g1-w8/evidence/`、`/home/demxdev/g1-w8/probe/out/`。
本目录为对应文件的完整副本：**数值/错误原文均未改动**。原始 disql 文本与控制台输出的行尾空白/行尾符在入库前做了规范化（去行尾空白、LF、无 BOM），`12_stop_instance.txt` 同时去除 PowerShell 产生的 BOM/CRLF；测试机原件保留在 `/home/demxdev/g1-w8/`。`SHA256SUMS.txt` 记录的是本目录规范化副本的校验和（与测试机原件在仅含尾空白差异的文本上有字节差异）。复现脚本：`scripts/remote/g1_w8/`。实测报告：`docs/acceptance/W1-W4_8KB页DM8迁移实测_20261221.md`。

| 文件 | 内容 |
|---|---|
| `01_dminit.log` | `dminit ... PAGE_SIZE=8 ...` 初始化日志（含版本/license/成功时间；不含口令） |
| `02_instance_params.txt` | SYSDBA 查询 `V$INSTANCE`、`V$BUFFERPOOL.PAGE_SIZE=8192`、`V$DM_INI`（LENGTH_IN_CHAR=0 等）、`SF_GET_PAGE_SIZE()=8192`、`DBA_USERS` |
| `03_dmini_params.txt` | `dm.ini` 中与页/字符长度相关键的 grep；仅 `NVARCHAR_LENGTH_IN_CHAR=1` 存在（PAGE_SIZE 不落 dm.ini 文本，以 02 的运行时查询为准） |
| `04_create_schema.txt` | 新建空用户/模式 `DEMX_W8` 的 DDL 输出（口令已 redact） |
| `05_empty_schema.txt` | 迁移前 DEMX_W8：`USER_TABLES=0`、`USER_OBJECTS=0`；DEMX_W8 无 `V$BUFFERPOOL` 查询权限（-5504），页大小以 SYSDBA 的 02 为准 |
| `06_source_jar_sha256.txt` | 从 HEAD `1e39447` 工作区同步到测试机后构建的 server jar SHA-256 |
| `06_server_start_meta.txt` | 服务启动时间、JDK、堆参数 |
| `07_schema_version_and_columns.txt` | 迁移后 `SCHEMA_VERSION` 19 行（含 CHECKSUM/APPLIED_AT）、表清单 58 张、6 张目标表 85 行 `USER_TAB_COLUMNS` 定义 |
| `08_constraints_and_counts.txt` | 目标表 `USER_CONSTRAINTS`（仅主键，无 CHECK/非空约束记录）；`AGENT_NODE=0,METRIC_SAMPLE=0,INGEST_BATCH=0` |
| `09_health_before_stop.json` | 停服前 `/api/health` 返回 `status=UP, database=UP` |
| `10_server_migration_summary.txt` | 启动日志中 SchemaMigrator 摘要（19 条 Applied migration、19 newly applied、58 tables、启动完成） |
| `10_server_startup_full.txt` | 服务完整启动日志（已扫描，无配置口令/密钥明文） |
| `11_post_probe_state.txt` | 写入探针后：19 迁移、58 表、临时表已删、6 张表 0 行、列定义未变；实例仍 8192 页/UNICODE_FLAG=1/LENGTH_IN_CHAR=0/OPEN |
| `12_stop_instance.txt` | 停止隔离实例（SIGTERM，DM 正常 shutdown）；共享 DEMXDB(5237)/EXAMDB(5238) 仍运行 |
| `g1_write_results.csv` | 边界写入探针全部 338 次尝试逐条结果（UTF-8 CSV，含阶段、表、列、请求字节/字符数、结果、回读 LENGTHB、耗时、错误类/SQLSTATE/错误码/错误原文、备注） |
| `g1_write_summary.txt` | 探针自动汇总：前后行数、17 个关键边界的 maxAccepted/firstRejected 与错误原文、尝试统计 |
| `g1_write_probe_console.log` | 探针控制台逐条输出（与 CSV 同源） |
