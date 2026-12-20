# W4-Windows 实测记录（W4.4）

- 日期：2026-12-20（13:41–14:10 +08:00）
- 工作树：`D:\BaiduSyncdisk\工作\3-技术\7-南网DEM\w4-worktrees\win`（分支 `w4/win`，基线 `f421875`，实现提交 `09fbcfa933f5a8c9ca5460de6124e9060dace6b3d6711f1cbbf3047a416234d4`）
- 实现：W4.4 Linux/Windows 跨平台 Agent 适配（task-4，owner win）
- 关联：`docs/adr/ADR-008-windows-os-adapter.md`、`docs/metrics/metric-dictionary.md` §10、`THIRD_PARTY_NOTICES.txt` W4.4 additions、`deploy/agent-windows/README-Windows.md`

## 0. 结论摘要（如实）

| 项 | 状态 |
|---|---|
| 本机 Windows（Windows 11 Home，非管理员）上 JUnit 全绿 | 通过：**43 tests / 0 failures / 0 errors / 0 skipped**（基线 35 全保留，新增 8） |
| Windows 上真实主机指标（OSHI） | 通过：9/14 OK 真实数字；5/14 按设计 NO_DATA（value=null，带原因）；0 ERROR |
| Windows 上真实进程指标（OSHI） | 通过：当前 JVM 进程 exists=1、内存/线程/uptime 真实数字；首次 CPU NO_DATA，第二周期 CPU OK >0 |
| HostFacts Windows 值 | 通过：osVersion=`Windows 11 Home (build 26300)`、memTotalMb=16108、diskTotalMb=204799、hostname=VizziniX16、ipList=2 个真实本机 IPv4 |
| Windows 安装/启动/停止/状态/卸载（非管理员） | 通过（本机实测） |
| 计划任务「服务化」（非管理员 AtLogOn） | 通过（本机实测：注册→Start→Running→stop→Ready→卸载移除） |
| 管理员 SYSTEM 开机任务 / 真实 SCM 服务 | **未实测**（本机非管理员；未提权/UAC） |
| Windows Agent → **真实平台** 注册/心跳/采集/命令 E2E | **未做**（本分支只做了本机回环 mock 平台验证，见 §4；真实平台 E2E 待 lead 部署 fresh 实例） |
| Windows 上 DB JDBC 指标（连接 DM 实例） | **未做**（本机无可用 DM 实例测试目标；JDBC 采集代码无 OS 特化） |
| Linux（Kylin）远端 `mvn test` 回归 | 见 §7（远端 w4_worker agent-test 结果，如通过写入） |
| W4.1 spool / W4.3 升级回滚 / W4.2 process.start/stop/restart | 不在本分支范围（其他队友做），未实现、未验收 |

## 1. 本机环境

| 项 | 值（实测） |
|---|---|
| OS | Microsoft Windows 11 家庭版 中文版；Version 10.0.26300，Build 26300 |
| 主机名 | VizziniX16 |
| 当前用户 | VIZZINIX16\10951 |
| 管理员 | **否**：`WindowsPrincipal.IsInRole(Administrator)=False`（未尝试 UAC/提权） |
| 逻辑 CPU | 12（Runtime.availableProcessors；OSHI logical=12） |
| 物理内存总量 | OSHI 16,890,978,304 bytes → memTotalMb **16108** |
| 系统盘 | C: total 214,748,360,704 bytes → diskTotalMb **204799**；D: 也存在 |
| IP | 192.168.3.5（wlan1）、10.38.62.19（aTrust Tunnel 等非虚拟过滤后）；ipList `[192.168.3.5, 10.38.62.19]` |
| JDK | Temurin **17.0.21.1+2**，`C:\Users\10951\.dem-lab\jdk17-win\jdk` |
| Maven | **3.9.9**，`C:\Users\10951\.dem-lab\w1\tools_agentcmd\apache-maven-3.9.9\bin\mvn.cmd` |
| Maven 备注 | `maven-win\maven.zip` 当时正被另一进程占用，未解压/未使用（Maven Central 可访问：HTTP 200） |
| 时区/编码 | Asia/Shanghai；控制台 GBK（脚本全 ASCII + 显式 UTF-8 文件读写规避） |

命令模板：`$env:JAVA_HOME='C:\Users\10951\.dem-lab\jdk17-win\jdk'; $env:MAVEN_OPTS='-Xmx400m'; & <mvn.cmd> -B -f agents/demx-agent/pom.xml test`

## 2. Agent JUnit（本机 Windows）

### 2.1 基线（改动前）

2026-12-20 13:43:41，`mvn -B -f agents/demx-agent/pom.xml test`：

```text
Tests run: 35, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

基线说明：原 35 条 Linux `/proc` 夹具测试在 Windows 上也能通过（它们用 `@TempDir` 造 `/proc` 结构，与 OS 无关）；本次未删减任何旧断言。

### 2.2 最终（改动后，含新增 8 条 Windows 实测）

2026-12-20 14:0x（clean package 之后），`mvn -B -f agents/demx-agent/pom.xml test`：**Tests run: 43, Failures: 0, Errors: 0, Skipped: 0, BUILD SUCCESS**。

| 测试类 | 用例数 | 说明 |
|---|---:|---|
| AgentCommandHandlerTest | 8 | 原有，不变 |
| AgentMainTest | 3 | 原有，不变 |
| AgentSqlGateTest | 2 | 原有，不变 |
| AgentUnitTest | 7 | 原有，不变 |
| CollectionSchedulerTest | 5 | 原有，不变 |
| HostCollectorTest | 3 | 原有，不变（Linux /proc 夹具） |
| ProbeExecutorTest | 3 | 原有，不变 |
| ProcessCollectorTest | 4 | 原有，不变（Linux /proc 夹具） |
| **WindowsAdapterTest（新）** | 4 | AgentMain 选择 Windows 采集器；script.run 明确不支持；CustomMonitor SCRIPT 保护；AgentConfig UTF-8 中文值 |
| **WindowsHostCollectorTest（新）** | 2 | 真实 Windows 主机指标 + HostFacts 值（`assumeTrue(HostFacts.isWindows())`，其它 OS skip） |
| **WindowsProcessCollectorTest（新）** | 2 | 真实当前 JVM 进程 OSHI 采集（PID/NAME/COMMAND/argsFilter/不存在/基线重置/retain）+ nameMatches 纯逻辑 |
| 合计 | **43** | |

新增测试全部 `assumeTrue(HostFacts.isWindows())`（nameMatches 纯逻辑与 AgentConfig UTF-8 除外），Linux 上自动 skip，不修改旧断言。

## 3. 真实 Windows 主机/进程指标数字（OSHI 实测）

以下来自本机 Agent 实际启动后上报给本机 mock 平台的 `agent/report` JSON（`dist/w4-windows/e2e-mock/requests*.jsonl`，未入库），以及 `WindowsHostCollectorTest`/`WindowsProcessCollectorTest` 断言。

### 3.1 Host facts（注册报文，2026-12-20 13:59:31）

```json
hostname=VizziniX16  os=Windows  osVersion=Windows 11 Home (build 26300)  arch=amd64
cpuCores=12  memTotalMb=16108  diskTotalMb=204799
ipList=[192.168.3.5, 10.38.62.19]
capabilities=host,db,probe,commands.v1,agent.ping,agent.sync_config,collect.now,script.v1,process.v1,deep.v1,os.windows
```

（对照：改前 memTotalMb 读 `/proc/meminfo` 在 Windows 返回 0、osVersion 空串；现为真实值。capabilities 仅追加 `os.windows`，旧能力全在。）

### 3.2 host.stat 14 项（一次上报，2026-12-20 14:00:11 左右；值随时间变化属正常）

| 指标 | status | value | unit | error/备注 |
|---|---|---:|---|---|
| host.cpu.usage_percent | OK | 17.03 | % | 采样窗 1000ms，OSHI ticks 差分 |
| host.memory.usage_percent | OK | 60.99 | % | (total−available)/total |
| host.swap.usage_percent | OK | 0.12 | % | 页面文件 16 GiB，已用 ~20 MB |
| host.disk.usage_percent | OK | 69.96 | % | 系统盘 C:，与 diskTotalMb 同口径 |
| host.load.1m | NO_DATA | null | count | Windows 无 POSIX load average（不可得，不写 0） |
| host.load.5m | NO_DATA | null | count | 同上 |
| host.load.15m | NO_DATA | null | count | 同上 |
| host.net.rx_kbps | OK | 3.86 | kbit/s | 所有 NetworkIF 字节差分 |
| host.net.tx_kbps | OK | 734.65 | kbit/s | |
| host.disk.read_kbps | OK | 15.89 | KB/s | HWDiskStore readBytes 差分 |
| host.disk.write_kbps | OK | 210.54 | KB/s | HWDiskStore writeBytes 差分 |
| host.uptime_seconds | OK | 4294.0 | s | OSHI getSystemUptime |
| host.disk.read_wait_ms_per_op | NO_DATA | null | ms/op | Windows 无 /proc/diskstats 等价等待计数（不可得，不写 0） |
| host.disk.write_wait_ms_per_op | NO_DATA | null | ms/op | 同上 |

报告汇总：samples=14，errorSamples=0，noDataCount=5；多次周期（10s）结果一致，OK 值每次变化（非写死）。JUnit 的 CPU 断言在人工加热 12 核约一半线程后 >0 且 ≤100；内存/磁盘在 0–100 内；磁盘使用率与 `FileStore(C:)` 计算值误差 <1.5 个百分点。

### 3.3 process.stat（受管进程 id=7001，matchType=NAME，matchValue=java；Windows 实际匹配到 Agent 自己的 JVM）

| 指标 | 第 1 次（14:00:10，刚启动） | 第 2 次（14:00:20） |
|---|---|---|
| process.exists | OK 1 | OK 1 |
| process.cpu.usage_percent | NO_DATA（首次无 CPU 基线） | OK **12.14** % |
| process.memory.usage_percent | OK 0.57 | OK 0.54 |
| process.threads | OK 49 | OK 52 |
| process.uptime_seconds | OK 1.61 | OK 11.33 |

JUnit 额外验证：PID 匹配当前 JVM、NAME 大小写不敏感 + `.exe` 可省略、COMMAND 子串（80 字符前缀）、argsFilter 生效/不生效、不存在 PID → exists=0 OK + 其余 NO_DATA、匹配到其它进程 → CPU 重新 NO_DATA（基线不串用）、`retain(Set.of())` 后重新 NO_DATA。

## 4. 本机回环 mock 平台全链路（不是真实平台）

为验证 Windows Agent 的注册/配置/心跳/采集/上报/命令处理在真实 Windows 上可跑，本机起了自写的 **Python 标准库 HTTP mock**（`dist/w4-windows/e2e-mock/mock_platform.py`，仅 127.0.0.1:59998，**不是**平台服务端、未入库）。
实际（2026-12-20 13:59:30–14:01:51，两次运行，含最终 zip 冒烟）：

- `POST /agent/register` → agentId=`win-mock-agent-1`、hostId=`424242`、configVersion=1；agent 落 `data/state.properties`。
- `GET /agent/config`（configVersion=1→2，hostFreq=10s；processes: [{id:7001, matchType:NAME, matchValue:java, collectFreq:10}]）→ `Config applied: ... slots=2`。
- 心跳周期 5s 持续成功（mock 统计 `/agent/heartbeat` 多次）。
- 上报：host 批次 14 样本/批（OK 9 + NO_DATA 5），process 批次 5 样本/批（第 1 次 1 个 NO_DATA，之后 0）；日志 `Report accepted ... errorCount=0 noDataCount=5/0 duplicate=false`；最终 zip 冒烟运行共 5 个 report 批次。
- 命令（`/agent/commands/claim` → `/agent/commands/<id>/result`）：
  - `agent.ping` → `SUCCEEDED / PONG`（result 含 pong=true、agentId、hostId、hostname、protocolVersion=1.2、collector slots=1）；
  - `collect.now {target:HOST}` → `SUCCEEDED / COLLECT_TRIGGERED`；随后收到额外 host 上报批次；
  - `script.run`（script=`echo 42`、sha256 匹配、interpreter=sh、本地 `agent.exec.allowScripts=true`）→ `FAILED / SCRIPT_UNSUPPORTED_ON_WINDOWS`（message 明确“未执行任何脚本”）。
- 启动日志（真实 UTF-8）：`Local facts: hostname=VizziniX16 os=Windows Windows 11 Home (build 26300) arch=amd64 cpus=12 memTotalMb=16108 ipList=[192.168.3.5, 10.38.62.19]`。

**未做/未声称**：以上只是本机 mock 平台验证，不是真实平台入库/页面/告警验证；真实 Windows→平台 E2E（含平台 `hostId` 分配、配置、采集入库、页面查询、告警、命令）待 lead 在 fresh 实例上完成。DB JDBC 指标亦未在 Windows 上验证。

## 5. Windows 安装 / 启动 / 服务化 / 卸载实测（非管理员）

包：`dist/w4-windows/demx-agent-windows-0.1.0.zip`（展开 `pkg/`），解压到 `dist/w4-windows/e2e-extract` 后执行。

### 5.1 install.ps1（非管理员）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File <extract>\install.ps1 `
  -ServerUrl http://127.0.0.1:59999 -EnrollKey <16+ chars test key> `
  -InstallDir <...>\dist\w4-windows\e2e-install -JavaHome C:\Users\10951\.dem-lab\jdk17-win\jdk
```

- 结果：exit 0；生成 `conf\agent.properties`（UTF-8 无 BOM、agent.key 32 位 hex 随机生成、`java.home=C:/Users/10951/.dem-lab/jdk17-win/jdk`）。
- 重跑 install（不改 server.url）：`Kept existing ... (agent.key unchanged; server.url not modified)`。
- 非法 enroll key（含空格/!）→ 抛错 `enroll-key must be 8-128 chars of A-Z a-z 0-9 _ -`（exit 非 0）。
- **ACL（icacls 实测）**：对 `conf` 目录与 `conf\agent.properties` 去除继承（无 `(I)` 权限项）后仅：
  ```text
  ...\conf\agent.properties VIZZINIX16\10951:(F)
                              NT AUTHORITY\SYSTEM:(F)
  ...\conf                  VIZZINIX16\10951:(F)
                              NT AUTHORITY\SYSTEM:(F)
  ```
  （管理员安装会再加 Administrators(F)；本机非管理员故未加，不是漏项。）

### 5.2 start / status / stop

- `bin\start.ps1 -InstallDir ...` → exit 0，耗时 ~2.0 秒返回，输出 `DEMX agent started (pid 14288)`；日志 `logs\agent.log` 有启动两行 Local facts，`logs\agent-error.log` 仅 SLF4J NOP 警告。
- `bin\status.ps1` → `DEMX agent RUNNING (pid 14288)` exit 0；`bin\stop.ps1` → `DEMX agent stopped (pid 14288)` exit 0；再 status → `NOT RUNNING` exit 1。
- 起不来的平台（http://127.0.0.1:59999 无监听）时 Agent 自身行为：启动日志正常，5s 重试 `Register failed ... ConnectException`，不崩溃（符合设计）。
- **实现细节（踩坑记录）**：初版 `start.ps1` 用 `Start-Process -RedirectStandardOutput ... -PassThru`，当调用方捕获其 stdout（如 `| Out-String`）时，JVM 继承管道且 PowerShell 等待被重定向子进程结束 → start.ps1 阻塞不返回（已实测到、超过 180s）。改为：start.ps1 生成 `run\launch-spec.json`，用无重定向的 `Start-Process powershell.exe -File run\agent-launcher.ps1 -Spec ...` 启动一个脱离的 launcher；launcher 内部 `Start-Process java ... -RedirectStandardOutput/Err ... -PassThru`、写 pid 后 `WaitForExit`。修复后 start.ps1 2 秒返回。
- 日志归档：每次 start 将上次 `agent.log`/`agent-error.log` 移动到 `logs\archive\agent-YYYYMMDD-HHmmss.log`，保留最近 20 个。
- Java 探测：`-JavaHome` > `DEMX_JAVA_HOME` > `conf java.home` > `JAVA_HOME` > PATH；`Assert-DemxJava17` 解析 `java -version` major，<17 拒绝。

### 5.3 计划任务「服务化」（非管理员 AtLogOn）

- `bin\install-service.ps1 -InstallDir <...> -TaskName DEMXAgentW44Test -Start`：exit 0；输出 `Scheduled task registered: DEMXAgentW44Test [AtLogOn (current user, limited; non-admin mode)]`；`Start-ScheduledTask requested`。
- `Get-ScheduledTask` → `State: Running`；`Win32_Process` 见到 `java.exe`（AgentMain，classpath 指向安装目录）；`logs\agent.log` 于 13:58:46 启动并注册重试（平台未起）。
- `stop.ps1` 后 task → `State: Ready`。
- `uninstall.ps1 -PurgeData` → 先 `Unregister-ScheduledTask`（输出 `Scheduled task removed: DEMXAgentW44Test`），再停进程；之后 `Get-ScheduledTask` 不存在。
- **未测**：管理员分支（SYSTEM / AtStartup / Highest；`Register-ScheduledTask -Principal SYSTEM -LogonType ServiceAccount`）。本机非管理员，未提权、未弹 UAC。管理员分支代码已按同一脚本实现，但**未经实测**。

### 5.4 uninstall.ps1（不误删用户文件）

- 安装目录先放一个用户文件 `user-note.txt`；`uninstall.ps1`（不带 -PurgeData）→ `DEMX agent uninstalled ... (14 installed files removed)`；剩余：`user-note.txt`、`conf\agent.properties`、`logs\*`、`run\*`（保留用户数据与配置；manifest 外的 user-note 未被删）。
- 重装后 `uninstall.ps1 -PurgeData` → 清 `conf\agent.properties`、`data`、`logs`、`run`，仍保留 `user-note.txt`。

### 5.5 打包

- 命令：`powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build_agent_package_windows.ps1`（JDK17 clean package + 复制依赖 + SHA256SUMS + Compress-Archive）。
- 产物（`dist/` 被 `.gitignore` 忽略，**未提交**，仅留本机工作树 + 本记录哈希）：
  - `dist/w4-windows/demx-agent-windows-0.1.0.zip`（12,162,526 bytes）SHA-256 **3955d78762c0bac5d0fca7bdb49c70b4c4064a3651c4ee5fcf5619f6fb81828a**
  - `dist/w4-windows/pkg/demx-agent.jar`（6,940,778 bytes）SHA-256 **95aae432db074f867dede24c839ccffe1372d3c439dac68942339df4d83d98ab**
  - `dist/w4-windows/BUILD-INFO.txt`：built_at=2026-12-20 14:18:31 +08:00，java=`C:\Users\10951\.dem-lab\jdk17-win\jdk`
  - zip 内 `SHA256SUMS.txt` 含全部 payload 文件；重建后逐文件复核 `hash mismatches=0`。
  - 说明：Maven shade jar 非可复现构建（jar 内时间戳），同源重打包 SHA-256 会变；上述为最终一次构建值。最终 zip 再次做了解压→install→start→status RUNNING→stop→uninstall 冒烟，通过。
- zip 内容：`demx-agent.jar`、`install.ps1`、`README-Windows.md`、`THIRD_PARTY_NOTICES.txt`、`SHA256SUMS.txt`、`bin\{common,install-service,start,status,stop,uninstall}.ps1`、`conf\agent.properties.template`、`lib\{DmJdbcDriver,oshi-core-6.9.3,jna-5.18.1,jna-platform-5.18.1,slf4j-api-2.0.17}.jar`、`licenses\{OSHI-LICENSE,SLF4J-LICENSE,JNA-AL2.0,JNA-LGPL2.1,JNA-LICENSE}.txt`。
- 备注：`scripts\build_agent_package_windows.ps1` 在无参数时优先用 `C:\Users\10951\.dem-lab\jdk17-win\jdk`（避开本机 `JAVA_HOME` 指向 JDK8）；`-JavaHome` 可显式覆盖；构建前会校验 `java -version` 为 17.x。

## 6. 实现要点 / 改动点（供 lead 合并）

| 文件 | 改动 |
|---|---|
| `agents/demx-agent/pom.xml` | 新增 `com.github.oshi:oshi-core:6.9.3`（compile）；其余依赖未动 |
| `.../HostMetricsCollector.java`（新） | 接口 `List<AgentSample> collect(long hostId) throws Exception` |
| `.../ProcessMetricsCollector.java`（新） | 接口 `collect(processId, matchType, matchValue, argsFilter, hostId)`、`retain(Set<Long>)` |
| `.../HostCollector.java` | 仅 `implements HostMetricsCollector`（一行）；`/proc` 逻辑与既有测试不变 |
| `.../ProcessCollector.java` | 仅 `implements ProcessMetricsCollector`（一行）；逻辑不变 |
| `.../WindowsHostCollector.java`（新） | OSHI 实现：14 项 host 指标；5 条不可得 NO_DATA；static 块设 OSHI batch 命令行开关 |
| `.../WindowsProcessCollector.java`（新） | OSHI 实现：NAME/COMMAND/PID/argsFilter、exists、CPU%（user+kernel ms 差分）、RSS%、线程、uptime；基线绑 pid+startTime |
| `.../HostFacts.java` | Windows 分支：osVersion/memTotalMb（OSHI+MXBean 兜底）/diskRoot(SystemDrive)/hostname(COMPUTERNAME 兜底)/ipList 虚拟网卡过滤；新增 `diskRoot()`；Linux 分支保留 |
| `.../AgentMain.java` | 字段类型 `HostCollector→HostMetricsCollector`、`ProcessCollector→ProcessMetricsCollector`；构造器按 `HostFacts.isWindows()` 选择一次（原 Linux 两行保留）；`registerWithRetry` capabilities 追加 `os.windows/os.linux`；`main` 首设 `oshi.os.windows.commandline.batch=true`（3 行）；其余未动 |
| `.../AgentCommandHandler.java` | `script.run` 在 `scriptAllowed` 判断之后加 Windows 早退：`Outcome.failed("SCRIPT_UNSUPPORTED_ON_WINDOWS", ...)`；Linux 路径不变 |
| `.../CustomMonitorExecutor.java` | `executeScript` 开头 Windows 保护（返回 FAILED + SCRIPT_UNSUPPORTED_ON_WINDOWS，不调用 /bin/sh）；Linux 逻辑不变 |
| `.../AgentConfig.java` | `load` 改 UTF-8 Reader 读 properties（兼容 ASCII 旧配置，修中文值）；imports 相应调整 |
| `src/test/.../WindowsHostCollectorTest.java`、`WindowsProcessCollectorTest.java`、`WindowsAdapterTest.java`（新） | 真实 Windows 断言（`assumeTrue(isWindows)`） |
| `deploy/agent-windows/*`（新） | `install.ps1`、`bin/common.ps1`、`bin/start.ps1`、`bin/stop.ps1`、`bin/status.ps1`、`bin/install-service.ps1`、`bin/uninstall.ps1`、`conf/agent.properties.template`、`README-Windows.md` |
| `scripts/build_agent_package_windows.ps1`（新） | Windows 离线包打包 |
| `THIRD_PARTY_NOTICES.txt` | 追加 W4.4 additions（OSHI/JNA/slf4j + SBOM delta 说明） |
| `licenses/OSHI-LICENSE.txt`、`licenses/SLF4J-LICENSE.txt`、`licenses/JNA-{LICENSE,AL2.0,LGPL2.1}.txt`（新） | 新依赖许可全文 |
| `docs/adr/ADR-008-windows-os-adapter.md`（新） | W4.4 独立 ADR（完整 ADR-008 由 lead 统一） |
| `docs/metrics/metric-dictionary.md` | 追加 §10 Windows 口径（不改既有指标名/单位/语义） |
| `docs/acceptance/W4-Windows实测记录.md`（新） | 本文件 |

合并提示：`AgentMain` 只有 4 处小改（import 无需新增：用全限定 `HostMetricsCollector` 已在同包；字段两行、构造器 if/else、capability 一行、main 三行）。与另一队友的 spool/命令改动合并时可保留 `HostMetricsCollector`/`ProcessMetricsCollector` 字段类型与构造器选择；`AgentProtocol.CAPABILITIES` 未改（`os.windows` 在 AgentMain 注册处追加，避免与队友冲突）。

## 7. 远端 Linux（Kylin）回归

命令：`w4_worker.ps1 -Action sync -Name win -LocalDir <工作树>`，然后 `-Action agent-test -Name win`。
说明：sync 初次遇到 lab SSH 隧道 `kex_exchange_identification: read: Connection reset`（重试多次）；改用 ssh stdin 流式 tar 上传并在第 4 次重试成功同步到 `/home/demxdev/w4-win`。随后 `-Action agent-test -Name win` 一次成功（2026-12-20 14:18）。提交后在最终提交 `09fbcfa` 上再次同步并重跑，结果相同（43 run / 0 failures / 0 errors / 6 skipped / BUILD SUCCESS）。
结果（远端 Kylin，JDK 17 / Maven 3.9.16 环境）：

```text
Tests run: 43, Failures: 0, Errors: 0, Skipped: 6 -- BUILD SUCCESS
  （WindowsAdapterTest 4: Skipped 3；WindowsHostCollectorTest 2: Skipped 2；WindowsProcessCollectorTest 2: Skipped 1 —— assumeTrue(isWindows) 自动 skip）
  Linux 原有 35 条全绿；原 HostCollectorTest/ProcessCollectorTest 均通过，未删减。
```

Linux 上新依赖 OSHI 可解析、编译通过但运行期不加载（`HostFacts.isWindows()==false` 走 `/proc` 分支）。

## 8. 未完成项 / 需要 lead 做的事

1. **真实平台 Windows E2E**（必须由 lead 在 W4 fresh 实例做）：Windows Agent 注册（host 入库、hostId 分配）、心跳、`host.stat` 14 项入库/查询（NO_DATA 5 项页面应显示 —/未知）、受管进程（NAME=java 等）入库、`agent.ping`/`collect.now`、`script.run` 的 Windows 明确不支持结果在平台命令记录中可见。本分支只用本机回环 mock 验证过 Agent 侧链路，**不声称平台 E2E 通过**。
2. **DB JDBC 指标在 Windows Agent 上**：本机没有可达 DM 实例测试目标。DbCollector/ProbeExecutor 是 JDBC 代码，无 `/proc` 依赖，但 Windows 上未实测；lead 可用现有测试 DM 实例在 fresh 平台的 Windows Agent 配置中验证。
3. **管理员服务化（SYSTEM/AtStartup）**：本机非管理员，未测。lead 可在管理员 PowerShell 下复验 `install.ps1 -Service` / `install-service.ps1`；非管理员 AtLogOn 已测。
4. **合并/回归**：本分支基于 `f421875`（W3 收尾）。与 W4.1/W4.2 的 `AgentMain`/`AgentProtocol` 改动合并以 lead 为准；合并后需在 Linux Kylin 重跑 Agent JUnit（应 43 全绿或按合并后总数），并复核 Windows 本机 jUnit（本分支已 43/43）。
5. **`dist/` 离线包未入库**（.gitignore 忽略）：位于本工作树 `dist/w4-windows/`（zip `ab15fc7e…`、jar `0a27fe3b…`，见 §5.5）；必要时由 lead 归档/发布。
6. W4.7 的依赖漏洞扫描/统一 SBOM 更新未做；本次仅记录依赖增量与许可。
7. W4.1 spool、W4.3 升级/回滚、W4.2 process.* 不在本分支实现范围，Windows 上的这些能力待 lead 合并后复验。
