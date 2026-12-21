# R1（安全与阻断）验收证据索引

- 仓库基线：`southgrid-dem` HEAD `36aa8c7`（G1 `4f123e2` + G2 `d8db022` 及两次哈希回填之后），`main`，开工时工作树干净。
- 执行日期：2026-12-21 晚至 2026-12-22 凌晨（Asia/Shanghai）。
- 环境：Kylin 测试机 `kylin10`（`/home/demxdev/w4-lead` 为 R1 同步工作区），JDK `17.0.21.1+2`，Maven `3.9.16`，DM8 元库 `127.0.0.1:5237`。
- E2E 使用**全新空 schema `DEMX_R1`**（未复用 W1–W4 的任何业务数据），新端口 `18088`，`DEMX_AUTH_ENABLED=true`、`DEMX_TRUSTED_PROXIES=127.0.0.1`，随机生成的 master/enroll/管理员/受限用户口令只保存在测试机 `/home/demxdev/r1-e2e/secrets/`（600，未入仓库）；证据中不含口令/密钥。
- E2E 服务 jar：`/home/demxdev/r1-e2e/opt/app/southgrid-dem-server.jar`，sha256 见 `server_meta.txt`；由 R1 工作区 `mvn -B -f apps/server/pom.xml -DskipTests package` 打出（仅跳过测试打包，不代表测试结果；测试另见下）。

## 1. 自动化测试与构建

| 项 | 命令 | 结果 | 证据 |
|---|---|---|---|
| R1 新测试在**旧代码**上先失败（server） | 基线 HEAD 源码（`git archive` 导出）+ 新测试 → `mvn -B -o -f apps/server/pom.xml -Dtest=W3LogicTest,TrustedProxyTest,AuthFilterTest,AlertEngineTest,DemV2ControllerTest test` | 56 个中 12 个失败（TrustedProxyTest 3、AlertEngineTest 3、W3LogicTest 1、AuthFilterTest 3、DemV2ControllerTest 2）| `baseline_red_summary.txt` |
| R1 新测试在**旧代码**上先失败（agent） | 同上基线源码 + 新测试 → `mvn -B -o -f agents/demx-agent/pom.xml -Dtest=AgentSqlGateTest test` | 5 个中 4 个失败（块注释绕过被放行、字面量 into 被误拒、未闭合注释被放行等）| `baseline_red_summary.txt` |
| server 全量测试（修复后） | `mvn -B -f apps/server/pom.xml test`（`/home/demxdev/w4-lead`） | **Tests run: 288, Failures: 0, Errors: 0, Skipped: 0**；BUILD SUCCESS | `mvn_server_test_summary.txt` |
| Agent 全量测试（修复后） | `mvn -B -f agents/demx-agent/pom.xml test` | **Tests run: 80, Failures: 0, Errors: 0, Skipped: 6**；BUILD SUCCESS（6 个 skipped 为既有 Windows-only 用例在 Linux 跳过）| `mvn_agent_test_summary.txt` |
| 服务端打包 | `mvn -B -f apps/server/pom.xml -DskipTests package` | BUILD SUCCESS | `mvn_server_package_summary.txt` |
| web 构建 | `apps/web` 下 `npm run build`（`tsc --noEmit && vite build`） | 通过；产物 `dist/assets/index-zTxedInF.css` 39,249 字节、`index-AMjhhNS8.js` | `css_build_check.txt` |
| 构建 CSS PostCSS 断言 | 解析 `dist/assets/index-zTxedInF.css` | 无 `+:` 选择器；`:root[data-theme=dark]` 规则存在且含 `--bg=#0d131f`、`--card=#151e2d`、`--text=#dbe4f3` 等 28 个变量；`color-scheme: light/dark` 存在；`.alert-total-num`/`.stat-box-value`/`.metric-tile-value`/`.kv-grid dd`/`.trend-toolbar`/`.json-block`/`.card-title` 7 条语义声明无硬编码浅色 | `css_build_check.txt` |
| 空白/补丁检查 | `git -C southgrid-dem diff --check` | exit 0 | 见整改记录 |

说明：`R1DashboardAccessTest` 依赖 R1 新注入的 `PermissionService`（旧 `DashboardService` 构造器没有该参数），在旧代码上表现为编译错误而非行为失败；R1.4 的 `AlertEngineTest.canViewEventHonorsDomainViewPermissionForHostAndDbEvents` 与 R1.1 的 `operatorWithAlertManageCannotWriteIndependentRules` 等行为用例在旧代码上实际失败（见 `baseline_red_summary.txt`）。

## 2. 真实 HTTP 验收（新库 DEMX_R1，端口 18088）

脚本 `r1_e2e.py`（运行于测试机；`/home/demxdev/r1-e2e/secrets/` 读取临时口令）对 `http://127.0.0.1:18088` 执行并产出 `r1_e2e_summary.json` / `r1_e2e_stdout.txt`：**42/42 通过**（第二轮；首轮 41/45 中 4 项失败源于验收脚本把明文口令传给 API v2 `getToken`，而该接口要求先用无鉴权 `sysconfig:encrypt` 动作得到 demPwd；修正脚本后全过，非产品缺陷）。覆盖：

1. **R1.1 权限**：管理员创建独立告警规则成功（201）；仅持 `alert.manage` 的自定义角色（`R1_ALERTMGR`：`host.view`+`alert.view`+`alert.manage`，非超管）对独立规则 POST/PUT/DELETE 全部 **403 FORBIDDEN** 且规则内容未被改动；仅持 `system.config` 的非超管修改 `agent_script_enabled` **403** 且值仍为 `0`；API v2 给仅有 `host.view`+`alert.view` 的用户签发 token 后，`alert:markAlertHistories`（已关闭/不存在的事件 ID）与 `alert:setAlertEnable`（不存在的配置 ID）均在查库前返回 **403 FORBIDDEN**（不是 200 `{marked:0}`、不是 404）。管理员审计查询可见 `alert.manage:admin-only`、`alert.manage`、`system.config:admin-only` 的 DENIED 记录。
2. **R1.4 首页单域**：三个受限自定义角色（仅 `db.view`；仅 `host.view`+`alert.view`；仅 `system.config`）调用 `/api/dashboard` 与 `/api/dashboard/overview` **全部 200**（旧代码会因无条件 `listHosts()/listDbInstances()` 403）；响应 `canViewHosts`/`canViewDatabases`/`canViewAlerts` 与角色权限一致；无权域返回空数据（不返回假数）。注：该新库无 HOST/DB 业务数据，所以数字均为 0；非零口径由 `R1DashboardAccessTest` 覆盖。
3. **R1.3 反代 CSRF**：以受信任 `127.0.0.1` 直连并带管理员会话 + CSRF 头，`X-Forwarded-Proto: https` + `X-Forwarded-Host: dem.example.com`（无 `X-Forwarded-Port`，模拟标准 Nginx）POST 告警规则 **201**；跨源 `Origin: https://evil.example` **403 CSRF_INVALID**；`dem.example.com:8443` + `Origin: https://dem.example.com:8443` **201**；端口不符 **403**；`[::1]:8443` + `Origin: https://[::1]:8443` **201**；`[::2]:8443` 跨源 **403**。
4. 以上受限角色由管理员通过真实 API（`/api/roles`、`/api/users`、首次强制改密）创建；创建后新登录 `/api/auth/me` 中 `superAdmin=false` 且权限集为预期。

## 3. 存量独立规则盘点（只读，未改数据）

2026-12-22 00:05（Asia/Shanghai）对 `127.0.0.1:5237` 的 7 个 DEMX schema 以 SYSDBA 只读查询；**未新增/停用/删除任何规则**：

| schema | SCHEMA_VERSION | ALERT_RULE 行 | `CONFIG_ID IS NULL AND DELETED_AT IS NULL` | 核对结论 |
|---|---|---|---|---|
| DEMX_W1 | 014 | 27 | 1（规则 ID 30028，`W1-E2E-并发规则-617761`，DB/db.redo.usage_percent，启用） | 创建审计 `AUDIT_LOG` ID 30029：`ACTOR_USER_ID=1029`，`ACTOR_NAME=admin`，`RESULT=SUCCESS`，时间 2026-12-19 02:18:42；`USER_ROLE` 中 1029 只有 ROLE_ID 1（`ADMIN`）→ **超管创建**，无需处置 |
| DEMX_W2 | 016 | 46 | 0 | 无独立规则 |
| DEMX_W3 | 016 | 0 | 0 | 无 |
| DEMX_W4 | 020 | 0 | 0 | 无 |
| DEMX_W1TLS | 009 | 0（旧结构，无 CONFIG_ID 列） | — | 无规则 |
| DEMX_M3 | 009 | 1（ID 46446 `M3验收-会话数告警`，`ENABLED=0`，旧结构无 CONFIG_ID；创建审计 ACTOR_NAME=admin，RESULT=SUCCESS） | — | 旧版已停用；创建人为 admin |
| DEMX（主库） | 003 | 1（ID 7267 `M2自动化-数据库会话数告警`，`ENABLED=0`；该 schema 无 AUDIT_LOG 表，无法溯源创建人） | — | 旧版已停用；**创建人无法核实**（缺审计表），非启用状态、非当前结构，未处置；如用于正式环境请由业务方确认 |

结论：按当前结构（有 `CONFIG_ID`/`DELETED_AT` 列）的 4 个 schema 中，**唯一一条启用的独立规则由超级管理员 admin 创建，不存在非超管创建的独立规则，无需用户确认处置**。旧结构且已停用的两条规则见上表（DEMX 主库旧版本无审计表）。

## 4. 文件清单

| 文件 | 用途 |
|---|---|
| `baseline_red_summary.txt` | 新测试在旧代码（HEAD 36aa8c7）上失败的摘录（server 12 failures / agent 4 failures） |
| `mvn_server_test_summary.txt` / `mvn_agent_test_summary.txt` | 修复后全量 JUnit 汇总（288/0/0/0；80/0/0/6 skipped） |
| `mvn_server_package_summary.txt` | 服务端 jar 打包结果 |
| `server_meta.txt` | E2E jar sha256、启动时间、JDK、端口、schema、trusted proxies |
| `server_start_migration_summary.txt` | 新空库 DEMX_R1 启动时 V001–V020 迁移（19 个脚本）及启动成功日志摘录 |
| `r1_e2e.py` | 真实 HTTP 验收脚本（只读测试机 secrets 路径；不含口令） |
| `r1_e2e_setup.sh` | 新 schema/隔离实例启动脚本（随机口令写测试机 600 文件，未入仓库） |
| `r1_e2e_summary.json` / `r1_e2e_stdout.txt` | E2E 42/42 的逐项断言与响应摘要 |
| `css_build_check.txt` | `npm run build` 产物的 PostCSS 断言结果 |

## 5. 残余 / 未做

- 未在本批进行**浏览器截图走查**：测试机无 Playwright/浏览器自动化依赖；单域角色登录验收采用计划允许的 **API 方式**（`r1_e2e.py`）+ TypeScript 构建。`HomePage.tsx`/`DashboardPage.tsx` 的按 flag 条件渲染已通过 `tsc --noEmit` 编译但未做浏览器视觉验收，建议 R6 的 Playwright 走查补上（含暗色主题对比度目视复核）。
- `DEMX` 主库（V003，旧结构）的唯一一条已停用规则缺审计表，无法确认创建人；当前结构（W1–W4）已核对完成。
- 未执行 R2 及以后步骤；未写 V021；未改 V001–V020；未改 `database-monitor/`。
- 本机 Windows 无 Maven，JUnit 全在 Linux 测试机 `/opt/demx/tools/jdk-17.0.21.1+2` + Maven 3.9.16 下执行；`npm run build` 在 Windows 本机执行（首次沙箱内 esbuild spawn EPERM，用更宽权限重跑通过；后续权限策略为 never ask，未再请求审批）。
