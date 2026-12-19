# evidence/W1 索引（W1 验收证据）

- 生成时间：2026-12-19 01:15（初始交付 `e218d3c`）；**2026-12-19 02:19–03:19 独立审批 P0 补丁后全部重跑并覆盖本目录对应结果**（见 `W1-审批整改记录_20261219.md`）。全部为脚本/命令实际输出；文本证据全部 UTF-8 无 BOM（初始 11 个 UTF-16LE 已转码）。
- 对应验收记录：`docs/acceptance/W1-阶段验收记录_20261219.md`；已知问题：`docs/acceptance/W1-已知问题_20261219.md`。
- 环境：W1 fresh 隔离实例 18083（schema `DEMX_W1`，目录 `/home/demxdev/w1-fresh`，新端口/新密钥）；TLS fresh 实例 18084（`DEMX_W1TLS`，自签证书 + 显式 trustStore）；升级后旧 W0-B 实例 18081（`DEMX_M3`，原位升级 V004–V008）。归档 `evidence/M1–M3` 未改动。

## 顶层

| 文件 | 内容 / 来源 |
|---|---|
| `junit_final_server_agent.txt` | 最终 JUnit 完整汇总（`mvn -B -o … test` 输出）：server **147/147**、Agent **29/29**，共 **176/176**（二次复审小修后；此前 175/175、161/161 的历史记录见 git 历史）；含 jar sha256 |
| `instance_evidence.txt` | 测试机环境（Kernel/内存/磁盘/JDK/Maven）、三个实例的进程/监听/文件权限、18083 与 18084 与 18081 的 SCHEMA_VERSION/表数/Agent/样本/汇总等 SQL 证据 |
| `migration_evidence.txt` | 18081 升级 V004–V008 应用日志（3 already applied, 5 newly applied）、18084 新 schema V001–V008 全新建表日志、升级 pre/post 计数 |
| `upgrade_pre_post_counts.txt` | 升级前后表计数对照表（6843 样本等全部保留） |
| `w1_auth_rbac_result.json` / `_console.txt` | `tests/w1_auth_rbac.py` **102/102**：匿名/绕过、CSRF 负例、角色/用户/资源组/动态授权/对象范围（列表/详情/指标/样本/overview/命令/写操作 17 处 403+DENIED 审计）、首改密/禁用/重置、锁定/IP 节流、重启恢复、logout、审计无明文/BCrypt |
| `w1_e2e_result.json` / `_console.txt` | `tests/w1_e2e.py` **60/60**：EXAMDB 12 新 DB 指标真实 OK、错误口令负例、24h 夹具 5m/1h/12h 逐桶独立复算、文本/空档/重跑幂等、自动粒度、告警快照/逻辑删除/归档/并发、dashboard 口径、命令 ping/sync/collect、幂等/取消/旧 Agent 兼容 |
| `w1_tls_result.json` / `w1_tls_console.txt` | `tests/w1_tls.py` **14/14**（补丁后重跑；可重复运行；负例为读取归档的真实断言）：自签默认校验失败；HTTPS 登录 Cookie HttpOnly+Secure+SameSite=Strict；明文访问 TLS 端口 400；HTTPS 首次改密/重登/上报/命令回执全链路 |
| `w1_tls_agent_negative.txt` | 未配置 `tls.truststore` 的独立 Agent 对自签 HTTPS 报 `SSLHandshakeException … PKIX path building failed`，不注册；受信 Agent 仍在线 |
| `w1_ui_result.json` / `w1_ui_console.txt` | `tests/w1_ui_walk.py` **35/35**（补丁后重跑；页面创建的命令捕获 id 并断言该行 `data-command-status=SUCCEEDED` 且含 PONG；用户管理可见新建用户；Playwright Chromium 1600×900，真实 18083）：登录/错误提示/首页/菜单/角色、主机列表磁盘等待两列+分组/编辑、主机详情新指标+趋势切 raw、数据库新指标列/详情、远程命令页新建 ping→回执可见、用户/角色/资源组/审计（筛选/详情）、普通用户首次改密→受限主机列表/隐藏系统入口/无管理按钮/直接访问被拦、无未预期 console error/无 5xx |
| `w1_host_admin_result.json` / `_console.txt` | `tests/w1_host_admin.py` **24/24**：主机编辑校验与回显、资源组 CRUD+主机分组替换（不触碰 DB 成员/去重/未知组 400）、有 DB→409 HOST_HAS_DB、无 DB→DELETE 200 且清 Agent/组成员/保留 DB 成员、审计 host.update/group.membership.replace/host.delete |

| `w1_patch_security_result.json` / `w1_patch_security_console.txt` | **审批 P0 专项 E2E（补丁新增）56/56**（`tests/w1_patch_security.py`）：① test-connection 受限用户 403（存凭据/ad-hoc/不存在 id），管理员直连成功与 ad-hoc 失败均写审计；② OPERATOR 不再含 group.manage，带 group.manage/user.manage/role.manage 的自定义角色非 superAdmin 的 13 类写操作全部 403 且组/成员/角色未被篡改；③ 改密失败/资源组越权的事务回滚后 FAILURE/DENIED 审计仍存在；④ 伪造 XFF 不改变审计 IP、换 XFF 不能绕过 IP 节流（第 11 次 429）；⑤ 启用规则改 metric→旧 ACTIVE 自动 RESOLVED 且快照不变，管理员可读已删资源历史事件（非管理员 403）；⑥ 过期 10s 命令在 Agent 重启后 EXPIRED/attempts=0，新命令仍 SUCCEEDED/PONG |
| `w1_patch_regression_summary.txt` | 补丁后 VM 上顺序回归摘要（host_admin 24/24、e2e 60/60、auth_rbac 102/102；TLS 首次 13/14 为读取旧 UTF-16 归档残留，转码后重跑 14/14，见 `w1_tls_result.json`） |

| `screens/w1_01_login.png … w1_24_restricted_system_denied.png` | 24 张 W1 页面截图（真实 18083；见下表） |
| `w0b_regression/` | W0-B 回归（升级后 18081）**151/151**：`main_flow_result.json` 27/27、`protocol_checks_result.json` 13/13、`failure_recovery_result.json` 35/35、`liveness_result.json` 20/20、`ui_walk_result.json` 20/20、`security_scan_result.json` 36/36；各自 console；`screens/` 34 张（m3_ui_walk 输出） |

### 24 张 W1 截图

`w1_01_login`, `w1_02_login_error`, `w1_03_home_admin`, `w1_04_user_menu`, `w1_05_hosts`, `w1_06_host_edit`, `w1_07_host_detail`（full）, `w1_08_host_trend_raw`, `w1_09_commands`, `w1_10_command_ping_done`, `w1_11_databases`, `w1_12_db_detail`（full）, `w1_13_system_users`, `w1_14_system_roles`, `w1_15_system_groups`, `w1_16_system_audit`, `w1_17_audit_filtered`, `w1_18_force_change_password`, `w1_19_relogin_notice`, `w1_20_restricted_home`, `w1_21_restricted_menu`, `w1_22_restricted_hosts`, `w1_23_restricted_host_detail`, `w1_24_restricted_system_denied`（均为 `.png`）。

## 未放入证据的敏感材料（按红线）

- 测试口令/主密钥/注册密钥/Agent key/TLS keystore 口令均不在仓库与证据中：宿主非同步 `~/.dem-lab/w1/`（`admin-init.pass` 已因首次改密失效；`admin.pass`、`exam.pass`、`tls-admin.pass` 等）与测试机 `w1-fresh/secrets/`（600）、`w1-tls/tls/keystore.pass`（600）、`~/.dem-lab/w1/`（600）。
- `w1_auth_rbac_result.json` / `w1_e2e_result.json` 等 JSON 中的 detail 字段不含口令/令牌明文；日志与响应均未回显（见 `_console.txt` 与安全扫描 0 命中）。
