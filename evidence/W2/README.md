# evidence/W2 索引

- 日期：2026-12-19（Asia/Shanghai）
- 实例：W2 fresh 隔离实例 DEMX_W2 @127.0.0.1:18085（/home/demxdev/w2-fresh，新 schema/目录/端口/密钥），EXAMDB 5238；升级复验用 W1 fresh 18083（DEMX_W1）。
- 对应记录：[W2 阶段验收记录](../../docs/acceptance/W2-阶段验收记录_20261219.md)、[W2 已知问题](../../docs/acceptance/W2-已知问题_20261219.md)、[W2 页面对照清单](../../docs/acceptance/W2-页面对照清单_20261219.md)

| 文件 | 内容 | 结果 |
|---|---|---|
| `w2_review_result.json` / `w2_review_console.txt` | **W2 审批整改专项 E2E（新增）**：P0-6 模板就地更新不误关活动事件；P1-1 删除后同名重建；P0-3 非超管模板/渠道/GLOBAL 静默 403、规则/记录范围过滤；P0-4 SMTP 注入输入 400；P1-2 host.manage 用户删除绑定配置的进程成功级联、缺 hostId 400；P1-4 处置时间/审计 from | **38/38** |
| `w2_e2e_result.json` / `w2_e2e_console.txt` | W2 综合 API E2E：模板→配置→规则→事件→处置/处理记录→删配置历史可读；Webhook HMAC；SMTP AUTH LOGIN 夹具；通知 SENT/FAILED/重试/去重；静默；进程 RUNNING/NOT_RUNNING 实采；6 类深度快照；总览同口径；告警 TOP；云点图；SSE | **55/55**（整改后重跑 17:38） |
| `w2_security_result.json` / `w2_security_console.txt` | W2 权限隔离（受限用户告警配置/进程/总览/云点图/事件/深度快照 403 或过滤）、审计、渠道掩码、静默只抑制通知 | **27/27**（整改后重跑 17:39） |
| `w2_ui_result.json` / `w2_ui_console.txt` / `screens/` | Playwright 1600×900 页面走查：主题切换+持久化、基础大盘/云点图、告警模板/配置/静默、通知渠道/记录、进程监控、告警处置页、数据库深度页签（13 张截图） | **22/22**（整改后：新增 P0-7 通知页点击入口/编辑 Webhook 断言） |
| `junit_final.txt` | 最终 JUnit 控制台：server 153 + Agent 33 | **196/196**（整改后 server 163 + Agent 33） |
| `w2_upgrade_result.json` | W1 fresh 18083 首版升级 V010–V013计数一致（历史）；`upgrade_result_review.json` 整改版升级 V014 + 计数一致 | 通过 |
| DUMMY | W1 fresh 18083（DEMX_W1）原位升级 V010–V013：pre/post 计数（HOST 2/DB 3/SAMPLE 112389/RULE 21/EVENT 30/AGENT 1/USER 40/AUDIT 1379/ROLLUP 10640）一致，health=true | 通过 |
| `w1_regression/w1_auth_rbac_result.json` / `_console.txt` | 升级后 18083 上 W1 身份治理 E2E 回归 | **102/102** |
| `w1_regression/w1_e2e_result.json` / `w1_e2e_console.txt` | 升级后 18083 上 W1 综合 E2E 回归（24h 汇总/指标/告警加固/命令） | **60/60** |

生成方式：所有 JSON 均由 `tests/w2_e2e.py`、`tests/w2_security.py`、`tests/w2_ui_walk.py`、`tests/w1_auth_rbac.py`（w1_e2e）自动写出，未手工修改。测试口令/密钥仅在非同步目录（宿主 ~/.dem-lab/w2/admin.pass、VM w2-fresh/secrets），未入仓库或证据；证据中的渠道 secret/password 均为掩码。

整改后产物 sha256：server jar `d532f56c9fcdaabe30119a83575210ac27dde9d0120f37669d135a1c5878c4b4`；Agent jar `3629bf48258793a5d6d2d697475b6f5860e3b298bb1acf6688fc310f4b94c7e5`；Agent 离线包 `9983ef30ffabb2925118245f090c2a1a41df21565fc1f7301f734609995e2158`。（首版：server 418af965… / Agent 1f6a4a98… / 离线包 1a3d56ce…）

## 二审尾项（2026-12-19 更晚，最终状态以本段为准）

- JUnit **200/200**（server 167 + Agent 33）；w2_e2e **55/55**、w2_security **27/27**、w2_review **51/51**（含尾项：PROCESS 删除清理成员/直授，delete 与 deleteByHost 两条路径；TEST 记录重试非超管 403 / 超管 200）、w2_ui **26/26**（含非超管：模板无“新建模板”、渠道无“新建渠道/测试发送”、静默对话框无 GLOBAL 选项；console error 0）。
- w2_review 新增尾项断言 13 条（38 → 51）；w2_ui 新增 4 条（22 → 26）；JUnit 新增 4 条（196 → 200：ProcessService 删除清理 2、TEST 重试超管 2）。
- 额外修复：SSE 每 tick 发送 `keepalive` 注释，已关闭连接在写时立即 IOException → 移除；`MAX_PER_SESSION_CONNECTIONS` 16（全局 200 不变）。此前快速切页会使旧连接驻留到 5 分钟上限，占满全局 200 后新页面 /api/events/stream 500。
- W1 回归（18083 尾项版）：auth/e2e 见 `w1_regression_review2/`。
- 尾项后产物 sha256：server `88f2abef0330903cd22b65554fa1c921c710981573f69a964bc3713b0e37eb9a`；Agent `3629bf48258793a5d6d2d697475b6f5860e3b298bb1acf6688fc310f4b94c7e5`；离线包 `ca8969b50952c99085e4ddd0dbed5074c90ce8967a71b9e5d8b92444126d6d0c`。
- 未改任何已发布迁移（V001–V014 原样，V014 为 r2 整改时新增）。
