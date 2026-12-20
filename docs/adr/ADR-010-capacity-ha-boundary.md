# ADR-010 容量基线、压测口径与多实例/HA 边界（W4）

- 日期：2026-12-20
- 状态：已采纳（W4.7 / W4.8）；**单实例部署为交付基线，不承诺 HA**

## 1. 压测口径

- 环境：Kylin V10 共享功能机 2 vCPU / 2.9 GB（与 2 个 Agent、1 个 DM8 实例共用）；**这不是容量结论**。计划目标环境（8 vCPU/16 GB，200 主机/500 数据库/60s 周期，列表 P95<1.5s，24h 趋势 P95<2s，采集入库延迟 P95<60s，阈值满足后两个周期内告警）**未在该环境验证**，列为环境受限缺口。
- `tests/w4_load.py` 合成负载（160 批 × 14 样本、并发 4）：160/160 ACCEPTED，2240 样本，入账 0.83s（193.8 reports/s），report 延迟 P95 35.06ms；查询 P95：hosts 27.29ms、samples 6.48ms、ingestStats 6.99ms、24h 5m 趋势 3.85ms（12 次抽样，功能机数据非承诺值）。
- 该夹具只证明「不会明显卡死」与「服务端聚合口径正确」，不能外推 200/500 规模。

## 2. 故障注入证据

- 平台中断 → Agent spool 落盘 → `kill -9` Agent → 重启 Agent/平台 → spool 清空、REPLAY 入库、同 batchId 无重复（`evidence/W4/w4_e2e_offline_result.json` 38/38）。
- 升级失败（swap 后模拟失败）→ 自动回滚旧 jar/config 并健康（`upgrade_rollback.log`，退出码 3=已回滚）。
- HTTP 5xx/400/连接拒绝的重试/隔离由 Agent JUnit（SpoolStore/AgentMainSpool/AgentMainSpoolTest）与 W4.1/E2E 覆盖。
- 未做的故障注入（环境/时间）：真实磁盘写满导致 spool 写入失败、Windows 服务重启、SMTP/Webhook 无实时实例注入（仅 JUnit 模拟）、DB 拒绝连接/长查询超时（W0-B/W3 已有部分）。详见 W4-已知问题。

## 3. 多实例 / HA（仅设计，不实现）

- 当前单实例任务租约：`JOB_LEASE` 条件更新（`JobLeaseService`）；命令状态迁移全走条件 UPDATE；告警评估以 DB 行锁/版本（`ALERT_RULE` 行锁 + VERSION）保护；会话 DB 持久化。
- 已知多实例风险：`@Scheduled` 定时任务（RollupScheduler/W2Scheduler/W3Scheduler/AgentCommandScheduler）仅局部锁 + 任务租约（部分任务未抢租约）；SSE `EventStreamService` 广播在单 JVM 内存；`SessionCleanupService`、通知 dispatcher 未全部纳入 DB 租约；`AgentUpgradeService.sweep` 与 `AgentCommandService.sweep` 无租约（条件 UPDATE 幂等但会重复扫描）。
- 后续拆分方向：所有后台任务先抢 `JobLeaseService`；SSE 用 DB 通知/外部总线；告警分区按资源哈希；会话/令牌清理以租约或唯一约束保证；升级任务状态机加租约。
- 结论：**本版本只支持单实例**；不经测试不宣称 HA。若需 HA 另立范围/环境。

## 4. 依赖安全

- 2026-12-20 OSV 查询（`api.osv.dev/v1/query`，Maven ecosystem）结果见 `docs/acceptance/W4-SBOM-CVE与安全报告_20261220.md`：初扫（Spring Boot 3.3.5/Jackson 2.17.2/log4j 2.23.1）13 个包有公告 → 升级 Spring Boot 3.5.16 → 5 → 再显式升 Jackson 2.22.4 与 log4j 2.26.1 → 27 个 GAV **0 known vulns**。
- 升级后 server JUnit 244/244、API 契约 38/38 通过；Spring Boot 大版本升级（3.3.5→3.5.16）属于计划内安全加固补丁，已重新打包并部署验证。
