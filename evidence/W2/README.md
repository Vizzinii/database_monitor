# evidence/W2 索引

- 日期：2026-12-19（Asia/Shanghai）
- 实例：W2 fresh 隔离实例 DEMX_W2 @127.0.0.1:18085（/home/demxdev/w2-fresh，新 schema/目录/端口/密钥），EXAMDB 5238；升级复验用 W1 fresh 18083（DEMX_W1）。
- 对应记录：[W2 阶段验收记录](../../docs/acceptance/W2-阶段验收记录_20261219.md)、[W2 已知问题](../../docs/acceptance/W2-已知问题_20261219.md)、[W2 页面对照清单](../../docs/acceptance/W2-页面对照清单_20261219.md)

| 文件 | 内容 | 结果 |
|---|---|---|
| `w2_e2e_result.json` / `w2_e2e_console.txt` | W2 综合 API E2E：模板→配置→规则→事件→处置/处理记录→删配置历史可读；Webhook HMAC；SMTP AUTH LOGIN 夹具；通知 SENT/FAILED/重试/去重；静默；进程 RUNNING/NOT_RUNNING 实采；6 类深度快照；总览同口径；告警 TOP；云点图；SSE | **55/55** |
| `w2_security_result.json` / `w2_security_console.txt` | W2 权限隔离（受限用户告警配置/进程/总览/云点图/事件/深度快照 403 或过滤）、审计、渠道掩码、静默只抑制通知 | **27/27** |
| `w2_ui_result.json` / `w2_ui_console.txt` / `screens/` | Playwright 1600×900 页面走查：主题切换+持久化、基础大盘/云点图、告警模板/配置/静默、通知渠道/记录、进程监控、告警处置页、数据库深度页签（13 张截图） | **16/16** |
| `junit_final.txt` | 最终 JUnit 控制台：server 153 + Agent 33 | **186/186** |
| `w2_upgrade_result.json` | W1 fresh 18083（DEMX_W1）原位升级 V010–V013：pre/post 计数（HOST 2/DB 3/SAMPLE 112389/RULE 21/EVENT 30/AGENT 1/USER 40/AUDIT 1379/ROLLUP 10640）一致，health=true | 通过 |
| `w1_regression/w1_auth_rbac_result.json` / `_console.txt` | 升级后 18083 上 W1 身份治理 E2E 回归 | **102/102** |
| `w1_regression/w1_e2e_result.json` / `w1_e2e_console.txt` | 升级后 18083 上 W1 综合 E2E 回归（24h 汇总/指标/告警加固/命令） | **60/60** |

生成方式：所有 JSON 均由 `tests/w2_e2e.py`、`tests/w2_security.py`、`tests/w2_ui_walk.py`、`tests/w1_auth_rbac.py`（w1_e2e）自动写出，未手工修改。测试口令/密钥仅在非同步目录（宿主 ~/.dem-lab/w2/admin.pass、VM w2-fresh/secrets），未入仓库或证据；证据中的渠道 secret/password 均为掩码。

产物 sha256：server jar `418af965ded9d0218f2f03a07ee6c880f5013b374b9d22db0354ca69ff2f0e55`；Agent jar `1f6a4a988054c222b9c972e690e1239042154eb38eab77960cc55b5f6692f4fb`；Agent 离线包 `1a3d56ceb5f09ea42fc7da5a35eb027ca13a5ddd260804d7455c95584d749444`。
