# ADR-008 Agent 可靠性、离线升级与 Windows 适配（W4）

- 日期：2026-12-20
- 状态：已采纳（W4.1 / W4.3 / W4.4）
- 关联：计划 §4.2、§4.3、§4.5；`docs/design/W4-离线补传与迟到数据规格.md`；`docs/design/W4-远程执行引擎_20261220.md`；`docs/adr/ADR-008-windows-os-adapter.md`（Windows 依赖评估，W4.4 子代理独立撰写，仍然有效）

## 1. Agent 本地持久化 spool（W4.1）

- 位置：`<agent-home>/data/spool/batch-<seq>.json`（POSIX 600），外加 `counters.json` 与 `quarantined/`；`spool.dir` 可配。
- 写：临时文件 → `FileChannel.force(true)` → `ATOMIC_MOVE`；重启扫描恢复 `.tmp` 残留清理、损坏批次隔离。
- 生命周期：只把网络错误/超时/408/429/5xx 视为可重试（指数退避，base 5s 上限 300s，持久化 attempts/nextAttemptAt）；其它 4xx 移入 quarantined 不重试；容量按 FIFO 淘汰最旧（默认 64MiB/1000 批，可配）并计 dropped；只有 2xx ACK 才删除。
- 重放：`replay=true` + `originalCollectedAt`，同一 batchId 幂等；心跳携带 spooled/dropped/quarantined/corrupt/spoolBytes/lastError 诊断；`/api/ingest/stats` 与 `/api/agents` 可见。
- 服务端时间窗：未来偏差 > `max-clock-skew-sec`(180s) 仍严格拒绝 `TIME_OUT_OF_WINDOW`；过去 <= `max-replay-age-sec`(7 天，可配) 按 LATE 接收并按原 `collectedAt` 入库、置脏 5m/1h/12h 重算；超时限 → `400 TIME_TOO_OLD` 并留 `INGEST_BATCH` 拒绝记录（`REJECTED_TOO_OLD`）可见。
- 告警冻结：迟到批次 `receivedAt - collectedAt > late-alert-horizon-sec`(300s) 不参与实时评估/通知（`ALERT_SKIPPED=1`），只补历史样本与汇总；≤阈值按原 `collectedAt` 正常评估。
- 健康度/状态单调：迟到批次不回退 lastSuccess/lastError/lastReport；早于 lastAttemptAt 的历史 ERROR/OK 不改当前状态。
- 权衡：spool 为明文 JSON（与 state.properties 相同的 600 权限模型）；`markDirty` 在入库提交后调用，存在「提交成功但未置脏即崩溃」的窄窗口（recent 窗口可覆盖近 2 桶），已记录在规格 §5。

## 2. 平台离线安装/升级/回滚（W4.3）

- `deploy/install/install-platform.sh`：预检查（Linux、JDK17、端口、磁盘、disql 连通/schema 可建）→ 参数摘要（不含密钥）→ 建目录/写 600 配置 → 启动 → 健康检查。自带 `--systemd` 单元模板（需 root 或免密 sudo）；默认进程模式。失败时仅在「本次新建的安装目录」清理。
- `deploy/install/upgrade-platform.sh`：先 `dexp` 备份 schema（`SCHMEMA=...` → 实际 `SCHEMAS=<meta user>`）与 jar/config/bin/data 快照到 `--backup-root`；停服；替换 jar；启动并健康检查；失败自动回滚旧 jar/config 并重启（退出码 3=已回滚，4=回滚失败需人工）。
- `deploy/install/restore-platform.sh`：恢复 jar/config/bin（含可选 data tar），`--restore-db` 用 `dimp TABLE_EXISTS_ACTION=REPLACE` 还原升级前 dexp。
- `deploy/install/uninstall-platform.sh`：默认只停服；`--purge --yes` 才删除带 `.demx-installed` 标记的安装目录，拒删系统目录，外部 data/log 不删。
- 数据库迁移只向前：仅回退 jar 不能代表回退 schema；必须用升级前 dexp/dimp 备份。
- Agent 自升级（`AGENT_UPGRADE` V020 + `/api/hosts/{id}/upgrade` + `/agent/upgrades/**`）：管理员引用 W3.5 RESOURCE_PACKAGE（.tar.gz/.tgz、LINUX/ANY）；Agent 主动轮询 → 原子 claim → 流式下载 → SHA-256 校验 → tar 条目白名单（拒绝对路径/`..`）→ 暂存 → 启动 `bin/upgrade-helper.sh`（备份当前 → 停旧 → 原子替换 jar/lib/bin → 改 `agent.version` → 启动 → 等新版本写 `health-<id>.ok`；失败自动还原并重启旧版）。结果经 `result-<id>.properties` → Agent 回传 `/agent/upgrades/{id}/result`（幂等）。升级不触碰 data/state/conf 密钥，spool 保留。
- 已知限制：Windows 尚无 upgrade-helper（升级仅 Linux 验证）；CLAIMED 超时 1800s 由 sweep 标 FAILED（不会自动回滚文件）。

## 3. Windows / Linux OS 适配（W4.4）

- 详见 `docs/adr/ADR-008-windows-os-adapter.md`：OSHI core 6.9.3（MIT）+ JNA 5.18.1（Apache-2.0 选用）+ jna-platform + slf4j-api；`HostMetricsCollector`/`ProcessMetricsCollector` 接口，Linux 保留 `/proc` 实现零改动，Windows 用 OSHI；同一指标字典与 OK/ERROR/NO_DATA 语义。
- Windows 不可得指标（load×3、磁盘等待×2）固定 NO_DATA（value=null）而非 0；进程首次 CPU 无基线 NO_DATA。
- Windows 安装/启动/停止/计划任务「服务化」为 PowerShell 脚本（`deploy/agent-windows/`）；不捆绑 NSSM/WinSW；管理员 SYSTEM 启动分支未实测。
- `script.run` 在 Windows 上明确 `FAILED / SCRIPT_UNSUPPORTED_ON_WINDOWS`（不执行任何脚本）；Linux 行为不变。
- 平台业务不按 OS 分叉；`protocolVersion 1.4` 的 Agent 能力新增 `os.windows`/`os.linux` 与 `upgrade.v1`、`exec.v2`、`proc.v1`。

## 4. 被否方案

- 将 spool 存内存或只在一个大 JSON 中：重启丢失/损坏破坏整库 → 拒绝。
- 允许迟到数据走告警/通知：会补发过期告警 → 用时间地平线隔离。
- 平台主动连 Agent 推送升级：违背「Agent 只主动出站」 → 拒绝。
- 升级只回滚 jar（不清点 schema）：承诺过度 → 文档明确需 dexp/dimp。
