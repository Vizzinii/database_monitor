# ADR-008（独立分册，W4.4）：Windows Agent OS 适配与依赖选型

- 状态：已采纳（W4.4 实现，2026-12-20）
- 范围：Agent 侧 Linux/Windows 跨平台；平台服务端仍按 Linux 部署（V1.6 说明，Windows 服务端另立需求）
- 关联：`docs/metrics/metric-dictionary.md` §10、`docs/acceptance/W4-Windows实测记录.md`、`THIRD_PARTY_NOTICES.txt`（W4.4 additions）
- 说明：完整 ADR-008（spool/升级回滚/Windows 适配的合并稿）由 lead 统一编写；本文件是 W4.4 Windows 适配的独立决策记录，内容可直接并入。

## 1. 背景与问题

`agents/demx-agent` 原实现假定 Linux：`HostCollector` 读 `/proc/{stat,meminfo,loadavg,uptime,net/dev,diskstats}`，`ProcessCollector` 读 `/proc/<pid>/{stat,cmdline}`，`HostFacts` 读 `/etc/os-release`、`/proc/meminfo`、`FileStore("/")`，`CustomMonitorExecutor.executeScript` 调用 `/bin/sh -c`。
在 Windows 上：`Paths.get("/proc")` 指向当前盘符根下的 `\proc`（不存在）；`/etc/os-release` 不存在；`FileStore("/")` 在 Windows 上指向当前驱动器根而 `diskTotalMb` 结果依赖进程当前盘；脚本执行会因 `/bin/sh` 不存在而失败。
W4.4 要求：Windows Agent 能安装/启动/服务化，注册、心跳、采集主机/进程指标并接受命令；指标名/单位/OK-ERROR-NO_DATA 语义与指标字典一致；平台端不按 OS 分叉业务；Windows 没有的指标必须 NO_DATA（value=null），不能写 0。

## 2. 备选方案评估（主机/进程指标采集）

| 方案 | 优点 | 缺点 / 风险 | 结论 |
|---|---|---|---|
| A. OSHI core 6.9.3（+ JNA、jna-platform、slf4j-api） | 成熟（GitHub oshi/oshi，6.x 活跃）；Apache-2.0 系宽松许可（MIT）；提供 CPU ticks、内存/页面文件、磁盘、网络、进程（CPU 时间/线程/RSS/命令行/启动时间）、uptime、OS 版本；纯用户态，无管理员权限即可采集本用户进程 | 新增 4 个 jar（约 4.5 MB）；Windows 命令行默认逐进程 WMI 很慢（须开 `oshi.os.windows.commandline.batch=true`）；非管理员下其它用户进程的命令行可能读不到（平台对其它用户进程 COMMAND/argsFilter 匹配则为“未匹配”，与 Linux 非 root 读 cmdline 受限类似）；无 load average、无 diskstats 等待口径 | **采用** |
| B. JDK MXBean（`OperatingSystemMXBean`）+ `FileStore` + `ProcessHandle` | 零新依赖 | CPU 只有进程/系统负载近似值（`getCpuLoad` 可用但非 ticks 差分且可能 -1）；无页面文件、无网络/磁盘吞吐、无其它进程 CPU 时间/线程数/命令行；覆盖不了指标字典的 14 项 | 仅作 `HostFacts.memTotalMb` 的兜底 |
| C. PowerShell / CIM（`Get-Counter`、`Get-CimInstance Win32_Process`） | 无 jar 依赖；数据全 | 每次采集起子进程（数十 ms–数秒），解析本地化文本/计数器名风险（中文 Windows），权限/编码/超时管理复杂，易被 WMI 抖动拖慢；无法做低开销高频采样 | 不采用（可作为排障参照） |
| D. 自写 JNA 原生调用 | 无 OSHI 依赖 | 维护成本高（PDH/NTAPI/WMI COM），等价于重写 OSHI | 不采用 |

## 3. 决策

1. **主机指标**：新增 `HostMetricsCollector` 接口（`collect(long hostId)`）。
   - Linux：`HostCollector implements HostMetricsCollector`（原 `/proc` 逻辑与测试不变）。
   - Windows：新增 `WindowsHostCollector implements HostMetricsCollector`（OSHI）。
   - `AgentMain` **构造处一处**按 `HostFacts.isWindows()` 选择；后续调度/上报/告警/汇总不分 OS。
2. **进程指标**：新增 `ProcessMetricsCollector` 接口（`collect(...)`、`retain(Set<Long>)`）。
   - Linux：`ProcessCollector implements ProcessMetricsCollector`（原逻辑与测试不变）。
   - Windows：新增 `WindowsProcessCollector implements ProcessMetricsCollector`（OSHI）。
3. **HostFacts**：Windows 分支用 OSHI 取 osVersion（`OSVersionInfo.toString()`）、memTotalMb（`GlobalMemory.getTotal()`；OSHI 失败回退 `com.sun.management.OperatingSystemMXBean.getTotalMemorySize()`）、diskRoot 用 `SystemDrive`（默认 `C:\`）；hostname 回退 `COMPUTERNAME`；ipList 额外按 displayName 过滤 Hyper-V/VMware/TAP/WAN Miniport/Teredo 等虚拟口（JDK 在 Windows 的接口名是 eth0/wlan0，不能按 Linux 前缀过滤）。Linux 分支代码原样保留。
4. **脚本**：Windows 上 `script.run` 与自定义监控 SCRIPT 类型明确不支持——在 `agent.exec.allowScripts=true` 之后、执行前返回 `FAILED / SCRIPT_UNSUPPORTED_ON_WINDOWS`（文案“未执行任何脚本”）；`CustomMonitorExecutor.executeScript` 增加 Windows 保护，不调用 `/bin/sh`。Linux `/bin/sh` 路径与既有测试不变。**不**在本 WP 实现 process.start/stop/restart（W4.2）或离线 spool（W4.1）。
5. **服务化**：不捆绑 NSSM/WinSW 等外部包装器；`java.exe` 不是 SCM 服务二进制。采用 **Windows 任务计划程序**（`Register-ScheduledTask`）：管理员 → 系统启动时以 SYSTEM 最高权限运行；非管理员 → 当前用户登录时运行（Limited）。脚本 `deploy/agent-windows/bin/install-service.ps1`，参数 `-TaskName`（默认 `DEMXAgent`）、`-Start`。
   - 备选 NSSM：需额外分发第三方可执行（许可/供应链/杀软）；WinSW 需 .NET 运行时；原生 SCM 需自写服务包装器。任务计划程序为系统自带、可无管理员使用，满足 W4.4 的“能用”目标。
   - 已知限制：非管理员模式只在用户登录后启动；系统启动/无人值守场景需管理员安装（SYSTEM 模式）。
6. **配置与日志编码**：`AgentConfig.load` 改用 `Files.newBufferedReader(file, UTF_8)` + `Properties.load(Reader)`（原 `InputStream` 按 ISO-8859-1 会读乱中文）。Windows 启动用 `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`，脚本用 `System.IO.File::ReadAllText/WriteAllText` 显式 UTF-8；`*.ps1` 源码全 ASCII，避免 Windows PowerShell 5.1 ANSI 解码问题。
7. **配置 ACL**：`install.ps1` 对 `conf` 目录、`conf\agent.properties`、模板执行 `icacls /inheritance:r /grant:r` 仅保留：安装用户(F) + SYSTEM(F)（管理员安装再加 Administrators(F)）。等价 Linux `chmod 600` 的“仅安装账号可读”。
8. **能力宣告**：`AgentMain.registerWithRetry` 的 capabilities 列表追加 `os.windows` / `os.linux`（另一队友也可改 `AgentProtocol.CAPABILITIES`，为避免冲突未改 `AgentProtocol`）。旧能力全部保留。

## 4. 依赖与 SBOM 变化（仅 Agent）

| 坐标 | 版本 | 许可 | 大小 (bytes) | SHA-256 | 说明 |
|---|---|---|---:|---|---|
| `com.github.oshi:oshi-core` | 6.9.3 | MIT | 1,030,151 | `2256b41314316f0fd7500317757606afba41048f21109b4e567d34772845cf98` | 新增（直接依赖） |
| `net.java.dev.jna:jna` | 5.18.1 | Apache-2.0 OR LGPL-2.1-or-later（按 Apache-2.0 分发） | 2,002,994 | `260c4b1e22b1db9e110ee441c4f13ce115f841fa48c41d78750986214b395557` | 新增（传递） |
| `net.java.dev.jna:jna-platform` | 5.18.1 | Apache-2.0 OR LGPL-2.1-or-later（按 Apache-2.0 分发） | 1,380,744 | `ad14c1b1ec4f43d396231219dfa635ebf828f738eac9f890ea1bc07795892d9a` | 新增（传递） |
| `org.slf4j:slf4j-api` | 2.0.17 | MIT | 69,908 | `7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832` | 新增（传递；无 provider，启动 stderr 有三行 NOP 警告） |

- 解析来源：Maven Central（`repo.maven.apache.org`，2026-12-20 本机外网解析成功；`mvn dependency:tree` 输出与上表一致）。未新增 server 端依赖。
- 许可文件：`licenses/OSHI-LICENSE.txt`（MIT 全文）、`licenses/JNA-AL2.0.txt`、`licenses/JNA-LGPL2.1.txt`、`licenses/JNA-LICENSE.txt`、`licenses/SLF4J-LICENSE.txt`；`THIRD_PARTY_NOTICES.txt` 新增 “W4.4 additions” 段。Windows zip 内 `licenses/` 与 `THIRD_PARTY_NOTICES.txt` 随包分发。
- 打包：`oshi-core` 等进入 `agents/demx-agent` 的 shade fat jar（加入后 `demx-agent.jar` 实测 6,940,778 bytes；新增 4 个依赖 jar 未压缩合计约 4.48 MB）。Windows 离线包 `lib/` 同时保留同版本原始 jar（`oshi-core-6.9.3.jar`、`jna-5.18.1.jar`、`jna-platform-5.18.1.jar`、`slf4j-api-2.0.17.jar`）+ `DmJdbcDriver.jar`，classpath 为 `demx-agent.jar;lib\*`（fat jar 先命中，重复类无影响）。
- 尚未做：OSV/NVD 漏洞扫描复跑（W4.7 范围），以及 lead 合并后统一 SBOM 文件（`docs/acceptance/W4-*SBOM*`）的重新生成。本 ADR 只记录依赖增量与哈希；**不**声称已过漏洞扫描。
- DmJdbcDriver8 8.1.4 沿用既有专有许可声明（`THIRD_PARTY_NOTICES.txt` 顶部），无变化。

## 5. 使用 OSHI 的关键注意点（实测发现）

1. **命令行批量查询**：OSHI 6.9.3 默认 `oshi.os.windows.commandline.batch=false`，`OSProcess.getCommandLine()` 逐进程 WMI 查询：本机约 250 进程时一次 `COMMAND` 匹配约 **18–21 秒**（实测）。在 `WindowsOSProcess` 类首次加载**之前**设置系统属性 `oshi.os.windows.commandline.batch=true` 后，一次约 0.4–1.1 秒，之后缓存命中约 50ms。设置位置：`WindowsHostCollector`/`WindowsProcessCollector` 的 static 块 + `AgentMain.main` 最前（均在 `HostFacts`/OSHI 实例化之前）。注意 `oshi.util.GlobalConfig` 的 static 初始化会把 `System.getProperties()` 中 `oshi.*` 覆盖进配置，所以必须在任何 OSHI 类加载前设置。
2. **非管理员权限**：实测当前用户非管理员（`WindowsPrincipal.IsInRole(Administrator)=false`）。`getProcesses()` / PID 查当前 JVM 进程可读 CPU 时间、RSS、线程、命令行；其它用户/系统进程的 `getCommandLine()` 可能为空（WMI 访问限制）。此时 `COMMAND`/`argsFilter` 匹配不到该进程（相当于“未匹配”），不会抛异常。管理员/SYSTEM 安装（任务计划 -Service）可读范围更大。
3. **不可得指标**：Windows 无 POSIX load average、无 `/proc/diskstats` 的 `ms_read/ms_write` 等待计数；OSHI `HWDiskStore.getTransferTime()` 是 I/O 占用时间（无逐操作完成计数），语义不同，故不映射，5 条指标固定 NO_DATA（value=null，error 写原因）。
4. **swap = 页面文件**：`VirtualMemory.getSwapTotal()/getSwapUsed()` 在本机为 16 GiB 页面文件；`swapTotal=0`（未配置页面文件）→ NO_DATA。
5. **内存口径**：`GlobalMemory.getAvailable()` 对应“可用物理内存”，`(total−available)/total` 与 Linux `MemAvailable` 口径同义；本机 `total=16,890,978,304` bytes → `HostFacts.memTotalMb()=16108`。
6. **盘口径**：`host.disk.usage_percent` 与 `HostFacts.diskTotalMb()` 均用 `HostFacts.diskRoot()`（`SystemDrive` → `C:\`）；本机 C: total 214,748,360,704 bytes → diskTotalMb 204799。
7. **Linux 回归**：新增 OSHI 依赖不改变 Linux 采集路径；`HostCollector`/`ProcessCollector` 只加 `implements` 与共享的 `HostMetricsCollector`/`ProcessMetricsCollector` 接口；OSHI 只在 `HostFacts.isWindows()==true` 分支使用。Linux 构建与 JUnit 需在远端 Kylin 复跑（见验收记录）。

## 6. 后果与待办

- 正面：Windows 上 9/14 主机指标 + 5/5 进程指标为 OSHI 真实采集；5 条主机指标 NO_DATA 有据可查；平台无 OS 分叉。
- 负面：Agent 体积 +约 4.5 MB；Windows 首次采集需要 JNA 解包本机库（本机 ~0.5–1 秒）；非管理员 COMMAND 匹配受限；NSSM 级开机自启需管理员（Task Scheduler 当前用户登录触发）。
- 待 lead 完成（不在 W4.4 本分支范围）：真实平台上的 Windows Agent E2E（注册→心跳→主机/进程指标入库→平台页面/API 查询→命令），DB JDBC 指标在 Windows Agent 上的实测（DM 实例可达时），W4.1 spool 与 W4.3 升级/回滚在 Windows 上复验，W4.7 依赖漏洞扫描、SBOM 统一更新、Kylin V10 实机/远端 Linux 复跑。
- 本分支对 `AgentMain` 的改动为最小手术式（字段类型+构造选择、register capabilities 两行、main 最前三行）；另一队友的 spool/命令改动合并时保留 `hostCollector` 的接口类型 `HostMetricsCollector` 与 `processCollector` 为 `ProcessMetricsCollector` 即可。
