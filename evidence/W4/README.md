# evidence/W4 证据索引

- 收集时间：2026-12-20。所有 JSON 由脚本自动生成（未手改）；都是 W4 fresh 实例（共享 DM8 的独立 schema DEMX_W4 @18087、新端口/目录/密钥）上的结果，除非另注。

| 文件 | 结果 | 来源 |
|---|---|---|
| w4_e2e_offline_result.json | 38/38 | tests/w4_e2e.py --with-offline（含断网、kill -9、恢复补传、REPLAY） |
| w4_e2e_result.json | 23/23（最终安全构建复跑） | tests/w4_e2e.py（迟到/未来/超期/幂等/置脏/独立原始复算） |
| w4_exec_e2e_result.json | 21/21 | tests/w4_exec_e2e.py（增强 script.run、超时、取消、审计、process 关闭负例） |
| w4_api_contract_result.json | 38/38 | tests/w4_api_contract.py |
| w4_windows_e2e_result.json | 25/25（构建 a9d1c25） | tests/w4_windows_e2e.py（Windows 11→真实平台经隧道） |
| w4_upgrade_live_result.json | 8/9（版本断言时序，见已知问题） | tests/w4_upgrade_live.py（Agent 自升级 0.1.0→0.2.0） |
| w4_load_result.json | 160 批/2240 样本/0 失败 | tests/w4_load.py（功能机负载，非容量结论） |
| upgrade_counts.txt / upgrade_success.log / upgrade_rollback.log / upgrade_drill_console.log | 升级成功 + 自动回滚 rc=3 | deploy/install/upgrade-platform.sh 演练 |
| security_scan.txt | 0 命中（官方条目/进程/密钥/日志） | 2026-12-20 晚复审整改后重跑（原一次性 `_w4_sec_scan.sh` 已从主干清理） |
| sbom_server_libs.txt / sbom_agent_libs.txt | **42 个 BOOT-INF/lib jar**（含 Spring 6.2.19、Tomcat 10.1.63、Spring Security 6.5.11、Micrometer 1.15.12、Jackson 2.22.4、log4j 2.26.1）/ Agent 运行时 8 项 | 从最终 release jar 重新生成 |
| osv_scan_result.json / _v2.json / _v3.json | **历史过程结果（已撤回“0”结论：漏扫 19 个核心 jar）** | OSV API 2026-12-20 |
| **osv_scan_result_v4.json** | **权威终扫**：`mvn dependency:list` 全量 52 GAV；Tomcat 10.1.63 后 49 包 0 公告；3 条 Spring 6.2.19 公告残留（适用性评估不适用，需用户接受） | OSV API 2026-12-20 晚 |
| deps-mvn-server.txt / deps-mvn-agent.txt / deps-gav-v4.json/.txt | Maven 解析的完整 GAV 清单（48 + 8 → 52） | `mvn dependency:list` |
| w4_review_e2e_result.json | **18/18** | tests/w4_review_e2e.py（`/api/upgrades` hostId/status 过滤、非超管范围、越权 403） |
| w4_upgrade_live_result.json / w4_upgrade_live_result2.json | **9/9 与 9/9**（0.2.3、0.2.4 连续两次） | tests/w4_upgrade_live.py |
| deps-gav.json / deps-gav-v2.txt / root-* | 中间扫描清单 | 保留过程，非最终结论 |

- 测试环境：Kylin V10 x86_64 2 vCPU 2.9GB；JDK 17.0.21.1；DM8 5237 (共享) / EXAMDB 5238；新 schema `DEMX_W4`；实例 `/home/demxdev/w4-fresh`，端口 18087。Windows 11 Home 26300 / JDK 17.0.21.1 / 12 logical CPU。
- 秘密（admin.pass、master.key、meta.pass、enroll.key、sysdba、升级备份）仅在测试机 `/home/demxdev/w4-secrets`（700/600）与宿主机 `~/.dem-lab/w4/`（600），不在仓库/证据中。
- 复算：见 `docs/acceptance/W4-阶段验收记录_20261220.md` §5；测试脚本 `tests/w4_*.py`。
- **2026-12-21 二次复审 P3 尾项**：claim 能力列表与注册统一（`AgentProtocol.registrationCapabilities`）；Agent JUnit Linux **77 run/6 skip**、Windows **77 run/15 skip**；server 未改仍 251/251；文档残留字样修正，详见 `docs/acceptance/W4-二次复审尾项整改记录_20261221.md`。发布物 Agent 哈希更新（`SHA256SUMS.txt`）。
