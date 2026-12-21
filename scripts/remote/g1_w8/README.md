# G1（8KB 页 DM8 全量迁移实测）远程执行脚本

日期：2026-12-21；基线 HEAD `1e39447`。这些脚本只用于 G1 先导实测，不是产品运行依赖；未修改 `V001–V020` 或 `apps/`/`agents/` 源码。

## 文件

| 文件 | 用途 |
|---|---|
| `01_verify_instance.sh` | 以 SYSDBA 复核新建 `DEMXW8@5248` 的页大小/字符集/LENGTH_IN_CHAR，并新建空用户/模式 `DEMX_W8` |
| `02_start_server.sh` | 把 HEAD 当前源码构建的 jar 指向全新 `DEMX_W8` 启动一次服务（端口 18088），触发 `SchemaMigrator` |
| `03_verify_migration.sh` | 以 `DEMX_W8` 查询迁移后的 `SCHEMA_VERSION`、表清单、目标列定义、约束与业务行数 |
| `G1WriteProbe.java` | JDBC 边界写入探针（真实业务表 + 临时行上限表，338 次尝试，结束后不留探针行） |
| `04_post_probe_state.sh` | 探针后只读复核（19 迁移/58 表/0 数据行/无临时表/仍 8192 页） |

## 在测试机上的前置步骤（本次由会话中临时脚本完成，未全部收进本目录）

1. 在 2.9GB 内存的 Kylin 测试机上，以 `dmdba` 用 `dminit` 初始化独立实例（不要使用共享 5237 实例）：
   ```bash
   sudo -u dmdba /dm/dmdbms/bin/dminit PATH=/dm/data/G1W8 PAGE_SIZE=8 \
     DB_NAME=DEMXW8 INSTANCE_NAME=DEMXW8 PORT_NUM=5248 CHARSET=1 \
     SYSDBA_PWD=<generated> SYSAUDITOR_PWD=<generated> BUFFER=128 LOG_SIZE=256 AUTO_ADJ_PARA=0
   ```
   口令写入测试机 `/home/demxdev/g1-w8/secrets/`（目录 700、文件 600），不要进仓库/证据。
2. 低内存启动前在 `/dm/data/G1W8/DEMXW8/dm.ini` 把 `MEMORY_POOL` 调至 40、`BUFFER` 调至 64、`MAX_SESSIONS` 调至 100（保留 `dm.ini.dminit-orig`；不要改页大小相关行为）。
3. 启动隔离实例：
   ```bash
   sudo -u dmdba bash -c 'cd /dm/data/G1W8/DEMXW8 && setsid /dm/dmdbms/bin/dmserver /dm/data/G1W8/DEMXW8/dm.ini > dmserver.out 2>&1 < /dev/null & echo $! > dmserver.pid'
   ```
   等 5248 监听后确认 `V$BUFFERPOOL.PAGE_SIZE` 全为 8192。
4. 同步本仓 HEAD 工作区到测试机 `/home/demxdev/w4-g1w8` 并用 JDK17 离线构建：
   `mvn -B -o -Dmaven.test.skip=true -f apps/server/pom.xml package`（产物 jar SHA-256 应记录到证据；本次为 `187dabfa…`）。
5. 依次执行 `01_verify_instance.sh` → `02_start_server.sh`（后台退出，等启动完成约 21s）→ `03_verify_migration.sh`。
6. 把 `G1WriteProbe.java` 放到 `/home/demxdev/g1-w8/probe/`，用 JDK17 和 `/home/demxdev/w4-g1w8/libs/DmJdbcDriver.jar` 编译后运行：
   ```bash
   javac -encoding UTF-8 -cp DmJdbcDriver.jar -d out G1WriteProbe.java
   java -Dfile.encoding=UTF-8 -cp DmJdbcDriver.jar:out G1WriteProbe \
     jdbc:dm://127.0.0.1:5248 DEMX_W8 /home/demxdev/g1-w8/secrets/demx_w8.pass \
     out/g1_write_results.csv out/g1_write_summary.txt
   ```
7. 再执行 `04_post_probe_state.sh`；停掉 G1 服务与隔离实例（保留 `/dm/data/G1W8` 数据目录），把 `evidence/` 与 `probe/out/` 的输出下载到仓库 `evidence/G1/`。

## 结果

实测报告：`docs/acceptance/W1-W4_8KB页DM8迁移实测_20261221.md`。分支 A：19/19 迁移成功，写入在 8KB 页行预算处失败（`-2665 记录超长`）。证据详见 `evidence/G1/README.md`。
