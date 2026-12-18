# DEMX 平台与自研 Agent 安装说明（W0-B 最小版）

> 适用版本：W0-B（server `0.1.0`，Agent `0.1.0`）。本文件是阶段三 3.7 要求的“部署/安装说明最小版”。
> 目标读者：在 Linux 测试/试点环境从零安装本产品的实施人员。W0-B 的范围：平台 + 元数据库 schema + 自研 Agent；不包含官方 DEM/dmagent、不包含 HTTPS/TLS、RBAC、离线补传。

## 1. 组成与前置

| 组件 | 说明 | 前置 |
|---|---|---|
| 平台 `southgrid-dem-server.jar` | Spring Boot 3 可执行 jar（内嵌前端静态包与 V001/V002/V003 迁移脚本） | Java 17（Temurin 17.0.21.1 已测）；仅监听 `127.0.0.1:18080`（可改） |
| 元数据库 | DM8 实例中的独立 schema（测试机：DEMXDB 5237，schema `DEMX`；验收 fresh：schema `DEMX_M3`） | DM8 已启动；一个具备 `RESOURCE` 角色（CREATE TABLE 等）的用户；空 schema 首次启动自动迁移 |
| 自研 Agent | `demx-agent.jar` + `DmJdbcDriver.jar` + `bin/*.sh`（离线包 `demx-agent-0.1.0.tar.gz`） | Java 17；只主动出站，不监听任何端口 |
| 被监控数据库 | DM8（如 EXAMDB 5238），账号需可见 `V$*`/`DBA_*` 视图（W0-B 用 SYSDBA 口径） | JDBC 网络可达（Agent 直连 + 平台直连测试） |

测试机已有工具（本环境）：`/opt/demx/tools/jdk-17.0.21.1+2`、`/opt/demx/tools/apache-maven-3.9.16`（仅构建机需要 Maven；运行机只要 JDK 17）。

## 2. 首次安装（平台）

```bash
# 1) 准备目录（示例 /opt/demx；可为任意目录）
mkdir -p /opt/demx/{app,bin,config,logs,run}

# 2) 放置发布物与脚本
cp southgrid-dem-server.jar /opt/demx/app/
cp deploy/server/{start.sh,stop.sh,status.sh} /opt/demx/bin/
chmod 755 /opt/demx/bin/*.sh

# 3) 新建空 schema 用户（DM SQL 语法：口令不能用单引号括起！口令只用字母数字）
#    以 DEMXDB 的 SYSDBA 执行（口令由实施人员本地保管，勿写入脚本/仓库）：
/dem/dmdbms/bin/disql 'SYSDBA/<SYSDBA_PWD>@127.0.0.1:5237' <<'SQL'
CREATE USER DEMX_MY IDENTIFIED BY <字母数字口令, 如 M3xxxxxxxx> DEFAULT TABLESPACE MAIN;
GRANT RESOURCE TO DEMX_MY;
COMMIT;
SQL

# 4) 生成 server.env（chmod 600；样例见 deploy/server/server.env.example）
#    必填：DEMX_META_URL/USER/PASSWORD、DEMX_MASTER_KEY（openssl rand -base64 32）、DEMX_ENROLL_KEY（openssl rand -hex 16）
#    最小登录：DEMX_AUTH_ENABLED=true、DEMX_AUTH_USER=admin、DEMX_AUTH_PASSWORD=<随机口令>
cp deploy/server/server.env.example /opt/demx/config/server.env
chmod 600 /opt/demx/config/server.env
# 编辑填入真实值。注意：DEMX_HOME 要在调用 start.sh 之前通过环境变量指定
# （例如 DEMX_HOME=/srv/demx /srv/demx/bin/start.sh；默认 /opt/demx），写在 server.env 内不能再改变根目录位置。
# 若 JDK 17 不在 $DEMX_HOME/tools/jdk-17.0.21.1+2，请显式 export DEMX_JAVA_HOME=<JDK17 路径> 后再执行 start.sh。

# 5) 启动（首次启动自动建表/迁移 001、002、003）
/opt/demx/bin/start.sh
/opt/demx/bin/status.sh
curl -s http://127.0.0.1:18080/api/health
# 期望 {"status":"UP","version":"0.1.0","time":"...","database":"UP"}
```

- 端口/绑定：`DEMX_PORT`（默认 18080）、`DEMX_BIND_ADDRESS`（默认 `127.0.0.1`）。W0-B 仅回环；远程访问用 SSH 端口转发，不要直接暴露公网。
- 首次启动会生成随机 `service_key`（仅掩码可见）并执行 `SchemaMigrator`：空 schema 执行 `V001__init.sql`（14 表）+ `V002__stage2_alerts.sql`（ALERT_STATE 等）+ `V003__db_last_report.sql`（`DB_INSTANCE.LAST_REPORT_AT` 列与索引）→ 15 表 + `SCHEMA_VERSION`；重启只检查不重复执行（`3 migrations already applied, 0 newly applied`）。从旧版本升级时 V003 自动执行；旧库 `service_key` 若为明文或首版 `enc:v1:` 密文，启动时自动迁移为带用途 AAD 的 `enc:v2:` 密文（迁移失败会拒绝启动，不会带着明文继续运行）。
- 停/启/状态：`stop.sh`（SIGTERM 优雅停，≤30s）、`start.sh`（等 `/api/health` ≤90s）、`status.sh`。堆内存固定 `-Xms128m -Xmx320m`（小内存测试机实测可运行）。
- 失败排查：`/opt/demx/logs/server.out` 与 `server.log`；数据库口令错会以 `用户名或密码错误` 失败。日志绝不写口令。

## 3. 首次安装（自研 Agent，离线包）

离线包结构（`deploy/agent/` 模板 + `agents/demx-agent` 构建产物）：

```
demx-agent-0.1.0.tar.gz
├── install.sh                      # 安装脚本（生成 agent.key 到 conf/agent.properties，600）
├── demx-agent.jar                  # 自研 Agent（shade，含 Jackson）
├── lib/DmJdbcDriver.jar            # 第三方 DM JDBC 驱动
├── bin/{start.sh,stop.sh,status.sh}
├── conf/agent.properties.template
└── THIRD_PARTY_NOTICES.txt          # 达梦 JDBC 驱动的版权/许可/免责声明（随包）
```

```bash
# 推荐先把离线包解压到独立的暂存目录（直接解压到安装目录的原地配置也支持，见本节末说明）
STAGE=/tmp/demx-agent-pkg
rm -rf "$STAGE" && mkdir -p "$STAGE" && tar -xzf demx-agent-0.1.0.tar.gz -C "$STAGE"
bash "$STAGE/install.sh" --server-url http://127.0.0.1:18080 --enroll-key '<DEMX_ENROLL_KEY>' --install-dir /opt/demx-agent
/opt/demx-agent/bin/start.sh
/opt/demx-agent/bin/status.sh
tail -n 20 /opt/demx-agent/logs/agent.log
```

- `JAVA_HOME`：**Agent** 的 `bin/start.sh` 默认 `/opt/demx/tools/jdk-17.0.21.1+2`（可用 `DEMX_JAVA_HOME=<JDK17 路径>` 覆盖）；**平台** `bin/start.sh` 默认 `$DEMX_HOME/tools/jdk-17.0.21.1+2`，不同机器需 `export DEMX_JAVA_HOME=<JDK17 路径>`。Agent 的 `DEMX_AGENT_HOME` 可指定根目录。
- `install.sh` 用 `/dev/urandom` 在本机生成 `agent.key`，`conf/agent.properties` 600；`data/state.properties`（agentId）由 Agent 首次注册后保存，重启复用 → 不重复注册。**不要删除 state.properties**（丢失后平台按 key 哈希找回同一 Agent，仍不重复建）。
- 注册需要 `enroll-key` 与平台 `DEMX_ENROLL_KEY` 一致，否则 `403 ENROLL_DENIED`（不创建脏记录）。已注册 Agent 的请求只需 `X-Agent-Id` + `X-Agent-Key`。
- 启动后平台 `AGENT_NODE` 出现 1 条 ONLINE、`HOST` 1 条 ONLINE（inner/outer IP 自动回填首个 IP）。Agent 只做 HTTP 出站，无入站端口（`ss -lntup | grep <pid>` = 0）。
- 修改平台地址：编辑 `conf/agent.properties` 的 `server.url`（完整 base URL，不带 `/dem`），重启 Agent。
- 连接参数（`connectParams`）：仅允许白名单 key 的 `key=value&...`（`connectTimeout`、`socketTimeout`、`loginMode`、`loginEncrypt`、`compatibleMode`、`schema`、`appName`、`autoCommit`、`columnNameUpperCase`、`timezone`、`time_zone`）；`connectTimeout`/`socketTimeout` 必须为 1–3600000 的整数毫秒；`loginMode`/`loginEncrypt`/`autoCommit`/`columnNameUpperCase` 仅 0/1/true/false；`compatibleMode` 仅 0–4；其余按字母数字字符集校验。使用已保存凭据时不能修改 host/port/username/connectParams，否则返回 `400 STORED_CREDENTIAL_BOUND`；如要临时测试其他地址，请在表单里填写本次口令（不使用已存凭据）。
- 连接目标 host：只接受合法 IPv4 地址或 RFC-1123 主机名（字母数字、`.`、`-`），不能含 `?`、`&`、`/`、`:`、`;`、空白、方括号等（否则 `400 INVALID_HOST`）；主机名不支持 IPv6 字面量。
- 修改已有数据库实例（`PUT /api/db-instances/{id}`）：只要改 host/port/username/connectParams/hostId 中任一项，就必须在本次请求里重新填写 `password`，否则 `400 STORED_CREDENTIAL_BOUND`（防止把已存口令悄悄发往新目标）。仅改名称、描述、频率、启用状态或重输同值密码（含改密码）不受影响。修改主机“配置网络”的 `innerIp` 时，若该主机下仍有数据库实例指向旧地址，返回 `409 HOST_IN_USE_BY_DB`，需先逐个编辑这些实例并重新输入口令。
- `install.sh` 会校验 `--enroll-key`（8–128 位字母/数字/下划线/连字符）与 `--server-url`（仅 http(s)://host[:port][/path]）字符集；`conf/agent.properties` 先在 0600 临时文件中生成再原子替换，不宽权限落盘。

### 构建 Agent 离线包（在有 Maven 的构建机上）

```bash
cd southgrid-dem
export DEMX_JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
export PATH="$DEMX_JAVA_HOME/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH"
bash scripts/build_agent_package.sh build     # 产出 build/demx-agent-0.1.0.tar.gz（脚本内 chmod 755 install.sh 与 bin/*.sh）
```

`install.sh` 支持两种用法：解压到暂存目录后 `bash <暂存目录>/install.sh --install-dir <目标目录>`（推荐，见上），或直接把离线包解压到目标目录后 `bash <目标目录>/install.sh --install-dir <目标目录>`（原地配置，不会因 `cp` 到自身而失败）。

## 4. 装好之后（验收/自检顺序）

1. 浏览器（或 `curl`）`http://127.0.0.1:18080/` → 管理员登录 → 首页：主机总览 1 正常；数据库空态 `--`。
2. 监控 → 数据库 → 添加：选主机（需已有 inner_ip）→ 填端口/用户名/密码/名称 → “测试 ▾”直连测试、代理测试（各跑正/负例）→ 保存并关闭。
3. 约 1 个采集周期（实测 8–17s）后列表出现 EXAMDB：正常 + OPEN/NORMAL/会话/TPS/QPS；详情 20 项指标；主机详情 12 项指标。
4. 告警 → 规则：新增（如 `db.sessions.total >= 1`，连续 2 次）→ 事件页看到 ACTIVE → 改阈值/恢复正常后自动 RESOLVED。
5. 停止 Agent 观察 `mf_invalid_time=180s`/`db_invalid_time=300s`：页面变“未知”，数值“—”；重新启动后恢复。
6. 系统管理 → 系统配置：`service_key` 仅 `******`，可改不回显；`mf_invalid_time`/`db_invalid_time` 等可调。
- 安全回归（2026-12-18 返工，含下午复审补充）：未登录访问 `/api/**`（含 `/%61pi/...` 等编码路径）必须被拒绝（401/400），被拒请求也会进入访问日志（`RequestLogFilter` 先于认证过滤器）；直连测试/探针/修改实例/主机网络都不得在未重输口令时把已存凭据发往其他目标；`service_key` 在库中为 `enc:v2:`（AES-256-GCM + 固定用途 AAD）密文；新增 `DB_INSTANCE.LAST_REPORT_AT`（API `lastReportAt`/`reportAgeSec`）用于失联计时，页面“最近上报（失联计时）”显示该字段。

## 5. 升级/重装/清理

- 升级：替换 `app/southgrid-dem-server.jar` → `stop.sh` → `start.sh`（迁移自动、幂等）；配置与数据保留。
- 全新重装（测试环境）：停止平台/Agent → 用 SYSDBA `DROP USER DEMX_MY CASCADE` → 删除安装目录 → 按 §2/§3 重来。
- 本机 `scripts/remote/m3_fresh_install.sh` 把 §2–§3 自动化（生成新 schema/密钥/目录/端口 18081，耗时约 22s）；该脚本依赖测试机既有路径与 `/home/demxdev/m3-fresh/artifacts`，仅测试环境使用，不是通用安装器。

## 6. 已知限制（安装相关，W0-B 口径）

- 仅 HTTP 回环（`127.0.0.1`）；正式 TLS、远程监听、防火墙放行策略留 W1。远程访问请走 SSH 隧道。
- 单管理员、会话内存态（重启需重新登录）；无 RBAC/审计/多用户（W1）。
- 单个平台只支持一个元数据库 schema（`DEMX_*` 前缀按用户隔离）；W0-B 不做多实例高可用/分布式锁。
- Agent 不做离线补传：待发批次只保存在进程内存 Map，Agent 重启或平台长时间停机期间未送达的样本会丢失，不保证补发；离线补传留 W4。
- 测试机 JDK 17 位于 `/opt/demx/tools/`，生产机请自备并设置 `DEMX_JAVA_HOME`。
- 元数据库与平台可同机也可分机（`DEMX_META_URL`），但需网络可达；W0-B 仅在单机（同 VM）实测。
