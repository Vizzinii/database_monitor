# DEMX W4 Release（w4-release，复审整改后）— 2026-12-20 晚

## 范围声明

本发布是 **W4 计划范围内可验证部分**的交付：Agent 离线补传、完整远程执行（Linux）、平台离线安装/升级自动回滚、Linux Kylin + Windows Agent 适配、DEM API v2 P0/P1 动作矩阵收口、P1 保留期清理、安全依赖升级与扫描、运维文档。
**不是“W4 全部 Gate 通过”，也不是“全量 DEM 对齐”**；未满足项见 `docs/acceptance/W4-已知问题_20261220.md`（环境阻断：无独立 VM/独立 DM、无 8vCPU/16GB 压测环境、Windows DB JDBC 未测、管理员 SYSTEM 服务未测；API 26 待用户确认动作 + 19 实验性；encrypt/getToken 无官方黄金样本；部分注入/还原路径未实测）。

## 本轮复审整改（2026-12-20 晚；取代此前 w4-release）

- P0：`AgentUpgradeService.list` SQL 绑定参数遗漏（筛选/非超管必 500）已修并补 5 单测；OSV/SBOM 改用 `mvn dependency:list` 全量 **52 GAV**（含 Spring/Tomcat/Spring Security/Micrometer），发现 Tomcat 10.1.55 公告 → 覆盖 **Tomcat 10.1.63**；残留 3 条 Spring 6.2.19 公告（代码级不适用，需用户接受，详见整改记录）。
- P1：前端 env 白名单校验反写；claim 时对禁用 script.run/process.* 的 PENDING 用 failPending 终态失败；安装/升级/恢复脚本 DB 口令移出 argv（disql /nolog+stdin、dexp/dimp stdin；helper curl -K 600 配置且去 -k）；升级/回滚清理 lib 残留；Windows 不宣告 Linux-only 能力；tar 拒绝 symlink/hardlink；升级结果超长改合法 JSON 摘要；修复 helper fd9 锁被新 Agent 继承导致第二次升级卡死。
- P2：install.ps1 跨目录复制模板/不改源 ACL；restore --files-only；rollback 清 bin.failed；retryLater 时钟；单批超限直接拒收；一次性调试试探脚本清理。
- 详见 `docs/acceptance/W4-复审整改记录_20261220.md`。

## 产物（本目录，二进制被 gitignore，不随 git 对象分发；校验见 SHA256SUMS.txt）

| 文件 | 说明 | SHA-256 |
|---|---|---|
| `southgrid-dem-server.jar` | 平台服务端（Spring Boot 3.5.16 / Spring 6.2.19 / Tomcat 10.1.63 / Jackson 2.22.4 / log4j 2.26.1 / logback 1.5.34；含前端 dist `index-NpaVF1ca.js`、迁移 V001–V018 + V020） | `7837ddb4…` 见 SHA256SUMS |
| `demx-agent.jar` | 自研 Agent fat jar（协议 v1.4，含 OSHI 6.9.3/JNA 5.18.1/Jackson 2.22.4；Windows 过滤 Linux-only 能力；二次复审 P3 后统一 claim 能力列表） | `078f5e46…` |
| `demx-agent-windows-0.1.0.zip` | Windows Agent 离线包（PowerShell 安装/启动/停止/计划任务、OSHI/JNA lib、install.ps1 模板修复） | `64fe2f29…` |
| `demx-agent-0.1.0.tar.gz` | Linux Agent 离线包（install.sh、start/stop/status/upgrade-helper.sh（fd9 修复+lib 清理+curl 凭据）、DmJdbcDriver） | `48995819…` |
| `SHA256SUMS.txt` | 各二进制 SHA-256 | — |

- 平台包来自整改后最终提交的 local clean 构建；远端部署验证的同一代码构建为 `801ff703…`（内容一致，仅归档时间戳差异）。
- 安装器与运维脚本在仓库 `deploy/install/`、`deploy/agent/`、`deploy/agent-windows/`；本目录不含这些脚本的副本，请使用仓库对应 tag 的 `deploy/`。
- `docs/` 内是本发布对应文档副本（验收记录、复审整改记录、已知问题、SBOM/CVE 报告、运维手册）。

## 快速开始

1. 平台离线安装：见 `docs/deployment/W4-运维手册_20261220.md` §2（`deploy/install/install-platform.sh`）。
2. Linux Agent：解压 `demx-agent-0.1.0.tar.gz` 后运行 `install.sh --server-url ... --enroll-key ... --install-dir ...`，再 `bin/start.sh`。
3. Windows Agent：解压 `demx-agent-windows-0.1.0.zip` 后 `powershell -ExecutionPolicy Bypass -File install.ps1 -ServerUrl ... -EnrollKey ... -InstallDir ... -JavaHome ... -Start`。
4. 首次登录 admin 强制改密；默认认证开启、agent_script_enabled=0、agent_process_enabled=0。

## 验证摘要（2026-12-20 晚，整改后）

- server JUnit **251/251**（服务端代码本轮未改）；Agent JUnit Linux **77 run/6 skip**，Windows **77 run/15 skip**（Linux-only W4ExecTest；二次复审 P3 尾项后）。
- W4 真实实例 E2E（新 schema DEMX_W4 @18087）：W4.1 **38/38**（含断网/杀进程/恢复）、W4.2 **21/21**、W4.5 HTTP 契约 **38/38**、复审 `/api/upgrades` **18/18**、Agent 自升级连续两次 **9/9**（0.2.3、0.2.4）；W4.4 Windows→真实平台 **25/25**（安全升级前构建 a9d1c25）。
- W4.3 平台 fresh 安装（V001–V018/V020，19 迁移/58 表）；升级演练（stdin 口令路径）dexp 备份 + 失败自动回滚成功（退出码 3，健康 UP）。
- OSV CVE：全量 52 GAV；Tomcat 10.1.63 后 49 包 0 公告，**3 条 Spring 6.2.19 公告残留**（不适用当前代码路径，需用户/法务接受）。零依赖/密钥/日志扫描 0 命中；合成负载 160/160 批次无失败（功能机，非容量结论）。
- 二次复审（2026-12-21）代码级审批通过；2 项 P3 尾项已整改：claim 请求体能力列表与注册/心跳统一（`AgentProtocol.registrationCapabilities`）、SBOM 报告/页面对照等残留字样修正。详见 `docs/acceptance/W4-二次复审尾项整改记录_20261221.md`。
- 详见 `docs/acceptance/W4-阶段验收记录_20261220.md`、`docs/acceptance/W4-复审整改记录_20261220.md`、`evidence/W4/README.md`。
