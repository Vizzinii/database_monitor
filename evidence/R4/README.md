# R4（Agent 自升级 / 采集器 / ARM64 / Linux+Windows 脚本）验收证据索引

- 仓库基线：`southgrid-dem` HEAD `4acd200`（R3 主提交 `7235773` 及回填之后），`main`，开工前工作树干净。
- 执行日期：2026-12-23（Asia/Shanghai）。
- 测试机：Kylin `kylin10`，JDK `17.0.21.1+2`，Maven `3.9.16`，工作区 `/home/demxdev/w4-lead`；本机 Windows PowerShell 5.1 + 本地 JDK17。
- 口令/密钥只在测试机 600 文件与临时环境变量中，未入仓库或证据。
- 本批改动：Agent 5 个生产文件 + server 2 个生产文件 + 脚本/模板/文档；未改迁移（V001–V021 原样）、未改 Web 前端、未改 `database-monitor/`。

## 1. 自动化测试（修复后全量，Linux 测试机）

| 项 | 命令 | 结果 | 证据 |
|---|---|---|---|
| server 全量 | `mvn -B -f apps/server/pom.xml test` | **Tests run: 348, Failures: 0, Errors: 0, Skipped: 0**；BUILD SUCCESS（基线 344 → 348，+4） | `mvn_server_test_summary.txt` |
| agent 全量 | `mvn -B -f agents/demx-agent/pom.xml test` | **Tests run: 102, Failures: 0, Errors: 0, Skipped: 6**；BUILD SUCCESS（基线 82 → 102，+20；6 skipped 均为既有 Windows-only 用例在 Linux 跳过） | `mvn_agent_test_summary.txt` |

新增/修改测试（+24 个用例）：

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `AgentUpgradeManagerTest`（新） | 6 | 4xx 清 result/message/health/current 并复位 importing、5xx 保留重试；`startedAfterMs` 与心跳联动（旧进程/未心跳不写 marker，新进程心跳后才写）；helper 启动失败清 current 并回传 `HELPER_START_FAILED`；startUpgrade 写 startedAfterMs |
| `R4BaselineRedTest`（新，agent） | 6 | 基线红测（见 §2），修复后同测试通过 |
| `ProcessCollectorTest` | +2 | `/proc/<pid>/status` 的 VmRSS(kB) 优先（2048kB → 0.2%）；status 缺失才回退页数 |
| `CollectionSchedulerTest` | +2 | close 后 `executorFor` 返回 null 不新建线程池；运行中槽改短周期重算 nextDueAt、period=0 不再自动调度 |
| `AgentCommandHandlerTest` | +2 | script.run 可选字段显式 JSON null 视为未提供；attempt=0 归一为 1 |
| `AgentMainTest` | +2 | handledProbes 有界 LRU 2000（最旧淘汰）；解密失败目标不进 enabledDbIds/databases（好密文目标保留） |
| `R4UpgradePackageGuardTest`（新，server） | 4 | 资源包被活跃 AGENT_UPGRADE 引用 → 409 `PACKAGE_IN_USE` 且不删；0 引用可删；create 在事务内先 AGENT_NODE FOR UPDATE 再查活跃再 INSERT；已存在活跃任务 409 且不 INSERT/回滚 |
| `AgentUpgradeServiceTest` | 改构造器 | 追加 TransactionTemplate 依赖（既有 5 个用例保持通过） |

## 2. 基线红测（旧代码 4acd200 上先失败）

- 方法：`git archive 4acd200` → `/home/demxdev/w4-r4base`；仅放入 R4 新测试（agent `R4BaselineRedTest`；server `R4ServerBaselineRedTest` 位于 `evidence/R4/baseline_red/`，用旧构造器签名以便在旧代码编译）。
- 结果：agent **Tests run: 6, Failures: 6, Errors: 0**；server **Tests run: 2, Failures: 2, Errors: 0**。
- 证据：`baseline_red_agent_summary.txt`、`baseline_red_server_summary.txt`。
- 失败点（均为行为断言而不是缺符号）：4xx 后 result 未清；旧迭代路径的旧同版本进程提前写 health marker；executorFor 在 close 后仍 new 线程池；VmRSS 场景仍按页算得 0.1% 而不是 0.2%；script.run 的 JSON null 可选字段被拒；运行中槽改短周期后 nextDueAt 仍在 60s 后；资源包被引用仍可删（未抛 409）；create 未进入事务（mock txm 未调用）。
- 修复后同一批断言：`R4BaselineRedTest` 6/6 含在 agent 全量 102 中通过；server 对应行为由 `R4UpgradePackageGuardTest` 4/4 覆盖。

## 3. 脚本验证（Linux，bash -n + 函数级模拟）

- `bash -n`：11 个改动/相关 shell 脚本全部 OK（见 `script_validation.txt`）；`deploy/agent/agent.properties.template` 已纯 LF（CRLF=0）；Windows 模板也 LF（Git 自动换行策略由 R5.4 统一）。`grep -n python3 upgrade-helper.sh` 仅剩注释，无 python3 硬依赖；`DriverManager.setLoginTimeout` 在 agent 主源码中已无调用（R2.3 已完成）。
- 函数级模拟 `bash evidence/R4/helper_sim_test.sh /home/demxdev/w4-lead`：**pass=19 fail=0**（`helper_sim_test_output.txt`）。
  - json_escape 生成合法 JSON（引号/反斜杠/换行/制表符）；
  - wait_health 不命中旧日志同版本 banner，命中本次新增 banner；回滚用 `ROLLBACK_LOG_FROM` 行号基线；
  - direct_report 200 后删 current/health/result/message，上报 JSON 合法；
  - finish_result 先写 message 再 mv result（读 result 时 message 已存在）；
  - `demx_disql_quote_password`：普通口令原样，含 `@ / ;` 用双引号，内含双引号双写；`demx_disql_stdin` 生成 `CONN SYSDBA/"p@ss/;word"@127.0.0.1:5237` 到达 fake disql；返回与 TERM 中断后 /tmp 无明文口令残留；
  - helper 的 start_agent/stop_agent 用 `DEMX_AGENT_HOME="$HOME_DIR"` 而非 `HOME=`；
  - 提取到 install_cleanup；install-platform 复制 restore/uninstall；process 失败分支先 stop.sh 再删本次新建目录；systemd 失败分支 `systemctl disable --now` 后删目录。
- 真实 DM8 disql 语法探测（`/dm/dmdbms/bin/disql` 5237，不存在的用户）：未加引号的 `p@ss/;word` 被解析为 host `ss/;word@...`（服务端名错误）；`"`双引号包裹后到达认证阶段（`[-2501] 用户名或密码错误`），证明引号写法能过连接串解析。

## 4. Windows 实测（本机 Windows PowerShell 5.1）

证据文本 `windows_validation.txt`（含工具输出摘要）。

- PowerShell 语法解析（`[System.Management.Automation.Language.Parser]::ParseFile`）：`deploy/agent-windows/start.ps1`、`install.ps1`、`scripts/build_agent_package_windows.ps1` 均 0 errors。
- 含空格安装路径实测（TEMP 下，避开百度同步盘 ACL 策略）：`...\win space test\demx-agent`。
  - **基线 start.ps1**（4acd200）：`DEMX agent exited during startup`，错误 `找不到或无法加载主类 space`（argv 在空格处拆断）→ exit 1。
  - **修复后 start.ps1**：`DEMX agent started (pid 12300)`，3 秒后仍存活；agent.log：`DEMX agent starting: version=0.1.0 protocol=1.4 home=...\win space test\demx-agent`；stop.ps1 正常停止。
  - 日志中出现 spool ready 的路径也正确含空格。
- install.ps1 的 ACL 目标列表：本机执行环境（低完整性/百度同步盘）对 `icacls /inheritance:r` 返回 Access is denied，**无法在本机完成真实 ACL 生效验证**。改为用 stub `icacls.exe` 记录调用参数：`conf`、`conf\agent.properties`、`conf\agent.properties.template`、`data` 四个目标均在 `/inheritance:r /grant:r *S-1-5-18:F <user>:F` 参数下；`data` 已在列表中（R4.3 本次新增）；目录走 `/T /C` 递归。真实 ACL 生效留 R6/有权限的 Windows 管理员机复核。

## 5. 证据文件

| 文件 | 用途 |
|---|---|
| `environment.txt` | 日期/内核/JDK/Maven 指纹 |
| `mvn_server_test_summary.txt` / `mvn_agent_test_summary.txt` | 修复后全量 348 / 102 结果（逐类 + 尾部） |
| `baseline_red_agent_summary.txt` / `baseline_red_server_summary.txt` | 基线 4acd200 红测 6/6 与 2/2 |
| `baseline_red/R4ServerBaselineRedTest.java` | server 基线红测源（旧构造器，不入套件） |
| `script_validation.txt` | bash -n 11 个脚本、模板 LF、python3 残留、setLoginTimeout 残留 |
| `helper_sim_test.sh` / `helper_sim_test_output.txt` | 脚本模拟 19 项断言（pass=19 fail=0） |
| `windows_validation.txt` | 本机 Windows 空格路径/ACL 参数验证摘要 |
| `focused_agent_tests_first_pass.txt` / `focused_server_tests.txt` | 首次定向测试（含一条测试自身断言修正记录） |
| `SHA256SUMS.txt` | 本目录证据文件校验和 |

## 6. 残余 / 未验证 / 局限

- **未做 live 自升级两次**：本批 R4.1 的 helper 修复以函数级模拟 + JUnit 验证；未在真实部署机重启 Agent 完成两轮 live 自升级（R6 全量回归的“升级/回滚 live 两次”应覆盖）。
- **真实 NTFS ACL 生效未实测**：见 §4；安装脚本传入的目标（含 data）已用 stub 验证，icacls 实际生效受当前低完整性环境限制。
- **systemd KillMode=process 仅文档**：已在 `docs/deployment/W4-运维手册_20261220.md` §4.1 写明；未在真实 systemd 部署上起 Agent 验证（R6/生产部署时确认 unit 设置）。
- **disql 特殊字符口令以不存在的用户探测**：已确认语法到达认证阶段（错误为用户名或密码错误），未用真实特殊字符口令的账号做成功登录（避免改测试库账号）。
- **未真机验证**：ARM64 64KB 页（用临时 proc 目录 + VmRSS 2048kB 断言验证计算）；真实 Agent 升级回滚（同上的 live 项）。
- `DEMX_JAVA_OPTS` 只在脚本层验证了数组拼接，未真正用自定义值启动 server（R6 可顺带 smoke）。
- 未改 V001–V021、未改 `database-monitor/`、未进 R5。
