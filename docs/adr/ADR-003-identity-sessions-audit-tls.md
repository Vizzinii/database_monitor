# ADR-003 身份治理、持久会话、审计与 TLS（W1.1/W1.2）

- 状态：**已接受（Accepted）**（2026-12-18 实现，2026-12-19 W1 验收通过）
- 关联：W1 计划 §1.3/§1.4；`docs/design/W1-实现契约_20261218.md` §2/§3；`V004__w1_identity_audit.sql`、`V005__w1_resource_groups.sql`
- 代码：`AuthService`/`AuthController`/`AuthFilter`/`PasswordHasher`/`LoginRateLimiter`、`PermissionCatalog`/`PermissionService`/`AuthContext`、`IdentityService`/`IdentityStore`/`IdentityController`、`ResourceGroupService`/`ResourceGroupStore`、`AuditService`/`AuditStore`、`SessionCleanupService`、`bootstrap/IdentityBootstrap`、`deploy/server/*`、`scripts/tls/gen_self_signed.sh`

## 1. 背景

W0-B 只有 `DEMX_AUTH_ENABLED` 单管理员 + JVM 内存会话，无多用户/权限/审计/TLS。W1 必须在不推倒现有 Spring Boot 3.3 + JdbcTemplate + 自研过滤器的前提下，把认证从“环境变量单一口令”升级为数据库身份治理底座，并保证 W0-B 回归与安全默认开启。

## 2. 决策

### 2.1 密码

- 采用 **BCrypt**（`spring-security-crypto:6.3.4` 的 `BCryptPasswordEncoder`，强度 10），仅此一个新增依赖；**不引入 Spring Security 过滤器链**（继续由 `RequestLogFilter` → `AuthFilter` 显式控制）。
- BCrypt 仅处理前 72 字节 → 先对 UTF-8 口令做 SHA-256 十六进制预摘要（固定 64 字符）再 BCrypt；`$2a$10$...` 60 字符只存 `USER_ACCOUNT.PASSWORD_HASH`。不存明文/可逆密文；测试覆盖 >72 字节/中文口令尾部差异。
- 策略：10–128 字符、至少大写/小写/数字/特殊字符三类、不含空白（`PasswordHasher.validatePolicy`）；新建/重置/改密均校验。引导管理员仅要求非空≤128，但 `MUST_CHANGE_PASSWORD=1` 强制首次改密。
- **引导**：`IdentityBootstrap` 仅当 `USER_ACCOUNT` 为空时，用 `DEMX_AUTH_USER/DEMX_AUTH_PASSWORD` 创建 ADMIN（BCrypt、强制改密）；此后登录只查库（`USERNAME_LOWER` 唯一索引，大小写不敏感）。空库未给口令/用户名 → 抛错拒绝启动，绝不使用固定默认口令。引导/用户创建/重置/改密均不进日志明文。
- 管理员禁用/改密/重置撤销该用户全部会话；`LOCKED` 只由登录失败自动产生，管理员可设 `ACTIVE`/`DISABLED`；禁止自己禁用自己、禁止禁用/降级最后一个启用 ADMIN（`ROLE` 行 `FOR UPDATE` 串行化 + 复核）。

### 2.2 会话与 CSRF

- `USER_SESSION` 只存 `TOKEN_HASH`（SHA-256）与 `CSRF_HASH`（SHA-256），不存明文；Cookie `DEMX_SESSION` HttpOnly + SameSite=Strict + Path=/ + Max-Age=8h（可配），HTTPS 时加 Secure；`DEMX_CSRF` 非 HttpOnly（前端读取后放 `X-CSRF-Token`），HTTPS 时 Secure。
- validate：`IdentityStore.validateSession` 用单条条件 UPDATE 对“未撤销且未过期且所属账号非 DISABLED”的会话原子更新 `LAST_SEEN_AT/EXPIRES_AT` 并读取用户；无行返回 null。logout：`revokeSession` 条件 `REVOKED_AT IS NULL AND EXPIRES_AT > now`，并发 validate/logout 中只有一个赢家，不“复活”（UPDATE 只命中未撤销行，撤销后 validate 无行）。每次请求从 DB 重建权限/范围 → 角色/授权/资源组成员变更下一请求生效。
- 登录失败：账号连续 5 次（可配）→ `STATUS='LOCKED'`、`LOCKED_UNTIL=now+15min`（可配），锁定期内即使口令正确也 429 `ACCOUNT_LOCKED`（错误口令统一 401 `BAD_CREDENTIALS`，不暴露账号存在性）；按 IP 5 分钟窗口失败 10 次（可配）→ 429 `TOO_MANY_ATTEMPTS`（内存 `LoginRateLimiter`，单实例；重启清空——测试与文档明确）。不存在的账号执行等时 BCrypt 拖平耗时。失败/锁定/节流均写审计（不含口令）。
- **CSRF**（`AuthFilter` 内实现，不单独加过滤器）：对已认证会话的 `/api/**` 非 GET/HEAD/OPTIONS（登录除外）：`X-CSRF-Token` == `DEMX_CSRF` Cookie 且 `SHA-256(头)` == 会话 `CSRF_HASH`，且 `Origin`（或缺失时 `Referer`）与请求 scheme/host/port 同源；任一项失败 403 `CSRF_INVALID` + `csrf.rejected` DENIED 审计（带 sessionId/原因，不含令牌）。GET 读请求无需 CSRF。
- `MUST_CHANGE_PASSWORD=1` 会话仅允许 `/api/auth/me|change-password|logout`，其余 `/api/**` 403 `PASSWORD_CHANGE_REQUIRED`；改密/重置后撤销全部会话，必须新口令重登。
- `/agent/**` 不走浏览器 Cookie 认证/CSRF（各自 `X-Agent-Id/X-Agent-Key`）；`/api/v2/**` 位于 `/api` 下（W3 引入自有 token 前保持默认拒绝）。`/api/health`、`/api/auth/login|logout|me` 精确白名单不变；原始可疑路径（`%`、`;`、`//`、`..`、反斜杠、控制字符）先 400 拒绝。`RequestLogFilter` @Order(HIGHEST_PRECEDENCE) 仍先于 `AuthFilter`。

### 2.3 权限与对象范围

- 权限点为代码内 `PermissionCatalog`（14 项，冻结）；内置角色 ADMIN（隐式全部权限+全部资源，不可删）、OPERATOR、VIEWER 与默认权限由 V004 写入。
- `ROLE_RESOURCE_GRANT`：`HOST` 授权=该主机+其下全部 DB；`DB` 授权=仅该 DB（不因此可看主机列表）；`RESOURCE_GROUP` 授权=该组**当前**成员（主机成员继续带出其下 DB，DB 成员仅该 DB；组增删成员即时生效）；ADMIN 全部。`PermissionService.require(permission[,type,id])` 对不存在对象 404、存在越权/无权限 403 `FORBIDDEN` + DENIED 审计（action=权限点）；`visibleHostIds()/visibleDbIds()/visibleAgentIds()` 用于列表过滤（返回 null 表示不限，空集合表示无可见）。
- 服务层强制：主机列表/详情/编辑/删除/分组/overview；DB 列表/详情/增改删/直连测试/探针/频率；`/api/samples`、`/api/collect-health`、`/api/metrics/query`、告警规则/事件与首页计数；命令创建/列表/详情/取消；系统配置、审计、用户/角色/组/权限目录 API。前端仅做隐藏（`/api/auth/me.permissions` + `roleRefs` 角色名）；越权以后端 403 为准。`ResourceGroupService` 的 `listGroups/getGroup` 仅 `group.manage` 可读（主机列表的 `groups` 字段由服务端对主机查看者返回，不额外放开组 APIs）。
- 资源组：`RESOURCE_GROUP`/`RESOURCE_GROUP_MEMBER`（成员仅 HOST/DB），同组唯一；CRUD + `POST/DELETE /api/resource-groups/{id}/members` 均写审计；`PUT /api/hosts/{id}/groups` 仅替换该主机 HOST 成员，不触碰 DB 成员与其他主机，写 `group.membership.replace`。

### 2.4 审计

- `AUDIT_LOG`（ID、EVENT_TIME、ACTOR_USER_ID、ACTOR_NAME、ACTION、RESULT、RESOURCE_TYPE、RESOURCE_ID 字符串化、DETAIL_JSON CLOB、REQUEST_ID、CLIENT_IP）；只追加，无删除/修改 API。`AuditService.success/failure/denied/record` 写库失败只记 error 日志（不改变业务结果、不回滚已提交迁移），不打印 detail。
- 脱敏：detail 按键名（password/passwd/pwd/token/secret/key/authorization/cookie/credential/signature/hash 等）整体替换 `***`；字符串值内联 `password=…`/`token:…`/`Bearer …` 也替换；最长 500 字符/项，detail_json 上限 8192 字符（超出写 `{_truncated:true,originalLength}`）；不存原始请求体/响应体。
- 覆盖动作（示例）：`auth.login`（成/败/锁定原因）、`auth.account.locked`、`auth.logout`、`auth.password.change`、`identity.bootstrap`、`user.create/update/password.reset`、`role.create/update/delete`、`group.create/update/delete/member.add/member.remove/membership.replace`、`csrf.rejected`、权限点本身作为 action 的 DENIED、`host.update/network.update/delete`、`db.create/update/delete`、`collect.config.update`、`alert.rule.create/update/delete`、`system.config.update`、`probe.create`、`command.create/claim/result/cancel/timeout/expire`。后台/Agent 动作无 Web 会话时 ACTOR_NAME=`system`、USER_ID NULL；`audit-logs` 查询 1-based 分页，筛选 from/to（带偏移 ISO-8601）、userId、action、result、resourceType、resourceId；读取需 `audit.view`。响应为解析后的 detail 对象，前端折叠展示。

### 2.5 TLS

- Spring Boot 原生 `server.ssl.*`，由环境变量映射：`DEMX_TLS_ENABLED`（默认 false）、`DEMX_TLS_KEYSTORE`、`DEMX_TLS_KEYSTORE_PASSWORD`、`DEMX_TLS_KEYSTORE_TYPE`（默认 PKCS12）、`DEMX_TLS_KEY_ALIAS`。默认仍只监听 `127.0.0.1` 回环 HTTP（SSH 隧道/反代）；生产入口应将 `DEMX_TLS_ENABLED=true` 并提供正式 CA 证书，勿暴露自签测试端口。
- `scripts/tls/gen_self_signed.sh <non-synced-dir> [SAN_HOST]`：keytool RSA2048/PKCS12，SAN 含 localhost/127.0.0.1（及可选测试 IP/主机名）；随机口令写 600 `keystore.pass`；导出 `demx-server.crt` 并生成 Agent 用 `demx-truststore.p12`；拒绝覆盖已有 keystore。证书/口令仅测试用，不入库。`deploy/server/start.sh/status.sh` 按 `DEMX_TLS_ENABLED` 用 https 做健康检查（自签场景 `-k` 仅本机测试）。
- Agent `PlatformClient`：默认 JVM 信任库 + 主机名校验（HTTPS 默认校验证书）；`agent.properties` 可选 `tls.truststore`、`tls.truststore.password`、`tls.truststore.type` 显式信任库（仅测试 CA/自签）。负例：未配 trustStore 的 Agent 对自签 HTTPS 报 `SSLHandshakeException ... PKIX path building failed` 且不注册（`evidence/W1/w1_tls_agent_negative.txt`）。证书续期：替换 keystore 文件并重启平台（`stop.sh/start.sh`）；若 SAN/CA 变化，同步更新 Agent trustStore 并重启 Agent；不提供自动续签。

## 3. 备选方案与取舍

- 引入完整 Spring Security 过滤器链 vs 保留自研 `AuthFilter`：选后者（改造面小、W0-B 路径绕过/访问日志回归可保留、无新框架语义）；代价是 CSRF/会话逻辑自实现需更全负例（已覆盖）。
- Argon2id vs BCrypt：选 BCrypt（Spring 自带，无额外原生依赖）；以 SHA-256 预摘要解决 72 字节问题。
- 审计同步入库 vs outbox：W1 选同事务外同步 best-effort 写（业务失败不影响），满足“成功/拒绝可查”；极端审计丢失不做 W1 阻断（已记录 `AuditService` 吞异常行为）。
- IP 节流内存态 vs DB 表：内存实现简单，单实例语义；多节点/重启会重置，文档与测试明确（重启清空），账号级锁定已持久化。

## 4. 后果

- 正面：多用户最小权限、对象隔离、持久会话重启恢复、CSRF/TLS 默认安全、全链路审计、无新增过滤器链/UI 框架；W0-B 回归通过。
- 代价/限制：单实例内存 IP 节流；`ResourceGroupService.listGroups` 需 `group.manage`（资源组页对 host.manage 用户提示无权限）；仅有 `db.manage` 无 `host.view` 的自定义角色不能从 UI 拉主机下拉（见已知问题 W1-KI-04）；新增 `spring-security-crypto` 需补 SBOM/NOTICE（W1-KI-08）。

## 5. 2026-12-19 审批整改补充（P0）

- **治理类写操作仅超级管理员**：资源组全部读/写（含 PUT /api/hosts/{id}/groups）与用户/角色写操作（create/update/resetPassword/role create/update/delete）在服务端额外要求 superAdmin（PermissionService.requireSuperAdmin），否则 403+DENIED 审计；内置 OPERATOR 默认权限由 V009 移除 group.manage（V004 不改）。ADMIN 仍隐式全权，认证关闭/后台任务不受限。
- **审计独立事务**：AuditStore.insert 为 REQUIRES_NEW，业务事务回滚不删除 FAILURE/DENIED 审计；RequestLogFilter 最早建立 WebRequestContext（requestId/客户端 IP），/api/auth/login 等白名单请求的审计也带 REQUEST_ID/CLIENT_IP。
- **转发头默认不信任**：新增 TrustedProxy；仅 remoteAddr 精确命中 DEMX_TRUSTED_PROXIES（默认空）时使用 X-Forwarded-For/Proto/Host/Port，用于登录 clientIp、Cookie Secure 判定、Origin 同源校验与访问日志；LoginRateLimiter 追踪 IP 硬上限 20000（LRU）且每 IP 失败时间戳上限=maxFailures。
- **脱敏**：AuditService.isSensitiveKey 不再一律屏蔽含 key 的键名（configKey 等可读）；明确秘密词与以 key 结尾的敏感键仍脱敏，内联凭据模式仍清洗。
- **TLS 脚本**：scripts/tls/gen_self_signed.sh 修正 SAN 生成，不再产生 dns:127.0.0.1（IP 用 ip: 条目）。
