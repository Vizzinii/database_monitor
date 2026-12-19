# ADR-007：W3 运维执行与 DEM API v2 兼容层

- 日期：2026-12-19
- 状态：已实施

## 决策

1. **直连数据库查询（联机巡检 / 批量 SQL）复用 W0-B 安全口径**：`DirectQueryExecutor` 走
   `HostValidator` + `JdbcParams` 白名单 + `DirectDbTester.jdbcUrl`（socketTimeout 默认 30s），
   只允单条 SELECT/WITH，行数/单元格上限 2000/2000 字符，查询超时每条可配（500-120000ms）。
2. **联机巡检走中心直连 DB，不走 Agent**；单条 SQL 失败只影响该结果；状态汇总：
   FAIL > ERROR > WARN > SUCCESS。HTML 报告写 `${demx.data-dir}/reports`，内容全部 HTML 转义；
   下载按 runId 定位并校验 DB 对象范围，不接受路径参数。
3. **自定义监控走 Agent 路径**：定义通过既有 configVersion 下发（`customMonitors` 段），结果走专用
   `POST /agent/custom-results`（X-Agent-Id/X-Agent-Key），`(monitorId, executionId)` 幂等；
   不在 AGENT_COMMAND 表里按周期建行。SQL 使用平台已二次加密下发的 DB 凭据，在 Agent 本机 JDBC 执行，
   仅 SELECT/WITH。SCRIPT 受 `agent_script_enabled`（默认 0）门控。
4. **批量执行三路径**：SQL=中心直连（同上）；SCRIPT=Agent `script.run` 受控命令（需 script.v1 能力、
   sha256 与 script 内容一致、参数白名单、超时 ≤120s、输出截断）；SSH=中心用 Apache MINA SSHD 直连
   （`sshd-core 2.13.2`，Apache-2.0）。SSH 凭据 AES-256-GCM 用途 AAD=`host-ssh-credential`，
   仅在内存中解密，不写日志；主机公钥按 TOFU 记录 SHA-256 指纹并校验。
5. **命令白名单扩展**：W1 三个内置命令之外新增 `script.run`；默认由 `agent_script_enabled=0` 关闭，
   原有 agent.ping/sync_config/collect.now 不变；不开放任意 shell 会话/文件写/进程控制。
6. **资源包**：上传 multipart ≤100MB，文件名清洗（basename + 字符集 + 扩展名白名单），临时文件 + SHA-256，
   存 `${demx.data-dir}/packages/<uuid>.bin`；数据库仅元数据；下载需鉴权并写审计；删除同。
7. **DEM API v2 鉴权**：`token` 请求头（SHA-256 存储、绑定用户、有效期可配、继承用户权限与对象范围），
   与浏览器 Cookie 会话完全分离；`AuthFilter` 对 `/api/v2/**` 放行，由 `DemV2Controller` 做 token 鉴权；
   统一 envelope + `X-Api-Stage`。未实现动作返回 HTTP 501，不伪造成功。
8. **调度**：巡检计划用 Spring CronExpression（6 段），W3Scheduler 每 15s tick，`JobLease inspection_schedule`
   租约防多实例重入，`INSPECT_PLAN.RUNNING_RUN_ID` 条件抢占防同计划并发；启动时把遗留 RUNNING 运行标 ERROR。
   批量运行使用有界并发（全局 2，每 Run parallelism 1-8），`@PreDestroy` 关闭线程池；重启恢复把未完成
   运行/明细标记中断。
9. **审计**：所有写操作与执行均写 `AUDIT_LOG`（`inspect.*`、`custom.monitor.*`、`batch.*`、
   `package.*`、`system.config.update`、`user.preference.update`、`api.token.issue` 等），
   审计查询新增 requestId 过滤；导出为追加式（不提供删除接口）。
10. **数据库迁移**：新增 `V015__w3_operations.sql`（34 条）与 `V016__w3_config_permissions.sql`（18 条），
    只增不改；已发布 V001–V014 未修改。新增用途 `host-ssh-credential`、`dem-api-secret` 已注册到
    `CryptoService`（CryptoDomainMigrator 只迁移已有 4 张表的旧密文，新用途只用于新表。
