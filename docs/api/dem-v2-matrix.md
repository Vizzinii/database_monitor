# DEM API v2 兼容矩阵（W4.5 全量收口，2026-12-20）

> 依据：`_调研_20261215/api.md`（官方 API 文档，逐章节机械提取；113 个 `##` 接口条目 = 113 个 `domain:action`，action 名去重 110，19 条 Beta 🧪）+ `DemV2Controller.IMPLEMENTED` / `KNOWN_ACTIONS` 源码对照。
> 本表由 `scripts/api/build_dem_v2_matrix.py` 从官方文档 + 控制器源码重新生成；机器可读清单 `docs/api/dem-v2-actions.json` 可按同一脚本重算。**不是凭印象手写 action**。

- 实现入口：`POST /api/v2/{domain}?action={action}`；鉴权用 `token` 请求头（浏览器 Cookie 不参与）。
- 统一响应外层：`data / successful / timestamp / duration / status / message`（失败带 `code`）；响应头 `X-Api-Stage`（GA 动作 `GA`；501 为 `-`）。
- 状态口径：**已实现并通过契约测试** / **待用户确认（本轮 501）** / **明确 501 不支持** / **实验或范围外（Beta 🧪）**。
- 未实现/实验动作一律 HTTP 501 + `successful=false` + `code=NOT_IMPLEMENTED`；完全未知 action → 400 `UNKNOWN_ACTION`；未知 domain → 400 `INVALID_DOMAIN`；未带/无效 token → 401 `UNAUTHENTICATED`。

## 汇总（可重算）

| 指标 | 数值 |
|---|---:|
| api.md 接口条目（`###` 章节，逐 action 一行） | 113 |
| 其中 Beta 🧪 实验性接口 | 19 |
| action 名去重（跨 domain 同名只计一次） | 110 |
| domain:action 去重 | 113 |
| **已实现**（IMPLEMENTED，GA） | **50** |
| 其中 W3.7 原有实现 | 29 |
| 其中 W4.5 本轮新增实现 | 21 |
| **待用户确认**（本轮 501） | 26 |
| **明确 501 不支持** | 18 |
| **实验或范围外（Beta 🧪）** | 19 |
| 未实现合计（501） | 63 |
| KNOWN_ACTIONS 去重 action | 110 |
| IMPLEMENTED 条数 | 50 |
| 已实现 action 全部在 KNOWN_ACTIONS 中 | 是 |

- **契约测试证据**：`apps/server/src/test/java/com/southgrid/demx/web/W4ApiContractTest.java`（18 个测试）本轮逐一覆盖 W4.5 新增 21 个动作的通道/字段/分页/权限/错误语义；`W4RetentionTest`（6 个测试）覆盖 W4.6 保留清理/扫描上限/配置范围。server JUnit 211/211 通过（基线 187 + 新增 24）。W3.7 原有 29 个动作沿用 W3 整体验收证据（W3 JUnit 222/222、W3 E2E 122/122 含 W3.7 段），本轮 W4.5 只做源码复核与既有 e2e 断言更正，未逐 action 另写 HTTP 断言。
- **HTTP 契约脚本**：`tests/w4_api_contract.py`（self-contained 登录/encrypt/token，凭据仅来自 `$DEMX_W3_ROOT/secrets`），**本轮未对真实运行实例执行**（工作树分支未部署）；lead 部署后按脚本输出 JSON 重算证据。既有 W3.7 `tests/w3_e2e.py` 段已按计划内语义变更更新（getAuditRecord/501 取样动作）。
- **兼容性风险（沿用 W3-KI-01）**：`encrypt` 密文是自研 AES-256-GCM+用途 AAD 的 hex 编码，未与官方 DEM 黄金样本比对；只能保证本平台 `encrypt → getToken` 自闭环。时间/状态/字段映射为工程适配口径。
- **W4.5 新增实现说明**：`getAuditRecord` 按 ID 精确查询（新增 `AuditStore.findById`/`AuditService.get`，不存在 404，不扫第一页）；`getDatabaseSqls`/`getDmIni` 基于最近一次 `SQL_DETAIL`/`INI` 深快照（不虚构历史区间检索）；`deleteMainframe`/`createDatabase`/`modifyDatabase`/`deleteDatabase` 走 `PlatformService` 现有方法（createDatabase 仅 `type=DB`，`config`/`backupSeachPath`/`startParam`/`autoRestart=true` 等无对应字段的参数明确 400）；`getAlertConfigs`/`getAlertConfig`/`setAlertEnable` 走 `AlertPlatformService.listConfigs/getConfig/updateConfig`；`markAlertHistories` 对 ACTIVE/ACKNOWLEDGED/IGNORED 事件调用 `alertPlatform.close`（≤100 条，幂等跳过已关闭/已恢复）；`getAlertNotifications` 由 `NotificationService.listRecords` 派生（SMTP/WEBHOOK 通道，userId/userName 无模型 → null）；`createAlertRuleGroup`/`modifyAlertRuleGroup`/`deleteAlertRuleGroups`/`addAlertRulesForGroup`/`removeAlertRulesFromGroup` 走 `AlertPlatformService` 模板 CRUD；数值 itemId/value2/strFilters/monItemId/gid≠0 明确 400；`deleteUdSqls`/`deleteUdScripts` 走 `CustomMonitorService.delete`（类型不符 404）；`createUser`/`modifyUser` 走 `IdentityService`（roleId 单选，pwd 兼容 encrypt 密文或明文；enable=false 为建后禁用/禁用调用；email/phone/description 无列 → 400 UNSUPPORTED_PARAMETER，不静默丢弃）。`deleteResourcePkgs` 修回官方 `ids`（逗号分隔），保留旧 `id` 兼容。

## 逐 action 完整表（113 行，与 api.md 一一对应）

| # | domain | action | 官方功能摘要 | 实验性 | 本次结论 | 原因 / 证据 |
|---|---|---|---|:---:|---|---|
| 3.1 | `base` | `modifyCurrentUser` | 修改当前登录用户基础信息 | GA | 待用户确认（本轮 501） | DEMX 有 /api/me/profile 与 /api/auth/change-password，但官方 oldPwd/newPwd 需 encrypt、且 email/phone 在 USER 表无列；字段兼容映射待确认 |
| 4.1 | `development` | `getServerConnections` | 查询数据库连接列表。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.2 | `development` | `getServerConnection` | 查询数据库连接信息。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.3 | `development` | `createServerConnection` | 添加数据库连接。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.4 | `development` | `modifyServerConnection` | 修改指定数据库连接配置信息。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.5 | `development` | `deleteServerConnections` | 删除指定的数据库连接。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.6 | `development` | `getDatabaseUsers` | 查询指定连接的所有数据库用户。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.7 | `development` | `getDatabaseUser` | 查询指定连接的数据库用户的详细信息。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.8 | `development` | `createDatabaseUser` | 创建指定连接的数据库用户 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.9 | `development` | `modifyDatabaseUserPassword` | 修改指定连接的数据库用户密码 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.10 | `development` | `modifyDatabaseUserPrivilege` | 修改指定连接数据库用户的权限(至少配置角色/系统/对象权限中的一项)。仅修改请求中涉及的权限，未涉及权限不变。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.11 | `development` | `resetDatabaseUserPrivilege` | 重置指定连接数据库用户的权限(至少配置角色/系统/对象权限中的一项) | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.12 | `development` | `deleteDatabaseUser` | 删除指定连接的数据库用户。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.13 | `development` | `getObjectDDL` | 通过连接服务器执行DBMS_METADATA.GET_DDL获取对象定义语句。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.14 | `development` | `executeSelect` | 执行一条SELECT查询SQL，返回查询结果。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.15 | `development` | `executeDDL` | 执行CREATE/DROP/ALTER/TRUNCATE等数据库管理SQL。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.16 | `development` | `executeDDLAsync` | 异步执行CREATE/DROP/ALTER/TRUNCATE等数据库管理SQL，返回任务ID。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.17 | `development` | `querySqlAsyncTask` | 根据任务ID查询异步SQL任务执行信息。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 4.18 | `development` | `cancelSqlAsyncTask` | 取消指定的异步SQL任务，释放数据库连接，任务将以CANCELLED状态保留可供查询。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 5.1 | `alert` | `getAlertRuleItems` | 查询告警项信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 5.2 | `alert` | `getAlertRuleGroups` | 查询告警模板列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 5.3 | `alert` | `getAlertRuleGroup` | 查询指定告警模板的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 5.4 | `alert` | `createAlertRuleGroup` | 创建告警模板。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.5 | `alert` | `modifyAlertRuleGroup` | 修改告警模板。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.6 | `alert` | `deleteAlertRuleGroups` | 删除指定的告警模板。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.7 | `alert` | `addAlertRulesForGroup` | 给指定告警模板添加告警规则。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.8 | `alert` | `removeAlertRulesFromGroup` | 删除指定告警模板的告警规则。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.9 | `alert` | `getAlertConfigs` | 查询告警配置列表。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.10 | `alert` | `getAlertConfig` | 查询指定告警配置的详细信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.11 | `alert` | `createAlertConfig` | 创建告警配置。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.12 | `alert` | `modifyAlertConfig` | 修改告警配置。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.13 | `alert` | `deleteAlertConfigs` | 删除指定的告警配置。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.14 | `alert` | `addAlertRulesForConfig` | 给指定告警配置添加告警规则。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.15 | `alert` | `removeAlertRulesFromConfig` | 删除指定告警配置的告警规则。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.16 | `alert` | `addApplyRuleGroups` | 给指定告警配置添加应用的告警模板。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.17 | `alert` | `removeApplyRuleGroups` | 删除指定告警配置应用的告警模板。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.18 | `alert` | `getAlertHistories` | 查询告警历史列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 5.19 | `alert` | `getAlertHistory` | 查询指定告警历史的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 5.20 | `alert` | `markAlertHistories` | 标记指定告警历史已处理。一次最多同时标记100条告警历史 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.21 | `alert` | `getAlertNotifications` | 查询告警通知列表。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.22 | `alert` | `setAlertEnable` | 启用或禁用告警配置。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 5.23 | `alert` | `setMailNotifyEnable` | 启用或禁用告警配置的邮件通知。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.24 | `alert` | `setCustomNotifyEnable` | 启用或禁用告警配置的自定义通知。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.25 | `alert` | `addNotificationUsers` | 添加指定告警配置的通知用户。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.26 | `alert` | `removeNotificationUsers` | 删除指定告警配置的通知用户，一次最多删除10位用户。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.27 | `alert` | `addApplyResources` | 给指定告警添加应用资源（主机、数据库、进程等）。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 5.28 | `alert` | `removeApplyResources` | 删除指定告警配置的应用资源（主机、数据库、进程等），一次最多删除10个资源。 | GA | 待用户确认（本轮 501） | 告警配置完整模型：官方 AlertConfig 含多规则/多模板/多资源/多通知用户/邮件与自定义通知开关；DEMX 仅支持 模板×单资源×渠道，缺通知用户与多资源数据模型，硬映射会丢语义 → 需模型扩展并由用户确认 |
| 6.1 | `audit` | `getAuditRecords` | 查询审计信息列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 6.2 | `audit` | `getAuditRecord` | 查询指定的审计信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.1 | `resource` | `getMainframes` | 查询主机列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.2 | `resource` | `getMainframe` | 查询指定的主机信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.3 | `resource` | `deleteMainframe` | 删除已失效的主机监控。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.4 | `resource` | `setMainframesNetCfg` | 配置主机内外网IP。 批量配置时，仅当所有目标主机针对请求参数均有且仅有一个匹配的IP地址时，才会执行网络配置操作 | GA | 待用户确认（本轮 501） | DEMX 有单机网络配置 API（PUT /api/hosts/{id}/network），但官方批量语义 targetType/ids/canRepeatedNetCfg 及“全部主机唯一匹配才执行”的原子性未确认 |
| 7.5 | `resource` | `getDatabaseNodes` | 查询数据库实例的清单列表，单层平铺展示，不分级。 | 🧪 Beta | 实验或范围外（Beta 🧪） | 官方标注实验性（19 条之一）；不进入 IMPLEMENTED，统一 501 NOT_IMPLEMENTED |
| 7.6 | `resource` | `getDatabases` | 查询数据库相关信息，包括单机数据库和集群数据库。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.7 | `resource` | `getDatabase` | 查询数据库信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.8 | `resource` | `getCluster` | 查询集群/单机组信息。 | GA | 明确 501 不支持 | DEMX 无集群/单机组数据模型，且无真实 DM 集群/DSC/W 测试环境（环境受限 P1 缺口）；不提供伪集群 |
| 7.9 | `resource` | `createDatabase` | 添加数据库单实例监控 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.10 | `resource` | `modifyDatabase` | 修改指定单实例或集群下单站点的监控配置信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.11 | `resource` | `deleteDatabase` | 从监控列表中删除当前数据库监控信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.12 | `resource` | `createCluster` | 添加集群/单机组监控信息。 | GA | 明确 501 不支持 | DEMX 无集群/单机组数据模型，且无真实 DM 集群/DSC/W 测试环境（环境受限 P1 缺口）；不提供伪集群 |
| 7.13 | `resource` | `modifyCluster` | 修改指定集群/单机组的监控配置信息。 | GA | 明确 501 不支持 | DEMX 无集群/单机组数据模型，且无真实 DM 集群/DSC/W 测试环境（环境受限 P1 缺口）；不提供伪集群 |
| 7.14 | `resource` | `deleteCluster` | 从监控列表中删除当前集群/单机组监控信息。 | GA | 明确 501 不支持 | DEMX 无集群/单机组数据模型，且无真实 DM 集群/DSC/W 测试环境（环境受限 P1 缺口）；不提供伪集群 |
| 7.15 | `resource` | `getMetricGroups` | 查询对应类型的监控指标。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.16 | `resource` | `getMetrics` | 查询指定对象的相关指标的监控信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.17 | `resource` | `getTopMetricGroups` | 查询对应类型的监控TOP指标。 | GA | 明确 501 不支持 | DEMX 无 TOP 指标采集/数据源（TOP 指标为 DEM 实时监控专有）；CLUSTER 也无模型，不能伪造 |
| 7.18 | `resource` | `getTopMetrics` | 查询指定对象的相关指标的监控TOP信息。(基本对应DEM资源监控对应资源打开后的实时监控) | GA | 明确 501 不支持 | DEMX 无 TOP 指标采集/数据源；返回 getMetrics 数据冒充 TOP 会误导 |
| 7.19 | `resource` | `getDatabaseSqlStatistic` | 查询数据库指定时间内SQL统计信息。每次最多返回top条数据，top可由请求参数自行设置 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 7.20 | `resource` | `getDatabaseSqls` | 查询数据库指定时间内SQL明细信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.21 | `resource` | `getDmIni` | 查询数据库V$DM_INI视图中参数信息。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 7.22 | `resource` | `getIniFileContent` | 远程读取数据库指定INI配置文件的内容。 | GA | 明确 501 不支持 | 需 Agent 读取数据库实例 INI 文件内容；当前只有 V$DM_INI 参数快照(INI)，无文件内容采集 |
| 8.1 | `resource_pkg` | `getResourcePkgs` | 查询资源包列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 8.2 | `resource_pkg` | `getResourcePkg` | 查询资源包的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 8.3 | `resource_pkg` | `deleteResourcePkgs` | 删除指定的资源包。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 9.1 | `ud_script` | `getUdScripts` | 查询自定义脚本列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 9.2 | `ud_script` | `getUdScript` | 查询自定义脚本的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 9.3 | `ud_script` | `deleteUdScripts` | 删除指定的自定义脚本。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 10.1 | `ud_sql` | `getUdSqls` | 查询自定义SQL列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 10.2 | `ud_sql` | `getUdSql` | 查询自定义SQL的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 10.3 | `ud_sql` | `deleteUdSqls` | 删除指定的自定义SQL。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 11.1 | `deploy` | `deployDatabases` | 部署达梦数据库/集群。 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 11.2 | `deploy` | `startDatabases` | 启动达梦数据库，支持集群节点批量启动。 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 11.3 | `deploy` | `stopDatabases` | 停止达梦数据库，支持集群节点批量停止。 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 11.4 | `deploy` | `modifyInis` | 修改数据库各类INI参数。 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 11.5 | `deploy` | `redeployDatabases` | 维护达梦数据库/集群。 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 11.6 | `deploy` | `undeployDatabases` | 卸载数据库/集群 | GA | 明确 501 不支持 | deploy 域是数据库部署/启停/改INI/卸载等危险写操作，计划列为 P2/范围外；DEMX 不执行真实部署 |
| 12.1 | `role` | `getRoles` | 查询角色列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 12.2 | `role` | `getRole` | 查询DEM角色的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 12.3 | `role` | `createRole` | 创建DEM的角色。 | GA | 待用户确认（本轮 501） | 官方角色是数值模块权限（0/3/7：MANAGER/DTS/...），与 DEMX 权限点代码目录不同，映射需确认 |
| 12.4 | `role` | `modifyRole` | 修改指定的DEM角色。 | GA | 待用户确认（本轮 501） | 官方角色是数值模块权限（0/3/7），与 DEMX 权限点代码目录不同，映射需确认 |
| 12.5 | `role` | `deleteRoles` | 删除指定的DEM角色 | GA | 待用户确认（本轮 501） | 官方角色删除涉及内置角色保护/引用中角色/批量 ids；DEMX 仅单删且有引用保护，需确认语义 |
| 12.6 | `role` | `getDemModules` | 查询DEM模块信息。 | GA | 待用户确认（本轮 501） | 官方返回 DEM 专有模块权限标识（MANAGER/DTS/...）；DEMX 模块目录不同，自造映射会误导 → 是否映射 DEMX 模块清单待确认 |
| 12.7 | `role` | `getSYSObjectGrants` | 查询角色所有对象受权信息。 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 12.8 | `role` | `addSYSObjectGrants` | 将一些对象授权给指定角色 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 12.9 | `role` | `deleteSYSObjectGrants` | 回收某角色一些对象的权限 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 13.1 | `user` | `getUsers` | 查询用户列表。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 13.2 | `user` | `getUser` | 查询DEM用户的详细信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 13.3 | `user` | `createUser` | 创建DEM的用户。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 13.4 | `user` | `modifyUser` | 修改指定的DEM用户。 | GA | 已实现并通过契约测试 | W4.5 JUnit W4ApiContractTest（本轮新增）; HTTP tests/w4_api_contract.py（待部署后运行） |
| 13.5 | `user` | `deleteUsers` | 删除指定的DEM用户。 | GA | 待用户确认（本轮 501） | 官方为批量删除用户（ids）；DEMX 无批量删用户 API，且需防误删最后一个 ADMIN/级联会话，语义待确认 |
| 13.6 | `user` | `getSsoUsers` | 查询SSO用户列表。 | GA | 明确 501 不支持 | DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外） |
| 13.7 | `user` | `getSsoUser` | 查询DEM的SSO用户。 | GA | 明确 501 不支持 | DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外） |
| 13.8 | `user` | `createSsoUser` | 创建DEM的SSO用户。 | GA | 明确 501 不支持 | DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外） |
| 13.9 | `user` | `modifySsoUser` | 修改指定的SSO用户。 | GA | 明确 501 不支持 | DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外） |
| 13.10 | `user` | `deleteSsoUsers` | 删除指定的SSO用户。 | GA | 明确 501 不支持 | DEMX 无 SSO 用户模型/单点登录能力（SSO 明确为 P2 范围外） |
| 13.11 | `user` | `getSYSObjectGrants` | 查询用户所有对象受权信息。 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 13.12 | `user` | `addSYSObjectGrants` | 将一些对象授权给指定用户 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 13.13 | `user` | `deleteSYSObjectGrants` | 回收某用户一些对象的权限 | GA | 待用户确认（本轮 501） | 官方对象授权（资源包/文档等授权对象）在 DEMX 无对应模型；DEMX 用 ROLE_RESOURCE_GRANT 授权 HOST/DB/进程/资源组，语义不同，需用户确认兼容口径 |
| 14.1 | `sysconfig` | `encrypt` | 使用加密引擎加密字符串。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 14.2 | `sysconfig` | `getToken` | 获取DEM登录认证的token。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 14.3 | `sysconfig` | `getSYSConfig` | 查询DEM系统配置信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 14.4 | `sysconfig` | `modifySYSConfig` | 修改DEM系统配置信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |
| 15.1 | `sysstat` | `getSYSStatus` | 查询DEM系统状态信息。 | GA | 已实现并通过契约测试 | W3.7 已实现（W3 阶段 JUnit 222/222、W3 E2E 122/122 整体验收；本轮 W4.5 复核，未逐 action 新增 HTTP 断言） |

## 附：W4.6 P1 收尾（同分支，非 API action）

- **W3-KI-06 保留期清理**：新增 `W3RetentionService`，`W3Scheduler.purgeW3Runs()` 每轮清理`custom_run_retention_days`（原有，小批量有界）、`inspect_retention_days`（INSPECT_RUN + INSPECT_RESULT + REPORT_FILE + dataDir/reports/inspection-<id>.html 物理文件）、`batch_run_retention_days`（BATCH_RUN + BATCH_RUN_ITEM）。只删已结束且过期记录（`STATUS <> 'RUNNING'`，RUNNING 永不删）；每类每 tick 最多 5 批（500/100/200 行）；幂等；有清理/失败时写 `JOB_RUN_LOG` 与审计 `w3.retention.purge`（actor=system）。报告物理文件删除前校验：REPORT_TYPE=INSPECT_*、文件名 `inspection-<数字>.html`、storagePath 必须 `reports/<filename>`，且位于 dataDir/reports 内、非符号链接的普通文件；不匹配/越界文件跳过并计数 `reportPhysicalFilesSkipped`，失败计数 `reportPhysicalFilesFailed`。配置范围校验：`inspect_retention_days`/`batch_run_retention_days` 1–3650，0/3651/非整数 400。
- **BatchService.listRuns 受限用户分页扫描上限**：`MAX_SCOPED_RUN_SCAN_PAGES=50` × 100 行/页（5000 行）；达到上限即停并返回 `scanTruncated=true`（日志告警），不再无界扫；未受限（superAdmin）路径仍是单次查询 `scanTruncated=false`。
- **P1 三态清单**：见 `docs/acceptance/W4-范围核对.md`。

*生成时间：2026-12-20 14:02（Asia/Shanghai）；重新生成：`python scripts/api/build_dem_v2_matrix.py`。*
