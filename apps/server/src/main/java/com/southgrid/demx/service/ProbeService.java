package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.HostValidator;
import com.southgrid.demx.common.JdbcParams;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.ProbeRequest;
import com.southgrid.demx.model.Models.ProbeTask;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 探针（W0-B 仅“代理测试”）：平台创建一次性连接测试任务，同步等待 Agent 领取并回传；
 * 离线立即返回 AGENT_OFFLINE，等待超时返回 TIMEOUT。探针只承载连接测试，不承载脚本/命令。
 */
@Service
public class ProbeService {
    private static final Logger log = LoggerFactory.getLogger(ProbeService.class);

    private final AgentStore agents;
    private final ConfigStore configs;
    private final ProbeStore probes;
    private final CryptoService crypto;
    private final TimeService times;
    private final DemxProperties props;
    private final PermissionService permissions;
    private final AuditService audit;

    public ProbeService(AgentStore agents, ConfigStore configs, ProbeStore probes, CryptoService crypto,
                        TimeService times, DemxProperties props) {
        this(agents, configs, probes, crypto, times, props, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProbeService(AgentStore agents, ConfigStore configs, ProbeStore probes, CryptoService crypto,
                        TimeService times, DemxProperties props, PermissionService permissions, AuditService audit) {
        this.agents = agents;
        this.configs = configs;
        this.probes = probes;
        this.crypto = crypto;
        this.times = times;
        this.props = props;
        this.permissions = permissions;
        this.audit = audit;
    }

    public Map<String, Object> startProbe(ProbeRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        int waitMs = req.waitMs() == null ? props.getAgent().getProbeWaitMs() : req.waitMs();
        waitMs = Math.max(1000, Math.min(waitMs, 15000));
        int timeoutMs = req.timeoutMs() == null ? props.getAgent().getProbeTimeoutMs() : req.timeoutMs();
        timeoutMs = Math.max(500, Math.min(timeoutMs, 15000));

        String agentId;
        String host;
        int port;
        String username;
        String password;
        String instanceName;
        String connectParams;
        Long dbInstanceId = req.dbInstanceId();
            if (dbInstanceId != null) {
                if (permissions != null) {
                    permissions.require("db.manage", "DB", dbInstanceId);
                }
                DbInstance db = configs.findDb(dbInstanceId);
            if (db == null) {
                throw ApiException.notFound("数据库监控对象不存在: " + dbInstanceId);
            }
            Host h = agents.findHostById(db.hostId());
            if (h == null) {
                throw ApiException.badRequest("数据库监控对象没有对应主机");
            }
            Credential cred = configs.findCredential(dbInstanceId);
            if (cred == null) {
                throw ApiException.badRequest("数据库监控对象没有凭据");
            }
            agentId = h.agentId();
            // 2026-12-18 复审二轮：host/port/connectParams 全部校验通过后才用主密钥解密已存口令
            host = HostValidator.require(db.host(), "host");
            port = db.port();
            if (port < 1 || port > 65535) {
                throw ApiException.badRequest("port 必须在 1-65535 之间");
            }
            username = cred.username();
            instanceName = db.instanceName();
            connectParams = JdbcParams.normalize(db.connectParams());
            password = crypto.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, cred.passwordEnc());
        } else {
            if (req.agentId() == null || req.agentId().isBlank()) {
                throw ApiException.badRequest("需要 dbInstanceId，或 ad-hoc 方式的 agentId/host/port/username/password");
            }
            if (req.host() == null || req.host().isBlank() || req.port() == null
                || req.username() == null || req.username().isBlank()
                || req.password() == null || req.password().isEmpty()) {
                throw ApiException.badRequest("ad-hoc 探针需要 host/port/username/password");
            }
            if (req.port() < 1 || req.port() > 65535) {
                throw ApiException.badRequest("port 必须在 1-65535 之间");
            }
            AgentNode node = agents.findAgentByAgentId(req.agentId().trim());
            if (node == null) {
                throw ApiException.notFound("Agent 不存在: " + req.agentId());
            }
            if (permissions != null) {
                Host ah = agents.findHostByAgentId(node.agentId());
                if (ah == null) {
                    permissions.require("db.manage");
                } else {
                    permissions.require("db.manage", "HOST", ah.id());
                }
            }
            agentId = node.agentId();
            host = HostValidator.require(req.host(), "host");
            port = req.port();
            username = req.username().trim();
            password = req.password();
            instanceName = req.instanceName();
            connectParams = JdbcParams.normalize(req.connectParams());
        }

        LocalDateTime now = times.now();
        AgentNode node = agents.findAgentByAgentId(agentId);
        String probeId = UUID.randomUUID().toString();
        String offlineReason = offlineReason(node, now);

        ProbeTask task = new ProbeTask(probeId, agentId, dbInstanceId, host, port, username,
            crypto.encryptPurpose(CryptoService.PURPOSE_PROBE_TASK, password), instanceName, connectParams, timeoutMs,
            offlineReason == null ? "PENDING" : "AGENT_OFFLINE", now,
            now.plusNanos((waitMs + timeoutMs + 2000L) * 1_000_000L), null,
            offlineReason == null ? null : now, offlineReason == null ? null : false,
            offlineReason, null);
        probes.insert(task);
        if (audit != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("probeId", probeId);
            d.put("agentId", agentId);
            d.put("dbInstanceId", dbInstanceId);
            d.put("host", host);
            d.put("port", port);
            d.put("offline", offlineReason != null);
            audit.success("probe.create", "PROBE", probeId, d);
        }
        if (offlineReason != null) {
            log.info("Probe {} not sent: agentId={} offline ({})", probeId, agentId, offlineReason);
            return probeResponse(probes.find(probeId), waitMs, offlineReason, false);
        }

        long deadline = System.nanoTime() + waitMs * 1_000_000L;
        ProbeTask latest;
        while (true) {
            latest = probes.find(probeId);
            if (latest != null && latest.finishedAt() != null) {
                return probeResponse(latest, waitMs, null, true);
            }
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                break;
            }
            try {
                Thread.sleep(Math.min(100L, remainingMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        latest = probes.find(probeId);
        if (latest != null && latest.finishedAt() != null) {
            return probeResponse(latest, waitMs, null, true);
        }
        String msg = "等待 Agent 回传超时（" + waitMs + "ms），目标不可达或 Agent 未响应";
        // R2.3：TIMEOUT 同时补 FINISHED_AT/RESULT_MESSAGE，避免迟到结果覆写或永远没有结束时间。
        probes.markTimedOut(probeId, times.now(), msg);
        log.info("Probe {} timeout after {}ms: agentId={} host={}:{}", probeId, waitMs, agentId, host, port);
        return probeResponse(probes.find(probeId), waitMs, msg, false);
    }

    private String offlineReason(AgentNode node, LocalDateTime now) {
        if (node == null) {
            return "Agent 不存在";
        }
        int threshold = configs.systemConfigInt("mf_invalid_time", 180);
        if (!"ONLINE".equals(node.status())) {
            return "Agent 状态为 " + node.status() + "，不在线";
        }
        if (node.lastHeartbeatAt() == null) {
            return "Agent 没有心跳记录，视为离线";
        }
        long ageSec = Duration.between(node.lastHeartbeatAt(), now).toSeconds();
        if (ageSec > threshold) {
            return "Agent 最后一次心跳距今 " + ageSec + "s，超过 mf_invalid_time=" + threshold + "s，视为离线";
        }
        return null;
    }

    private Map<String, Object> probeResponse(ProbeTask p, int waitMs, String fallbackMessage, boolean fromAgent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("probeId", p.probeId());
        m.put("agentId", p.agentId());
        m.put("dbInstanceId", p.dbInstanceId());
        m.put("host", p.host());
        m.put("port", p.port());
        m.put("username", p.username());
        m.put("status", p.status());
        m.put("success", Boolean.TRUE.equals(p.resultOk()));
        m.put("message", p.resultMessage() == null ? fallbackMessage : p.resultMessage());
        m.put("latencyMs", p.resultLatencyMs());
        m.put("waitMs", waitMs);
        m.put("finishedAt", times.iso(p.finishedAt()));
        m.put("serverTime", times.isoNow());
        return m;
    }
}
