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
| security_scan.txt | 0 命中（官方条目/进程/密钥/日志） | scripts/remote/_w4_sec_scan.sh |
| sbom_server_libs.txt / sbom_agent_libs.txt / deps-gav-v3.txt | 43 个 server lib + 27 去重 GAV | 最终 jar 提取 |
| osv_scan_result.json / _v2.json / _v3.json | 初 46 GAV/13 包有公告 → Boot 3.5.16 后 5 → 最终 0 | OSV API 2026-12-20（在线截面） |
| deps-gav.json / deps-gav-v2.txt / root-* | 中间扫描清单 | 保留过程，非最终结论 |

- 测试环境：Kylin V10 x86_64 2 vCPU 2.9GB；JDK 17.0.21.1；DM8 5237 (共享) / EXAMDB 5238；新 schema `DEMX_W4`；实例 `/home/demxdev/w4-fresh`，端口 18087。Windows 11 Home 26300 / JDK 17.0.21.1 / 12 logical CPU。
- 秘密（admin.pass、master.key、meta.pass、enroll.key、sysdba、升级备份）仅在测试机 `/home/demxdev/w4-secrets`（700/600）与宿主机 `~/.dem-lab/w4/`（600），不在仓库/证据中。
- 复算：见 `docs/acceptance/W4-阶段验收记录_20261220.md` §5；测试脚本 `tests/w4_*.py`。
