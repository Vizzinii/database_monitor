# DEMX W4 Release（w4-release）— 2026-12-20

## 范围声明

本发布是 **W4 计划范围内可验证部分**的交付：Agent 离线补传、完整远程执行（Linux）、平台离线安装/升级自动回滚、Linux Kylin + Windows Agent 适配、DEM API v2 P0/P1 动作矩阵收口、P1 保留期清理、安全依赖升级与扫描、运维文档。
**不是“W4 全部 Gate 通过”，也不是“全量 DEM 对齐”**；未满足项见 `docs/acceptance/W4-已知问题_20261220.md`（环境阻断：无独立 VM/独立 DM、无 8vCPU/16GB 压测环境、Windows DB JDBC 未测、管理员 SYSTEM 服务未测；API 26 待用户确认动作 + 19 实验性；encrypt/getToken 无官方黄金样本；部分注入/还原路径未实测）。

## 产物（本目录，二进制被 gitignore，不随 git 对象分发；校验见 SHA256SUMS.txt）

| 文件 | 说明 | SHA-256 |
|---|---|---|
| `southgrid-dem-server.jar` | 平台服务端（Spring Boot 3.5.16 / Java 17，含前端 dist `index-DtmA6oUY.js`、迁移 V001–V018 + V020） | 见 SHA256SUMS |
| `demx-agent.jar` | 自研 Agent fat jar（协议 v1.4，含 OSHI 6.9.3/JNA 5.18.1/Jackson 2.22.4） | 见 SHA256SUMS |
| `demx-agent-windows-0.1.0.zip` | Windows Agent 离线包（PowerShell 安装/启动/停止/计划任务、OSHI/JNA lib） | 见 SHA256SUMS |
| `demx-agent-0.1.0.tar.gz` | Linux Agent 离线包（install.sh、start/stop/status/upgrade-helper.sh、DmJdbcDriver） | 见 SHA256SUMS |
| `SHA256SUMS.txt` | 各二进制 SHA-256 | — |

- 平台包来自最终提交的 clean 构建；远端部署验证的同一代码构建为 `99c0c8fc…`（内容一致，仅归档时间戳差异）。
- 安装器与运维脚本在仓库 `deploy/install/`、`deploy/agent/`、`deploy/agent-windows/`；本目录不含这些脚本的副本，请使用仓库对应 tag 的 `deploy/`。
- `docs/` 内是本发布对应文档副本（验收记录、已知问题、SBOM/CVE 报告、运维手册）。

## 快速开始

1. 平台离线安装：见 `docs/deployment/W4-运维手册_20261220.md` §2（`deploy/install/install-platform.sh`）。
2. Linux Agent：解压 `demx-agent-0.1.0.tar.gz` 后运行 `install.sh --server-url ... --enroll-key ... --install-dir ...`，再 `bin/start.sh`。
3. Windows Agent：解压 `demx-agent-windows-0.1.0.zip` 后 `powershell -ExecutionPolicy Bypass -File install.ps1 -ServerUrl ... -EnrollKey ... -InstallDir ... -JavaHome ... -Start`。
4. 首次登录 admin 强制改密；默认认证开启、agent_script_enabled=0、agent_process_enabled=0。

## 验证摘要（2026-12-20）

- server JUnit 244/244；Agent JUnit Linux 73 run/6 skip，Windows 73 run/15 skip（Linux-only）。
- W4 真实实例 E2E（新 schema DEMX_W4 @18087）：W4.1 38/38（含断网/杀进程/恢复）、W4.2 21/21、W4.5 契约 38/38、W4.4 Windows→真实平台 25/25（安全升级前构建 a9d1c25）。
- W4.3 平台 fresh 安装（V001–V018/V020，19 迁移/58 表）；Agent 自升级实测 SUCCEEDED（0.1.0→0.2.0）；升级演练 dexp 备份 + 失败自动回滚成功（退出码 3，健康 UP）。
- OSV CVE：依赖安全升级后 27 GAV 0 known vulns；零依赖/密钥/日志扫描 0 命中；合成负载 160/160 批次无失败（功能机，非容量结论）。
- 详见 `docs/acceptance/W4-阶段验收记录_20261220.md`、`evidence/W4/README.md`。
