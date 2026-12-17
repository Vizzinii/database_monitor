# 数据库迁移与初始化（DEMXDB 5237 / 模式 DEMX）

## 自动迁移（正常方式）

平台启动时 `SchemaMigrator` 自动执行：
1. 若无 `SCHEMA_VERSION` 则建表；
2. 读取 `classpath:db/migrations/V*.sql`（来源 `southgrid-dem/deploy/db/migrations/`，Maven 构建时打进 jar）；
3. 按文件名序执行尚未记录的版本（按分号切分、忽略注释；在 `SCHEMA_VERSION` 记录 version/description/sha256 checksum/applied_at）；
4. 再次启动只做检查、不重复执行（日志：`Schema migration check complete: 2 migrations already applied, 0 newly applied`）。

当前迁移：`V001__init.sql`（阶段一 14 张表）、`V002__stage2_alerts.sql`（阶段二：`ALERT_STATE` 连续命中状态表 + `ALERT_EVENT` 资源索引 + `SYSTEM_CONFIG.service_key` 掩码占位，4 条语句）。已部署实例从阶段一升级到阶段二只需替换 jar 并重启（平台启动时自动应用 V002，2026-12-18 实测：`Applied migration V002__stage2_alerts.sql (4 statements)`，重新部署后 `2 migrations already applied, 0 newly applied`，阶段一数据未动）。

**不要手工重复执行 V001**（表已存在会报错）；空库初始化直接启动平台即可。

## 手工执行（仅排障/空库重建参考）

```bash
# 测试机，DEMX 用户
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
( cat southgrid-dem/deploy/db/migrations/V001__init.sql; echo; echo 'exit;' ) \
  | /dm/dmdbms/bin/disql DEMX/<DEMX口令>@127.0.0.1:5237
```

## 重置阶段一业务数据（仅测试环境重跑证据用）

`reset-data.sql` 清空 `PROBE_TASK/COLLECT_HEALTH/METRIC_SAMPLE/INGEST_BATCH/COLLECT_CONFIG/DB_CREDENTIAL/DB_INSTANCE/HOST/AGENT_NODE`，并把 `CONFIG_STATE.config_version` 置 1；**不动** `SCHEMA_VERSION`、`SYSTEM_CONFIG`、`OLD_DEMX_*` 旧原型备份。平台与 Agent 均在运行时会继续写入，重跑前先停 Agent。

## 旧原型备份

- `dexp` 导出：测试机 `/home/demxdev/backup/demx_legacy_20261217.dmp`（325,484 B）+ `.log`（2026-12-17 20:10，旧 6 张表：DEMX_ALERT 6、DEMX_METRIC_DEF 10、DEMX_SAMPLE 4810、DEMX_SCHEMA_VERSION 1、DEMX_STRATEGY 9、DEMX_TARGET 1 行）。
- 旧 6 张表已改名 `OLD_DEMX_*` 留在 DEMX 模式中；不进入新模型、不被新代码查询。
- 备份副本 `V001__init.sql` 在 `/home/demxdev/backup/`（人工校验用）。

## 新建用户/授权

DEMXDB 实例中 `DEMX` 用户已存在且拥有 `DEMX` 模式全部对象；新环境按测试机同等步骤建用户/模式后授权（`GRANT CREATE TABLE, CREATE SEQUENCE ... TO DEMX` 或 DBA 到 DEMX 模式）。迁移脚本只操作当前用户（DEMX）模式，表名前缀无模式名。
