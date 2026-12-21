# DEMX 数据库监控平台（自研）

- 自研产品仓库：平台（Java 17 / Spring Boot 3）+ 自研 Agent（Java 17）+ DM8 存储。
- **零依赖官方 DEM / dmagent**；官方安装仅留在测试机作对照（已停止，目录与数据保留未动）。

## W4 实现摘要（2026-12-20，tag `w4-release`）

- **状态**：W4 计划范围内**可验证部分**已交付；**不是全部 W4 Gate 通过，也不是全量 DEM 对齐**。未满足/环境受限项见 [W4 已知问题](docs/acceptance/W4-已知问题_20261220.md)；验收汇总见 [W4 阶段验收记录](docs/acceptance/W4-阶段验收记录_20261220.md)、[evidence/W4](evidence/W4/README.md)、[SBOM/CVE 报告](docs/acceptance/W4-SBOM-CVE与安全报告_20261220.md)、[运维手册](docs/deployment/W4-运维手册_20261220.md)。
- **W4.1 离线补传/迟到数据**：Agent `SpoolStore` 持久化 spool（原子写、重启恢复、4xx 隔离、指数退避、FIFO 容量淘汰、2xx ACK 后删除、心跳诊断）；服务端未来时钟仍严格拒绝、过去 7 天内迟到接收并按原 collectedAt 入库+置脏 5m/1h/12h、超期 `TIME_TOO_OLD` 可见；迟到超过 300s 不参与实时告警；`GET /api/ingest/stats`；V017。E2E 含断网/kill -9/恢复 **38/38**。
- **W4.2 完整远程执行**：协议 v1.4；script.run 增强（args/cwd/env/outputLimit）、process.start/stop/restart（systemd unit + 平台/Agent 四重门禁，默认关闭）；租约续期 `/agent/commands/{id}/lease`；取消下发 + Agent 轮询杀进程树；`CommandLedger` 持久化去重；输出有界合法 JSON；V018。真实 E2E **21/21**，HostCommandsPage 支持新字段。
- **W4.3 离线安装/升级/回滚**：`deploy/install/install-platform.sh`（预检查/摘要/600 配置/systemd 可选/健康检查）、`upgrade-platform.sh`（dexp 备份→停服→换 jar→健康→失败自动回滚）、`restore-platform.sh`、`uninstall-platform.sh`；V020 `AGENT_UPGRADE` + `/api/hosts/{id}/upgrade` + `/agent/upgrades/**`；Agent 自升级 helper（备份/替换/健康检查/失败 ROLLED_BACK，仅 Linux）。新 schema DEMX_W4 @18087 安装成功；升级/自动回滚演练成功。
- **W4.4 Linux/Windows**：OSHI 6.9.3 + JNA 5.18.1 的 Windows 主机/进程适配（Linux `/proc` 保留）；Windows PowerShell 安装/启动/停止/计划任务/卸载与离线 zip；Windows `script.run` 明确 `SCRIPT_UNSUPPORTED_ON_WINDOWS`；Windows 本机→真实平台 E2E **25/25**（14 指标=9 OK + 5 NO_DATA，进程，ping/collect.now）。Windows JUnit 73 run/15 skip；Linux Agent 73 run/6 skip。
- **W4.5/W4.6 API 与 P1 收尾**：113 条 API 矩阵逐项结论（**50 已实现**，63 个 501=26 待用户确认/18 明确/19 实验性）；新增 21 个真实实现动作（审计精确查询、SQL/INI 快照、告警配置与模板写、用户创建修改等）；HTTP 契约 38/38；`W3RetentionService` 保留期清理、BatchService 扫描页上限、[W4 范围核对](docs/acceptance/W4-范围核对.md)。encrypt/getToken 官方黄金样本仍未比对。
- **W4.7/W4.8**：OSV CVE 初扫 13 包有公告 → 升级 Spring Boot 3.5.16、Jackson 2.22.4、log4j 2.26.1；**复审整改后**改用 `mvn dependency:list` 全量 **52 GAV** 重扫（含 Spring/Tomcat/Spring Security/Micrometer），发现 Tomcat 10.1.55 公告 → 覆盖 **Tomcat 10.1.63**；最终 49 包 0 公告、**3 条 Spring 6.2.19 公告残留（不适用当前代码路径，需用户接受）**，不再声称“0 known vulns”；零依赖/密钥/日志/端口扫描 0 命中；`tests/w4_load.py` 合成负载（功能机，非容量结论）；[ADR-008](docs/adr/ADR-008-w4-agent-reliability-windows.md)、[ADR-010](docs/adr/ADR-010-capacity-ha-boundary.md)、运维手册/备份恢复/HA 边界。
- **验证（复审整改后，2026-12-20 晚）**：server JUnit **251/251**；Agent JUnit Linux 77 run/6 skip、Windows 77 run/15 skip（二次复审 P3 尾项后）；W4 E2E 38/38（含 offline）、21/21、38/38、复审 `/api/upgrades` 18/18、自升级连续两次 9/9；Windows→平台 E2E 25/25（安全升级前构建）。发布物在 `release/w4/`（SHA256SUMS.txt、RELEASE_NOTES.md）。**复审整改见 [W4-复审整改记录](docs/acceptance/W4-复审整改记录_20261220.md)**：修复 `AgentUpgradeService.list` SQL 绑定、claim 策略复核、前端 env 校验、脚本口令移出 argv、升级 helper lib 清理/fd9 锁、Windows Linux-only 能力过滤、tar 链接拒绝等；OSV 改为全量 52 GAV（含 Spring/Tomcat），覆盖 Tomcat 10.1.63 后仍有 3 条 Spring 6.2.19 公告（代码级不适用，需用户接受）。
- **未满足/环境阻断**：无独立 VM/独立 DM 实例（共享 5237 新 schema）；无 8 vCPU/16 GB 容量环境；Windows DB JDBC 与管理 SYSTEM 服务未测；process.* 无真实 systemd 启停；dimp 还原未演练；API 26 项待用户确认；P1 可配置大盘/PDF/集群等未做。完整清单见 W4 已知问题。

- **W3（日常运维、系统管理与 DEM API v2 兼容层）已正式结项——2026-12-20 终审批准通过（Go for W4），基线 `dc75b44` / tag `w3-accepted-r3`**：见 [W3 终审结论与结项](docs/acceptance/W3-终审结论与结项_20261220.md)、[W3 阶段验收记录](docs/acceptance/W3-阶段验收记录_20261219.md)、[W3 已知问题](docs/acceptance/W3-已知问题_20261219.md)、[W3 页面对照清单](docs/acceptance/W3-页面对照清单_20261219.md)、[evidence/W3 README](evidence/W3/README.md)。JUnit **222/222**（server 187 + Agent 35）；W3 综合 E2E **122/122**、页面走查 **24/24**（9 张截图）、W1 auth/RBAC 回归 **102/102**；W2→W3 原位升级通过；2026-12-19 审计整改见 [W3-审计整改记录](docs/acceptance/W3-审计整改记录_20261219.md)；2026-12-20 二次审批尾项修复见 [W3-二次审批尾项整改记录](docs/acceptance/W3-二次审批尾项整改记录_20261220.md)；新隔离实例 DEMX_W3 @18086（V001–V016，56 张表）全新安装通过。实现：V015/V016（巡检模板/计划/运行/结果/报告、自定义监控及结果、批量任务/运行/明细、资源包、主机 SSH 凭据、API_TOKEN、USER_PREFERENCE、W3 配置键与新权限点）；W3.1 系统状态/配置目录/审计 requestId/个人偏好/首页近7天巡检统计；W3.2 联机巡检（中心直连 DB，只读 SQL，失败隔离，HTML 报告）；W3.3 自定义监控（configVersion 下发 + /agent/custom-results 幂等回传 + Agent 本地调度）；W3.4 批量执行（SQL直连 / SCRIPT 经 Agent script.run / SSH 直连 MINA SSHD）；W3.5 资源包（上传/下载/SHA-256）；W3.6 CSV 与配置 JSON 导入导出；W3.7 `/api/v2/{domain}?action=` + token 鉴权 + encrypt/getToken + P0 动作 + 501 结构化（见 [兼容矩阵](docs/api/dem-v2-matrix.md)、[OpenAPI](openapi/dem-v2.yaml)）；部署 `scripts/remote/w3_fresh_install.sh`，测试 `tests/w3_e2e.py`、`tests/w3_ui_walk.py`。
- **当前进度：W1（监控核心与治理底座）已交付（`e218d3c`）；独立审批先 Hold（列 6 项 P0），2026-12-19 补丁修复全部 P0 并重跑全部回归后，二次复审结论为**批准通过（Go for W2）**；复审提出的 2 项小修及 P2 边角项已补齐并重跑回归（见 [W1 审批整改记录](docs/acceptance/W1-审批整改记录_20261219.md) §6；最终 JUnit **176/176**、W0-B **151/151**、W1 各套件 102/60/14/35/24/56/16 全过）。** 详见 [W1 审批整改记录](docs/acceptance/W1-审批整改记录_20261219.md)（含 V009 迁移、P0 修复清单、补丁后结果：JUnit **175/175**、W0-B 回归 **151/151**、W1 E2E auth 102 / e2e 60 / TLS 14 / UI 35 / host_admin 24 / P0 专项 56）。**W0-B 归档结论（`352a234` / `w0b-rework-r3`，150/150、JUnit 58/58）保留不变；W1 基线 tag `w1-baseline` → `352a234`。** 外部未完成阻断项：独立 VM/独立 DM 实例“真·全新环境”复验。
- **W2（告警平台化、监控深化与可视化）已开发完成并自验通过（2026-12-19）**：见 [W2 阶段验收记录](docs/acceptance/W2-阶段验收记录_20261219.md)、[W2 已知问题](docs/acceptance/W2-已知问题_20261219.md)、[W2 页面对照清单](docs/acceptance/W2-页面对照清单_20261219.md)、[evidence/W2](evidence/W2/README.md)。JUnit **186/186**（server 153 + Agent 33）；W2 综合 E2E **55/55**、安全/隔离 **27/27**、页面走查 **16/16**（13 张截图）；W1 auth RBAC 回归 **102/102**、W1 综合 e2e 回归 **60/60**。新隔离实例 DEMX_W2 @18085（V001–V013，39 张表）全新安装通过；W1 fresh 18083 原位升级 V010–V013，pre/post 数据计数一致。
- 当前进度：**W0-B 已完成并结项（M3 通过，2026-12-18）**：阶段一「数据通道打通」（M1）→ 阶段二「平台能看能报警」（M2）→ 阶段三「验收」（M3，Go）。阶段二经独立复核通过（[复核记录](docs/acceptance/W0B-M2-阶段二复核记录_20261218.md)）；阶段三在隔离 fresh 实例（18081 / `DEMX_M3`）完成 3.1–3.8。
- 文档入口：
  - **W1 审批整改（最新）**：[docs/acceptance/W1-审批整改记录_20261219.md](docs/acceptance/W1-审批整改记录_20261219.md)（6 项 P0 阻断缺陷处置、弱/永真断言清理、证据 UTF-8 整改、补丁后全量回归结果）；独立审批意见见本轮用户消息/复审记录
  - **W1 验收记录**：[docs/acceptance/W1-阶段验收记录_20261219.md](docs/acceptance/W1-阶段验收记录_20261219.md)；[W1 已知问题](docs/acceptance/W1-已知问题_20261219.md)；[W1 基线冻结](docs/acceptance/W1-基线冻结_20261218.md)；[W1 页面对照清单](docs/acceptance/W1-页面对照清单_20261218.md)；[W1 证据索引](evidence/W1/README.md)
  - **W1 设计/规格**：[W1 实现契约](docs/design/W1-实现契约_20261218.md)；[指标族第一批规格](docs/metrics/w1-metric-spec.md)；[ADR-003 身份/会话/审计/TLS](docs/adr/ADR-003-identity-sessions-audit-tls.md)；[ADR-004 汇总/租约](docs/adr/ADR-004-metrics-rollup-job-lease.md)；[ADR-005 Agent 命令通道](docs/adr/ADR-005-agent-command-channel.md)；[W1 运维说明](docs/deployment/W1-运维说明.md)
  - **协议 v1.2**（W1.6 定稿）：[docs/protocols/agent-protocol.md](docs/protocols/agent-protocol.md)（§9 并发采集与最小远程命令）；**指标字典**（含 W1 §8 新增 14 项）：[docs/metrics/metric-dictionary.md](docs/metrics/metric-dictionary.md)
  - 设计方案 v1.0：[W0B_技术设计方案_20261217.md](../W0B_技术设计方案_20261217.md)
  - 执行计划：[W0B_执行计划_20261217.md](../W0B_执行计划_20261217.md)
  - 协议 v1.1：[docs/protocols/agent-protocol.md](docs/protocols/agent-protocol.md)
  - 指标字典：[docs/metrics/metric-dictionary.md](docs/metrics/metric-dictionary.md)
  - ADR-001：[docs/adr/ADR-001-tech-stack-runtime.md](docs/adr/ADR-001-tech-stack-runtime.md)
  - 阶段一验收（M1）：[docs/acceptance/W0B-M1-阶段一验收记录_20261217.md](docs/acceptance/W0B-M1-阶段一验收记录_20261217.md)；独立复核：[W0B-M1-阶段一复核记录_20261218.md](docs/acceptance/W0B-M1-阶段一复核记录_20261218.md)
  - 阶段二验收（M2）：[docs/acceptance/W0B-M2-阶段二验收记录_20261218.md](docs/acceptance/W0B-M2-阶段二验收记录_20261218.md)；页面对照清单：[W0B-M2-页面对照清单_20261218.md](docs/acceptance/W0B-M2-页面对照清单_20261218.md)
  - 阶段二复核：[docs/acceptance/W0B-M2-阶段二复核记录_20261218.md](docs/acceptance/W0B-M2-阶段二复核记录_20261218.md)
  - 阶段二执行结果：[../W0B_阶段二执行结果_20261218.md](../W0B_阶段二执行结果_20261218.md)
  - **阶段三验收（M3 · W0-B 结项）**：[docs/acceptance/W0B-M3-阶段三验收记录_20261218.md](docs/acceptance/W0B-M3-阶段三验收记录_20261218.md)；执行结果：[../W0B_阶段三执行结果_20261218.md](../W0B_阶段三执行结果_20261218.md)
  - 验收用例表：[docs/acceptance/W0B-acceptance.md](docs/acceptance/W0B-acceptance.md)；页面/字段对照（M3 第二轮）：[W0B-M3-页面对照清单_20261218.md](docs/acceptance/W0B-M3-页面对照清单_20261218.md)；SBOM：[W0B-M3-SBOM_20261218.md](docs/acceptance/W0B-M3-SBOM_20261218.md)；已知问题与 W1 待办：[W0B-M3-已知问题与W1待办_20261218.md](docs/acceptance/W0B-M3-已知问题与W1待办_20261218.md)
- 部署/安装说明（最小版）：[docs/deployment/W0B-安装说明.md](docs/deployment/W0B-安装说明.md)
  - 证据目录：[evidence/M1/](evidence/M1/)、[evidence/M2/](evidence/M2/)、[evidence/M3/](evidence/M3/)（已同步）

## W1 实现摘要（2026-12-19 验收）

- **身份治理**：`V004/V005`（USER_ACCOUNT/ROLE/USER_ROLE/ROLE_PERMISSION/ROLE_RESOURCE_GRANT/USER_SESSION/AUDIT_LOG/RESOURCE_GROUP(_MEMBER)）；BCrypt（SHA-256 预摘要，`spring-security-crypto:6.3.4` 仅此依赖）；默认开启认证、空库用 `DEMX_AUTH_USER/DEMX_AUTH_PASSWORD` 引导 ADMIN（无固定默认口令、强制首次改密）；DB 持久会话（滑动续期 8h、logout 条件撤销、重启恢复）；账号锁定（5 次/15min）+ IP 节流（10 次/5min）；CSRF 双重提交（头==Cookie==会话绑定哈希 + 同源 Origin/Referer）；14 个权限点、ADMIN/OPERATOR/VIEWER + 自定义角色、主机/DB/资源组动态对象范围；后端全接口 `PermissionService` 强制，前端按 `/api/auth/me` 隐藏。TLS 用 Spring `server.ssl.*`（env 映射），自签脚本 `scripts/tls/gen_self_signed.sh`，Agent 默认校验证书/显式 trustStore。审计追加式、脱敏（键名+内联凭据）、可按操作人/动作/结果/资源/时间/分页查询。
- **数据底座**：`V006`（JOB_LEASE / METRIC_ROLLUP / METRIC_ROLLUP_WATERMARK）；raw→5m→1h→12h 加权平均/极值/最新/文本/计数、空档不造点、按 COLLECTED_AT 平台时区归桶、最近窗口重算+水位续跑+脏区间；`GET /api/metrics/query`（auto|raw|5m|1h|12h；auto 阈值 raw≤6h / 5m≤24h / 1h≤7d / 更长 12h）；保留期 7/30/365/1095 天（可配，小批量删除）；会话清理接入租约。**24h 夹具 5m 93 / 1h 20 / 12h 2 桶逐桶与独立复算一致，重跑行数稳定。**
- **指标**：主机 `host.disk.read_wait_ms_per_op`、`host.disk.write_wait_ms_per_op`（/proc/diskstats 等待时间/完成次数 = ms/op；无完成 I/O→NO_DATA）；DB 新族 `db.memory.*`(6)、`db.redo.*`(4)、`db.trx.active_count/deadlock_count`(2)，共 +14 项，总 46 项（主机 14 + DB 32）；频率键 `gather_db_memory_freq|gather_db_redo_freq|gather_db_trx_freq`（默认 60）。详见 [w1-metric-spec.md](docs/metrics/w1-metric-spec.md)（含实机 SQL、口径、NO_DATA/ERROR 负例）。
- **告警**：`V007` 逻辑删除 DELETED_AT/RULE_VERSION/归档 ALERT_RULE_ARCHIVE + 事件 8 项规则快照（回填旧事件）；规则写/删/evaluate 共 DB 行锁；KI-01→快照、KI-02→DB 行锁+版本、KI-03→移除 `recentAlertTotal` 改 `activeAlertTotal`、KI-04→注释修正。保留 ERROR/NO_DATA 不推进不误报不消警、重启计数、改规则清计数保活动事件、停用/删除 RESOLVED。
- **Agent 与命令**：独立心跳/配置/上报/探针/命令线程；`CollectionScheduler` 每 DB 每族独立有界调度槽、主机独立线程、同槽不重叠（SKIPPED_BUSY）、JDBC connectTimeout=5000/socketTimeout=30000/queryTimeout=5s；Probe 优先。协议 v1.2：`protocolVersion`、capabilities `commands.v1/agent.ping/agent.sync_config/collect.now`；`V008` AGENT_COMMAND 状态机（条件 UPDATE，租约/重领/幂等回执，过期/超时后台）；管理 API `/api/hosts/{id}/commands`、`/api/commands`、`/api/commands/{id}`、`/api/commands/{id}/cancel`，Agent API `/agent/commands/claim`、`/agent/commands/{commandId}/result`；白名单仅 `agent.ping|agent.sync_config|collect.now`（无 shell/脚本/文件写）；旧 v1.1 Agent 不进入命令路径（409 AGENT_UPGRADE_REQUIRED/claim null）；旧 Agent 仍能注册/心跳/上报。
- **页面（W1.7）**：系统管理新增 用户/角色权限/资源组/审计 四页；用户菜单显示角色名（`/api/auth/me.roleRefs`）、强制改密页；主机分组筛选/编辑/分组/删除（有 DB→409 HOST_HAS_DB，无 DB→删主机并注销 Agent/清组成员）；主机/数据库详情趋势改 `/api/metrics/query`（范围 1h/6h/24h/7d/30d × 粒度 auto/raw/5m/1h/12h）+ W1 新指标表；数据库列表新增缓冲池命中率/内存池占用率/重做日志使用率/活跃事务列；远程命令页（创建/轮询/取消/详情，旧 Agent 显示待升级）；前端权限隐藏 + 后端主判据；SPA 路由补充 `/hosts/{id}/commands`、`/system/users|roles|groups|audit`，审计分页固定 1-based，新前端 `index-D4Nac7UZ.js`（审批补丁后）。

### W1 验证结果（全部证据在 `evidence/W1/`；初始交付 `e218d3c` / `w1-accepted`，二次复审通过后的最终 W1 标签 `w1-accepted-r2`，基线 `w1-baseline` = `352a234`）

| 套件/项目 | 结果 |
|---|---|
| W1 JUnit：初始交付 server 132 + Agent 29 = 161；审批补丁后 146+29=175；**二次复审小修后 server 147 + Agent 29 = 176** | **176/176**（`evidence/W1/junit_final_server_agent.txt`） |
| W0-B 回归 6 套件（升级后 18081）：main_flow / protocol_checks / failure_recovery / liveness / ui_walk / security_scan | **151/151**（27+13+35+20+20+36；`evidence/W1/w0b_regression/`） |
| W1 身份治理/RBAC/持久会话/CSRF/审计 E2E（18083） | **102/102**（补丁后重跑） |
| W1.3–W1.6 综合 E2E：24h 汇总+指标+告警加固+命令（18083+EXAMDB） | **60/60**（补丁后重跑） |
| W1.2 TLS E2E（18084，自签+显式 trustStore；含未信任 Agent 负例） | **14/14**（补丁后重跑；负例从硬编码改为读取归档真实断言；+ `w1_tls_agent_negative.txt`） |
| W1.7 页面走查（Playwright 真实实例，24 张截图） | **35/35**（补丁后重跑） |
| W1.7 主机编辑/分组/删除约束 E2E | **24/24**（补丁后重跑） |
| **W1 审批 P0 专项 E2E（补丁新增）** | **56/56**（`w1_patch_security_result.json`：直连测试鉴权、资源组/身份提权防护、审计独立事务、XFF、告警消警与历史事件、过期命令） |
| **W1 二次复审 P2 专项 E2E（新增）** | **16/16**（`w1_patch_p2_result.json`：删除主机清理成员/角色直授/ALERT_STATE、活动事件自动 RESOLVED、管理员可读历史事件、非管理员无筛选列表不泄露已删资源事件） |
| 新隔离实例（新 schema `DEMX_W1` @18083、新目录、新端口、新密钥；TLS 另 18084 `DEMX_W1TLS`） | V001–V009 全新建表 29 张、首次引导/改密/采集/汇总/命令全链路通过（`instance_evidence.txt`、`migration_evidence.txt`）；V009 为审批补丁迁移（从 OPERATOR 移除 group.manage） |
| 旧 W0-B 实例 18081 `DEMX_M3` 原位升级 | V004–V009 应用；升级前后主机1/DB1/样本6843/规则1/事件1/Agent1 完全保留；首次引导 ADMIN + 改密；回滚 jar 在 `/home/demxdev/backup/w1-pre/` |

**W1 未完成/外部事项（不冒充完成）**：① 真正独立 VM 或独立 DM 实例的“真·全新环境”复验未取得（测试机 2 vCPU/2.9GB 限制；现为共享 DEMXDB 的新 schema 隔离实例，已登记已知问题 W1-KI-01）；② 新增 `spring-security-crypto` 的 SBOM/THIRD_PARTY_NOTICES 更新与 CVE 扫描未做（W1-KI-08）；③ 多节点分布式锁仅 ADR 记录；④ 新指标口径为实机可复算的工程口径，官方手册原文待有资料后复核；`db.redo` 无切换次数、等待事务沿用既有 `db.trx.wait_count`。范围外项（告警模板/通知/处置、进程、深度监控、巡检/自定义/批量/API v2、离线补传/升级/跨平台、主题等）按计划转 W2–W4，无空壳入口。完整清单见 [W1 已知问题](docs/acceptance/W1-已知问题_20261219.md)。

### W1 重跑（摘要；详见 W1 运维说明 §3–§4 与验收记录 §5）

```powershell
cd southgrid-dem; $env:PYTHONUTF8='1'
# 需 W1 fresh 18083 运行且本机/或 VM 本机可达（w1_common: DEMX_W1_BASE 默认 http://127.0.0.1:18083）
python tests/w1_auth_rbac.py evidence/W1/w1_auth_rbac_result.json
python tests/w1_e2e.py       evidence/W1/w1_e2e_result.json
python tests/w1_ui_walk.py   evidence/W1/w1_ui_result.json
python tests/w1_host_admin.py evidence/W1/w1_host_admin_result.json
# 需 TLS fresh 18084 运行（自签）：
python tests/w1_tls.py evidence/W1/w1_tls_result.json
# W0-B 回归（升级后 18081）：DEMX_M3_BASE/ADMIN_PW_FILE/EVIDENCE 指向 18081 与 evidence/W1/w0b_regression
```

> 运行凭据/密钥只在非同步目录（宿主 `~/.dem-lab/w1/` 与 VM `w1-fresh/secrets`、`w1-tls/tls`、`~/.dem-lab/w1`）；仓库/证据/审计无明文。W1 fresh 的初始引导口令已因首次改密失效；当前口令文件为宿主 `~/.dem-lab/w1/admin.pass`（VM `w1-fresh/secrets/admin.pass`）。W1 测试脚本的 SSH 隧道/本地模式细节见 `tests/w1_common.py` 头部说明；测试机资源有限且为共享 DEMXDB，复跑前勿清生产/归档实例（`evidence/M1–M3` 未改动）。

## 目录

```text
apps/server/            Spring Boot 3 平台（Agent 网关、入库、管理接口、迁移执行器、加密）
apps/web/               前端（React 18 + TypeScript + Vite；阶段二已实现，宿主机 build 后 dist 打进 server jar）
agents/demx-agent/      自研 Agent（注册/心跳/上报/配置/探针；只主动出站）
deploy/db/migrations/   V001–V009（W1 补丁新增 V009__w1_patch_security.sql；唯一迁移源，打包进平台 jar）
deploy/server/          平台 server.env 样例 + start/stop/status
deploy/agent/           Agent 安装/启停脚本 + 配置模板（install.sh 生成 agent.key）
docs/                   协议、ADR、指标字典、验收记录、deployment/（安装说明）
libs/DmJdbcDriver.jar   DM8 JDBC 驱动 8.1.4.170（来自测试机 /dm/dmdbms/drivers/jdbc/DmJdbcDriver8.jar）
scripts/remote/         宿主机→测试机 SSH 辅助脚本（rsh / rput / rsync）+ m3_fresh_install.sh（全新隔离实例安装冒烟）+ m3_scan.sh（零依赖/安全扫描）
tests/                  M1a / M1 联调脚本、M2 自动化脚本（m2_*.py）、M3 验收脚本（m3_*.py：主流程/协议/失败恢复/失联/页面/安全，Python 3.10 + Playwright 宿主机执行）
evidence/M1/            阶段一证据
evidence/M2/            阶段二证据（截图、E2E 结果 JSON、SQL/端口扫描等）
evidence/M3/            阶段三证据（fresh 实例安装/主流程/协议/失败恢复/失联/页面/安全扫描；19 文本+JSON + 34 张截图）
```

## 构建（测试机，JDK 17 + Maven 3.9，堆限制 320 MB）

前端先在宿主机构建（测试机无 Node）：

```powershell
cd southgrid-dem/apps/web
npm install        # 官方 npm registry（本机 npm 默认 taobao 源证书过期，需 --registry https://registry.npmjs.org/）
npm run build      # tsc --noEmit && vite build → apps/web/dist → rsync 同步到测试机
```

> `scripts/remote/rsync.ps1` 已排除 `*.baiduyun.*` 等同步盘临时文件（曾导致 dist 里混入旧 index.html 的 `.baiduyun.uploading.cfg`，构建后需在测试机清一次 dist/target）。

```bash
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
export PATH="$JAVA_HOME/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH"
export MAVEN_OPTS="-Xmx320m -XX:MaxMetaspaceSize=160m"
cd /home/demxdev/southgrid-dem
mvn -B -f apps/server/pom.xml package            # 测试 + 产出 apps/server/target/southgrid-dem-server.jar
mvn -B -f agents/demx-agent/pom.xml package      # 测试 + 产出 agents/demx-agent/target/demx-agent.jar
```

## 部署（测试机，当前已部署状态）

- 运行目录：`/opt/demx`（`app/southgrid-dem-server.jar`、`config/server.env`（600）、`bin/{start,stop,status}.sh`、`logs/`、`run/`）。
- 平台：`/opt/demx/bin/start.sh` → `http://127.0.0.1:18080`（仅回环；可用 `ssh -L 18080:127.0.0.1:18080 ...` 转发）。堆 `-Xms128m -Xmx320m`。
- 元数据库：DEMXDB 5237 / DEMX（启动时自动迁移 V001、V002）。
- Agent：`/home/demxdev/demx-agent`（`conf/agent.properties` 600、`data/state.properties` 保存 agentId、`logs/agent.log`）；`bin/start.sh|stop.sh|status.sh`。堆 `-Xms64m -Xmx128m`。只出站，不监听端口。
- Agent 离线包：`/home/demxdev/build/demx-agent-0.1.0.tar.gz`（构建产物，见 `deploy/agent/install.sh`）。

## 阶段二：登录/告警/页面（当前运行态）

- 登录：`DEMX_AUTH_ENABLED=true` 时 `/api/**` 需要会话 Cookie（`/api/auth/login|logout|me`、`/api/health` 白名单）；单管理员账号 `DEMX_AUTH_USER` + `DEMX_AUTH_PASSWORD`（仅测试机 `/opt/demx/config/server.env` 600；口令不在仓库/同步盘）。`/agent/**` 仍为 Agent 自己的 `X-Agent-Id/X-Agent-Key` 鉴权，不受登录影响。平台重启后内存会话失效，需重新登录。
- 告警：`ALERT_RULE`（规则）+ `ALERT_EVENT`（事件）+ V002 `ALERT_STATE`（连续命中计数）；每次 `/agent/report` 入库提交后由 `AlertEngine` 同步评估 OK 样本；ERROR/NO_DATA 不参与（不误报、不消警）；平台重启计数与事件不丢。
- 失联：`LivenessService` 每 5s 按 `SYSTEM_CONFIG.mf_invalid_time`（180s）/`db_invalid_time`（300s）把失联的 Agent→OFFLINE、HOST/DB→UNKNOWN；恢复正常上报写回 ONLINE；页面未知时数值显示 `—`。
- 静态页：平台 jar 内 `classpath:/static`（`apps/web/dist`）；访问 `http://127.0.0.1:18080/`（经 SSH 隧道）即页面；未登录跳 `/login`。
- 重跑阶段二自动化（宿主机，平台经隧道可达 127.0.0.1:18080）：

```powershell
$env:PYTHONUTF8='1'; $env:PYTHONIOENCODING='utf-8'
python tests/m2_ui_walk.py evidence/M2/screens <管理员口令文件>
python tests/m2_api_negative.py evidence/M2/api_negative_result.json <管理员口令文件>
$env:DEMX_EXAM_PASSWORD='<EXAMDB口令>'
python tests/m2_form_e2e.py evidence/M2/form_e2e_result.json evidence/M2/screens <管理员口令文件>
python tests/m2_alert_e2e.py evidence/M2/alert_e2e_result.json <管理员口令文件>
python tests/m2_liveness_e2e.py evidence/M2/liveness_result.json evidence/M2/screens <管理员口令文件>
```

> 口令文件只放非同步目录（如 `C:\Users\<user>\.dem-lab\demx-admin.pass`）；不要提交。`m2_alert_e2e.py` 会临时改错再恢复 EXAMDB 监控口令、创建并停用一条 `M2自动化-*` 规则；`m2_form_e2e.py` 会临时清空/恢复主机网络、创建并删除临时实例 `EXAMDB_UI_M2`、修改 `service_key`（掩码，不回显）、临时改 `dem_page_refresh_freq` 并恢复；`m2_liveness_e2e.py` 真实停/启 Agent 并等待 180s/300s 阈值（约 6 分钟）。

## 关键配置（环境变量）

见 [deploy/server/server.env.example](deploy/server/server.env.example)。真实值（`DEMX_MASTER_KEY` 主密钥、`DEMX_ENROLL_KEY` 注册安装密钥、DEMXDB 口令）只存在测试机 `/opt/demx/config/server.env`（600）与 `~/.dem-lab`，不在本仓库/同步盘。`DEMX_ENROLL_KEY` 供 Agent 首次注册（`install.sh --enroll-key`）；`agent.key` 由 `install.sh` 在本机生成。

## 阶段一验收证据

`evidence/M1/`（摘要见验收记录）。重跑方式（测试机上，于 `southgrid-dem` 目录）：

```bash
# 1) 最小客户端闸门（需要空库/新 agent key；返回 agentId）
python3 tests/m1a_minimal_client.py http://127.0.0.1:18080 <enroll_key> <agent_key> /tmp/m1a.json
# 2) 全链路（真实 Agent 运行中）
python3 tests/m1_full_verify.py http://127.0.0.1:18080 setup /tmp/setup.json --db-password=<EXAMDB 口令>
python3 tests/m1_full_verify.py http://127.0.0.1:18080 wait-samples /tmp/samples.json --db-id=<id> --host-id=<id>
python3 tests/m1_freq_analysis.py http://127.0.0.1:18080 <db_id> <change_at> /tmp/freq.json
python3 tests/m1_failure_semantics.py http://127.0.0.1:18080 <db_id> <EXAMDB 口令> /tmp/fail.json
# 3) 重启持久化 / Agent 重启
python3 tests/m1_restart_persistence.py http://127.0.0.1:18080 before state.json before.json
#   （重启平台后）python3 tests/m1_restart_persistence.py http://127.0.0.1:18080 after state.json after.json
bash scripts/remote/m1_agent_restart_check.sh
```

> 注意：测试脚本的重跑会写入新样本/新探针（同一 Agent 下重复 `setup` 会识别既有 EXAMDB 对象）；证据 JSON 中的 agentId/hostId/dbId 为 2026-12-17 本轮实测值。`deploy/db/reset-data.sql` 可清空阶段一业务表重来（不动 `SCHEMA_VERSION` 与 `OLD_DEMX_*`）。

## 范围与结项状态

- 阶段一已完成：设计定稿、环境准备、工程骨架与 V001 迁移、协议与最短链路 M1a、自研 Agent 最小版、主机 12 项 + 数据库 20 项指标采集、配置下发与持久化联调、M1 验收。
- 阶段二已完成（M2 通过）：最小登录、首页/主机/数据库列表与详情、添加实例表单（直连测试/代理测试）、失联判定与“未知”显示、告警引擎（JUnit 12 项状态机测试 + 真实链路 E2E）与告警页/规则页、系统配置最小页、主机网络配置、字段核对清单。
- **阶段三已完成（M3 通过，2026-12-18）→ W0-B 结项**：验收用例映射（26 条）、全新隔离实例安装冒烟（22.2s）、主流程验收（27/27）、协议负例/幂等（13/13）、失败/恢复/持久化/配置下发/告警（34/34）、失联恢复真实计时（20/20）、fresh 页面走查（20/20）、安全/凭据/交叉鉴权（17/17）、JUnit 重跑（29/29）；第二轮页面对照（D1–D15 维持）；零依赖扫描 0 命中；文档/安装说明/已知问题/SBOM/Go-No-Go。
- 下一步（W1 起）：见 [W1 待办清单](docs/acceptance/W0B-M3-已知问题与W1待办_20261218.md)；范围外项（远程命令/批量执行/SMTP-Webhook/巡检/升级/RBAC/审计/多级汇总/API v2/离线补传等）按计划归 W1–W4。

## 阶段三验收重跑（fresh 实例，18081）

fresh 实例：测试机 `/home/demxdev/m3-fresh/`（opt/agent/secrets），schema `DEMX_M3`，由 `scripts/remote/m3_fresh_install.sh` 安装（先在 `m3-fresh/artifacts/` 用当前源码构建 Agent 离线包）。宿主机经 SSH 隧道把 18081 转发到本地后：

```powershell
$env:DEMX_M3_BASE="http://127.0.0.1:18081"; $env:DEMX_M3_ADMIN_PW_FILE="C:\Users\<user>\.dem-lab\m3-admin.pass"
$env:DEMX_EXAM_PASSWORD="<EXAMDB口令>"; $env:PYTHONUTF8="1"
python tests/m3_main_flow.py          # 27：主流程（Playwright）
python tests/m3_protocol_checks.py    # 由宿主机经 SSH 在测试机执行（见 evidence/M3/protocol_checks_console.txt）；也可在本机 python tests/...（需 BASE=18081）
python tests/m3_failure_recovery.py   # 34：失败/恢复/持久化/配置/告警
python tests/m3_liveness.py           # 20：失联/恢复真实计时（约 7 分钟）
python tests/m3_ui_walk.py            # 20：fresh 页面走查
python tests/m3_security_scan.py      # 17：API 安全/凭据/交叉鉴权/本机明文扫描
```

> 重跑会改变 fresh 实例的业务数据（新增样本、规则/事件等）；fresh 实例的 `service_key` 已被安全扫描旋转（掩码）；口令/密钥只存测试机 `m3-fresh/secrets/`（600）与宿主机非同步 `~/.dem-lab/m3-admin.pass`（600），不入仓库。`m3_fresh_install.sh` 的 SYSDBA 口令只从环境变量 `SYSDBA_PASSWORD` 传入，不落盘。

## 2026-12-18 下午返工（权威）

- 七类自审问题修复与结论见 [W0B_返工记录与GoNoGo_20261218.md](../W0B_返工记录与GoNoGo_20261218.md)。
- 变更摘要：`AuthFilter` 默认拒绝+拒绝编码/非规范路径（新增 `AuthFilterTest`）；`DirectDbTester` 禁止用已存凭据改 host/port/username/connectParams + `JdbcParams` 白名单（`DirectDbTesterTest`/`JdbcParamsTest`）；`service_key` AES-GCM 密文落库（`SystemConfigServiceTest`）；V003 `DB_INSTANCE.LAST_REPORT_AT` 与 API `lastReportAt/reportAgeSec`；Agent `install.sh` 原地安装修复+随包 DM JDBC 许可 `THIRD_PARTY_NOTICES.txt` + `scripts/build_agent_package.sh`；SBOM 重写（38 个 lib）；测试脚本与文档/证据更正。
- 返工后证据：`evidence/M3/` 全部重跑生成（6 套件 138/138、JUnit 39/39、18082 新隔离安装 23.6s）；初版证据归档到 `evidence/M3_prototype_20261218/`（作废）。
- 新发布物：server jar sha `b92975ce25fb23fe9680d82f7846c8efcee8635af618d22f08bda0c9b1569afb`；Agent 离线包 sha `b4f8e50536411a2c6630de9b07e8182726075ce1573d79a19ed8b2bcfe0a68de`。

## 第二轮复审（2026-12-18 下午，权威）

- 复审发现第一轮仍有缺口，已修复并重跑，见 [W0B_复审第二轮收口_20261218.md](../W0B_复审第二轮收口_20261218.md)。
- 追加修复：PUT /api/db-instances/{id} 改 host/port/username/connectParams 不带新口令 → 400 STORED_CREDENTIAL_BOUND；修改主机 innerIp 而仍有 DB 实例指向旧地址 → 409 HOST_IN_USE_BY_DB（不再静默改 DB 目标）；新增 HostValidator（IPv4/RFC-1123 主机名，拒绝 `? & / : ;` 等）用于直连/探针/创建/更新，Agent DbCollector 再次校验；JdbcParams 修 loginEncrypt 拼写并校验 timeout 范围与枚举值；service_key 密文升级为带用途 AAD 的 `enc:v2:`（启动时 v1/明文自动重封，迁移失败拒绝启动）；RequestLogFilter 加 @Order 先于认证过滤器（被拒请求也进访问日志）；DatabaseDetailPage 改用 lastReportAt；install.sh 校验 enroll-key/server-url 字符集并 0600 临时文件原子写；server.env.example 注释 DEMX_HOME、status.sh 读 server.env；安装说明补 V003/v2 与安全回归；m3_common.Api GET 对隧道瞬断重试；m3_liveness 异常退出可靠拉起 Agent。
- 第二轮结果：server `128405acd6e6da4d8e83cdaa854e4ccf9c56ab9d455076d86880f1bfcdd83540`（251 entries、38 lib）、Agent jar `d52b3605…`、离线包 `e657b93f…`；6 套件 **149/149**（main_flow 27、protocol 13、failure_recovery 34、liveness 20、ui_walk 20、security 35）、JUnit **48/48**（server 41 + Agent 7）；证据 `evidence/M3/`（新增 junit_r2_server_agent.txt、r2_runtime_probe.txt 等）。


## 第三轮复审收尾（2026-12-18 20:35，当前有效）

- 评审指出第二轮后的残余问题，已全部修复并重跑，见 [W0B_复审第三轮收口_20261218.md](../W0B_复审第三轮收口_20261218.md)。
- 修复：`install.sh` 改用 bash 内置 `case` 整串校验（拒绝含换行/任意非允许字符的 enroll-key、server-url；不再用按行匹配的 `grep -q`，不再用 sed，配置用逐行 bash 替换写出）；`HostValidator`/Agent `DbCollector.validHost` 拒绝非法 IPv4 写法（999.999.999.999、0177.0.0.1、纯整数、数字顶级标签）；Agent 侧也执行 `connectParams` 白名单/范围校验并默认 `socketTimeout=30000`；`HostsPage` 文案与 409 规则一致；主机网络 409 只拦截启用中且指向旧 inner IP 的实例；`DB_CREDENTIAL`/`AGENT_NODE`/`PROBE_TASK` 三类密文加用途 AAD 前缀 `enc:p1:`，`CryptoDomainMigrator` 启动迁移（失败拒绝启动），`service_key` 继续保持 `enc:v2:`；`RequestLogFilter` 清洗控制字符/Unicode 分隔符并截断；`server.env.example` 注释 DEMX_LOG_DIR、`start.sh/status.sh` 健康检查跟随 `DEMX_BIND_ADDRESS`、`start.sh` 预检 JDK；UI 走查导航/等待超时可经 `DEMX_UI_GOTO_TIMEOUT_MS` 放大。全部测试证据为 UTF-8；README/SBOM/验收文档数字更新到第三轮。
- 第三轮产物：server jar sha `567b96b754996afc88d13137dce213ff4d2d5a3fee7dba6e301f960375e9b680`（252 entries、38 lib、前端 `index-C5uNyg2h.js`）、Agent jar `cd8674a4da89ef22598817f2937f095bc91c94a3458e4b4400528e1e113f7cee`、离线包 `2021cdb66e604ee860f7dd5c223f3eb357c38cb996535951b32655d55ac4ddf0`。
- 第三轮结果：6 套件 **150/150**（main_flow 27、protocol 13、failure_recovery 34、liveness 20（186s/310s/27.4s）、ui_walk 20、security **36**）、JUnit **58/58**（server 49 + Agent 9）。

## W2 实现摘要（2026-12-19）

- **告警平台（V010）**：ALERT_TEMPLATE / ALERT_TEMPLATE_RULE / ALERT_CONFIG / ALERT_SILENCE / ALERT_EVENT_ACTION；ALERT_RULE 增加 CONFIG_ID / TARGET_RESOURCE_ID / TEMPLATE_RULE_ID（独立规则 CONFIG_ID IS NULL 完全保留）；ALERT_EVENT 扩展 ACTIVE / ACKNOWLEDGED / IGNORED / CLOSED / RESOLVED。模板 CRUD+复制+启停；配置把模板绑定 HOST/DB/PROCESS 并自动生成/同步规则（仅评估绑定资源；生成规则直接改 409 CONFIG_RULE_READONLY）；认领/忽略/关闭（行锁校验状态转换，非法 409，处理记录含操作人/时间/备注）；删除配置/模板后历史事件快照完整。静默 GLOBAL/CONFIG/RESOURCE，**只抑制通知入队，事件仍生成/更新**。
- **判定语义（W2.2）**：ACK/IGNORE 仍为未恢复（activeTotal 与 /api/alert-events?status=ACTIVE 同口径）；CLOSED 为终态，继续命中不重开，条件恢复清零连续计数但保持 CLOSED，新一轮连续命中可再产生新 ACTIVE；ERROR/NO_DATA 不推进不清零；模板/配置变更清计数留活动事件；仍用 W1 的 ALERT_STATE/行锁/快照。窗口聚合/AND-OR 复合条件**未做**（windowSec 必须 0、aggFunc=last，否则 400）。
- **通知（V011）**：NOTIFY_CHANNEL / ALERT_CONFIG_CHANNEL / NOTIFY_RECORD。SMTP（ESMTP+AUTH LOGIN+STARTTLS/SSL 代码）与 Webhook（POST/PUT/PATCH、headers、HMAC-SHA256 签名）；渠道配置 JSON 由 CryptoService 的 notify-channel 用途 AAD 加密（已加 CryptoDomainMigrator），GET 只返回掩码；SSRF 默认禁止 loopback/私网（显式 allowPrivate 可放行）；事件×渠道×转换唯一 DEDUP_KEY；W2Scheduler 每 5s JobLease notify_dispatch 领取到期记录，PENDING→SENDING→SENT/FAILED，指数退避、上限 notify_max_attempts、手工重试；失败不影响样本入库/评估。
- **进程监控（V012）**：PROCESS（HOST_ID、MATCH_TYPE=NAME/COMMAND/PID、MATCH_VALUE、ARGS_FILTER、COLLECT_FREQ）；Agent ProcessCollector 只读 /proc 采 process.exists / cpu.usage_percent / memory.usage_percent / threads / uptime_seconds，每进程独立槽（PROCESS 组）；不存在 exists=0(OK)+其余 NO_DATA，主机失联 UNKNOWN；多匹配选最早启动；主机授权/资源组授权自动覆盖其进程 + 直接 PROCESS 授权；/api/processes CRUD + /api/metrics/query?resourceType=PROCESS；页面 /processes。只读，不提供启停。
- **总览/云点图/SSE（W2.5）**：OverviewService 的 /api/dashboard/overview（增 processes 卡）、/api/dashboard/top-alerts、/api/dashboard/resource-map；与列表同查询源同权限范围；GET /api/events/stream SSE snapshot 摘要（权限上下文内计算、只推变化签名）+ EventSource 自动重连 + 定时轮询降级；首页新增进程总览、活动告警口径含 ACK/IGNORED。
- **基础大盘 & 主题（W2.6）**：/dashboard 资源总览、告警 TOP、资源云点图（HOST/DB/PROCESS 节点着色/点击下钻）；:root[data-theme=dark] 完整 token 覆盖；顶部主题按钮，localStorage demx.theme 持久化（刷新保持）。
- **深度监控（V013）**：DB_DEEP_SNAPSHOT（KIND/STATUS/ROW_COUNT/DATA_JSON/ERROR_TEXT）；Agent AgentDeepCollector 每 60s 采 SQL_STAT（V$SQL_STAT）、SQL_DETAIL（V$LONG_EXEC_SQLS）、INI（V$DM_INI）、INSTANCE_LOG（V$INSTANCE_LOG_HISTORY）、BACKUP（V$BACKUP_HISTORY）、JOB（V$JOBS_RUNNING）；POST /agent/deep-snapshots；查询 API /api/db-instances/{id}/deep-snapshots|{kind}|sql-stats|sql-details|ini|logs|backups|jobs|deep-history；数据库详情 6 个页签；保留期 snapshot_retention_days 默认 30 天（W2Scheduler 租约清理）。**数据库级 CPU/内存/IO/QPS(IN PL/SQL)/健康度仍不做（—）**，口径文档 docs/metrics/w2-deep-metric-spec.md。
- **文档**：[告警实体映射](docs/analysis/w2-alert-entity-mapping.md)、[W2 深度指标规格](docs/metrics/w2-deep-metric-spec.md)、[ADR-006](docs/adr/ADR-006-alert-templates-notifications-processes.md)、指标字典 §9（process）、协议 §10（processes / deep-snapshots）。
- **验证**：JUnit 186/186（首版）；w2_e2e 55/55、w2_security 27/27、w2_ui 16/16（首版）；W1 auth 回归 102/102；新隔离实例 18085（V001–V013 / 39 表 / 新目录/端口/密钥）；18083 原位升级计数一致。产物 sha256：server 418af965…、Agent 1f6a4a98…、离线包 1a3d56ce…。**首版经审批提出 7 项 P0，见下方“W2 审批整改”。**
- **W2 未做/遗留（见 W2-已知问题）**：窗口聚合/复合条件（P1）、数据库级 CPU/内存/IO/QPS(IN PL/SQL)/健康度（无口径→—）、通知用户/角色级接收人、JOB 仅运行时视图、SMTP STARTTLS/SSL 分支未 E2E、Windows 进程（W4）、独立 VM/DM 环境复验（沿用 W1-KI-01）。

## W2 审批整改（2026-12-19 晚）

首版交付（140022c / 7b29557，tag w2-accepted / w2-accepted-r2 记录）经审批提出 **7 项 P0 + 7 组 P1 + P2**，已全部整改，详见 [W2-审批整改记录_20261219.md](docs/acceptance/W2-审批整改记录_20261219.md)。

- **P0-1**：新增 `V014 ALERT_CLOSE_SUPPRESSION`（模板规则 id 就地更新 V014 也含）。CLOSED 不再被当未结事件；关闭后持续命中受抑制、不新建；条件恢复删抑制、计数清零，新一轮命中按 consecutiveTimes/durationSec 正常触发。补 consecutiveTimes=3 / durationSec 回归 JUnit。
- **P0-2**：dispose 先锁 ALERT_RULE 再锁 ALERT_EVENT，evaluateOne 在规则锁后对未结事件 FOR UPDATE（统一锁序），人工状态不再被并发评估回写覆盖。
- **P0-3**：模板 create/update/copy/delete、通知渠道 create/update/delete/test、GLOBAL 静默 均 requireSuperAdmin；取消静默按作用域对象范围校验；通知记录/重试按关联事件资源对象范围（AlertEngine.canViewEvent）；配置生成规则列表/详情按 targetResource 过滤。
- **P0-4**：SMTP from/recipients 严格邮箱校验（禁 CR/LF/<>）；SSRF 在保存时与**每次发送前**复验（allowPrivate=true 需超管创建）；SMTP SSL/STARTTLS 设置 SSLParameters endpoint identification=HTTPS。
- **P0-5**：SSE tick 用 AuthService.validateSessionById 只读复验（登出/过期/禁用立即断开）+ 最新权限重建；全局 200 / 单会话 8 连接上限（429 SSE_LIMIT）；subscribe 不再调用全量 tick、不污染请求线程 AuthContext。
- **P0-6**：模板规则编辑按 id 就地更新（保留 TEMPLATE_RULE_ID），仅增删差异项；前端回传规则 id；活动事件不被误关，无孤儿规则。
- **P0-7**：AlertTabs 增加“通知渠道/通知记录”入口（7 页签）；Notify 页面统一 AlertTabs；后端空 url 保留旧 url、空 headers 保留旧 headers；UI 编辑 Webhook 不再 400/清 headers。
- **P1/P2**：逻辑删除后同名重建（V014 drop NAME 唯一索引→(NAME,DELETED_AT)）；资源删除级联清理不再要求 alert.manage（内部专用入口）；PROCESS 直授/资源组成员支持；处置时间/操作人读回；乱序样本忽略；进程状态 process_invalid_time 新鲜度；Agent Deep jdbcUrl、CPU 基线 pid+starttime、retain、/proc IOException→ERROR、深度快照批次事务+时钟偏差；notify-channel 用途隔离测试；大盘趋势不再死代码、/dashboard 用 dashboard 刷新、导航/crumb、PROCESS 标签；（详见整改记录 §3）。
- **整改后验证**：JUnit **196/196**（server 163 + Agent 33）；w2_e2e 55/55、w2_security 27/27、**w2_review 38/38**、w2_ui **22/22**；18085 V014 迁移 + 18083 升级 V014、计数一致；W1 auth/e2e 回归见 evidence/W2/w1_regression_review/。
- **整改后产物** sha256：server `d532f56c9fcdaabe30119a83575210ac27dde9d0120f37669d135a1c5878c4b4`；Agent `3629bf48258793a5d6d2d697475b6f5860e3b298bb1acf6688fc310f4b94c7e5`；Agent 离线包 `9983ef30ffabb2925118245f090c2a1a41df21565fc1f7301f734609995e2158`。
- **新残余 W2-KI-18**：SSRF 发送前复验后 HttpClient 仍会再解析 DNS（未钉死 IP），DNS rebinding TOCTOU 理论窗口保留；SMTP TLS E2E 夹具仍缺（W2-KI-06）。

## W2 二审尾项整改（2026-12-19 更晚）

二审结论：**通过（W2 Gate 通过，可进入 W3）**，提出 3 个轻微尾项，已全部修复并推送：
1. 删除 PROCESS（`delete` / `deleteByHost`）时清理资源组成员与角色资源直授（`removeResourceReferencesOnDelete("PROCESS", id)`）。
2. TEST 通知记录重试 `requireSuperAdmin("alert.manage")`（与 testChannel 一致）；事件通知记录仍 alert.manage + 对象范围。
3. 模板页/通知渠道页写按钮 `can('alert.manage') && me.superAdmin`；非超管新建静默无 GLOBAL 选项、GLOBAL 静默行无取消按钮。
4. 额外修复 SSE：每 tick 发 keepalive 注释清理已关闭旧连接；单会话上限 16（全局 200）。流程：已发布迁移 V001–V014 原样未改（不再改已发布迁移含注释）。
- 验证：JUnit **200/200**（server 167 + Agent 33）；w2_e2e 55/55、w2_security 27/27、w2_review **51/51**、w2_ui **26/26**；W1 auth/e2e 回归（18083 尾项版）见 evidence/W2/w1_regression_review2/。
- 产物 sha256：server `88f2abef0330903cd22b65554fa1c921c710981573f69a964bc3713b0e37eb9a`；Agent `3629bf48258793a5d6d2d697475b6f5860e3b298bb1acf6688fc310f4b94c7e5`；离线包 `ca8969b50952c99085e4ddd0dbed5074c90ce8967a71b9e5d8b92444126d6d0c`。
- 详见 [W2-二审尾项整改记录_20261219.md](docs/acceptance/W2-二审尾项整改记录_20261219.md)。