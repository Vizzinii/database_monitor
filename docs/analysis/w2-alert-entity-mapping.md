# W2.1 告警项 / 模板 / 告警配置 / 事件处置 实体映射

- 日期：2026-12-19（Asia/Shanghai）
- 依据：[W1-W4 代码编写计划](../../../W1-W4_代码编写计划_20261218.md) §2.2（W2.1）、§2.3（W2.2）；W0-A 页面对照清单（D1–D15）与实机 DM8 视图实测
- 口径：本轮无法取得官方 DEM 手册原文（与 W1 指标口径相同的取证限制）。下表的官方术语映射以 W0-A 取证记录 + 规划文档用语为准，**不是**从官方 DEM 二进制/资料复制来的结构。没有依据处已标“本平台自定”，验收不得对外宣称与官方 DEM 同义或同算法。

## 1. 四类实体的对应关系

| 规划用语 | 本平台实现 | 说明 |
|---|---|---|
| 告警项（指标项） | 代码内 `MetricCatalog` 条目（指标 key + 中文名 + 单位 + targetType） | 告警规则/模板规则只能引用 `MetricCatalog` 中的数值指标；文本指标不可做阈值比较。不是独立表：指标定义随代码发布。 |
| 告警模板 | `ALERT_TEMPLATE` + `ALERT_TEMPLATE_RULE` | 一组可复用的阈值条件；不绑定具体资源。模板可启用/停用、复制；删除为逻辑删除（`DELETED_AT`）；被配置引用时禁止删除（409 `TEMPLATE_IN_USE`）。 |
| 告警配置 | `ALERT_CONFIG` + `ALERT_CONFIG_CHANNEL` | 模板（条件集合）+ 一个具体资源（TARGET_TYPE/TARGET_ID：HOST/DB/PROCESS）+ 通知渠道；启用后由服务端自动生成/同步 `ALERT_RULE`。 |
| 独立告警规则 | `ALERT_RULE`（`CONFIG_ID IS NULL`） | W0-B/W1 的单规则模式，**完全保留**；升级不迁移/不删除旧规则与旧事件。 |
| 告警事件 | `ALERT_EVENT`（V007 快照 + V010 处置时间/人） | 状态：ACTIVE / ACKNOWLEDGED / IGNORED / CLOSED / RESOLVED（见 §3）。 |
| 事件处置记录 | `ALERT_EVENT_ACTION` | 每次人工转换一行（动作、原状态、新状态、操作人 id/用户名、备注、时间）。 |
| 静默 | `ALERT_SILENCE` | 作用域 GLOBAL / CONFIG / RESOURCE；**只抑制通知入队，事件仍生成/更新**（本平台自定语义，见下）。 |
| 告警通知用户 | 未单独实现“用户↔配置”通知表 | W2 以“配置 → 通知渠道”为主；通知内容为事件摘要（不含敏感数据）。用户/角色级通知接收人在 W3/W4 再评估；不渲染空壳。 |

## 2. 配置绑定后如何生成规则（W2 实现约定）

1. `POST /api/alert-configs` 校验模板存在、target 类型/存在性、对象授权（`alert.view` + 对象范围）、模板内至少一条适用于该 targetType 的启用规则。
2. 在**同一事务**内对模板中每条 applicable 的启用规则创建一条 `ALERT_RULE`：
   - `CONFIG_ID` = 配置 ID，`TARGET_RESOURCE_ID` = 绑定资源 ID，`TEMPLATE_RULE_ID` = 模板规则 ID；
   - name = "<配置名> · <metric>"（≤200），description = "模板:<模板名> | <规则说明>"（≤500）；
   - `CONSECUTIVE_TIMES`/`DURATION_SEC`/`SEVERITY`/`ENABLED` 取模板规则值。
3. 评估仍走 W1.5 `AlertEngine`（ALERT_STATE 持久计数、ALERT_RULE 行锁、事件快照）；新增：`TARGET_RESOURCE_ID` 非空的规则**只评估绑定资源**。
4. 模板/模板规则/配置 修改（PUT）在事务内重新同步：缺的新建、改的更新（清计数）、不再适用的停用；配置/模板停用会关闭（RESOLVED）其生成规则下的活动事件。
5. 配置生成的规则在 `/api/alert-rules` 中带 `configId/source="CONFIG"`，直接 PUT/DELETE 返回 409 `CONFIG_RULE_READONLY`（必须通过配置修改）；不得用独立规则方式绕过绑定范围。
6. 删除配置 = 逻辑删除 `ALERT_CONFIG.DELETED_AT` + 停用生成规则；**历史事件不改**（快照仍完整可读）。

## 3. 事件状态机（W2 最终语义）

```
              ACK                IGNORE             CLOSE
ACTIVE ──────────► ACKNOWLEDGED ─────► IGNORED
  │                    │                  │
  │ IGNORE             │ ACK              │ ACK
  ▼                    ▼                  ▼
IGNORED          (ACK 仅 ACTIVE/IGNORED)   ...
  │
  └─ CLOSE ─→ CLOSED（终态）
条件恢复（OK 样本不命中）对 ACTIVE/ACKNOWLEDGED/IGNORED → RESOLVED（自动）
RESOLVED 为只读历史；CLOSED 不再自动恢复，也不因继续命中重新打开
```

| 动作 | 允许的原状态 | 新状态 | 说明 |
|---|---|---|---|
| ACKNOWLEDGE | ACTIVE、IGNORED | ACKNOWLEDGED | 认领（处理中）；继续命中只更新同一条事件、不改状态 |
| IGNORE | ACTIVE、ACKNOWLEDGED | IGNORED | 忽略；条件持续期间不新建事件 |
| CLOSE | ACTIVE、ACKNOWLEDGED、IGNORED | CLOSED | 终态；**条件恢复时清零连续计数但状态保持 CLOSED**；恢复后新一轮连续命中（状态计数从 0 起）可产生新的 ACTIVE 事件 |
| 自动恢复 | ACTIVE、ACKNOWLEDGED、IGNORED（OK 非命中样本） | RESOLVED | 不改 CLOSED；ERROR/NO_DATA 不参与 |

- 非法转换返回 **409 `ILLEGAL_TRANSITION`**；事件已被并发改动返回 409 `EVENT_TRANSITION_CONFLICT`（行锁 `SELECT ... FOR UPDATE`）。
- 所有人工动作要求 `alert.manage` + 事件对象范围；成功/拒绝均审计。
- **未做（P1 增量）**：窗口聚合 avg/max/min/count 与 AND/OR 复合条件。模板规则的 `windowSec` 必须为 0、`aggFunc` 必须为 `last`（服务端返回 400 `WINDOW_AGG_UNSUPPORTED`）；没有在页面/文档宣称已支持。
- 静默语义（本平台冻结）：静默期**不阻止事件生成/状态更新**，只在事件状态转换事务入队通知时跳过（通知记录也查不到该静默区间内的新记录）；静默不删除已有通知记录；到期自动失效（按 END_AT > now）。符合 W1 文档“静默只抑制通知”的选项（计划要求先写规格再实现，此即规格）。

## 4. 通知映射（W2.3）

| 概念 | 实现 |
|---|---|
| 渠道 | `NOTIFY_CHANNEL`：TYPE=SMTP/WEBHOOK；CONFIG_ENC 用 `CryptoService.encryptPurpose("notify-channel", JSON)`（AAD 用途隔离）；GET 只返回掩码（password/secret = ******） |
| 配置渠道关联 | `ALERT_CONFIG_CHANNEL`（唯一 CONFIG_ID+CHANNEL_ID） |
| 通知记录/outbox | `NOTIFY_RECORD`：EVENT_ID、CHANNEL_ID、TRANSITION、STATUS（PENDING/SENDING/SENT/FAILED）、ATTEMPTS、NEXT_ATTEMPT_AT、LAST_ERROR、SENT_AT、DURATION_MS、DEDUP_KEY UNIQUE、PAYLOAD_JSON |
| 触发/恢复/处置 | 转换名 = TRIGGER、RESOLVED、ACKNOWLEDGED、IGNORED、CLOSED（处置转换统一用目标状态）；DEDUP_KEY = `e:<eventId>:c:<channelId>:<transition>` |
| 重试 | 失败按 `notify_retry_base_sec * 2^(attempts-1)`（上限 3600s）指数退避；达到 `notify_max_attempts` 后 FAILED；人工 `POST /api/notify-records/{id}/retry` 重置 PENDING/attempts=0 |
| 租约 | `W2Scheduler` 每 5s 以 `JobLeaseService` 的 `notify_dispatch` 租约领取；claim 条件 UPDATE（PENDING 或已到期的 SENDING→SENDING，ATTEMPTS+1），SENDING 租约 90s 后可被重领（重启续发） |
| SSRF | 默认拒绝 loopback/私网/link-local/CGNAT/ULA；渠道显式 `allowPrivate=true` 才允许（测试夹具用 127.0.0.1 需显式开启） |
