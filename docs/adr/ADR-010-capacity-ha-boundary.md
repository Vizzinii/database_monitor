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

## 4. 依赖安全（复审整改后替代旧结论）

- 旧结论“27 GAV 0 known vulns”漏扫了 19 个无 pom.properties 的 Spring/Tomcat/Micrometer jar，已撤回。整改后 `mvn -B dependency:list` 导出 server 48 + Agent 8（去重 **52 GAV**，compile/runtime/system），OSV 逐个查询：
  - Spring Boot 3.3.5 → 3.5.16、Jackson → 2.22.4、log4j → 2.26.1 后，全量扫描又发现 **Tomcat 10.1.55** 多条 CRITICAL/HIGH → 覆盖 `<tomcat.version>10.1.63</tomcat.version>`；
  - 最终 `osv_scan_result_v4.json`：**49/52 包 0 公告**；残留 3 条都在 Spring 6.2.19（spring-web GHSA-549f-4rpc-3rw9 MODERATE；spring-webmvc GHSA-j9f9-w8pj-32f8 CRITICAL、GHSA-pc63-qcmh-9cmg CRITICAL）——Spring 6.2.x 最新即 6.2.19，修复只在 Spring 7.0.9/Boot 4；本产品无 XsltView/无 Errors.getFieldErrors/SSE 非视图片段渲染，按前置条件不适用。**仍需用户/法务签字接受**（Gate 7 不满足）。
  - 详见 `docs/acceptance/W4-SBOM-CVE与安全报告_20261220.md`、`docs/acceptance/W4-复审整改记录_20261220.md`。
- 升级后 server JUnit 251/251、Agent Linux 76/6 skip、Windows 76/15 skip，W4.1 38/38、W4.2 21/21、W4.5 38/38、复审 E2E 18/18、自升级 9/9×2 均通过。
