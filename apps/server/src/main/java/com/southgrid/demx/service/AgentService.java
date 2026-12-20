package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.TimeWindow;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.CollectConfigRow;
import com.southgrid.demx.model.Models.CollectHealth;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.HeartbeatRequest;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.model.Models.MetricSample;
import com.southgrid.demx.model.Models.ProbeResultRequest;
import com.southgrid.demx.model.Models.ProbeTask;
import com.southgrid.demx.model.Models.RegisterRequest;
import com.southgrid.demx.model.Models.ReportRequest;
import com.southgrid.demx.model.Models.SampleInput;
import com.southgrid.demx.store.AgentSpoolStatusStore;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProcessStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Agent 网关核心：注册、鉴权、心跳、配置、上报入库、探针。 */
@Service
public class AgentService {
    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final int MAX_TEXT = 500;

    private final AgentStore agents;
    private final ConfigStore configs;
    private final IngestStore ingest;
    private final ProbeStore probes;
    private final CryptoService crypto;
    private final TimeService times;
    private final DemxProperties props;
    private final AlertEngine alerts;
    private final TransactionTemplate tx;
    private ProcessStore processStore;
    private CustomMonitorService customMonitorService;
    /** W4.1：迟到入库后置脏汇总（可选注入，缺失时不影响入库）。 */
    private RollupService rollupService;
    /** W4.1：心跳上送的 Agent 本地 spool 诊断（可选）。 */
    private AgentSpoolStatusStore spoolStatusStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRollupService(RollupService rollupService) {
        this.rollupService = rollupService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSpoolStatusStore(AgentSpoolStatusStore spoolStatusStore) {
        this.spoolStatusStore = spoolStatusStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProcessStore(ProcessStore processStore) {
        this.processStore = processStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCustomMonitorService(CustomMonitorService customMonitorService) {
        this.customMonitorService = customMonitorService;
    }

    public AgentService(AgentStore agents, ConfigStore configs, IngestStore ingest, ProbeStore probes,
                        CryptoService crypto, TimeService times, DemxProperties props, AlertEngine alerts,
                        org.springframework.transaction.PlatformTransactionManager txManager) {
        this.agents = agents;
        this.configs = configs;
        this.ingest = ingest;
        this.probes = probes;
        this.crypto = crypto;
        this.times = times;
        this.props = props;
        this.alerts = alerts;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------ auth

    public AgentNode authenticate(String agentId, String agentKey) {
        if (isBlank(agentId) || isBlank(agentKey)) {
            throw ApiException.unauthorized("缺少 X-Agent-Id 或 X-Agent-Key");
        }
        AgentNode node = agents.findAgentByAgentId(agentId.trim());
        if (node == null) {
            throw ApiException.unauthorized("Agent 未注册或 agentId 无效");
        }
        if (!CryptoService.constantTimeEquals(CryptoService.sha256Hex(agentKey.trim()), node.agentKeyHash())) {
            throw ApiException.unauthorized("Agent 密钥校验失败");
        }
        return node;
    }

    // ------------------------------------------------------------------ register

    public Map<String, Object> register(String agentKey, String enrollKey, String agentIdHint, RegisterRequest req) {
        if (isBlank(agentKey)) {
            throw ApiException.unauthorized("缺少 X-Agent-Key");
        }
        if (agentKey.length() < 16 || agentKey.length() > 128) {
            throw ApiException.badRequest("agent.key 长度需在 16-128 字符");
        }
        if (req == null || isBlank(req.hostname())) {
            throw ApiException.badRequest("hostname 必填");
        }
        String keyHash = CryptoService.sha256Hex(agentKey);
        LocalDateTime now = times.now();
        String hint = !isBlank(agentIdHint) ? agentIdHint.trim() : trim(req.agentId());
        AgentNode existing = null;
        if (!isBlank(hint)) {
            existing = agents.findAgentByAgentId(hint);
            if (existing != null && !CryptoService.constantTimeEquals(keyHash, existing.agentKeyHash())) {
                throw ApiException.unauthorized("Agent 密钥校验失败");
            }
        }
        if (existing == null) {
            existing = agents.findAgentByKeyHash(keyHash);
        }
        boolean created = false;
        if (existing == null) {
            String expectedEnroll = props.getAgent().getEnrollKey();
            if (isBlank(expectedEnroll) || isBlank(enrollKey) || !CryptoService.constantTimeEquals(expectedEnroll, enrollKey)) {
                throw ApiException.forbidden("ENROLL_DENIED", "注册密钥校验失败（enroll key 不匹配）");
            }
            existing = createAgent(agentKey, keyHash, req, now);
            created = true;
        } else {
            refreshAgent(existing, req, now);
        }
        Host host = agents.findHostByAgentId(existing.agentId());
        log.info("Agent {} agentId={} hostId={} hostname={}",
            created ? "registered" : "re-registered", existing.agentId(),
            host == null ? null : host.id(), req.hostname());
        return registerResponse(existing, host);
    }

    private AgentNode createAgent(String agentKey, String keyHash, RegisterRequest req, LocalDateTime now) {
        String agentId = UUID.randomUUID().toString();
        String ipList = joinIpList(req.ipList());
        String firstIp = firstIp(req.ipList());
        String caps = joinCapabilities(req.capabilities());
        AgentNode node = new AgentNode(
            agents.nextId(), agentId, keyHash, crypto.encryptPurpose(CryptoService.PURPOSE_AGENT_KEY, agentKey), CryptoService.mask(agentKey),
            trim(req.hostname()), trimOrNull(req.os()), trimOrNull(req.osVersion()), trimOrNull(req.arch()), ipList,
            req.cpuCores(), req.memTotalMb(), req.diskTotalMb(), trimOrNull(req.version()), caps, "ONLINE",
            now, now, now, now);
        agents.insertAgent(node);
        long hostId = agents.nextId();
        Host host = new Host(hostId, agentId, trim(req.hostname()), trimOrNull(req.os()), trimOrNull(req.osVersion()),
            trimOrNull(req.arch()), req.cpuCores(), req.memTotalMb(), req.diskTotalMb(), "ONLINE",
            firstIp, firstIp, ipList, now, null, now, now, now);
        agents.insertHost(host);
        long version = configs.bumpConfigVersion(now);
        configs.insertConfig(agentId, "HOST", hostId, "gather_mf_stat_freq", 60, version, now);
        return node;
    }

    private void refreshAgent(AgentNode existing, RegisterRequest req, LocalDateTime now) {
        String ipList = joinIpList(req.ipList());
        String firstIp = firstIp(req.ipList());
        Host oldHost = agents.findHostByAgentId(existing.agentId());
        AgentNode node = new AgentNode(
            existing.id(), existing.agentId(), existing.agentKeyHash(), existing.agentKeyEnc(), existing.agentKeyMasked(),
            trim(req.hostname()), trimOrNull(req.os()), trimOrNull(req.osVersion()), trimOrNull(req.arch()), ipList,
            req.cpuCores(), req.memTotalMb(), req.diskTotalMb(), trimOrNull(req.version()),
            joinCapabilities(req.capabilities()), "ONLINE", now, existing.registeredAt(), existing.createdAt(), now);
        agents.updateAgentOnRegister(node);
        if (oldHost == null) {
            long hostId = agents.nextId();
            Host host = new Host(hostId, existing.agentId(), trim(req.hostname()), trimOrNull(req.os()),
                trimOrNull(req.osVersion()), trimOrNull(req.arch()), req.cpuCores(), req.memTotalMb(), req.diskTotalMb(),
                "ONLINE", firstIp, firstIp, ipList, now, null, now, now, now);
            agents.insertHost(host);
            long version = configs.bumpConfigVersion(now);
            configs.insertConfig(existing.agentId(), "HOST", hostId, "gather_mf_stat_freq", 60, version, now);
            return;
        }
        String inner = oldHost.innerIp();
        String outer = oldHost.outerIp();
        String hostIpList = oldHost.ipList();
        boolean networkChanged = false;
        if (isBlank(inner)) {
            inner = firstIp;
            networkChanged = true;
        }
        if (isBlank(outer)) {
            outer = firstIp;
            networkChanged = true;
        }
        if (isBlank(hostIpList) && !isBlank(ipList)) {
            hostIpList = ipList;
            networkChanged = true;
        } else if (!isBlank(ipList) && !Objects.equals(hostIpList, ipList)) {
            hostIpList = ipList;
            networkChanged = true;
        }
        Host host = new Host(oldHost.id(), oldHost.agentId(), trim(req.hostname()), trimOrNull(req.os()),
            trimOrNull(req.osVersion()), trimOrNull(req.arch()), req.cpuCores(), req.memTotalMb(), req.diskTotalMb(),
            "ONLINE", inner, outer, hostIpList, now, oldHost.lastReportAt(), oldHost.registeredAt(),
            oldHost.createdAt(), now);
        agents.updateHostOnRegister(host);
        if (networkChanged) {
            configs.bumpConfigVersion(now);
        }
    }

    private Map<String, Object> registerResponse(AgentNode node, Host host) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", node.agentId());
        resp.put("hostId", host == null ? null : host.id());
        resp.put("configVersion", configs.configVersion());
        resp.put("heartbeatIntervalSec", props.getAgent().getHeartbeatIntervalSec());
        resp.put("reportIntervalSec", props.getAgent().getReportIntervalSec());
        resp.put("serverTime", times.isoNow());
        return resp;
    }

    // ------------------------------------------------------------------ heartbeat / config

    public Map<String, Object> heartbeat(AgentNode agent, String status, String version) {
        return heartbeat(agent, new HeartbeatRequest(status, version));
    }

    /**
     * W4.1：心跳可携带 Agent 本地 spool 诊断（spooled/dropped/quarantined/corrupt/spoolBytes/lastError）。
     * 心跳主语义（touchHeartbeat/configVersion 等）不变；诊断只 upsert 到 AGENT_SPOOL_STATUS（不含 payload）。
     */
    public Map<String, Object> heartbeat(AgentNode agent, HeartbeatRequest req) {
        LocalDateTime now = times.now();
        agents.touchHeartbeat(agent.agentId(), now);
        if (req != null && spoolStatusStore != null
            && (req.spooled() != null || req.dropped() != null || req.quarantined() != null
                || req.corrupt() != null || req.spoolBytes() != null || req.lastError() != null)) {
            try {
                spoolStatusStore.upsert(new AgentSpoolStatusStore.AgentSpoolStatus(agent.agentId(),
                    Math.max(0, req.spooled() == null ? 0 : req.spooled()), Math.max(0L, orZero(req.dropped())),
                    Math.max(0L, orZero(req.quarantined())), Math.max(0L, orZero(req.corrupt())),
                    Math.max(0L, orZero(req.spoolBytes())), truncate(req.lastError(), MAX_TEXT), now));
            } catch (RuntimeException ex) {
                log.warn("Heartbeat spool diagnostics persist failed for agent={}: {}", agent.agentId(), ex.getMessage());
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("serverTime", times.iso(now));
        resp.put("heartbeatIntervalSec", props.getAgent().getHeartbeatIntervalSec());
        resp.put("reportIntervalSec", props.getAgent().getReportIntervalSec());
        resp.put("configVersion", configs.configVersion());
        return resp;
    }

    public Map<String, Object> config(AgentNode agent, Long clientVersion) {
        long current = configs.configVersion();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("configVersion", current);
        resp.put("heartbeatIntervalSec", props.getAgent().getHeartbeatIntervalSec());
        resp.put("reportIntervalSec", props.getAgent().getReportIntervalSec());
        resp.put("serverTime", times.isoNow());
        if (clientVersion != null && clientVersion == current) {
            resp.put("unchanged", true);
            return resp;
        }
        resp.put("unchanged", false);
        Host host = agents.findHostByAgentId(agent.agentId());
        if (host == null) {
            throw ApiException.notFound("Agent 没有对应主机记录");
        }
        String agentKey = crypto.decryptPurpose(CryptoService.PURPOSE_AGENT_KEY, agent.agentKeyEnc());
        Map<String, Object> hostMap = new LinkedHashMap<>();
        hostMap.put("hostId", host.id());
        hostMap.put("name", host.name());
        hostMap.put("innerIp", host.innerIp());
        hostMap.put("outerIp", host.outerIp());
        hostMap.put("frequencies", frequencyMap(configs.listConfig("HOST", host.id())));
        resp.put("host", hostMap);

        List<Map<String, Object>> databases = new ArrayList<>();
        for (DbInstance db : configs.listDbsByHost(host.id())) {
            Credential cred = configs.findCredential(db.id());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dbInstanceId", db.id());
            m.put("name", db.name());
            m.put("dbType", db.dbType());
            m.put("host", db.host());
            m.put("port", db.port());
            m.put("instanceName", db.instanceName());
            m.put("serviceName", db.serviceName());
            m.put("siteType", db.siteType());
            m.put("enabled", db.enabled());
            m.put("connectParams", db.connectParams() == null ? "" : db.connectParams());
            m.put("username", cred == null ? null : cred.username());
            m.put("passwordAlg", CryptoService.AGENT_PASSWORD_ALG);
            m.put("passwordCipher", cred == null ? null
                : crypto.encryptForAgent(agent.agentId(), agentKey,
                    crypto.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, cred.passwordEnc())));
            m.put("frequencies", frequencyMap(configs.listConfig("DB", db.id())));
            databases.add(m);
        }
        resp.put("databases", databases);
        if (processStore != null) {
            List<Map<String, Object>> processes = new ArrayList<>();
            for (com.southgrid.demx.model.W2Models.ProcessDef p : processStore.listEnabledByHost(host.id())) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("id", p.id());
                pm.put("name", p.name());
                pm.put("matchType", p.matchType());
                pm.put("matchValue", p.matchValue());
                pm.put("argsFilter", p.argsFilter());
                pm.put("collectFreq", p.collectFreq());
                processes.add(pm);
            }
            resp.put("processes", processes);
        }
        if (customMonitorService != null) {
            resp.put("customMonitors", customMonitorService.listForAgent(agent.agentId()));
        }
        return resp;
    }

    private Map<String, Integer> frequencyMap(List<CollectConfigRow> rows) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (CollectConfigRow row : rows) {
            if (row.enabled()) {
                map.put(row.configKey(), row.configValue());
            }
        }
        return map;
    }

    // ------------------------------------------------------------------ report
    // 预留：供探针 API 获取 mf_invalid_time（与系统配置一致，默认 180s）
    public int mfInvalidTimeSec() {
        return configs.systemConfigInt("mf_invalid_time", 180);
    }

    // ------------------------------------------------------------------ report

    public Map<String, Object> report(AgentNode agent, ReportRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String batchId = req.batchId() == null ? null : req.batchId().trim();
        if (isBlank(batchId) || batchId.length() > 80) {
            throw ApiException.badRequest("INVALID_BATCH", "batchId 必填且长度 1-80");
        }
        LocalDateTime receivedAt = times.now();
        IngestBatch prior = ingest.findBatch(agent.agentId(), batchId);
        if (prior != null) {
            return duplicateOrOriginal(agent, prior, receivedAt);
        }
        OffsetDateTime collectedOffset;
        try {
            collectedOffset = times.parseOffset(req.collectedAt() == null ? "" : req.collectedAt().trim());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("INVALID_BATCH", "collectedAt 缺失或不是合法 ISO-8601 带偏移时间");
        }
        LocalDateTime collectedAt = times.toLocal(collectedOffset);

        List<SampleInput> normalized;
        try {
            normalized = validateReport(agent, req.samples());
        } catch (ApiException e) {
            recordRejected(agent, batchId, collectedAt, receivedAt, req, "REJECTED_INVALID", e.code(), e.getMessage(), null);
            throw e;
        }

        // W4.1：用平台自己的时间（receivedAt）分类——未来时钟偏差仍严格拒绝；过去样本在补传时限内接收为迟到。
        Instant serverInstant = receivedAt.atZone(times.zone()).toInstant();
        long delayMs = Math.max(0L, Duration.between(collectedOffset.toInstant(), serverInstant).toMillis());
        TimeWindow.Verdict verdict = TimeWindow.classify(collectedOffset, serverInstant,
            props.getAgent().getMaxClockSkewSec(), props.getAgent().getMaxReplayAgeSec());
        if (verdict == TimeWindow.Verdict.FUTURE) {
            String msg = "采集时间超前平台时间 " + TimeWindow.skew(collectedOffset, serverInstant).toSeconds()
                + "s，超过允许时钟偏差 " + props.getAgent().getMaxClockSkewSec() + "s，批次被拒绝（未入库）";
            recordRejected(agent, batchId, collectedAt, receivedAt, req, "REJECTED_TIME", "TIME_OUT_OF_WINDOW", msg, delayMs);
            throw ApiException.badRequest("TIME_OUT_OF_WINDOW", msg);
        }
        if (verdict == TimeWindow.Verdict.TOO_OLD) {
            String msg = "采集时间早于平台时间 " + Duration.ofMillis(delayMs).toSeconds()
                + "s，超过可补传时限 " + props.getAgent().getMaxReplayAgeSec() + "s，批次被拒绝（未入库）";
            recordRejected(agent, batchId, collectedAt, receivedAt, req, "REJECTED_TOO_OLD", "TIME_TOO_OLD", msg, delayMs);
            throw ApiException.badRequest("TIME_TOO_OLD", msg);
        }
        final boolean late = verdict == TimeWindow.Verdict.LATE;
        final int lateFlag = late ? 1 : 0;
        // replay=true 的 spool 重放即使未超 skew 也以 REPLAY 记录（容忍并记录重放标识）；否则按延迟 LATE/REALTIME。
        final String ingestMode = Boolean.TRUE.equals(req.replay()) ? "REPLAY" : (late ? "LATE" : "REALTIME");
        final long alertHorizonMs = Math.max(0L, props.getAgent().getLateAlertHorizonSec()) * 1000L;
        // 迟到超过告警时限的批次不参与实时告警评估/通知（避免停机补传后误报/重发历史告警）；阈值内正常评估。
        final boolean alertSkipped = delayMs > alertHorizonMs;

        try {
            final List<SampleInput> samples = normalized;
            final long fDelayMs = delayMs;
            Map<String, Object> resp = tx.execute(status -> writeAccepted(agent, batchId, collectedAt, receivedAt, req,
                samples, lateFlag, fDelayMs, ingestMode, alertSkipped));
            if (late) {
                // 迟到样本按原 collectedAt 落入 5m/1h/12h 桶：置脏后由 W1.3 汇总任务重算（实时批次不置脏）。
                RollupService rollup = rollupService;
                if (rollup != null) {
                    try {
                        rollup.markDirty(collectedAt);
                    } catch (RuntimeException ex) {
                        log.warn("Rollup markDirty failed for late batch agent={} batchId={}: {}",
                            agent.agentId(), batchId, ex.getMessage());
                    }
                }
            }
            // 告警评估在入库事务提交之后执行：告警评估异常不影响样本入库（错误只进日志）
            if (alertSkipped) {
                log.info("Late batch alert evaluation skipped: agent={} batchId={} delayMs={} horizonSec={}",
                    agent.agentId(), batchId, delayMs, props.getAgent().getLateAlertHorizonSec());
            } else {
                try {
                    alerts.evaluate(normalized, collectedAt);
                } catch (RuntimeException ex) {
                    log.error("Alert evaluation failed for agent={} batchId={}: {}", agent.agentId(), batchId, ex.getMessage(), ex);
                }
            }
            return resp;
        } catch (DuplicateKeyException e) {
            IngestBatch raced = ingest.findBatch(agent.agentId(), batchId);
            if (raced != null) {
                return duplicateOrOriginal(agent, raced, receivedAt);
            }
            throw e;
        }
    }

    private List<SampleInput> validateReport(AgentNode agent, List<SampleInput> samples) {
        if (samples == null || samples.isEmpty()) {
            throw ApiException.badRequest("INVALID_BATCH", "samples 不能为空");
        }
        if (samples.size() > props.getAgent().getMaxBatchSamples()) {
            throw ApiException.badRequest("INVALID_BATCH", "samples 超过单批上限 " + props.getAgent().getMaxBatchSamples());
        }
        Host host = agents.findHostByAgentId(agent.agentId());
        if (host == null) {
            throw ApiException.badRequest("INVALID_RESOURCE", "Agent 没有对应主机记录");
        }
        Set<Long> dbIds = new LinkedHashSet<>();
        for (DbInstance db : configs.listDbsByHost(host.id())) {
            dbIds.add(db.id());
        }
        Set<Long> processIds = new LinkedHashSet<>();
        if (processStore != null) {
            processIds.addAll(processStore.idsByHost(host.id()));
        }
        Set<String> seen = new LinkedHashSet<>();
        List<SampleInput> normalized = new ArrayList<>(samples.size());
        for (int i = 0; i < samples.size(); i++) {
            SampleInput s = samples.get(i);
            String where = "samples[" + i + "] ";
            if (s == null) {
                throw ApiException.badRequest("INVALID_BATCH", where + "不能为空");
            }
            String family = trim(s.family());
            String rt = trim(s.resourceType());
            String metric = trim(s.metric());
            String st = trim(s.status());
            if (!MetricCatalog.families().contains(family)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "family 非法: " + family);
            }
            if (!"HOST".equals(rt) && !"DB".equals(rt) && !"PROCESS".equals(rt)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "resourceType 必须为 HOST、DB 或 PROCESS");
            }
            if (s.resourceId() == null) {
                throw ApiException.badRequest("INVALID_BATCH", where + "resourceId 必填");
            }
            if ("HOST".equals(rt)) {
                if (s.resourceId() != host.id()) {
                    throw ApiException.badRequest("INVALID_RESOURCE", where + "HOST 资源不属于本 Agent");
                }
            } else if ("DB".equals(rt) && !dbIds.contains(s.resourceId())) {
                throw ApiException.badRequest("INVALID_RESOURCE", where + "DB 资源不属于本 Agent: " + s.resourceId());
            }
            if ("PROCESS".equals(rt) && (processIds == null || !processIds.contains(s.resourceId()))) {
                throw ApiException.badRequest("INVALID_RESOURCE", where + "PROCESS 资源不属于本 Agent: " + s.resourceId());
            }
            if (isBlank(metric) || metric.length() > 96) {
                throw ApiException.badRequest("INVALID_BATCH", where + "metric 必填且长度不超过 96");
            }
            String familyOfMetric = MetricCatalog.familyOf(metric);
            if (familyOfMetric == null) {
                throw ApiException.badRequest("INVALID_BATCH", where + "未知指标: " + metric);
            }
            if (!familyOfMetric.equals(family)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "metric " + metric + " 不属于 family " + family);
            }
            if ("HOST".equals(rt) && !"host.stat".equals(family)
                || "DB".equals(rt) && !family.startsWith("db.")
                || "PROCESS".equals(rt) && !"process.stat".equals(family)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "resourceType 与 family 不匹配");
            }
            if (!"OK".equals(st) && !"ERROR".equals(st) && !"NO_DATA".equals(st)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "status 必须为 OK/ERROR/NO_DATA");
            }
            Double value = s.value();
            String valueText = trimToNull(s.valueText());
            String error = trimToNull(s.error());
            if (value != null && !Double.isFinite(value)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "value 必须为有限数值");
            }
            if ("OK".equals(st)) {
                if (value == null && valueText == null) {
                    throw ApiException.badRequest("INVALID_BATCH", where + "OK 样本必须提供 value 或 valueText");
                }
            } else if ("ERROR".equals(st)) {
                if (value != null) {
                    throw ApiException.badRequest("INVALID_BATCH", where + "ERROR 样本 value 必须为 null（失败不得写 0）");
                }
                if (error == null) {
                    throw ApiException.badRequest("INVALID_BATCH", where + "ERROR 样本必须带 error 文本");
                }
            } else {
                if (value != null) {
                    throw ApiException.badRequest("INVALID_BATCH", where + "NO_DATA 样本 value 必须为 null");
                }
            }
            String key = rt + "|" + s.resourceId() + "|" + metric;
            if (!seen.add(key)) {
                throw ApiException.badRequest("INVALID_BATCH", where + "同批内重复指标: " + key);
            }
            normalized.add(new SampleInput(family, rt, s.resourceId(), metric, value, valueText,
                trimToNull(s.unit()), st, error));
        }
        return normalized;
    }

    private Map<String, Object> writeAccepted(AgentNode agent, String batchId, LocalDateTime collectedAt,
                                              LocalDateTime receivedAt, ReportRequest req,
                                              List<SampleInput> samples, int lateFlag, long ingestDelayMs,
                                              String ingestMode, boolean alertSkipped) {
        long batchRowId = agents.nextId();
        int errorCount = 0;
        int noDataCount = 0;
        for (SampleInput s : samples) {
            if ("ERROR".equals(s.status())) {
                errorCount++;
            } else if ("NO_DATA".equals(s.status())) {
                noDataCount++;
            }
        }
        IngestBatch batch = new IngestBatch(batchRowId, agent.agentId(), batchId, collectedAt, receivedAt,
            "ACCEPTED", req.configVersion(), samples.size(), errorCount, noDataCount, 0, null, null, null,
            lateFlag, ingestDelayMs, ingestMode, alertSkipped ? 1 : 0);
        ingest.insertBatch(batch);
        for (SampleInput s : samples) {
            MetricSample sample = new MetricSample(
                agents.nextId(), agent.agentId(), batchId, batchRowId, s.resourceType(), s.resourceId(), s.family(),
                s.metric(), s.value(), truncate(s.valueText(), MAX_TEXT), truncate(s.unit(), 32), s.status(),
                truncate(s.error(), 1900), collectedAt, receivedAt, lateFlag);
            ingest.insertSample(sample);
        }
        updateHealth(agent, collectedAt, receivedAt, samples, lateFlag == 1);
        updateResourceStates(agent, collectedAt, receivedAt, samples, lateFlag == 1);
        agents.updateHostReport(agent.agentId(), receivedAt);

        long processMs = Math.max(0, Duration.between(receivedAt, times.now()).toMillis());
        ingest.updateBatchProcessMs(batchRowId, processMs, "ACCEPTED");

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("batchId", batchId);
        resp.put("status", "ACCEPTED");
        resp.put("duplicate", false);
        resp.put("sampleCount", samples.size());
        resp.put("acceptedCount", samples.size());
        resp.put("errorCount", errorCount);
        resp.put("noDataCount", noDataCount);
        resp.put("configVersion", configs.configVersion());
        resp.put("processMs", processMs);
        resp.put("serverTime", times.iso(receivedAt));
        resp.put("late", lateFlag == 1);
        resp.put("lateFlag", lateFlag);
        resp.put("ingestDelayMs", ingestDelayMs);
        resp.put("ingestMode", ingestMode);
        resp.put("alertSkipped", alertSkipped);
        return resp;
    }

    /**
     * W4.1 健康度：时间只在新值更晚时推进（lastSuccess/lastAttempt 不回退）。
     * 迟到且早于已反映的最近样本时间（lastAttemptAt）时，只允许单调推进 lastSuccess，
     * 不再把历史 ERROR 计为新故障、也不让历史 OK 清当前错误（避免旧数据误报/误恢复）。
     */
    private void updateHealth(AgentNode agent, LocalDateTime collectedAt, LocalDateTime receivedAt,
                              List<SampleInput> samples, boolean late) {
        Map<String, List<SampleInput>> groups = new LinkedHashMap<>();
        for (SampleInput s : samples) {
            groups.computeIfAbsent(s.resourceType() + "|" + s.resourceId() + "|" + s.family(), k -> new ArrayList<>()).add(s);
        }
        for (Map.Entry<String, List<SampleInput>> entry : groups.entrySet()) {
            String[] parts = entry.getKey().split("\\|");
            String rt = parts[0];
            long rid = Long.parseLong(parts[1]);
            String family = parts[2];
            List<SampleInput> g = entry.getValue();
            boolean hasOk = false;
            boolean hasError = false;
            String firstError = null;
            for (SampleInput s : g) {
                if ("OK".equals(s.status())) {
                    hasOk = true;
                } else if ("ERROR".equals(s.status())) {
                    hasError = true;
                    if (firstError == null) {
                        firstError = s.error();
                    }
                }
            }
            CollectHealth old = ingest.findHealth(agent.agentId(), rt, rid, family);
            LocalDateTime lastSuccess = old == null ? null : old.lastSuccessAt();
            LocalDateTime lastAttempt = old == null ? null : old.lastAttemptAt();
            String lastError = old == null ? null : old.lastError();
            int failures = old == null ? 0 : old.consecutiveFailures();
            boolean newerOrEqual = lastAttempt == null || !collectedAt.isBefore(lastAttempt);
            if (late && !newerOrEqual) {
                // 迟到且早于已反映的最近样本：仅单调推进 lastSuccess；不改错误/恢复/连续失败计数。
                if (hasOk && (lastSuccess == null || collectedAt.isAfter(lastSuccess))) {
                    lastSuccess = collectedAt;
                }
            } else if (hasOk) {
                if (lastSuccess == null || collectedAt.isAfter(lastSuccess)) {
                    lastSuccess = collectedAt;
                }
                lastError = null;
                failures = 0;
            } else if (hasError) {
                failures = failures + 1;
                lastError = truncate(firstError, 1900);
            }
            if (lastAttempt == null || collectedAt.isAfter(lastAttempt)) {
                lastAttempt = collectedAt;
            }
            Long delay = Math.max(0L, Duration.between(collectedAt, receivedAt).toMillis());
            LocalDateTime now = times.now();
            if (old == null) {
                ingest.insertHealth(new CollectHealth(agents.nextId(), agent.agentId(), rt, rid, family, lastSuccess,
                    lastAttempt, lastError, failures, delay, now));
            } else {
                ingest.updateHealth(new CollectHealth(old.id(), old.agentId(), old.resourceType(), old.resourceId(),
                    old.metricFamily(), lastSuccess, lastAttempt, lastError, failures, delay, now));
            }
        }
    }

    /**
     * W4.1：实时批次保持 W1 语义（OK→ONLINE，ERROR→ERROR），但 lastSuccessAt 只前进不回退。
     * 迟到批次不改状态/lastError/version（历史 ERROR 不得成为当前新故障、历史 OK 不得当作恢复），
     * 只单调推进 lastSuccessAt；LAST_REPORT_AT 用 receivedAt（平台当前时间）。
     */
    private void updateResourceStates(AgentNode agent, LocalDateTime collectedAt, LocalDateTime receivedAt,
                                      List<SampleInput> samples, boolean late) {
        Map<Long, List<SampleInput>> byDb = new LinkedHashMap<>();
        for (SampleInput s : samples) {
            if ("DB".equals(s.resourceType())) {
                byDb.computeIfAbsent(s.resourceId(), k -> new ArrayList<>()).add(s);
            }
        }
        for (Map.Entry<Long, List<SampleInput>> entry : byDb.entrySet()) {
            DbInstance db = configs.findDb(entry.getKey());
            if (db == null) {
                continue;
            }
            boolean anyOk = false;
            boolean anyError = false;
            String firstError = null;
            String version = db.version();
            for (SampleInput s : entry.getValue()) {
                if ("OK".equals(s.status())) {
                    anyOk = true;
                    if ("db.instance.version".equals(s.metric()) && s.valueText() != null) {
                        version = truncate(s.valueText(), 250);
                    }
                } else if ("ERROR".equals(s.status())) {
                    anyError = true;
                    if (firstError == null) {
                        firstError = s.error();
                    }
                }
            }
            String state = db.status();
            LocalDateTime lastSuccess = db.lastSuccessAt();
            String lastError = db.lastError();
            if (late) {
                if (anyOk && (lastSuccess == null || collectedAt.isAfter(lastSuccess))) {
                    lastSuccess = collectedAt;
                }
                configs.updateDbCollectionState(db.id(), state, lastSuccess, lastError, db.version(), receivedAt);
                continue;
            }
            if (anyOk) {
                state = "ONLINE";
                if (lastSuccess == null || collectedAt.isAfter(lastSuccess)) {
                    lastSuccess = collectedAt;
                }
                lastError = null;
            } else if (anyError) {
                state = "ERROR";
                lastError = truncate(firstError, 1900);
            }
            configs.updateDbCollectionState(db.id(), state, lastSuccess, lastError, version, receivedAt);
        }
    }

    private void recordRejected(AgentNode agent, String batchId, LocalDateTime collectedAt, LocalDateTime receivedAt,
                                ReportRequest req, String status, String errorCode, String errorText,
                                Long ingestDelayMs) {
        int count = req.samples() == null ? 0 : req.samples().size();
        IngestBatch b = new IngestBatch(agents.nextId(), agent.agentId(), batchId, collectedAt, receivedAt, status,
            req.configVersion(), count, 0, 0, 0, null, truncate(errorCode + ": " + errorText, 1900), null,
            0, ingestDelayMs, "REJECTED", 0);
        try {
            ingest.insertBatch(b);
        } catch (DuplicateKeyException e) {
            log.info("Rejected batch already recorded: agent={} batchId={}", agent.agentId(), batchId);
        }
    }

    /**
     * 重复 batchId 的幂等回执：已接收批次返回原 sampleCount 等并 duplicate=true（不重复写样本/不重复评估告警）；
     * 原批次被拒时返回与原拒绝一致的错误码（含 W4.1 REJECTED_TOO_OLD → TIME_TOO_OLD）。
     */
    private Map<String, Object> duplicateOrOriginal(AgentNode agent, IngestBatch prior, LocalDateTime now) {
        ingest.incrementDuplicate(agent.agentId(), prior.batchId(), now);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("batchId", prior.batchId());
        resp.put("duplicate", true);
        resp.put("configVersion", configs.configVersion());
        resp.put("serverTime", times.iso(now));
        if ("ACCEPTED".equals(prior.status())) {
            resp.put("status", "DUPLICATE");
            resp.put("sampleCount", prior.sampleCount());
            resp.put("errorCount", prior.errorCount());
            resp.put("noDataCount", prior.noDataCount());
            resp.put("late", prior.lateFlag() == 1);
            resp.put("lateFlag", prior.lateFlag());
            resp.put("ingestDelayMs", prior.ingestDelayMs());
            resp.put("ingestMode", prior.ingestMode());
            resp.put("alertSkipped", prior.alertSkipped() == 1);
            log.info("Duplicate batch ignored: agent={} batchId={} duplicateCount={}", agent.agentId(),
                prior.batchId(), prior.duplicateCount() + 1);
            return resp;
        }
        String msg = prior.errorText() == null ? "原批次已被拒绝" : prior.errorText();
        if ("REJECTED_TIME".equals(prior.status())) {
            throw ApiException.badRequest("TIME_OUT_OF_WINDOW", msg);
        }
        if ("REJECTED_TOO_OLD".equals(prior.status())) {
            throw ApiException.badRequest("TIME_TOO_OLD", msg);
        }
        throw ApiException.badRequest("INVALID_BATCH", msg);
    }

    // ------------------------------------------------------------------ probes (claim / result)

    public Map<String, Object> claimProbes(AgentNode agent) {
        LocalDateTime now = times.now();
        List<ProbeTask> pending = probes.findPendingForAgent(agent.agentId(), now);
        String agentKey = crypto.decryptPurpose(CryptoService.PURPOSE_AGENT_KEY, agent.agentKeyEnc());
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProbeTask p : pending) {
            if (!probes.claim(p.probeId(), now)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("probeId", p.probeId());
            m.put("dbInstanceId", p.dbInstanceId());
            m.put("host", p.host());
            m.put("port", p.port());
            m.put("username", p.username());
            m.put("passwordAlg", CryptoService.AGENT_PASSWORD_ALG);
            m.put("passwordCipher", crypto.encryptForAgent(agent.agentId(), agentKey,
                crypto.decryptPurpose(CryptoService.PURPOSE_PROBE_TASK, p.passwordEnc())));
            m.put("instanceName", p.instanceName());
            m.put("connectParams", p.connectParams());
            m.put("timeoutMs", p.timeoutMs());
            m.put("expiresAt", times.iso(p.expiresAt()));
            out.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("probes", out);
        return resp;
    }

    public Map<String, Object> probeResult(AgentNode agent, ProbeResultRequest req) {
        if (req == null || isBlank(req.probeId()) || req.success() == null) {
            throw ApiException.badRequest("probeId 与 success 必填");
        }
        ProbeTask p = probes.find(req.probeId().trim());
        if (p == null || !p.agentId().equals(agent.agentId())) {
            throw ApiException.notFound("探针不存在或不属于本 Agent");
        }
        if (p.finishedAt() != null) {
            boolean same = p.resultOk() != null && p.resultOk().equals(req.success());
            if (same) {
                return probeDoneResponse(p.probeId());
            }
            throw ApiException.conflict("PROBE_ALREADY_DONE", "探针已完成且结果不一致");
        }
        String message = truncate(trim(req.message()), 500);
        long latency = req.latencyMs() == null ? 0L : Math.max(0L, req.latencyMs());
        String finalStatus = "TIMEOUT".equals(p.status()) ? "TIMEOUT" : (req.success() ? "SUCCESS" : "FAILED");
        probes.complete(p.probeId(), finalStatus, req.success(), message == null ? "" : message, latency,
            p.finishedAt() != null ? p.finishedAt() : times.now());
        log.info("Probe result: probeId={} agentId={} success={} latencyMs={} finalStatus={}", p.probeId(),
            agent.agentId(), req.success(), latency, finalStatus);
        return probeDoneResponse(p.probeId());
    }

    private Map<String, Object> probeDoneResponse(String probeId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("probeId", probeId);
        resp.put("status", "DONE");
        resp.put("serverTime", times.isoNow());
        return resp;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String trimOrNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String trimToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static long orZero(Long v) {
        return v == null ? 0L : v;
    }

    private static String joinIpList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<String> cleaned = new ArrayList<>();
        for (String v : values) {
            if (!isBlank(v)) {
                cleaned.add(v.trim());
            }
        }
        return cleaned.isEmpty() ? null : String.join(",", cleaned);
    }

    private static String joinCapabilities(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<String> cleaned = new ArrayList<>();
        for (String v : values) {
            if (!isBlank(v)) {
                cleaned.add(v.trim());
            }
        }
        return cleaned.isEmpty() ? null : String.join(",", cleaned);
    }

    private static String firstIp(List<String> values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (!isBlank(v)) {
                return v.trim();
            }
        }
        return null;
    }
}
