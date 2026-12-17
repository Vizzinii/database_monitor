# ADR-001：W0-B 技术栈与运行时

- 状态：已采纳（2026-12-17）
- 决策人：W0-B 执行方（阶段一）
- 关联：`W0B_技术设计方案_20261217.md` §3、`W0B_执行计划_20261217.md` 1.3

## 背景

W0-B 从零重建自研平台（旧原型 `database-monitor/` 冻结停用，表结构/采集路径不沿用）。测试机为 Kylin V10（2 vCPU / 2.9 GB 内存），已停官方 DEM 与 DEMDB 腾内存；系统默认 Java 8 且官方 dmagent 依赖 Java 8，不能替换；测试机**没有 Node/npm**；已有 `/opt/demx/tools/jdk-17.0.21.1+2` 与 `/opt/demx/tools/apache-maven-3.9.16`，Maven 中央仓库可达（`/root/.m2` 有 Spring Boot 3.3.5 缓存）。

## 决策

| 维度 | 决策 | 理由 |
|---|---|---|
| 平台语言/框架 | Java 17 + Spring Boot 3.3.5（web / jdbc / validation） | 计划 §4.2 指定 Java 17 + Spring Boot 3；需要 JDBC 访问 DM8 与内嵌 HTTP 服务；Java 生态稳定 |
| 持久层 | **Spring JDBC（JdbcTemplate）+ 手写 SQL**（替代计划的 MyBatis） | W0-B 阶段一表/查询量小（14 张表、简单 CRUD 与按索引查询），`JdbcTemplate` 无额外依赖、无 XML/映射器学习成本，DM8 兼容性完全可控；不引入 MyBatis 启动/依赖风险。偏离原计划“MyBatis”一项已记录；后续如查询复杂度上升（阶段二告警/统计），可在不改表与接口契约的前提下引入 MyBatis 或保持 JDBC |
| 迁移 | 自研 `SchemaMigrator`：启动时按 `classpath:db/migrations/V*.sql` 顺序执行、`SCHEMA_VERSION` 记录版本/校验和；不引入 Flyway/Liquibase | DM8 对第三方迁移工具支持不确定；脚本量小（V001 39 条语句）；语义简单可审计；迁移脚本唯一来源 `deploy/db/migrations`，构建时打进 jar |
| 主键 | `SEQ_DEMX` 序列（DM8 `NEXTVAL`，旧原型已验证同型用法） | 与 DM8 兼容、无自增方言风险 |
| 加密 | 平台侧 AES-256-GCM（JDK 自带 `javax.crypto`）；落库主密钥 `DEMX_MASTER_KEY`，下发 Agent 用 `SHA-256("demx-db-cred-v1|"+agentId+"|"+agentKey)` 派生 | 不引第三方 KMS；主密钥不离开平台；满足评审“落库主密钥+下发派生密钥”口径 |
| Agent | Java 17 独立进程：`java.net.http.HttpClient` + Jackson + DM8 JDBC；无 Spring；`maven-shade-plugin` 打可执行 fat jar + 系统范围驱动 | 启动快、内存小（Xmx128m）；符合计划“Java 17 Agent，不依赖官方 dmagent”；主动出站、无监听端口 |
| 前端 | 阶段二：React + TypeScript + Vite，宿主机 `npm run build` 后上传静态包（测试机无 Node） | 计划指定；内存限制下不在测试机跑 Node 构建 |
| 存储 | 达梦 DM8 实例 DEMXDB（5237）/模式 DEMX，V001 新建 14 张表；旧 6 张 `DEMX_*` 备份并改名 `OLD_DEMX_*` | 计划与评审要求；不沿用旧原型表 |
| 运行 | 平台 `-Xms128m -Xmx320m`、Agent `-Xms64m -Xmx128m`（`-XX:+UseSerialGC`）；平台绑定 `127.0.0.1:18080`；系统默认 Java 8 不动，启动脚本显式 `JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2` | 2.9 GB 内存；与官方 dmagent（Java 8）隔离 |
| 驱动 | `libs/DmJdbcDriver.jar` = 测试机 `/dm/dmdbms/drivers/jdbc/DmJdbcDriver8.jar`（8.1.4.170，SHA-256 `755556ed…a7d0328`） | DM8 标准 JDBC 驱动，属第三方依赖，需在依赖清单登记（阶段三扫描）；不得使用官方 DEM/dmagent 组件 |
| 最小鉴权 | 阶段一管理接口不鉴权（回环）；阶段二加最小会话登录（单管理员 + 开关）；RBAC 留 W1 | W0-B 边界 |
| 版本库 | `southgrid-dem/` 内 `git init`，基线 tag `w0b-baseline` | 1.3 要求 |

## 后果

- 正向：依赖极少（Spring Boot 3 全家桶 + DM 驱动 + Agent 的 Jackson），构建/启动快；迁移/加密/协议完全自研可控，便于阶段三零依赖扫描。
- 负向/待办：无 MyBatis 让复杂查询需手写 SQL（阶段二如需要再评估）；无 Flyway 需要自己保证迁移脚本兼容 DM8（已在空库和重复启动下实测）；测试机无 `node`，阶段二前端需在宿主机搭建工具链。
- 合规：产品运行不依赖官方 DEM、dmagent 或官方后台表结构；测试机上官方安装与数据保留，仅作对照。
