package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自研 DEMX Agent（协议 v1.2，W1.6）主程序。
 * 全部请求主动出站；不监听任何入站端口。功能：注册（幂等）、心跳、周期采集上报、配置版本检查/拉取、
 * 探针领取/回传、最小远程命令（claim/result）。
 *
 * <p>并发模型（W1.6）：心跳、配置拉取、上报、探针轮询、命令轮询各占一条独立 daemon 线程；
 * 采集统一交给 {@link CollectionScheduler}（主机 1 线程、每 DB 独立有界线程池、每 DB 每族一个调度槽，
 * 同族不重叠，慢 JDBC 不阻塞心跳/主机/其他 DB）。线程池关闭不泄漏。
 */
public final class AgentMain {
    private static final String PROTOCOL_VERSION = AgentProtocol.PROTOCOL_VERSION;

    private final AgentConfig config;
    private final PlatformClient client;
    private final HostMetricsCollector hostCollector;
    private final DbCollector dbCollector = new DbCollector();
    private final ProcessMetricsCollector processCollector;
    private final AgentDeepCollector deepCollector = new AgentDeepCollector();
    private final ProbeExecutor probeExecutor = new ProbeExecutor();
    private final AgentState state;

    private volatile String agentId;
    private volatile long hostId = -1;
    private volatile long localConfigVersion = -1;
    private volatile long heartbeatIntervalMs;
    private volatile long reportIntervalMs;

    private volatile long hostFreqSec = 0;
    private volatile Map<Long, DbCollector.DbTarget> databases = new LinkedHashMap<>();
    private volatile Set<Long> enabledDbIds = Set.of();

    /**
     * W4.1：持久化 spool（每个待上报批次一个 JSON 文件；重启扫描恢复；payload 按需从磁盘读，不在内存常驻）。
     * 上报线程独立于心跳/配置/命令线程；重放按条数+时间预算限流。
     */
    private final SpoolStore spool;
    private final Object reportLock = new Object();
    /** R2.2：发生过可重试失败（断网/5xx）后的重放纪元；恢复期间发送的批次都带 replay。 */
    private boolean spoolReplayEpoch;
    private final AtomicBoolean configFetchNeeded = new AtomicBoolean(true);
    private final AtomicBoolean forceConfigFetch = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final List<AgentLoops.Loop> loops = new ArrayList<>();

    private volatile CollectionScheduler scheduler;
    private volatile AgentCommandHandler commandHandler;
    private volatile AgentUpgradeManager upgradeManager;
    private volatile Thread mainThread;
    private volatile Map<Long, JsonNode> customMonitors = new LinkedHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> customNextRunAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> customVersions = new java.util.concurrent.ConcurrentHashMap<>();
    // W3 审计整改 P1：有界队列（32）+ 单 monitorId 在途去重，避免慢执行堆积 OOM / 重叠。
    private final java.util.concurrent.ThreadPoolExecutor customExecutor = new java.util.concurrent.ThreadPoolExecutor(
        2, 2, 60L, java.util.concurrent.TimeUnit.SECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(32), r -> {
            Thread t = new Thread(r, "demx-custom-exec");
            t.setDaemon(true);
            return t;
        }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()); // 必须抛 RejectedExecutionException，由 submit 处 catch 释放 customInFlight
    private final Set<Long> customInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private AgentMain(AgentConfig config) {
        this.config = config;
        this.client = new PlatformClient(config.serverUrl, config.tlsTrustStore, config.tlsTrustStorePassword,
            config.tlsTrustStoreType);
        // W4.4 OS 适配层：Linux 保留 /proc（HostCollector/ProcessCollector），Windows 用 OSHI（WindowsHostCollector/WindowsProcessCollector）。
        // 两套实现输出同一批指标名/单位/状态语义；仅在此处按 OS 选择一次，业务路径不分叉。
        if (HostFacts.isWindows()) {
            this.hostCollector = new WindowsHostCollector(config.hostSampleWindowMs);
            this.processCollector = new WindowsProcessCollector();
        } else {
            this.hostCollector = new HostCollector(Paths.get("/proc"), Paths.get("/"), config.hostSampleWindowMs);
            this.processCollector = new ProcessCollector();
        }
        this.state = AgentState.load(config.stateFile);
        this.spool = SpoolStore.open(config.spoolDir, config.spoolMaxBytes, config.spoolMaxBatches,
            config.spoolRetryBaseMs, config.spoolRetryMaxMs, config.spoolQuarantineMaxFiles);
        SpoolStore.Diagnostics sd = spool.diagnostics();
        Log.info("Spool ready: dir=" + config.spoolDir + " spooled=" + sd.spooled() + " dropped=" + sd.dropped()
            + " quarantined=" + sd.quarantined() + " corrupt=" + sd.corrupt() + " bytes=" + sd.bytes()
            + " maxBytes=" + config.spoolMaxBytes + " maxBatches=" + config.spoolMaxBatches);
        this.heartbeatIntervalMs = config.heartbeatIntervalMs;
        this.reportIntervalMs = config.reportIntervalMs;
        if (state.agentId != null) {
            this.agentId = state.agentId;
        }
        if (state.hostId != null) {
            this.hostId = state.hostId;
        }
    }

    public static void main(String[] args) {
        // W4.4：OSHI 在 Windows 上的进程命令行批量查询开关（须早于任何 OSHI/WindowsOSProcess 类加载）。
        if (HostFacts.isWindows() && System.getProperty("oshi.os.windows.commandline.batch") == null) {
            System.setProperty("oshi.os.windows.commandline.batch", "true");
        }
        String home = args.length > 0 && !args[0].isBlank() ? args[0]
            : System.getProperty("demx.agent.home", System.getenv().getOrDefault("DEMX_AGENT_HOME", "."));
        try {
            AgentConfig config = AgentConfig.load(Paths.get(home).toAbsolutePath().normalize());
            AgentMain main = new AgentMain(config);
            Runtime.getRuntime().addShutdownHook(new Thread(main::shutdown, "shutdown"));
            main.run();
        } catch (Throwable t) {
            Log.error("Agent fatal", t);
            System.exit(1);
        }
    }

    private void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Log.info("Agent stopping (shutdown requested)");
        Thread t = mainThread;
        if (t != null) {
            t.interrupt();
        }
        List<AgentLoops.Loop> snapshot;
        synchronized (loops) {
            snapshot = new ArrayList<>(loops);
            loops.clear();
        }
        for (AgentLoops.Loop loop : snapshot) {
            loop.close();
        }
        CollectionScheduler sched = scheduler;
        if (sched != null) {
            sched.close();
        }
        AgentCommandHandler handler = commandHandler;
        if (handler != null) {
            handler.close();
        }
        probeExecutor.close();
        customExecutor.shutdownNow();
    }

    private void run() {
        mainThread = Thread.currentThread();
        Log.info("DEMX agent starting: version=" + config.version + " protocol=" + PROTOCOL_VERSION
            + " home=" + config.home + " server=" + config.serverUrl);
        Log.info("Local facts: hostname=" + HostFacts.hostname() + " os=" + HostFacts.osName() + " "
            + HostFacts.osVersion() + " arch=" + HostFacts.arch() + " cpus=" + HostFacts.cpuCores()
            + " memTotalMb=" + HostFacts.memTotalMb() + " ipList=" + HostFacts.ipList());
        while (running.get() && !registerWithRetry()) {
            sleep(5000);
        }
        if (!running.get()) {
            return;
        }
        // W1.6：心跳/配置/上报/探针/命令各自独立线程；采集由 CollectionScheduler 独立调度。
        this.scheduler = new CollectionScheduler(new SchedulerListener());
        this.scheduler.start();
        // W4.2：脚本/进程双重白名单 + cwd 根 + 持久化命令台账（data/command-state/，默认 200 条）。
        AgentCommandHandler.Options commandOptions = new AgentCommandHandler.Options();
        commandOptions.scriptAllowed = () -> config.allowScripts;
        commandOptions.processControlAllowed = config.allowProcessControl;
        commandOptions.processServices = config.allowedProcessServices;
        commandOptions.scriptCwdRoots = config.scriptCwdRoots;
        commandOptions.stateDir = config.commandStateDir;
        commandOptions.maxEntries = config.commandStateMaxEntries;
        this.commandHandler = new AgentCommandHandler(client, () -> agentId, () -> config.agentKey,
            new CommandActions(), commandOptions);
            // W4 复审 P1-6：Windows 没有 /bin/tar 与 Linux helper，不自升级（也不宣告 upgrade.v1）。
        this.upgradeManager = HostFacts.isWindows() ? null : new AgentUpgradeManager(client, () -> agentId, () -> config.agentKey, config.home, config.version);

        final long[] lastHeartbeatAt = {0};
        final long[] lastProbePollAt = {0};
        final long[] lastCommandPollAt = {0};
        final long[] lastDeepAt = {0};

        addLoop(AgentLoops.start("demx-heartbeat", 100, () -> {
            long now = System.currentTimeMillis();
            if (now - lastHeartbeatAt[0] >= heartbeatIntervalMs) {
                doHeartbeat();
                lastHeartbeatAt[0] = System.currentTimeMillis();
            }
        }));
        // 独立配置线程：heartbeat/命令只是置标志，慢 HTTP 配置拉取不阻塞心跳。
        addLoop(AgentLoops.start("demx-config", 100, () -> {
            if (configFetchNeeded.get()) {
                fetchConfig();
            }
        }));
        // R4.2：上报节奏接入配置的 reportIntervalMs（本地 report.interval.sec，注册/心跳响应可更新）；
        // 每个 tick 只有到期才 flush，而不是此前写死每 250ms 无条件扫描 spool。
        final long[] lastReportAt = {0};
        addLoop(AgentLoops.start("demx-report", 250, () -> {
            long now = System.currentTimeMillis();
            if (now - lastReportAt[0] >= reportIntervalMs) {
                flushPending(now);
                lastReportAt[0] = System.currentTimeMillis();
            }
        }));
        // 探针线程独立（探针优先）：即使正在等探针 JDBC/超时，也不影响心跳、上报与采集。
        addLoop(AgentLoops.start("demx-probe", 100, () -> {
            long now = System.currentTimeMillis();
            if (now - lastProbePollAt[0] >= config.probePollIntervalMs) {
                pollProbes();
                lastProbePollAt[0] = System.currentTimeMillis();
            }
        }));
        // 命令轮询线程独立：旧服务端无 /agent/commands 时自动停用（404/405），不影响旧协议流程。
        addLoop(AgentLoops.start("demx-command", 100, () -> {
            AgentCommandHandler handler = commandHandler;
            if (handler == null || handler.isUnsupported()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastCommandPollAt[0] >= config.commandPollIntervalMs) {
                handler.pollOnce();
                lastCommandPollAt[0] = System.currentTimeMillis();
            }
        }));
        // W3.3 自定义监控本地调度（按定义 interval 到期执行，结果走 /agent/custom-results 专用端点）
        addLoop(AgentLoops.start("demx-custom", 500, this::pollCustomMonitors));
        // W4.3 Agent 升级：独立线程轮询平台下发的升级任务（下载→校验→helper 替换→健康检查/回滚→回传）。
        addLoop(AgentLoops.start("demx-upgrade", 1000, () -> {
            AgentUpgradeManager m = upgradeManager;
            if (m != null) {
                m.tick();
            }
        }));
        // W2.7 深度快照独立线程：与指标采集/心跳隔离，慢 JDBC 不阻塞心跳；每次按 DB 逐个采集。
        addLoop(AgentLoops.start("demx-deep", 1000, () -> {
            long now = System.currentTimeMillis();
            if (now - lastDeepAt[0] >= config.deepCollectIntervalMs) {
                lastDeepAt[0] = now;
                collectDeepSnapshots();
            }
        }));
        // 主线程驻留直到收到停机信号（所有工作线程均为 daemon；主线程退出会触发 JVM 关闭）。
        while (running.get()) {
            sleep(1000);
        }
    }

    private void addLoop(AgentLoops.Loop loop) {
        synchronized (loops) {
            if (!running.get()) {
                loop.close();
                return;
            }
            loops.add(loop);
        }
    }

    // ------------------------------------------------------------------ registration

    private boolean registerWithRetry() {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            if (state.agentId != null) {
                body.put("agentId", state.agentId);
            }
            String hn = HostFacts.hostname();
            this.registeredHostname = hn;
            body.put("hostname", hn);
            body.put("os", HostFacts.osName());
            body.put("osVersion", HostFacts.osVersion());
            body.put("arch", HostFacts.arch());
            body.put("ipList", HostFacts.ipList());
            body.put("cpuCores", HostFacts.cpuCores());
            body.put("memTotalMb", HostFacts.memTotalMb());
            body.put("diskTotalMb", HostFacts.diskTotalMb());
            body.put("version", config.version);
            // 协议 v1.2：显式 protocolVersion + 能力宣告（commands.v1 / agent.ping / agent.sync_config / collect.now）。
            // 旧 v1.1 服务端会忽略未知字段或仍按 capabilities 前缀判断，不影响注册/心跳/上报兼容。
            body.put("protocolVersion", PROTOCOL_VERSION);
            // W4 复审 P1-6：Windows 不宣告 Linux-only 能力（script.v1/exec.v2/proc.v1/upgrade.v1），
            // 因此平台不会把脚本/服务控制/自升级任务派给无法执行的 Windows Agent；process.v1(进程监控)/deep.v1 保留。
            boolean windows = HostFacts.isWindows();
            // 能力列表统一由 AgentProtocol.registrationCapabilities(windows) 生成，claim 请求体也使用同一列表。
            List<String> caps = AgentProtocol.registrationCapabilities(windows);
            body.put("capabilities", caps);
            if (state.installTime != null) {
                body.put("installTime", state.installTime);
            }
            PlatformClient.Resp r = client.register(state.agentId, config.agentKey, config.enrollKey, body);
            if (!r.ok()) {
                Log.error("Register failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                    + " message=" + r.body().path("message").asText(""));
                return false;
            }
            JsonNode b = r.body();
            String id = b.path("agentId").asText(null);
            if (id == null || id.isBlank()) {
                Log.error("Register response missing agentId");
                return false;
            }
            state.agentId = id;
            state.hostId = b.path("hostId").isMissingNode() || b.path("hostId").isNull() ? null : b.path("hostId").asLong();
            if (state.installTime == null) {
                state.installTime = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }
            state.save(config.stateFile);
            agentId = state.agentId;
            hostId = state.hostId == null ? -1 : state.hostId;
            updateIntervals(b);
            localConfigVersion = -1;
            configFetchNeeded.set(true);
            Log.info("Registered: agentId=" + agentId + " hostId=" + hostId
                + " serverConfigVersion=" + b.path("configVersion").asLong(-1)
                + " heartbeatIntervalMs=" + heartbeatIntervalMs + " reportIntervalMs=" + reportIntervalMs);
            return true;
        } catch (Exception e) {
            Log.error("Register failed (platform unreachable?), retry in 5s", e);
            return false;
        }
    }

    private void updateIntervals(JsonNode b) {
        long hb = b.path("heartbeatIntervalSec").asLong(0);
        if (hb >= 1) {
            heartbeatIntervalMs = Math.min(hb, 3600) * 1000L;
        }
        long rp = b.path("reportIntervalSec").asLong(0);
        if (rp >= 1) {
            reportIntervalMs = Math.min(rp, 3600) * 1000L;
        }
    }

    private void maybeConfigNeeded(JsonNode b) {
        long cv = b.path("configVersion").asLong(-1);
        if (cv >= 0 && cv != localConfigVersion) {
            configFetchNeeded.set(true);
        }
    }

    // ------------------------------------------------------------------ config

    private void fetchConfig() {
        boolean force = forceConfigFetch.getAndSet(false);
        try {
            Long clientVersion = force ? null : (localConfigVersion >= 0 ? localConfigVersion : null);
            PlatformClient.Resp r = client.config(agentId, config.agentKey, clientVersion);
            if (!r.ok()) {
                Log.warn("Config fetch failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?"));
                if (force) {
                    forceConfigFetch.set(true);
                }
                return;
            }
            JsonNode b = r.body();
            updateIntervals(b);
            long cv = b.path("configVersion").asLong(-1);
            if (b.path("unchanged").asBoolean(false)) {
                if (cv >= 0) {
                    localConfigVersion = cv;
                }
                configFetchNeeded.set(false);
                return;
            }
            if (cv >= 0) {
                localConfigVersion = cv;
            }
            applyConfig(b);
            configFetchNeeded.set(false);
        } catch (Exception e) {
            if (force) {
                // sync_config 强制重取失败：保留强制标志，下一次配置线程重试仍取完整配置。
                forceConfigFetch.set(true);
            }
            Log.warn("Config fetch failed: " + e.getMessage());
        }
    }

    private void applyConfig(JsonNode b) {
        long now = System.currentTimeMillis();
        JsonNode host = b.path("host");
        long newHostFreq = Math.max(0, host.path("frequencies").path("gather_mf_stat_freq").asLong(60));
        hostFreqSec = newHostFreq;

        List<CollectionScheduler.SlotSpec> slots = new ArrayList<>();
        // 主机槽始终存在（周期 0 = 仅 collect.now 手动触发），保持旧语义：freq=0 不自动采集。
        slots.add(new CollectionScheduler.SlotSpec("HOST", "HOST", newHostFreq * 1000L,
            () -> hostCollector.collect(hostId)));

        Map<Long, DbCollector.DbTarget> newDatabases = new LinkedHashMap<>();
        Set<Long> newEnabledIds = new LinkedHashSet<>();
        JsonNode dbs = b.path("databases");
        if (dbs.isArray()) {
            for (JsonNode n : dbs) {
                long dbId = n.path("dbInstanceId").asLong(-1);
                if (dbId < 0) {
                    continue;
                }
                boolean enabled = n.path("enabled").asBoolean(true);
                Map<String, Integer> freqs = new LinkedHashMap<>();
                for (String family : Metrics.DB_FAMILIES) {
                    String freqKey = Metrics.freqKeyOf(family);
                    if (freqKey == null) {
                        continue;
                    }
                    JsonNode fv = n.path("frequencies").path(freqKey);
                    int freq = fv.isNumber() ? Math.max(0, fv.asInt()) : Metrics.defaultDbFreq(freqKey);
                    freqs.put(family, freq);
                }
                String password;
                String cfgHost = n.path("host").asText("");
                String cfgConnectParams = n.path("connectParams").asText("");
                // 2026-12-18 复审二轮：Agent 侧先做 host/connectParams 白名单校验，非法目标直接跳过，不进入 JDBC URL
                try {
                    DbCollector.normalizeParams(cfgConnectParams);
                    if (!DbCollector.validHost(cfgHost)) {
                        throw new IllegalArgumentException("invalid host");
                    }
                } catch (IllegalArgumentException e) {
                    Log.error("Config: skip DB target with invalid host/connectParams dbInstanceId=" + dbId + " : " + e.getMessage());
                    continue;
                }
                try {
                    String alg = n.path("passwordAlg").asText("");
                    if (!alg.startsWith("AES-256-GCM")) {
                        throw new IllegalStateException("不支持的库口令算法");
                    }
                    password = Crypto.decryptFromPlatform(agentId, config.agentKey, n.path("passwordCipher").asText(""));
                } catch (Exception e) {
                    // R4.2：解密失败的目标不得以空口令进入调度槽/enabledDbIds（会触发 DM8 锁号）；
                    // 记录错误后跳过该目标，等待下一次配置下发。
                    Log.error("Config: cannot decrypt DB password for dbInstanceId=" + dbId + " -> skip target", e);
                    continue;
                }
                final DbCollector.DbTarget target = new DbCollector.DbTarget(
                    dbId, cfgHost, n.path("port").asInt(5238),
                    n.path("username").asText(""), password, n.path("instanceName").asText(""),
                    cfgConnectParams, freqs);
                newDatabases.put(dbId, target);
                if (!enabled) {
                    continue;
                }
                newEnabledIds.add(dbId);
                // 每个已启用 DB 的每个族独立调度槽（含新族 db.memory/db.redo/db.trx，全部按 Metrics.DB_FAMILIES 通用处理）；
                // 周期 0 的族仍建槽（仅 collect.now 手动触发）。
                for (String family : Metrics.DB_FAMILIES) {
                    String freqKey = Metrics.freqKeyOf(family);
                    if (freqKey == null) {
                        continue;
                    }
                    int freqSec = freqs.getOrDefault(family, Metrics.defaultDbFreq(freqKey));
                    final String ff = family;
                    slots.add(new CollectionScheduler.SlotSpec(
                        "DB:" + dbId + ":" + family, "DB:" + dbId, freqSec * 1000L,
                        () -> dbCollector.collect(ff, target)));
                }
            }
        }
        databases = newDatabases;
        enabledDbIds = newEnabledIds;
        dbCollector.retainBaselines(newEnabledIds);
        // W2.4 受管进程槽：共享 PROCESS 组（独立线程池），按主机下发的 collectFreq 周期执行。
        JsonNode procs = b.path("processes");
        java.util.Set<Long> procIds = new java.util.LinkedHashSet<>();
        if (procs.isArray()) {
            for (JsonNode n : procs) {
                long procId = n.path("id").asLong(-1);
                if (procId < 0) {
                    continue;
                }
                String matchType = n.path("matchType").asText("NAME");
                String matchValue = n.path("matchValue").asText("");
                String argsFilter = n.path("argsFilter").isNull() ? null : n.path("argsFilter").asText(null);
                int freqSec = Math.max(5, n.path("collectFreq").asInt(30));
                long pid = procId;
                procIds.add(procId);
                slots.add(new CollectionScheduler.SlotSpec("PROC:" + procId, "PROCESS", freqSec * 1000L,
                    () -> processCollector.collect(pid, matchType, matchValue, argsFilter, hostId)));
            }
        }
        // W3.3 自定义监控定义（configVersion 下发；版本变化时重置首次到期时间）
        Map<Long, JsonNode> newMonitors = new LinkedHashMap<>();
        JsonNode cms = b.path("customMonitors");
        if (cms.isArray()) {
            for (JsonNode n : cms) {
                long mid = n.path("id").asLong(-1);
                if (mid < 0) {
                    continue;
                }
                if ("SCRIPT".equals(n.path("type").asText("")) && !config.allowScripts) {
                    // W3 审计整改 P0-3：Agent 本地脚本开关默认 false；平台下发也不执行。
                    continue;
                }
                newMonitors.put(mid, n);
                int ver = n.path("version").asInt(1);
                Integer old = customVersions.put(mid, ver);
                if (old == null || old != ver) {
                    long interval = Math.max(10, n.path("intervalSec").asInt(60)) * 1000L;
                    customNextRunAt.put(mid, System.currentTimeMillis() + interval);
                }
            }
        }
        customMonitors = newMonitors;
        customNextRunAt.keySet().retainAll(newMonitors.keySet());
        customVersions.keySet().retainAll(newMonitors.keySet());
        // W2 修复：必须把 PROCESS 槽一并加入后才 setSlots（此前在追加进程槽之前调用，导致槽从未生效）。
        CollectionScheduler sched = scheduler;
        if (sched != null) {
            sched.setSlots(slots);
        }
        // P1-6：清理已删除受管进程的 CPU 基线（此前从未调用 retain，长跑会泄漏）。
        processCollector.retain(procIds);
        StringBuilder sb = new StringBuilder();
        for (DbCollector.DbTarget t : newDatabases.values()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(t.instanceName()).append("(id=").append(t.dbInstanceId()).append(" ").append(t.host()).append(':')
                .append(t.port()).append(" freqs=").append(t.frequencies()).append(')');
        }
        Log.info("Config applied: version=" + localConfigVersion + " hostFreqSec=" + hostFreqSec
            + " databases=" + newDatabases.size() + " enabled=" + newEnabledIds.size()
            + " slots=" + slots.size() + " at=" + now + (sb.length() > 0 ? " -> " + sb : ""));
    }

    // ------------------------------------------------------------------ heartbeat

    private void doHeartbeat() {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ONLINE");
            body.put("version", config.version);
            // W4.1：本地 spool 诊断（只计数/最近错误文本，绝不发样本 payload）。
            SpoolStore.Diagnostics d = spool.diagnostics();
            body.put("spooled", d.spooled());
            body.put("dropped", d.dropped());
            body.put("quarantined", d.quarantined());
            body.put("corrupt", d.corrupt());
            body.put("spoolBytes", d.bytes());
            body.put("lastError", d.lastError());
            PlatformClient.Resp r = client.heartbeat(agentId, config.agentKey, body);
            if (r.ok()) {
                updateIntervals(r.body());
                maybeConfigNeeded(r.body());
                // R4.1：同版本重装时，只有完成一次有效心跳后的新进程才允许写 upgrade health marker。
                AgentUpgradeManager um = upgradeManager;
                if (um != null) {
                    um.onHeartbeatOk();
                }
            } else {
                Log.warn("Heartbeat failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                    + " message=" + r.body().path("message").asText(""));
            }
        } catch (Exception e) {
            Log.warn("Heartbeat failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ collection (scheduler callbacks)

    private final class SchedulerListener implements CollectionScheduler.Listener {
        @Override
        public void onSamples(String slotKey, List<AgentSample> samples) {
            enqueueReport(samples);
        }

        @Override
        public void onError(String slotKey, Throwable error) {
            // 保留 W0-B 语义：族内采集失败时该族每个指标写一条 ERROR 样本（value=null），绝不写 0。
            List<AgentSample> es = errorSamplesForSlot(slotKey, error);
            enqueueReport(es);
        }

        @Override
        public void onSkipped(String slotKey, String reason) {
            // CollectionScheduler 已写日志并累计 skippedCount；此处保留扩展点。
        }
    }

    /** 运行期采集失败：按槽 key 还原资源归属，生成该族全部指标的 ERROR 样本。 */
    private List<AgentSample> errorSamplesForSlot(String slotKey, Throwable t) {
        if ("HOST".equals(slotKey)) {
            return errorSamples("HOST", hostId, Metrics.HOST_FAMILY, t);
        }
        if (slotKey != null && slotKey.startsWith("DB:")) {
            int sep = slotKey.indexOf(':', 3);
            if (sep > 3) {
                try {
                    long dbId = Long.parseLong(slotKey.substring(3, sep));
                    String family = slotKey.substring(sep + 1);
                    return errorSamples("DB", dbId, family, t);
                } catch (NumberFormatException ignored) {
                    // fallthrough
                }
            }
        }
        if (slotKey != null && slotKey.startsWith("PROC:")) {
            try {
                long pid = Long.parseLong(slotKey.substring(5));
                return errorSamples("PROCESS", pid, Metrics.PROCESS_FAMILY, t);
            } catch (NumberFormatException ignored) {
                // fallthrough
            }
        }
        Log.error("Collection error for unknown slot: " + slotKey, t);
        return List.of();
    }

    private List<AgentSample> errorSamples(String resourceType, long resourceId, String family, Throwable t) {
        String msg = DbCollector.describe(t);
        List<AgentSample> out = new ArrayList<>();
        for (String metric : Metrics.metricsOf(family)) {
            out.add(AgentSample.error(family, resourceType, resourceId, metric, Metrics.unitOf(metric), msg));
        }
        return out;
    }

    /** 一个槽一次完成 = 一个独立批次（保证同批内指标唯一；幂等重试复用同一 batchId）。 */
    private void enqueueReport(List<AgentSample> samples) {
        if (samples == null || samples.isEmpty()) {
            return;
        }
        int errorSamples = 0;
        for (AgentSample s : samples) {
            if ("ERROR".equals(s.status())) {
                errorSamples++;
            }
        }
        String batchId = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batchId", batchId);
        body.put("collectedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        body.put("configVersion", Math.max(0, localConfigVersion));
        List<Map<String, Object>> list = new ArrayList<>(samples.size());
        for (AgentSample s : samples) {
            list.add(s.toMap());
        }
        body.put("samples", list);
        // W4.1：先落盘（临时文件→fsync→原子 rename）再返回；容量满时 spool 内部按 FIFO 淘汰最旧并计数。
        SpoolStore.Entry queued = spool.enqueue(body);
        if (queued == null) {
            Log.error("Report NOT queued (spool write failed): batchId=" + batchId + " samples=" + samples.size()
                + " lastError=" + spool.diagnostics().lastError());
            return;
        }
        SpoolStore.Diagnostics d = spool.diagnostics();
        Log.info("Report queued: batchId=" + batchId + " samples=" + samples.size() + " errorSamples="
            + errorSamples + " configVersion=" + localConfigVersion + " spooled=" + d.spooled()
            + " spoolBytes=" + d.bytes() + " dropped=" + d.dropped() + " quarantined=" + d.quarantined());
        // 独立上报线程每 250ms 检查到期批次并发送；网络发送不持 spool 锁，不阻塞采集线程。
    }

    /** 可重试的 HTTP 状态：网络/超时（异常）、408/429/5xx；其余 4xx（校验/版本/权限等）隔离不重试。 */
    static boolean retryableStatus(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    /**
     * W4.1：从持久化 spool 按 seq 顺序发送到期批次。仅 2xx ACK 后删除本地文件；可重试失败 → 指数退避后重试
     * （同 batchId/同 payload）；其他 4xx → quarantine（不重试、计数）；网络异常 → 退避并结束本轮（平台不可达）。
     * 每 tick 最多 spoolReplayMaxBatchesPerTick 条 + 时间预算 spoolReplayMaxMsPerTick，避免补传占满上报线程。
     */
    private void flushPending(long now) {
        synchronized (reportLock) {
            long deadline = System.currentTimeMillis() + config.spoolReplayMaxMsPerTick;
            int attempted = 0;
            for (SpoolStore.Entry entry : spool.due(now)) {
                if (attempted >= config.spoolReplayMaxBatchesPerTick) {
                    break;
                }
                if (System.currentTimeMillis() >= deadline) {
                    break;
                }
                Map<String, Object> body = spool.payload(entry);
                if (body == null) {
                    continue; // 运行期损坏：payload() 已隔离并计数
                }
                attempted++;
                // R2.2：replay 判定 = 该批经历过失败/断网等待（attempts/recovered/replayPending/epoch），
                // 而不仅是自己失败过的那一条；断网后 #1..#N 全部带 replay + originalCollectedAt。
                if (entry.attempts > 0 || entry.recovered || entry.replayPending || spoolReplayEpoch) {
                    body.put("replay", Boolean.TRUE);
                    body.put("originalCollectedAt", entry.collectedAt);
                }
                try {
                    PlatformClient.Resp r = client.report(agentId, config.agentKey, body);
                    if (r.ok()) {
                        spool.ack(entry);
                        JsonNode b = r.body();
                        updateIntervals(b);
                        maybeConfigNeeded(b);
                        Log.info("Report accepted: batchId=" + entry.batchId + " status=" + b.path("status").asText("?")
                            + " samples=" + b.path("sampleCount").asInt() + " errorCount=" + b.path("errorCount").asInt()
                            + " noDataCount=" + b.path("noDataCount").asInt() + " duplicate=" + b.path("duplicate").asBoolean(false)
                            + " late=" + b.path("late").asBoolean(false) + " ingestDelayMs=" + b.path("ingestDelayMs").asLong(-1)
                            + " attempts=" + entry.attempts + " configVersion=" + b.path("configVersion").asLong(-1));
                    } else if (retryableStatus(r.status())) {
                        String reason = "HTTP " + r.status() + " code=" + r.body().path("code").asText("?");
                        spool.retryLater(entry, System.currentTimeMillis(), reason);
                        // R2.2：一次可重试失败后，给当前在队全部批次（含 #2..N）持久化重放标记。
                        spool.markReplayPendingAll();
                        spoolReplayEpoch = true;
                        Log.warn("Report failed (will retry with backoff): batchId=" + entry.batchId + " " + reason);
                        break;
                    } else {
                        String reason = "HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                            + " message=" + r.body().path("message").asText("");
                        spool.quarantine(entry, reason);
                        Log.error("Report rejected (quarantined, not retried): batchId=" + entry.batchId + " " + reason);
                    }
                } catch (Exception e) {
                    spool.retryLater(entry, System.currentTimeMillis(), "network: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    // R2.2：网络异常同样给当前在队全部批次（含 #2..N）持久化重放标记。
                    spool.markReplayPendingAll();
                    spoolReplayEpoch = true;
                    Log.warn("Report failed (platform unreachable, retry with backoff): batchId=" + entry.batchId
                        + " :: " + e.getMessage());
                    break;
                }
            }
            // 全部积压已确认送达 → 结束重放纪元；此后正常首次发送不再带 replay。
            if (spool.size() == 0) {
                spoolReplayEpoch = false;
            }
        }
    }

    // ------------------------------------------------------------------ probes

    private void pollProbes() {
        try {
            PlatformClient.Resp r = client.probes(agentId, config.agentKey);
            if (!r.ok()) {
                if (r.status() == 401) {
                    Log.warn("Probe poll unauthorized: HTTP 401");
                }
                return;
            }
            JsonNode arr = r.body().path("probes");
            if (!arr.isArray()) {
                return;
            }
            for (JsonNode n : arr) {
                String probeId = n.path("probeId").asText("");
                if (probeId.isEmpty() || !markProbeHandled(probeId)) {
                    continue;
                }
                try {
                    String expiresAt = n.path("expiresAt").asText("");
                    if (!expiresAt.isEmpty()) {
                        try {
                            Instant exp = OffsetDateTime.parse(expiresAt).toInstant();
                            if (exp.isBefore(Instant.now().minusSeconds(1))) {
                                Log.warn("Probe already expired before execution, skipped: probeId=" + probeId);
                                continue;
                            }
                        } catch (Exception ignored) {
                            // 忽略解析失败的过期时间
                        }
                    }
                    ProbeExecutor.ProbeTaskSpec spec = new ProbeExecutor.ProbeTaskSpec(
                        probeId, n.path("dbInstanceId").asLong(0), n.path("host").asText(""),
                        n.path("port").asInt(0), n.path("username").asText(""),
                        n.path("passwordCipher").asText(""), n.path("passwordAlg").asText(""),
                        n.path("instanceName").asText(""), n.path("connectParams").asText(""),
                        n.path("timeoutMs").asInt(5000), expiresAt);
                    Log.info("Probe claimed: probeId=" + probeId + " target=" + spec.host() + ":" + spec.port());
                    ProbeExecutor.ProbeResult res = probeExecutor.execute(agentId, config.agentKey, spec);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("probeId", probeId);
                    body.put("success", res.success());
                    body.put("message", res.message());
                    body.put("latencyMs", res.latencyMs());
                    body.put("finishedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                    PlatformClient.Resp rr = client.probeResult(agentId, config.agentKey, body);
                    Log.info("Probe executed: probeId=" + probeId + " success=" + res.success()
                        + " latencyMs=" + res.latencyMs() + " resultHttp=" + rr.status());
                } catch (Exception e) {
                    Log.error("Probe handling failed: probeId=" + probeId, e);
                }
            }
        } catch (Exception e) {
            Log.warn("Probe poll failed: " + e.getMessage());
        }
    }

    /** R4.2：已处理探针 ID 的有界 LRU（容量 2000），防止长运行进程内存慢泄漏。 */
    static final int HANDLED_PROBE_CAPACITY = 2000;
    private final Map<String, Boolean> handledProbes = java.util.Collections.synchronizedMap(
        new LinkedHashMap<String, Boolean>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > HANDLED_PROBE_CAPACITY;
            }
        });

    /** 首次见到的 probeId 返回 true 并记入 LRU；见过的返回 false。 */
    private boolean markProbeHandled(String probeId) {
        return handledProbes.put(probeId, Boolean.TRUE) == null;
    }
    /** 注册时缓存的主机名（ping 命令不再做 InetAddress/反向 DNS 查询，避免阻塞命令超时）。 */
    private volatile String registeredHostname = "unknown";

    // ------------------------------------------------------------------ remote commands (protocol v1.2)

    /** 内置白名单命令的本地动作；只触发动作/读本机信息，不执行任意脚本或文件操作。 */
    private final class CommandActions implements AgentCommandHandler.Actions {
        @Override
        public Map<String, Object> ping() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pong", true);
            m.put("agentId", agentId);
            m.put("hostId", hostId);
            m.put("hostname", registeredHostname);
            m.put("version", config.version);
            m.put("protocolVersion", PROTOCOL_VERSION);
            m.put("configVersion", localConfigVersion);
            m.put("agentTime", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            m.put("collector", collectorSummary());
            return m;
        }

        @Override
        public Map<String, Object> syncConfig() {
            forceConfigFetch.set(true);
            configFetchNeeded.set(true);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("refreshRequested", true);
            m.put("configVersion", localConfigVersion);
            return m;
        }

        @Override
        public Map<String, Object> collectNow(String target) {
            return triggerCollect(target);
        }
    }

    private Map<String, Object> collectorSummary() {
        CollectionScheduler sched = scheduler;
        Map<String, Object> m = new LinkedHashMap<>();
        if (sched == null) {
            m.put("slots", 0);
            return m;
        }
        Map<String, CollectionScheduler.SlotHealth> health = sched.health();
        int running = 0;
        int skipped = 0;
        int errors = 0;
        int queueRejected = 0;
        for (CollectionScheduler.SlotHealth h : health.values()) {
            if (h.running) {
                running++;
            }
            skipped += h.skippedCount;
            errors += h.errorCount;
            queueRejected += h.queueRejectedCount;
        }
        m.put("slots", health.size());
        m.put("running", running);
        m.put("skipped", skipped);
        m.put("errors", errors);
        m.put("queueRejected", queueRejected);
        return m;
    }

    /** collect.now：立即触发主机与（ALL 时）全部已启用 DB 的所有族一次采集；不同步等待 JDBC。 */
    private Map<String, Object> triggerCollect(String target) {
        CollectionScheduler sched = scheduler;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("target", target);
        int requested = 0;
        int dbGroups = 0;
        boolean hostTriggered = false;
        if (sched != null) {
            if ("ALL".equals(target) || "HOST".equals(target)) {
                int n = sched.triggerGroup("HOST");
                requested += n;
                hostTriggered = n > 0;
            }
            if ("ALL".equals(target)) {
                for (Long dbId : enabledDbIds) {
                    int n = sched.triggerGroup("DB:" + dbId);
                    if (n > 0) {
                        requested += n;
                        dbGroups++;
                    }
                }
                int procN = sched.triggerGroup("PROCESS");
                requested += procN;
                m.put("processes", procN > 0);
            }
        }
        m.put("triggered", requested > 0);
        m.put("host", hostTriggered);
        m.put("databases", dbGroups);
        m.put("requestedSlots", requested);
        return m;
    }

    // ------------------------------------------------------------------ W3.3 custom monitors

    private void pollCustomMonitors() {
        if (agentId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<Long, JsonNode> e : customMonitors.entrySet()) {
            long mid = e.getKey();
            JsonNode m = e.getValue();
            Long next = customNextRunAt.get(mid);
            if (next == null || now < next) {
                continue;
            }
            if ("SCRIPT".equals(m.path("type").asText("")) && !config.allowScripts) {
                continue;
            }
            long interval = Math.max(10, m.path("intervalSec").asInt(60)) * 1000L;
            if (!customNextRunAt.replace(mid, next, now + interval)) {
                continue;
            }
            if (!customInFlight.add(mid)) {
                continue; // 上一次同 monitor 还在途：跳过本轮，避免重叠堆积
            }
            try {
                customExecutor.submit(() -> {
                    try {
                        runCustomMonitor(mid, m);
                    } finally {
                        customInFlight.remove(mid);
                    }
                });
            } catch (RuntimeException ex) {
                customInFlight.remove(mid);
                Log.warn("Custom monitor submit failed: monitorId=" + mid + " :: " + ex.getMessage());
            }
        }
    }

    private void runCustomMonitor(long mid, JsonNode m) {
        long started = System.currentTimeMillis();
        String type = m.path("type").asText("SQL");
        int timeoutMs = Math.max(500, Math.min(30000, m.path("timeoutMs").asInt(10000)));
        int version = m.path("version").asInt(1);
        CustomMonitorExecutor.Execution ex;
        if ("SQL".equals(type)) {
            long targetId = m.path("targetId").asLong(-1);
            DbCollector.DbTarget t = enabledDbIds.contains(targetId) ? databases.get(targetId) : null;
            ex = t == null
                ? new CustomMonitorExecutor.Execution("FAILED", null, null,
                    "该 DB 目标未在 Agent 当前已启用的配置中（禁用或未配置的目标不执行）", 0)
                : CustomMonitorExecutor.executeSql(t, m.path("definition").asText(""), timeoutMs, started);
        } else if ("SCRIPT".equals(type)) {
            ex = CustomMonitorExecutor.executeScript(m.path("definition").asText(""), timeoutMs, started);
        } else {
            return;
        }
        long finished = System.currentTimeMillis();
        String execId = mid + "-" + version + "-" + finished + "-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("monitorId", String.valueOf(mid));
        r.put("version", version);
        r.put("executionId", execId);
        r.put("status", ex.status());
        r.put("startedAt", started);
        r.put("finishedAt", finished);
        r.put("value", ex.value());
        r.put("resultText", ex.resultText());
        r.put("errorText", ex.errorText());
        r.put("elapsedMs", ex.elapsedMs());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("results", List.of(r));
        try {
            PlatformClient.Resp resp = client.customResults(agentId, config.agentKey, body);
            if (!resp.ok()) {
                Log.warn("Custom monitor result rejected: monitorId=" + mid + " HTTP " + resp.status()
                    + " " + resp.body().path("message").asText(""));
            }
        } catch (Exception e) {
            Log.warn("Custom monitor result upload failed: monitorId=" + mid + " :: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ W2.7 deep snapshots

    /** 每个启用 DB 依次采集 SQL/INI/日志/备份/作业快照并上报；失败记录日志，不影响其它 DB/线程。 */
    private void collectDeepSnapshots() {
        if (agentId == null || databases.isEmpty()) {
            return;
        }
        Map<Long, DbCollector.DbTarget> snapshot = databases;
        for (DbCollector.DbTarget t : snapshot.values()) {
            if (!enabledDbIds.contains(t.dbInstanceId())) {
                continue; // R4.2：禁用的 DB 不做深度快照采集
            }
            try {
                List<Map<String, Object>> snaps = deepCollector.collect(t);
                // 每个 DB 的 6 类快照拼成一批上报（服务端单批上限 60）。
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("snapshots", snaps);
                PlatformClient.Resp r = client.deepSnapshots(agentId, config.agentKey, body);
                if (!r.ok()) {
                    Log.warn("Deep snapshot upload failed: dbInstanceId=" + t.dbInstanceId() + " HTTP " + r.status()
                        + " code=" + r.body().path("code").asText("?"));
                }
            } catch (Exception e) {
                Log.warn("Deep snapshot collect failed: dbInstanceId=" + t.dbInstanceId() + " :: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ utils

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
