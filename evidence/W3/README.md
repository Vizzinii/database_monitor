# W3 证据索引（2026-12-19）

- 实例：W3 fresh 隔离实例 DEMX_W3 @18086（新 schema/新目录/新端口/新密钥；V001–V016，56 张表）
- 运行环境：VM 本机执行 API E2E / JUnit / W1 RBAC；宿主机经 SSH 隧道执行 Playwright 页面走查。
- 终审结论：2026-12-20 批准通过（Go for W4），W3 正式结项；终审基线 `dc75b44` / `w3-accepted-r3`（文档：[W3-终审结论与结项](../../docs/acceptance/W3-终审结论与结项_20261220.md)）。

| 文件 | 内容 |
|---|---|
| w3_e2e_result.json | W3 综合 E2E（二次审批尾项后）：122/122（W3.1–W3.7 + P0/P1 回归 + 定时巡检 + SSH 成功/超时/大输出/错误口令 + 取消/并发上限） |
| w3_e2e_console.txt | E2E 控制台输出（PASS/FAIL 明细） |
| w3_ui_result.json | Playwright 页面走查（宿主机，二次审批尾项后）：24/24（新增 viewer 权限页检查）+ 9 张截图 |
| screens/ | w3_01_inspect_templates … w3_09_system_config 共 9 张 1600×900 截图 |
| junit_server_summary.txt | 服务端 JUnit（187/187，含 W3RemediationTest 14、SystemConfigServiceTest 6）摘要 |
| junit_agent_summary.txt | Agent JUnit（35/35，含 AgentSqlGateTest 2）摘要 |
| w1_auth_rbac_regression_result.json | W1 auth/RBAC 回归（102/102，18086 上运行） |
| fresh_install_migration.txt | V015/V016 迁移与 56 张表、fresh 实例说明 |
| artifact_sha256.txt | server jar / Agent jar SHA-256（最后一次构建） |

## 复现

```bash
# VM 本机（18086）：
cd /home/demxdev/southgrid-dem
export DEMX_W3_BASE=http://127.0.0.1:18086 DEMX_W3_ROOT=/home/demxdev/w3-fresh
export DEMX_EXAM_PASSWORD='<EXAMDB 口令>'
python3 tests/w3_e2e.py evidence/W3/w3_e2e_result.json
# W1 RBAC：DEMX_W1_LOCAL=1 且 DEMX_W1_BASE/ROOT/SECRETS_DIR/ADMIN_PW_FILE 指向 18086；
# Playwright（宿主机，SSH 隧道 18086）：python tests/w3_ui_walk.py evidence/W3/w3_ui_result.json
```

## 备注

- 证据 JSON 由脚本自动生成，未手工修改数值。
- 口令/密钥只在非同步目录（VM secrets 与宿主 ~/.dem-lab/w3），不在本目录。
- W3 未完成项见 ../docs/acceptance/W3-已知问题_20261219.md。
| upgrade_before_counts.txt / upgrade_after_counts.txt / upgrade_migration.txt | W2→W3 原位升级（DEMX_W2 @18085）前后计数与迁移证据 |

| upgrade_config_seed.txt | 二轮：w2-fresh 升级库启动补 job_run_log_retention_days 并 PUT 持久 |
