# southgrid-dem（南网 DEM 功能对齐平台 · 自研）

- W0-B 自研产品仓库：平台（Java 17 / Spring Boot 3）+ 自研 Agent（Java 17）+ 达梦 DM8 存储。
- **零依赖官方 DEM / dmagent**；官方安装仅留在测试机作对照（已停止，目录与数据保留未动）。
- 当前进度：**W0-B 阶段一「数据通道打通」已完成（M1 通过）；阶段二「平台能看能报警」已完成（M2 通过，2026-12-18）**；阶段三（验收）待执行。
- 文档入口：
  - 设计方案 v1.0：[W0B_技术设计方案_20261217.md](../W0B_技术设计方案_20261217.md)
  - 执行计划：[W0B_执行计划_20261217.md](../W0B_执行计划_20261217.md)
  - 协议 v1.1：[docs/protocols/agent-protocol.md](docs/protocols/agent-protocol.md)
  - 指标字典：[docs/metrics/metric-dictionary.md](docs/metrics/metric-dictionary.md)
  - ADR-001：[docs/adr/ADR-001-tech-stack-runtime.md](docs/adr/ADR-001-tech-stack-runtime.md)
  - 阶段一验收（M1）：[docs/acceptance/W0B-M1-阶段一验收记录_20261217.md](docs/acceptance/W0B-M1-阶段一验收记录_20261217.md)；独立复核：[W0B-M1-阶段一复核记录_20261218.md](docs/acceptance/W0B-M1-阶段一复核记录_20261218.md)
  - 阶段二验收（M2）：[docs/acceptance/W0B-M2-阶段二验收记录_20261218.md](docs/acceptance/W0B-M2-阶段二验收记录_20261218.md)；页面对照清单：[W0B-M2-页面对照清单_20261218.md](docs/acceptance/W0B-M2-页面对照清单_20261218.md)
  - 阶段二执行结果：[../W0B_阶段二执行结果_20261218.md](../W0B_阶段二执行结果_20261218.md)
  - 证据目录：[evidence/M1/](evidence/M1/)、[evidence/M2/](evidence/M2/)（已同步）

## 目录

```text
apps/server/            Spring Boot 3 平台（Agent 网关、入库、管理接口、迁移执行器、加密）
apps/web/               前端（React 18 + TypeScript + Vite；阶段二已实现，宿主机 build 后 dist 打进 server jar）
agents/demx-agent/      自研 Agent（注册/心跳/上报/配置/探针；只主动出站）
deploy/db/migrations/   V001__init.sql + V002__stage2_alerts.sql（唯一迁移源，打包进平台 jar）
deploy/server/          平台 server.env 样例 + start/stop/status
deploy/agent/           Agent 安装/启停脚本 + 配置模板（install.sh 生成 agent.key）
docs/                   协议、ADR、指标字典、验收记录
libs/DmJdbcDriver.jar   DM8 JDBC 驱动 8.1.4.170（来自测试机 /dm/dmdbms/drivers/jdbc/DmJdbcDriver8.jar）
scripts/remote/         宿主机→测试机 SSH 辅助脚本（rsh / rput / rsync）
tests/                  M1a / M1 联调脚本、M2 自动化脚本（m2_*.py，Python 3.10 + Playwright 宿主机执行）
evidence/M1/            阶段一证据
evidence/M2/            阶段二证据（截图、E2E 结果 JSON、SQL/端口扫描等）
```

## 构建（测试机，JDK 17 + Maven 3.9，堆限制 320 MB）

前端先在宿主机构建（测试机无 Node）：

```powershell
cd southgrid-dem/apps/web
npm install        # 官方 npm registry（本机 npm 默认 taobao 源证书过期，需 --registry https://registry.npmjs.org/）
npm run build      # tsc --noEmit && vite build → apps/web/dist → rsync 同步到测试机
```

> `scripts/remote/rsync.ps1` 已排除 `*.baiduyun.*` 等同步盘临时文件（曾导致 dist 里混入旧 index.html 的 `.baiduyun.uploading.cfg`，构建后需在测试机清一次 dist/target）。

```bash
export JAVA_HOME=/opt/demx/tools/jdk-17.0.21.1+2
export PATH="$JAVA_HOME/bin:/opt/demx/tools/apache-maven-3.9.16/bin:$PATH"
export MAVEN_OPTS="-Xmx320m -XX:MaxMetaspaceSize=160m"
cd /home/demxdev/southgrid-dem
mvn -B -f apps/server/pom.xml package            # 测试 + 产出 apps/server/target/southgrid-dem-server.jar
mvn -B -f agents/demx-agent/pom.xml package      # 测试 + 产出 agents/demx-agent/target/demx-agent.jar
```

## 部署（测试机，当前已部署状态）

- 运行目录：`/opt/demx`（`app/southgrid-dem-server.jar`、`config/server.env`（600）、`bin/{start,stop,status}.sh`、`logs/`、`run/`）。
- 平台：`/opt/demx/bin/start.sh` → `http://127.0.0.1:18080`（仅回环；可用 `ssh -L 18080:127.0.0.1:18080 ...` 转发）。堆 `-Xms128m -Xmx320m`。
- 元数据库：DEMXDB 5237 / DEMX（启动时自动迁移 V001、V002）。
- Agent：`/home/demxdev/demx-agent`（`conf/agent.properties` 600、`data/state.properties` 保存 agentId、`logs/agent.log`）；`bin/start.sh|stop.sh|status.sh`。堆 `-Xms64m -Xmx128m`。只出站，不监听端口。
- Agent 离线包：`/home/demxdev/build/demx-agent-0.1.0.tar.gz`（构建产物，见 `deploy/agent/install.sh`）。

## 阶段二：登录/告警/页面（当前运行态）

- 登录：`DEMX_AUTH_ENABLED=true` 时 `/api/**` 需要会话 Cookie（`/api/auth/login|logout|me`、`/api/health` 白名单）；单管理员账号 `DEMX_AUTH_USER` + `DEMX_AUTH_PASSWORD`（仅测试机 `/opt/demx/config/server.env` 600；口令不在仓库/同步盘）。`/agent/**` 仍为 Agent 自己的 `X-Agent-Id/X-Agent-Key` 鉴权，不受登录影响。平台重启后内存会话失效，需重新登录。
- 告警：`ALERT_RULE`（规则）+ `ALERT_EVENT`（事件）+ V002 `ALERT_STATE`（连续命中计数）；每次 `/agent/report` 入库提交后由 `AlertEngine` 同步评估 OK 样本；ERROR/NO_DATA 不参与（不误报、不消警）；平台重启计数与事件不丢。
- 失联：`LivenessService` 每 5s 按 `SYSTEM_CONFIG.mf_invalid_time`（180s）/`db_invalid_time`（300s）把失联的 Agent→OFFLINE、HOST/DB→UNKNOWN；恢复正常上报写回 ONLINE；页面未知时数值显示 `—`。
- 静态页：平台 jar 内 `classpath:/static`（`apps/web/dist`）；访问 `http://127.0.0.1:18080/`（经 SSH 隧道）即页面；未登录跳 `/login`。
- 重跑阶段二自动化（宿主机，平台经隧道可达 127.0.0.1:18080）：

```powershell
$env:PYTHONUTF8='1'; $env:PYTHONIOENCODING='utf-8'
python tests/m2_ui_walk.py evidence/M2/screens <管理员口令文件>
python tests/m2_api_negative.py evidence/M2/api_negative_result.json <管理员口令文件>
$env:DEMX_EXAM_PASSWORD='<EXAMDB口令>'
python tests/m2_form_e2e.py evidence/M2/form_e2e_result.json evidence/M2/screens <管理员口令文件>
python tests/m2_alert_e2e.py evidence/M2/alert_e2e_result.json <管理员口令文件>
python tests/m2_liveness_e2e.py evidence/M2/liveness_result.json evidence/M2/screens <管理员口令文件>
```

> 口令文件只放非同步目录（如 `C:\Users\<user>\.dem-lab\demx-admin.pass`）；不要提交。`m2_alert_e2e.py` 会临时改错再恢复 EXAMDB 监控口令、创建并停用一条 `M2自动化-*` 规则；`m2_form_e2e.py` 会临时清空/恢复主机网络、创建并删除临时实例 `EXAMDB_UI_M2`、修改 `service_key`（掩码，不回显）、临时改 `dem_page_refresh_freq` 并恢复；`m2_liveness_e2e.py` 真实停/启 Agent 并等待 180s/300s 阈值（约 6 分钟）。

## 关键配置（环境变量）

见 [deploy/server/server.env.example](deploy/server/server.env.example)。真实值（`DEMX_MASTER_KEY` 主密钥、`DEMX_ENROLL_KEY` 注册安装密钥、DEMXDB 口令）只存在测试机 `/opt/demx/config/server.env`（600）与 `~/.dem-lab`，不在本仓库/同步盘。`DEMX_ENROLL_KEY` 供 Agent 首次注册（`install.sh --enroll-key`）；`agent.key` 由 `install.sh` 在本机生成。

## 阶段一验收证据

`evidence/M1/`（摘要见验收记录）。重跑方式（测试机上，于 `southgrid-dem` 目录）：

```bash
# 1) 最小客户端闸门（需要空库/新 agent key；返回 agentId）
python3 tests/m1a_minimal_client.py http://127.0.0.1:18080 <enroll_key> <agent_key> /tmp/m1a.json
# 2) 全链路（真实 Agent 运行中）
python3 tests/m1_full_verify.py http://127.0.0.1:18080 setup /tmp/setup.json --db-password=<EXAMDB 口令>
python3 tests/m1_full_verify.py http://127.0.0.1:18080 wait-samples /tmp/samples.json --db-id=<id> --host-id=<id>
python3 tests/m1_freq_analysis.py http://127.0.0.1:18080 <db_id> <change_at> /tmp/freq.json
python3 tests/m1_failure_semantics.py http://127.0.0.1:18080 <db_id> <EXAMDB 口令> /tmp/fail.json
# 3) 重启持久化 / Agent 重启
python3 tests/m1_restart_persistence.py http://127.0.0.1:18080 before state.json before.json
#   （重启平台后）python3 tests/m1_restart_persistence.py http://127.0.0.1:18080 after state.json after.json
bash scripts/remote/m1_agent_restart_check.sh
```

> 注意：测试脚本的重跑会写入新样本/新探针（同一 Agent 下重复 `setup` 会识别既有 EXAMDB 对象）；证据 JSON 中的 agentId/hostId/dbId 为 2026-12-17 本轮实测值。`deploy/db/reset-data.sql` 可清空阶段一业务表重来（不动 `SCHEMA_VERSION` 与 `OLD_DEMX_*`）。

## 范围与下一步

- 阶段一已完成：设计定稿、环境准备、工程骨架与 V001 迁移、协议与最短链路 M1a、自研 Agent 最小版、主机 12 项 + 数据库 20 项指标采集、配置下发与持久化联调、M1 验收。
- 阶段二已完成（M2 通过）：最小登录、首页/主机/数据库列表与详情、添加实例表单（直连测试/代理测试）、失联判定与“未知”显示、告警引擎（JUnit 12 项状态机测试 + 真实链路 E2E）与告警页/规则页、系统配置最小页、主机网络配置、字段核对清单。
- 下一步（阶段三）：全新安装冒烟、验收用例映射、Playwright 截图核对、零依赖与安全扫描、Go/No-Go。
