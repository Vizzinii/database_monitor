# R2（并发、锁序、补传与汇总；含 V021）验收证据索引

- 仓库基线：`southgrid-dem` HEAD `4f94923`（R1 提交 `7698a2a` 及哈希回填之后），`main`，开工前/结束后工作树状态见整改记录。
- 执行日期：2026-12-22（Asia/Shanghai）。
- 测试机：Kylin `kylin10`，JDK `17.0.21.1+2`，Maven `3.9.16`，工作区 `/home/demxdev/w4-lead`；8KB 页 DM8 隔离实例 `DEMXW8@5248`（G1 建立的 `PAGE_SIZE=8192`），新空 schema `DEMX_W8R2`。
- 口令/密钥只在测试机 600 文件（`/home/demxdev/r2-w8/secrets/`、`/home/demxdev/g1-w8/secrets/`），未入仓库/证据。

## 1. 自动化测试

| 项 | 命令 | 结果 | 证据 |
|---|---|---|---|
| server 全量（修复后） | `mvn -B -f apps/server/pom.xml test`（`/home/demxdev/w4-lead`） | **Tests run: 305, Failures: 0, Errors: 0, Skipped: 0**；BUILD SUCCESS | `mvn_server_test_summary.txt` |
| Agent 全量（修复后） | `mvn -B -f agents/demx-agent/pom.xml test` | **Tests run: 82, Failures: 0, Errors: 0, Skipped: 6**；BUILD SUCCESS（6 skipped 为既有 Windows-only） | `mvn_agent_test_summary.txt` |
| 新测试在旧代码（基线 4f94923）上先失败（server） | 基线 `git archive` 到 `/home/demxdev/r2-baseline`，仅放入 R2 新测试 → `mvn -B -o -f apps/server/pom.xml -Dtest=LatestMetricsReplayTest,RollupDirtyPropagationTest test` | **5 个/5 失败**（LatestMetricsReplayTest 2/2 失败：旧实现取到后写入的旧样本 99.0 而非 42.0，进程翻 NOT_RUNNING；RollupDirtyPropagationTest 3/3 失败：旧 markDirty 标 2 个粒度而非 1 个） | `baseline_red_summary.txt` |
| 新测试在旧代码（基线 4f94923）上先失败（agent） | `mvn -B -o -f agents/demx-agent/pom.xml -Dtest=AgentSpoolReplayFlagTest test` | **2 个中 1 个失败**（断网恢复后第 2 批 replay 期望 true 实际 false） | `baseline_red_summary.txt` |

新增/修改测试类：新增 `LatestMetricsReplayTest`(2)、`RollupDirtyPropagationTest`(3)、`AgentSpoolReplayFlagTest`(2)、`R2AlertConcurrencyTest`(5)、`R2CommandBatchLifecycleTest`(3)；扩展 `W4MigrationSqlTest`(+1：V021)、`AgentCommandServiceTest`(+1：旧 attempt 不确认取消)、`W2ReviewFixesTest`(+1：deleteByHost 两阶段锁序)、`AlertEngineTest`（资源存在性桩 + deletedRuleIds 内存实现）、`DirectDbTesterTest`（R2.3 超时上限断言）、`RollupJobTest`（内存 Store 版本语义）。

## 2. V021 与 8KB 页实测

- 8KB 页实例：`V$BUFFERPOOL.PAGE_SIZE` 唯一值 **8192**（`v021_page_size.txt`）。
- 全新空 schema `DEMX_W8R2` 上以真实服务（源 `mvn -DskipTests package` → jar，sha256 `f01d8664…`）启动触发 `SchemaMigrator`：**20 个迁移全部成功**，`Applied migration V021__w4_audit_remediation.sql (9 statements)`，`0 migrations already applied, 20 newly applied`，58 张表，服务启动成功、`/api/health` 200（`v021_migration_log_excerpt.txt`）。
- V021 后列类型实测（`v021_verify.txt`）：
  - `METRIC_ROLLUP_WATERMARK.DIRTY_VERSION`：BIGINT，NULLABLE=N，默认 0；
  - 7 列为 CLOB：`AGENT_COMMAND.PARAMS_JSON` / `RESULT_JSON`、`NOTIFY_RECORD.PAYLOAD_JSON`(NOT NULL)、`NOTIFY_CHANNEL.CONFIG_ENC`(NOT NULL)、`AGENT_UPGRADE.RESULT_JSON`、`CUSTOM_MONITOR_RUN.RESULT_TEXT`、`BATCH_RUN_ITEM.RESULT_TEXT`；
  - 原 NOT NULL 约束保留（`AGENT_COMMAND` / `NOTIFY_RECORD` 的非空列清单与原表一致）；
  - 新索引 `IDX_METRIC_SAMPLE_LATEST` 存在；`SCHEMA_VERSION` 20 行（`020`、`021` 均可见）。
- 大载荷写入实测（同一 8K 库，V021 后）：`AGENT_COMMAND` 同行 `PARAMS_JSON` 7000B + `RESULT_JSON` 4000B + `RESULT_MESSAGE` 1000B 插入成功；`NOTIFY_RECORD` 同行 `PAYLOAD_JSON` 7800B + `LAST_ERROR` 1000B 插入成功；回读 LENGTHB 与请求一致；测试行已删除（`v021_write_probe.txt`）。
- V021 文件 sha256：`5b57b4c82650de5034dd1a05397efeddda6d69e9ec664b26fcd6d372c5855f0c`（`hashes.txt`）；未改 V001–V020。

## 3. 文件清单

| 文件 | 用途 |
|---|---|
| `mvn_server_test_summary.txt` / `mvn_agent_test_summary.txt` | 修复后全量 JUnit 结果（305 / 82） |
| `baseline_red_summary.txt` | 基线 4f94923 + 新测试的失败摘录 |
| `v021_migration_log_excerpt.txt` | 8K 空库 V001→V021 的迁移日志摘录 |
| `v021_verify.txt` | V021 列类型/约束/索引验证 SQL 输出 |
| `v021_write_probe.txt` | V021 后 7000/7800 字节大载荷写入实测 + 回读 |
| `v021_page_size.txt` / `page.sql` | 8K 页复核 |
| `hashes.txt` | V021 文件与验证 jar 的 sha256 |

## 4. 残余 / 未验证

- 未做浏览器/前端改动（R2 无前端范围）；未重跑旧 E2E（留 R6）。
- `CLOB` 的 `LENGTHB`/回读只用 ASCII 大串做了实测；中文大串与 DM8 CLOB 驱动读写的端到端业务路径未逐条覆盖（R5.4 收尾时再确认新装/升级路径）。
- 未修改 `database-monitor/`；未修改 V001–V020；未进入 R3。
