# DEM API v2 兼容矩阵（W3.7，P0 域）

- 依据：`_调研_20261215/api.md`（113 条接口条目，action 去重后 110 个，19 个实验性 🧪）与 W0-A 取证记录。
- 实现入口：`POST /api/v2/{domain}?action={action}`；鉴权用 `token` 请求头（浏览器 Cookie 不参与）。
- 统一响应外层：`data / successful / timestamp / duration / status / message`；响应头 `X-Api-Stage`（GA/Beta/Deprecated）。
- 状态口径：
  - **GA 已实现**：调用现有 service/service 层能力，统一 envelope。
  - **501 NOT_IMPLEMENTED**：文档出现过、W3 未实现；返回 `successful=false`，绝不伪造成功。
  - **400 INVALID/DOMAIN**：缺失 action / 完全未知 action / 非 sysconfig 域调用 getToken。
- 本文档由 W3.7 交付时人工整理，不是自动生成；矩阵状态以 `DemV2Controller.IMPLEMENTED` 为代码事实。

## 已实现（P0 域，W3）

| domain | action | 说明 |
|---|---|---|
| sysconfig | encrypt | 返回 hex 编码的自研 AES-256-GCM 密文（见“兼容性风险”） |
| sysconfig | getToken | demUser + demPwd（encrypt 密文）+ validTime → token（仅返回一次；库中只存 SHA-256） |
| sysconfig | getSYSConfig | 系统配置列表（keyword 过滤；掩码项只返回 `******`） |
| sysconfig | modifySYSConfig | 数组 [{name,value}] → 走 SystemConfigService 校验/审计 |
| sysstat | getSYSStatus | 平台可真实测量的字段（pid/startTime/startUser/cpuPercent/memPercent/rss/threads 等）；未采集字段 null |
| resource | getMainframes | 主机列表（keyword/status 过滤；status=success/unknown） |
| resource | getMainframe | 单主机详情（id 必填） |
| resource | getDatabases | {`standalones`, `clusters`}：DB 列表；clusters 恒为空（W3 不伪造集群） |
| resource | getDatabase | 单 DB 详情（id 必填） |
| resource | getMetricGroups | 按 type=MF/DB 返回 MetricCatalog 指标目录 |
| resource | getMetrics | type=MF/DB + id + startTime/endTime（+可选 metricKeys）；走 MetricQueryService 聚合查询 |
| resource | getDatabaseSqlStatistic | 基于最新 SQL_STAT 深度快照；DBA 级明细依赖 W2 快照真实数据 |
| alert | getAlertRuleGroups | 告警模板分页列表（ruleName 过滤） |
| alert | getAlertRuleGroup | 告警模板详情 |
| alert | getAlertRuleItems | 指标目录作为告警项 |
| alert | getAlertHistories | 告警事件列表（solved/resourceId 过滤，分页） |
| alert | getAlertHistory | 单个告警事件 |
| audit | getAuditRecords | 审计列表（pageNum/pageSize/status 过滤） |
| user | getUsers | 用户列表（分页） |
| user | getUser | 用户详情 |
| role | getRoles | 角色列表 |
| role | getRole | 角色详情 |
| resource_pkg | getResourcePkgs | 资源包列表（name/fileVersion 过滤） |
| resource_pkg | getResourcePkg | 资源包详情 |
| resource_pkg | deleteResourcePkgs | 删除资源包 id |
| ud_sql | getUdSqls / getUdSql | 自定义监控（SQL 类）列表/详情 |
| ud_script | getUdScripts / getUdScript | 自定义监控（SCRIPT 类）列表/详情 |

## 明确未实现（501）

- 告警写入类全部（create/modify/deleteAlertRuleGroup、addAlertRulesForGroup、getAlertConfigs、createAlertConfig、
  markAlertHistories、getAlertNotifications、setAlertEnable、addNotificationUsers、addApplyResources 等）。
- 开发工具域 development 全部（getServerConnections、executeSelect、executeDDL 等；实验性 🧪）。
- 集群/数据库部署维护 deploy 全部；cluster 创建/修改/删除。
- 用户/角色写操作（createUser、modifyUser、deleteUsers、createRole、modifyRole、deleteRoles、getSYSObjectGrants 等）。
- getAuditRecord：W3 未实现按 ID 精确查询 → 已从 IMPLEMENTED 移除，返回 501 NOT_IMPLEMENTED（审计整改 P0-5）。
- getAlertConfigs/getAlertConfig、getDatabaseSqls、getDmIni、getIniFileContent、getTopMetricGroups、getTopMetrics、
  getDatabaseNodes、getMainframe 写操作、getUdScripts 删除等：W3 列为 **未实现 501**。
- 实验性 🧪 的所有动作：即使名字出现在 `KNOWN_ACTIONS`，当前全部 501（不宣称通过）。

> 说明：`KNOWN_ACTIONS` 中列出的官方 action 若未进入 `IMPLEMENTED`，一律返回 HTTP 501 + `NOT_IMPLEMENTED` 失败包；
> 未知 action 返回 400 UNKNOWN_ACTION。

## 兼容性风险（必须如实告知）

- `encrypt` 的密文是目前自研 `CryptoService.encryptPurpose("dem-api-secret")` + 大写 hex，
  **未与官方 DEM 黄金样本比对**（W0-A 仅记录官方文档示例，没有可用实机 golden 样本）。因此只能保证
  自研平台 `encrypt → getToken` 闭环；不能声称与官方 DEM 的加密算法逐字节兼容。
- getToken 的 `demPwd` 校验走自研密文解密；不对官方历史 token 的编码格式做兼容承诺。
- 时间字符串：请求 startTime/endTime 支持 `yyyy-MM-dd HH:mm:ss`（按 Asia/Shanghai）或带偏移 ISO-8601；
  返回 timestamp 形状需以官方黄金样本进一步验证（当前为 `yyyy-MM-dd HH:mm:ss`）。
- 数据模型映射（例如 host.status→success/unknown、db.status→success/fail/unknown）为工程适配口径。