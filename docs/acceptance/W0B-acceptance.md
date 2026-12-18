# W0-B 验收用例表（3.1 验收用例映射 → 阶段三实测结果）

> **2026-12-18 返工与复审最终更正（第三轮）**：本文件正文是初版（131/131、17/17、39 个依赖、M3 Go）的历史记录，**初版结论作废**。经三轮返工后的有效结论/数字以 [W0B_复审第三轮收口_20261218.md](<../../../W0B_复审第三轮收口_20261218.md>) 及 `evidence/M3/` 最新重跑证据为准：6 套件 **150/150**（main_flow 27、protocol 13、failure_recovery 34、liveness 20、ui_walk 20、security **36**）、JUnit **58/58**（server 49 + Agent 9）、18082 新隔离安装通过；新 server jar sha `567b96b7…e9b680`（252 entries、38 lib、前端 `index-C5uNyg2h.js`），service_key `enc:v2:`、DB/Agent/Probe 密文 `enc:p1:`。正文中与本更正冲突处以更正为准。

- 日期：2026-12-18（Asia/Shanghai）
- 依据：[W0B_执行计划_20261217.md](<../../../W0B_执行计划_20261217.md>) §1–§3、[W0B_技术设计方案_20261217.md](<../../../W0B_技术设计方案_20261217.md>) §10、[DEM 功能对齐平台代码编写计划 §8.1](<../../../DEM功能对齐平台_代码编写计划_v1.md>) 第 2–4 条（W0-B 最小闭环）、[W0A 行为取证清单](<../../../_调研_20261216/w0a/ui-field-checklist.md>)
- 证据目录：`southgrid-dem/evidence/M3/`（本轮阶段三实测）；`evidence/M1/`、`evidence/M2/`（阶段一/二证据，复核见 [M2 复核记录](<W0B-M2-阶段二复核记录_20261218.md>)）
- 环境：**全新隔离验收实例** — fresh 平台 `http://127.0.0.1:18081`（`/home/demxdev/m3-fresh/opt`），元数据 schema `DEMX_M3`（DEMXDB 5237，全新空 schema），fresh 自研 Agent `/home/demxdev/m3-fresh/agent`（新 agent.key/state），EXAMDB 5238 仍为参照监控对象；主实例 18080（阶段二现场）保持不变、仅用于阶段二复核与交叉鉴权。官方 DEM/DEMDB 未启动。
- 数字（第三轮，当前有效）：E2E/API/安全断言 **150/150**（main_flow 27、protocol_checks 13、failure_recovery 34、liveness 20、ui_walk 20、security_scan **36**）+ JUnit **58/58**（server **49** + agent **9**）+ 全新隔离安装 18082 冒烟 1 轮（`fresh_install.txt`）。初版 131+29、第一轮 138+39、第二轮 149+48 均作废。

## 1. 用例总表

| 用例号 | 来源 | 步骤（摘要） | 预期 | 证据文件 / 截图 | 结果 |
|---|---|---|---|---|---|
| **A-01** | 计划 §3.2 / 设计 §10-1 | 全新空 schema `DEMX_M3` + 新安装目录 + 新端口 18081 + 新密钥，按发布物（server jar 6baa0b3c…、自研 Agent 离线包 99946143…）启动平台，启动自研 Agent | 平台 health UP；自动迁移 001/002、15 表；Agent 自动注册 AGENT_NODE=1 HOST=1 ONLINE；不装/不启动官方 DEM/dmagent | `fresh_install.txt`（start 10:26:15、install 22.2s、health、迁移 VERSION 001/002、TABLES 15、AGENT_NODE 1、HOST 1、INNER_IP、agent sockets 0、官方进程 0、600 权限）、`fresh_agent_package_build.txt` | ✅ 通过 |
| **A-02** | 计划 §3.2 / 设计 §10-1 | 新管理员（新口令）登录；未登录访问 `/api/hosts` | 登录 200；未登录 401；会话 Cookie HttpOnly+SameSite=Strict | `fresh_install.txt`（auth_login_http=200、unauth_api_hosts_http=401）、`security_scan_result.json`（15 个端点 401）、`main_flow_result.json`（登录/自动注册） | ✅ 通过 |
| **A-03** | 计划 §3.2 | 缺网络/空库基线页面 | 新环境初始：首页主机 1 正常、数据库 0 显示空态 `--` 不显示假 0；添加实例主机下拉自动带出 inner_ip | `main_flow_result.json`（空库基线 2 项 + 主机下拉）、`screens/fresh_01_home_empty.png`、`fresh_03_databases_empty.png`、`fresh_04_db_add_form.png` | ✅ 通过 |
| **B-01** | 计划 8.1 第 4 条 / 设计 §10-2 / §3.3 | 页面“添加 → 单实例表单”填 EXAMDB（DM8、SYSDBA、5238、EXAMSVR）；测试下拉 **直连测试**：错口令、错端口 5239、正确口令 | 错口令 FAILED + 原因“用户名或密码错误”；错端口 FAILED + connection refused；正确 SUCCESS + `DM Database Server x64 V8`；页面不含明文口令 | `main_flow_result.json`（directWrongPassword/WrongPort/Success）、`screens/fresh_05_direct_wrong_password.png`、`fresh_06_direct_success.png` | ✅ 通过 |
| **B-02** | 同上 / 设计 §10-2 | **代理测试**（经 fresh 自研 Agent 探针）：错口令、错端口、正确口令 | 错口令 FAILED“用户名或密码错误”；错端口 FAILED refused；正确 SUCCESS“EXAMSVR (DM Database Server x64 V8)”（实测 0.95s） | `main_flow_result.json`（probeWrongPassword/WrongPort/Success）、`screens/fresh_07_probe_failed.png`、`fresh_08_probe_success.png` | ✅ 通过 |
| **B-03** | 设计 §10-2 负例 | 直连测试不可达地址 10.255.255.1；代理测试同地址 | 直连 `success=false` + `SocketTimeoutException: Connect timed out`（7.43s）；代理 `FAILED`“连接超时（超过 5000ms）”（7.35s） | `main_flow_result.json`（directUnreachable/probeUnreachable） | ✅ 通过 |
| **B-04** | 计划 §3.3 / 设计 §10-2 | 保存并关闭：新实例写库 → Agent 下一周期采集 | DB_INSTANCE 新增 EXAMDB（hasPassword=true、无明文、默认频率 60/60/600/60）；保存首态 UNKNOWN → **16.9s** 后 ONLINE；主机 12 项 + DB 20 项指标 OK 入库；`/api/samples` 有真实 OK 样本；凭据密文长度 52；迁移 001/002 | `main_flow_result.json`（保存/ONLINE/样本/API 详情）、`screens/fresh_09_db_list_unknown.png`、`fresh_10_db_list_online.png` | ✅ 通过 |
| **B-05** | 计划 §3.3 / 设计 §10-2 | 页面查看数据库列表/详情 | 列表“正常”+OPEN/NORMAL/会话/TPS/QPS；详情 20 项指标、用户名可见、密码“已加密保存”不回显 | `main_flow_result.json`、`screens/fresh_10_db_list_online.png`、`fresh_11_db_detail.png` | ✅ 通过 |
| **B-06** | 计划 8.1 第 4 条 / §3.3 | 控制面下发凭据与对象给 Agent（全新实例） | 新实例无需重启平台/Agent 即由 Agent 主动拉取配置并开始采集（UNKNOWN→ONLINE 16.9s）；配置版本随保存递增 | `main_flow_result.json`（onlineAfterSec、DB_INSTANCE 记录）、`20_m3_sql_evidence.txt`（CV=11、COLLECT_CONFIG） | ✅ 通过 |
| **C-01** | 计划 §3.4 / 设计 §10-4 | 页面/API 配置告警规则（db.sessions.total >= 1，连续 2 次，WARN） | 201；连续第 2 次才建 1 条 ACTIVE（event id 1780，consecutiveCount=2、triggerValue=1.0、startedAt 10:49:12）；第 1 次无事件 | `failure_recovery_result.json`（rule/eventAtTrigger） | ✅ 通过 |
| **C-02** | 计划 §3.4 | 重复命中去重 | 仍 1 条事件、同一 id，consecutiveCount 2→3（去重合并，不刷屏） | `failure_recovery_result.json`（eventAfterDedupe） | ✅ 通过 |
| **C-03** | 计划 §3.4 / 设计 §10-5 | ACTIVE 事件存在时重启 fresh 平台 | health UP；同一 ACTIVE 事件 id 1780、计数 4，不丢；旧会话 401 需重登 | `failure_recovery_result.json`（平台重启、eventAfterRestart） | ✅ 通过 |
| **C-04** | 计划 §3.4 / 设计 §10-4 | 临时改错 EXAMDB 口令 → 采集失败（ERROR） | 样本 status=ERROR、value=null、有 error 文本（“DMException: 用户名或密码错误”）；DB_INSTANCE=ERROR；连续 6 条 ERROR 样本；**事件仍 ACTIVE、id 不变、计数不变（4）、事件总数仍 1**（不消警、不误报） | `failure_recovery_result.json`（errorSample/eventDuringError/eventAtFirstError）、`20_m3_sql_evidence.txt`（ERROR_WITH_VALUE=0、NO_DATA_WITH_VALUE=0、ERROR_WITHOUT_TEXT=0） | ✅ 通过 |
| **C-05** | 计划 §3.4 | 恢复正确口令 | 样本回 OK（value 非空）、DB 回 ONLINE、lastError 清空、仍同一 ACTIVE 事件 id（未重复建） | `failure_recovery_result.json`（recoveredSample/eventAfterRecover） | ✅ 通过 |
| **C-06** | 计划 §3.4 / 设计 §10-4 | 阈值 1→999 后正常样本（会话数 1~2）不再命中 | 自动 RESOLVED、resolvedAt 10:50:33、lastValue=1<999、consecutiveCount=0；无 ACTIVE；历史事件保留 1 条；停用规则 enabled=false 留证 | `failure_recovery_result.json`（eventResolved/ruleFinal）、`20_m3_sql_evidence.txt`（ALERT_RULE 1743 ENABLED=0；ALERT_STATE=0） | ✅ 通过 |
| **C-07** | 计划 §3.4 | 停 fresh Agent → 180s 主机失联、300s 数据库失联 → 起 Agent 恢复 | 首次观测 UNKNOWN 时服务端 `heartbeatAgeSec`=189s（180<age≤200）；DB 失联观测时刻距最后上报 310.9s（300<Δ≤320）；主机 UNKNOWN 时 DB 仍 ONLINE（两阈值独立）；期间页面“未知”+数值“—”（无 %、无正常）；首页计数一致；离线代理测试 1.18s 立即 `AGENT_OFFLINE`；启动后 23.1s 三态回 ONLINE、新样本继续、代理测试 SUCCESS | `liveness_result.json`（hostUnknownState/dbUnknownState/timeline/probeWhileOffline/recovered/probeAfterRecover）、`screens/offline_*.png`、`offline_db_*.png`、`recovered_*.png` | ✅ 通过（见 §3 计时口径说明） |
| **C-08** | 计划 §3.4 / §1.7 | 平台重启后样本/配置/告警不丢；Agent 重启不重复注册 | 重启前后 SQL 计数一致（样本 577、批次 52、AGENT 1、DB 1、CV 7）、重启后新样本继续；Agent 重启后 AGENT_NODE 仍 1、agentId 不变（40b0eba6…）、样本数继续增长 | `failure_recovery_result.json`（before/afterPlatformRestart、Agent 重启、newSampleAfterPlatformRestart） | ✅ 通过 |
| **C-09** | 计划 1.7 / §3.4 | 采集频率配置下发：gather_db_stat_freq 60→10s → 还原 60 | PUT 返回 configVersion 递增（7→8）；变更后 db.stat 实际样本间隔 10.13/10.1/10.09s（4 个连续样本），证明 Agent 采纳新配置；还原 60（8→11） | `failure_recovery_result.json`（freqChange：samplesAfterChange 4、gapsSec） | ✅ 通过 |
| **C-10** | 计划 §3.4 / §1.4 | 重复 batchId、超时间窗、错误密钥、错误注册密钥、ERROR 带值/无文本（协议负例） | 重复 batchId → 200 DUPLICATE、SQL 仅 1 条样本、DUP=1；-10 分钟 collectedAt → 400 TIME_OUT_OF_WINDOW + REJECTED_TIME 1 条、样本 0；ERROR 带 value/无 text → 400 INVALID_BATCH；错误 agentKey/未注册 agentId → 401；新 key+错 enroll key → 403 ENROLL_DENIED 且 AGENT_NODE/HOST 仍 1 | `protocol_checks_result.json` 13/13、`20_m3_sql_evidence.txt`（INGEST_BATCH ACCEPTED 105 + REJECTED_INVALID 2 + REJECTED_TIME 1） | ✅ 通过 |
| **D-01** | 计划 8.1 第 2–4 条 + §3.5 | Playwright 逐页截图走查 fresh 实例：登录/错误口令/首页/主机列表/主机详情/数据库列表/数据库详情/告警事件/告警规则/系统配置/配置网络弹窗/添加实例表单/测试下拉/退出 | 20/20 项断言通过；12 项主机指标行、20 项 DB 指标行、表单字段与官方未实现字段标注、service_key 掩码、无未预期 console error、无 5xx | `ui_walk_result.json` 20/20、`screens/m3_01…m3_13*.png` | ✅ 通过 |
| **D-02** | 计划 8.1 第 13 条 / §3.5 | 与 W0-A 官方截图/`ui-field-checklist.md` 逐页对照（M3 第二轮） | 与 M2 第一轮一致；列名/顺序/字段/状态/弹窗层级对齐，差异 D1–D15 维持处置结论，无新增阻断差异 | [页面对照清单（M3 第二轮）](<W0B-M3-页面对照清单_20261218.md>)（对照 `screens/m3_*.png` ↔ `_调研_20261216/w0a/screens/*.png`） | ✅ 通过 |
| **E-01** | 计划 §3.6 / 设计 §10-7 | 零依赖扫描：发布 jar、Agent 离线包、运行进程/端口、官方进程 | 第三轮返工后 server jar 252 entries、Agent jar 1188 entries：官方条目（dem.war/dmagent/dmdem/com/dameng/dem）0；BOOT-INF/lib 38 个 jar均为 Spring/Tomcat/Jackson/Logback 等 + 登记过的 `DmJdbcDriver8-8.1.4.jar`；Agent 包仅自研 class + DmJdbcDriver.jar；官方进程 0；32156/6363/6364 无监听 | `scan_vm.txt` §1–§4、[SBOM](<W0B-M3-SBOM_20261218.md>) | ✅ 通过 |
| **E-02** | 计划 §3.6 | 端口：Agent 无入站监听；平台仅绑定 127.0.0.1 | fresh/main Agent 监听 socket 均 0；18080/18081 仅 `[::ffff:127.0.0.1]`；5237/5238 为 DM8 实例 | `scan_vm.txt` §1、`20_m3_sql_evidence.txt` 节选 | ✅ 通过 |
| **E-03** | 计划 §3.6 | 凭据与密钥：文件权限、库内密文、service_key 掩码/旋转不回显、日志无明文 | env/agent.properties/state/secrets 全部 600；`PASSWORD_ENC` 为 `enc:p1:` 密文（LEN 52 ≠ 明文）；service_key 库为 `enc:v2:`（AES-GCM+用途 AAD，LEN 87），GET only `******`，PUT 响应无 configValue、新值；旋转后 fresh server.log/server.out 命中 0；7 个 API 字段扫描 118 个键无敏感明文；VM 侧 17 个真实口令模式 ×225 文件命中 0；本机 4 个真实口令模式 ×269 文件命中 0 | `security_scan_result.json` 24/24、`scan_vm.txt` §2/§5/§6 | ✅ 通过 |
| **E-04** | 计划 §3.6 | 平台与 Agent 密钥一致/不一致两条路径 | 交叉鉴权：fresh 自己身份→18081 200，到 main 18080 → 401；main 身份→main 200，到 fresh → 401；两个实例 agentKeyMasked 不同 | `security_scan_result.json`（crossAuth） | ✅ 通过 |
| **F-01** | 计划 §3.7 | 文档：验收记录、部署/安装说明最小版、已知问题清单、W1 待办、SBOM、状态更新 | 见 `docs/acceptance/W0B-M3-*`、`docs/deployment/W0B-安装说明.md`、`docs/acceptance/W0B-M3-已知问题与W1待办_20261218.md`；README/计划/设计状态更新 | 本轮提交 | ✅ |
| **F-02** | 计划 §3.8 | Go/No-Go（M3） | 上表全部通过或有明确处置；未发现阻断项 | [W0-B M3 阶段三验收记录](<W0B-M3-阶段三验收记录_20261218.md>) §结论 | ✅ Go |

## 2. 与 M1/M2 已有证据的关系

- 阶段一（M1）证据 125 条断言、阶段二（M2）146 条 E2E + 22 JUnit 经 [M2 复核记录](<W0B-M2-阶段二复核记录_20261218.md>) 程序重算与现场复核通过；本轮**不重复**以 M1/M2 证据充当 M3 结果，而是在新环境重新走通 3.2–3.4，并对 regressions 重跑 JUnit（server 22 + agent 7）。
- M2 的 `TIMEOUT` 探针路径（Agent 在线但未回传）由 `evidence/M1/09_probe_timeout.json` 与 M2 `liveness`/`form_e2e` 覆盖；M3 fresh 实例覆盖 SUCCESS 3 / FAILED 3 / AGENT_OFFLINE 2 三类（`20_m3_sql_evidence.txt`）。
- W0-B **不做**（沿用执行计划 §5）：远程命令、批量执行、SMTP/Webhook、巡检、升级、RBAC/审计、多级汇总、DEM API v2、Agent 离线补传——不列入本验收表，不声称已验证。

## 3. 计时口径说明（C-07）

- 阈值判定依据服务端自己记录的时间：主机/Agent 用 `LAST_HEARTBEAT_AT`（180s），数据库用 `DB_INSTANCE.UPDATED_AT`（最后一次上报刷新，300s）。
- 脚本的第一次 3.4 计时把基准取了 `stop.sh` 调用前快照，而 `stop.sh` 优雅停 JVM 约 10s 期间 Agent 仍可能再发一次心跳，导致“自快照起 elapsed”偏小（173.5s）被误判 FAIL；第二轮把基准改为**首次观测到 UNKNOWN 时服务端返回的 `heartbeatAgeSec`（189s）**与 **`dbUpdatedAt`→观测时刻（310.9s）** 后两项均满足阈值定义（>180、>300 且在 5s tick + 3s 轮询粒度内），`liveness_result.json` 已按此记录并注明 `rescoringNote`；脚本 `tests/m3_liveness.py` 已改为使用同一口径。页面行为、状态翻转顺序、恢复计时不受影响。
- M2 阶段实测（188.7s/306.5s）与 M3 一致；差异来自测量起点不同（M2 从 `stop.sh` 返回后起算），非产品行为差异。
