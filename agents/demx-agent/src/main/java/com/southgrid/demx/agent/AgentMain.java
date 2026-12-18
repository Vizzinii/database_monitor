package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 自研 DEMX Agent（W0-B 最小版）主循环。
 * 全部请求主动出站；不监听任何入站端口。功能：注册（幂等）、心跳、周期采集上报、配置版本检查/拉取、探针领取/回传。
 */
public final class AgentMain {
    private static final String PROTOCOL_VERSION = "1.0";

    private final AgentConfig config;
    private final PlatformClient client;
    private final HostCollector hostCollector;
    private final DbCollector dbCollector = new DbCollector();
    private final ProbeExecutor probeExecutor = new ProbeExecutor();
    private final AgentState state;

    private String agentId;
    private long hostId = -1;
    private long localConfigVersion = -1;
    private long heartbeatIntervalMs;
    private long reportIntervalMs;
    private long tickMs;

    private long hostFreqSec = 0;
    private long lastHostRunAt = -1;
    private long nextHostDueAt = 0;
    private Map<Long, DbCollector.DbTarget> databases = new LinkedHashMap<>();
    private Map<String, FamilyState> familyStates = new LinkedHashMap<>();

    private final Map<String, PendingReport> pending = new LinkedHashMap<>();
    private long nextReportRetryAt = 0;
    private long lastHeartbeatAt = 0;
    private long lastProbePollAt = 0;
    private boolean configFetchNeeded = true;
    private final Set<String> handledProbes = new HashSet<>();
    private volatile boolean running = true;

    private static final class FamilyState {
        final long dbId;
        final String family;
        final int freqSec;
        long lastRunAt = -1;
        long nextDueAt;

        FamilyState(long dbId, String family, int freqSec) {
            this.dbId = dbId;
            this.family = family;
            this.freqSec = freqSec;
        }
    }

    private static final class PendingReport {
        final String batchId;
        final Map<String, Object> body;
        int attempts;
        long nextAttemptAt;

        PendingReport(String batchId, Map<String, Object> body) {
            this.batchId = batchId;
            this.body = body;
        }
    }

    private AgentMain(AgentConfig config) {
        this.config = config;
        this.client = new PlatformClient(config.serverUrl);
        this.hostCollector = new HostCollector(Paths.get("/proc"), Paths.get("/"), config.hostSampleWindowMs);
        this.state = AgentState.load(config.stateFile);
        this.heartbeatIntervalMs = config.heartbeatIntervalMs;
        this.reportIntervalMs = config.reportIntervalMs;
        this.tickMs = Math.max(200, Math.min(reportIntervalMs, 5000));
        if (state.agentId != null) {
            this.agentId = state.agentId;
        }
        if (state.hostId != null) {
            this.hostId = state.hostId;
        }
    }

    public static void main(String[] args) {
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
        running = false;
        Log.info("Agent stopping (shutdown requested)");
    }

    private void run() {
        Log.info("DEMX agent starting: version=" + config.version + " protocol=" + PROTOCOL_VERSION
            + " home=" + config.home + " server=" + config.serverUrl);
        Log.info("Local facts: hostname=" + HostFacts.hostname() + " os=" + HostFacts.osName() + " "
            + HostFacts.osVersion() + " arch=" + HostFacts.arch() + " cpus=" + HostFacts.cpuCores()
            + " memTotalMb=" + HostFacts.memTotalMb() + " ipList=" + HostFacts.ipList());
        while (running && !registerWithRetry()) {
            sleep(5000);
        }
        if (!running) {
            return;
        }
        lastHeartbeatAt = System.currentTimeMillis();
        while (running) {
            long now = System.currentTimeMillis();
            try {
                if (configFetchNeeded) {
                    fetchConfig();
                }
                if (System.currentTimeMillis() - lastHeartbeatAt >= heartbeatIntervalMs) {
                    doHeartbeat();
                    lastHeartbeatAt = System.currentTimeMillis();
                }
                if (System.currentTimeMillis() - lastProbePollAt >= config.probePollIntervalMs) {
                    pollProbes();
                    lastProbePollAt = System.currentTimeMillis();
                }
                if (System.currentTimeMillis() >= nextReportRetryAt) {
                    collectDueAndReport();
                }
            } catch (Exception e) {
                Log.error("Agent tick error", e);
            }
            sleep(tickMs);
        }
    }

    // ------------------------------------------------------------------ registration

    private boolean registerWithRetry() {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            if (state.agentId != null) {
                body.put("agentId", state.agentId);
            }
            body.put("hostname", HostFacts.hostname());
            body.put("os", HostFacts.osName());
            body.put("osVersion", HostFacts.osVersion());
            body.put("arch", HostFacts.arch());
            body.put("ipList", HostFacts.ipList());
            body.put("cpuCores", HostFacts.cpuCores());
            body.put("memTotalMb", HostFacts.memTotalMb());
            body.put("diskTotalMb", HostFacts.diskTotalMb());
            body.put("version", config.version);
            body.put("capabilities", List.of("host", "db", "probe"));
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
            configFetchNeeded = true;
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
            tickMs = Math.max(200, Math.min(reportIntervalMs, 5000));
        }
    }

    private void maybeConfigNeeded(JsonNode b) {
        long cv = b.path("configVersion").asLong(-1);
        if (cv >= 0 && cv != localConfigVersion) {
            configFetchNeeded = true;
        }
    }

    // ------------------------------------------------------------------ config

    private void fetchConfig() {
        try {
            PlatformClient.Resp r = client.config(agentId, config.agentKey,
                localConfigVersion >= 0 ? localConfigVersion : null);
            if (!r.ok()) {
                Log.warn("Config fetch failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?"));
                return;
            }
            JsonNode b = r.body();
            updateIntervals(b);
            long cv = b.path("configVersion").asLong(-1);
            if (b.path("unchanged").asBoolean(false)) {
                if (cv >= 0) {
                    localConfigVersion = cv;
                }
                configFetchNeeded = false;
                return;
            }
            if (cv >= 0) {
                localConfigVersion = cv;
            }
            applyConfig(b);
            configFetchNeeded = false;
        } catch (Exception e) {
            Log.warn("Config fetch failed: " + e.getMessage());
        }
    }

    private void applyConfig(JsonNode b) {
        long now = System.currentTimeMillis();
        JsonNode host = b.path("host");
        long newHostFreq = host.path("frequencies").path("gather_mf_stat_freq").asLong(60);
        newHostFreq = Math.max(0, newHostFreq);
        if (newHostFreq != hostFreqSec || lastHostRunAt < 0) {
            nextHostDueAt = lastHostRunAt < 0 ? now : lastHostRunAt + newHostFreq * 1000L;
        }
        hostFreqSec = newHostFreq;

        Map<Long, DbCollector.DbTarget> newDatabases = new LinkedHashMap<>();
        Map<String, FamilyState> newStates = new LinkedHashMap<>();
        Set<Long> enabledDbIds = new LinkedHashSet<>();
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
                    Log.error("Config: cannot decrypt DB password for dbInstanceId=" + dbId, e);
                    password = "";
                }
                DbCollector.DbTarget target = new DbCollector.DbTarget(
                    dbId, cfgHost, n.path("port").asInt(5238),
                    n.path("username").asText(""), password, n.path("instanceName").asText(""),
                    cfgConnectParams, freqs);
                newDatabases.put(dbId, target);
                if (!enabled) {
                    continue;
                }
                enabledDbIds.add(dbId);
                for (String family : Metrics.DB_FAMILIES) {
                    int freqSec = freqs.getOrDefault(family, 60);
                    String key = dbId + ":" + family;
                    FamilyState old = familyStates.get(key);
                    FamilyState fs = new FamilyState(dbId, family, freqSec);
                    if (old != null) {
                        fs.lastRunAt = old.lastRunAt;
                        if (old.freqSec == freqSec) {
                            fs.nextDueAt = old.nextDueAt;
                        } else {
                            fs.nextDueAt = old.lastRunAt >= 0 ? old.lastRunAt + freqSec * 1000L : now;
                        }
                    } else {
                        fs.nextDueAt = now;
                    }
                    if (freqSec <= 0) {
                        fs.nextDueAt = Long.MAX_VALUE;
                    }
                    newStates.put(key, fs);
                }
            }
        }
        databases = newDatabases;
        familyStates = newStates;
        dbCollector.retainBaselines(enabledDbIds);
        StringBuilder sb = new StringBuilder();
        for (DbCollector.DbTarget t : databases.values()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(t.instanceName()).append("(id=").append(t.dbInstanceId()).append(" ").append(t.host()).append(':')
                .append(t.port()).append(" freqs=").append(t.frequencies()).append(')');
        }
        Log.info("Config applied: version=" + localConfigVersion + " hostFreqSec=" + hostFreqSec
            + " databases=" + databases.size() + " enabled=" + enabledDbIds.size() + (sb.length() > 0 ? " -> " + sb : ""));
    }

    // ------------------------------------------------------------------ heartbeat

    private void doHeartbeat() {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ONLINE");
            body.put("version", config.version);
            PlatformClient.Resp r = client.heartbeat(agentId, config.agentKey, body);
            if (r.ok()) {
                updateIntervals(r.body());
                maybeConfigNeeded(r.body());
            } else {
                Log.warn("Heartbeat failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                    + " message=" + r.body().path("message").asText(""));
            }
        } catch (Exception e) {
            Log.warn("Heartbeat failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ collection & reporting

    private void collectDueAndReport() {
        long now = System.currentTimeMillis();
        List<AgentSample> samples = new ArrayList<>();
        int errorSamples = 0;
        if (hostFreqSec > 0 && now >= nextHostDueAt) {
            long runAt = now;
            try {
                samples.addAll(hostCollector.collect(hostId));
            } catch (Exception e) {
                Log.error("Host collection failed", e);
                samples.addAll(errorSamples("HOST", hostId, Metrics.HOST_FAMILY, e));
            }
            lastHostRunAt = runAt;
            nextHostDueAt = runAt + hostFreqSec * 1000L;
        }
        for (FamilyState fs : familyStates.values()) {
            if (fs.freqSec <= 0 || now < fs.nextDueAt) {
                continue;
            }
            DbCollector.DbTarget target = databases.get(fs.dbId);
            if (target == null) {
                continue;
            }
            long runAt = now;
            try {
                samples.addAll(dbCollector.collect(fs.family, target));
            } catch (Throwable e) {
                Log.error("DB collection failed dbInstanceId=" + fs.dbId + " family=" + fs.family, e);
                samples.addAll(errorSamples("DB", fs.dbId, fs.family, e));
            }
            fs.lastRunAt = runAt;
            fs.nextDueAt = runAt + fs.freqSec * 1000L;
        }
        for (AgentSample s : samples) {
            if ("ERROR".equals(s.status())) {
                errorSamples++;
            }
        }
        if (!samples.isEmpty()) {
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
            PendingReport pr = new PendingReport(batchId, body);
            pending.put(batchId, pr);
            Log.info("Report prepared: batchId=" + batchId + " samples=" + samples.size() + " errorSamples="
                + errorSamples + " configVersion=" + localConfigVersion);
        }
        flushPending(System.currentTimeMillis());
    }

    private List<AgentSample> errorSamples(String resourceType, long resourceId, String family, Throwable t) {
        String msg = DbCollector.describe(t);
        List<AgentSample> out = new ArrayList<>();
        for (String metric : Metrics.metricsOf(family)) {
            out.add(AgentSample.error(family, resourceType, resourceId, metric, Metrics.unitOf(metric), msg));
        }
        return out;
    }

    private void flushPending(long now) {
        Iterator<Map.Entry<String, PendingReport>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            PendingReport p = it.next().getValue();
            if (p.nextAttemptAt > now) {
                break;
            }
            try {
                PlatformClient.Resp r = client.report(agentId, config.agentKey, p.body);
                if (r.ok()) {
                    it.remove();
                    JsonNode b = r.body();
                    updateIntervals(b);
                    maybeConfigNeeded(b);
                    Log.info("Report accepted: batchId=" + p.batchId + " status=" + b.path("status").asText("?")
                        + " samples=" + b.path("sampleCount").asInt() + " errorCount=" + b.path("errorCount").asInt()
                        + " noDataCount=" + b.path("noDataCount").asInt() + " duplicate=" + b.path("duplicate").asBoolean(false)
                        + " configVersion=" + b.path("configVersion").asLong(-1));
                } else if (r.status() >= 500 || r.status() == 429 || r.status() == 408) {
                    p.attempts++;
                    p.nextAttemptAt = now + 5000;
                    Log.warn("Report failed (will retry in 5s): batchId=" + p.batchId + " HTTP=" + r.status()
                        + " code=" + r.body().path("code").asText("?"));
                    break;
                } else {
                    it.remove();
                    Log.error("Report rejected (dropped): batchId=" + p.batchId + " HTTP=" + r.status()
                        + " code=" + r.body().path("code").asText("?") + " message=" + r.body().path("message").asText(""));
                }
            } catch (Exception e) {
                p.attempts++;
                p.nextAttemptAt = now + 5000;
                Log.warn("Report failed (platform unreachable, retry in 5s): batchId=" + p.batchId + " :: " + e.getMessage());
                break;
            }
        }
        if (pending.isEmpty()) {
            nextReportRetryAt = 0;
        } else {
            long min = Long.MAX_VALUE;
            for (PendingReport p : pending.values()) {
                min = Math.min(min, p.nextAttemptAt);
            }
            nextReportRetryAt = min;
        }
        if (pending.size() > 100) {
            Iterator<String> drop = pending.keySet().iterator();
            while (pending.size() > 100 && drop.hasNext()) {
                String id = drop.next();
                drop.remove();
                Log.warn("Pending report queue exceeded 100; dropped oldest batchId=" + id);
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
                if (probeId.isEmpty() || !handledProbes.add(probeId)) {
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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
