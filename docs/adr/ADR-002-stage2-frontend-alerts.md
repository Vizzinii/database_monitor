# ADR-002：阶段二前端、最小登录与告警引擎实现

- 状态：已采纳（2026-12-18）
- 关联：`W0B_执行计划_20261217.md` §2、`W0B_技术设计方案_20261217.md` §12、ADR-001

## 背景

阶段一交付了 Agent 网关 + DEMXDB 数据通道（M1）。阶段二需要在不接官方 DEM 任何组件的前提下实现：最小登录、真实数据页面、失联判定与“未知”、阈值告警（触发/去重/恢复/失败不消警）与自动化测试、系统配置最小页（`service_key` 掩码）、主机网络配置。

测试机（Kylin V10，2 vCPU / 2.9 GB）无 Node/npm；宿主机有 Node 22 / npm 10，但默认 npm 源证书过期（需显式使用官方 registry）；平台与 Agent 同时运行内存约 1.3 GB 余量。

## 决策

| 维度 | 决策 | 理由 |
|---|---|---|
| 前端框架版本 | React 18.3.1 + TypeScript 5.6 + Vite 5.4 + react-router-dom 6.28；无 UI 组件库/图表库 | 稳定、依赖少、产物小（JS ~259KB / CSS ~26KB gzip 前）；趋势图用自绘 SVG |
| 前端分发 | 宿主机 `npm run build` → `apps/web/dist` → Maven 资源打入 `BOOT-INF/classes/static`；`WebRoutesController` 对 SPA 路由 forward `/index.html` | 测试机不跑 Node；单 jar 部署、同源 Cookie 会话 |
| 最小登录 | 单管理员环境变量 `DEMX_AUTH_USER/PASSWORD` + `DEMX_AUTH_ENABLED`（默认 false）；`AuthService` 内存会话 256bit 令牌 + `HttpOnly; SameSite=Strict` Cookie（8h 滑动）；`AuthFilter` 只拦 `/api/**`，白名单 health/auth；`/agent/**` 仍用 Agent 密钥 | 无外部依赖、无会话表迁移、不引入 Spring Security 复杂度；满足“最小会话登录、RBAC 留 W1”；会话不持久化（重启需重登）已记录 |
| 告警持久状态 | 新增 `ALERT_STATE`（rule×resource 唯一）持久化连续命中计数/firstHitAt；`ALERT_EVENT` 保存 ACTIVE/RESOLVED 历史 | “重启后连续计数不丢”只有计数落库才能保证；事件表不存中间计数会丢 streak |
| 告警评估时机 | `/agent/report` 入库事务提交后同步调用 `AlertEngine.evaluate`（方法 `synchronized` + 内层事务）；任何告警异常只记日志 | 保证样本入库不被告警失败影响；评估与事件创建原子；同 rule×resource 串行避免双 ACTIVE（单实例部署足够） |
| ERROR/NO_DATA 语义 | 只有 `status=OK` 且 `value` 非空样本参与评估；ERROR/NO_DATA 完全不触碰状态机（不推进计数、不创建、不恢复） | 计划 2.6“采集失败/无数据不静默消警；无数据不误报”的直接实现；单测 + 真实链路验证 |
| 规则变更语义 | 修改规则定义清空该规则连续计数并保留活动事件（下一次 OK 样本按新定义继续命中则更新同一事件、非命中则 RESOLVED）；停用/删除规则 RESOLVED 其活动事件，删除保留历史事件 | 避免旧规则的命中与新定义拼成错误触发；历史可追溯 |
| 失联判定 | `@Scheduled(fixedDelay=5000)` 的 `LivenessService`：HOST/AGENT 用 `mf_invalid_time`（`LAST_HEARTBEAT_AT`），DB 用 `db_invalid_time`（每次上报刷新的 `DB_INSTANCE.UPDATED_AT`）；阈值每次读 `SYSTEM_CONFIG`；只改线上状态行 | 计划 2.5 明确 180/300s；页面直接按状态行显示，无缓存数值；系统配置页修改立即生效 |
| 直连测试 | 平台进程 `DriverManager` JDBC（`dm.jdbc.driver.DmDriver`，login timeout 6s），错误消息合并 cause 链（如 `Communication error \| ConnectException: Connection refused`），口令打码；成功消息用 `V$INSTANCE.SVR_VERSION`（驱动 metadata 是 8.1.4.170 驱动版本，不能代表 DB 版本） | 与 Agent 探针失败消息口径一致，便于用户判断原因 |
| service_key | `SYSTEM_CONFIG.service_key`（masked=1），启动时随机生成；读写接口只返回 `******`；PUT 响应不含值；日志不记录值 | 计划 2.7b“修改不回显”；真实 RPC 使用留 W1 |
| 健康度/告警列 | 健康度列保留但显示 `--`（未采/未实现，不造分，W1）；告警列=真实 ACTIVE 事件条数；首页“告警中”=正常但存在活动告警的对象数 | W0-B 不编造指标；首页与列表同源保证数量一致（差异 TBD 已登记） |
| 智能体/探针 | 不改 Agent 代码；阶段二所有告警/失联/页面复用阶段一样本与配置接口；探针离线判定继续按 `mf_invalid_time` 读 `SYSTEM_CONFIG` | 稳定数据通道，避免回归 M1 |

## 后果

- 正向：单 jar 交付（后端 + 前端 + 迁移）；无新增后端第三方依赖（仅前端 devDeps）；告警状态机可单测（内存版 AlertStore 语义与 SQL 实现一致）+ 真实链路 E2E；页面全部真实数据。
- 负向/已知：会话内存态（平台重启失效）；告警评估在单 JVM 同步串行（多实例部署需分布式锁，W0-B 单实例）；规则不支持文本型指标/复合条件/聚合窗口（W0-B 最小：单指标即时值 + 连续计数 + 可选持续时间）；健康度、数据库级 CPU/内存/IO 等未采项不显示；见 `W0B-M2-页面对照清单_20261218.md` D1–D15。
- 构建注意：同步盘会生成 `*.baiduyun.uploading.cfg` 伴生文件，`rsync.ps1` 已排除；在测试机清理 `apps/web/dist` 与 `target` 后重建，避免旧资源（含残留 cfg）打进 jar。
