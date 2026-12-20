# DEMX Agent — Windows 离线包

本目录是 W4.4 的 Windows Agent 离线包（JDK 17 需自备）。打包内容：
`demx-agent.jar`、`lib/`（DmJdbcDriver + OSHI/JNA/slf4j）、`bin/`（PowerShell 脚本）、`conf/agent.properties.template`、
`install.ps1`、`README-Windows.md`、`THIRD_PARTY_NOTICES.txt`、`SHA256SUMS.txt`。

说明：`demx-agent.jar` 是 shade 后的 fat jar（OSHI/JNA/slf4j 已在其内，Linux 包行为不变）；
`lib/` 同时保留同版本的 OSHI/JNA/slf4j 原始 jar 与 DmJdbcDriver.jar（类加载先命中 fat jar，重复类无影响），
便于许可核对与离线排障；Windows 启动 classpath 为 `demx-agent.jar;lib\*`。

## 安装（非管理员可直接安装到用户目录）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\install.ps1 `
  -ServerUrl http://平台主机:端口 `
  -EnrollKey <平台安装密钥> `
  -InstallDir D:\demx-agent
```

- 不传 `-InstallDir` 时：管理员默认 `%ProgramData%\demx-agent`，非管理员默认 `%LOCALAPPDATA%\demx-agent`。
- `install.ps1` 生成 `conf\agent.properties`（agent.key 本机随机生成，已有配置不覆盖）；
  对 `conf` 目录与 `conf\agent.properties` 去除继承并用 `icacls` 收紧为：当前安装用户 + SYSTEM（管理员安装再加 Administrators）。
- 安装后可用 `-Service` 注册计划任务并立即启动（管理员：系统启动时以 SYSTEM 运行；非管理员：当前用户登录时运行）；
  也可 `-Start` 仅立即启动一次。
- 也可手工注册计划任务：
  `powershell -ExecutionPolicy Bypass -File <InstallDir>\bin\install-service.ps1 -InstallDir <InstallDir> -Start`

## 启动 / 停止 / 状态 / 卸载

```powershell
<InstallDir>\bin\start.ps1   -InstallDir <InstallDir>
<InstallDir>\bin\status.ps1  -InstallDir <InstallDir>
<InstallDir>\bin\stop.ps1    -InstallDir <InstallDir>
<InstallDir>\bin\uninstall.ps1 -InstallDir <InstallDir>          # 保留 conf/data/logs/run
<InstallDir>\bin\uninstall.ps1 -InstallDir <InstallDir> -PurgeData # 同时清理 conf/data/logs/run
```

`uninstall.ps1` 只删除安装时写入 `install-manifest.txt` 的文件（jar/lib/bin/文档），不会删除 manifest 之外的文件；
默认保留 `conf\agent.properties`、`data\`、`logs\`、`run\`，只有显式 `-PurgeData` 才清理。

## Java 17 探测顺序

`start.ps1 -JavaHome` > 环境变量 `DEMX_JAVA_HOME` > `conf\agent.properties` 的 `java.home` > 环境变量 `JAVA_HOME` > PATH 中的 `java.exe`。
要求 JDK 17+（低于 17 会拒绝启动）。`java.home` 请写正斜杠（Java .properties 会把反斜杠当转义）。

## 运行方式与限制（与 Linux 的差异）

- 日志：`logs\agent.log`（stdout，UTF-8）与 `logs\agent-error.log`（stderr）；重启时归档到 `logs\archive\`，保留最近 20 个。
  JVM 以 `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8` 启动；配置按 UTF-8 读取。
- 服务化：未捆绑 NSSM/WinSW 等外部服务包装器；`java.exe` 不是 SCM 服务二进制，因此使用 Windows 任务计划程序
  （管理员 = 启动时 SYSTEM 高权限任务；非管理员 = 当前用户登录时任务）。详见 `docs/adr/ADR-008-windows-os-adapter.md`。
- Windows 主机指标：CPU/内存/页面文件/系统盘使用率/网络 rx·tx/磁盘读写吞吐/uptime 为 OSHI 真实采集；
  `host.load.1m/5m/15m` 与 `host.disk.read_wait_ms_per_op`、`host.disk.write_wait_ms_per_op` 在 Windows 上为 `NO_DATA`（value=null，带原因），不写 0。
- 受管进程：OSHI 实现 NAME/COMMAND/PID/argsFilter 匹配；Windows 的 NAME 不区分大小写且 `.exe` 可省略；
  首次 CPU% 为 NO_DATA（建立基线后按进程 user+kernel CPU 时间差计算）。
- `script.run` 与自定义监控的 SCRIPT 类型在 Windows 上明确不支持：返回 `SCRIPT_UNSUPPORTED_ON_WINDOWS`，不执行任何脚本；Linux 行为不变。
- 进程/命令行的批量 WMI 查询由 OSHI `oshi.os.windows.commandline.batch=true` 开启（启动脚本/Agent 已设置），否则逐进程 WMI 查询很慢。
- 许可：OSHI 6.9.3（MIT）、JNA/jna-platform 5.18.1（Apache-2.0 或 LGPL-2.1+，按 Apache-2.0 分发）、slf4j-api 2.0.17（MIT）。
  `THIRD_PARTY_NOTICES.txt` 有清单，`licenses/` 有许可全文。启动时 stderr 可能出现三行 SLF4J NOP provider 警告，不影响功能。
- W4.1 离线 spool、W4.3 升级/回滚不在本 Windows 适配分支内；合并后由 lead 在 Windows 上复验。
