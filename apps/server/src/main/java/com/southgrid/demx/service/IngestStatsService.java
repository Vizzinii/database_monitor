package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.store.AgentSpoolStatusStore;
import com.southgrid.demx.store.AgentSpoolStatusStore.AgentSpoolStatus;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.IngestStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * W4.1 只读隔离统计（GET /api/ingest/stats）：未来拒绝 / 超期拒绝 / 迟到接收 / 重复 / 告警跳过计数、
 * 最近迟到批次与 Agent 本地 spool 诊断（来自心跳上送的 AGENT_SPOOL_STATUS）。
 *
 * <p>权限沿用现有模式：需 host.view / system.config / audit.view 之一（否则 PermissionService 抛 403 并写拒绝审计，
 * 未登录由 AuthFilter 401）；非超级管理员按 PermissionService.visibleAgentIds() 过滤，不能看其他主机的 Agent。</p>
 */
@Service
public class IngestStatsService {
    private final IngestStore ingest;
    private final AgentStore agents;
    private final AgentSpoolStatusStore spoolStatuses;
    private final PermissionService permissions;
    private final TimeService times;
    private final DemxProperties props;

    public IngestStatsService(IngestStore ingest, AgentStore agents, AgentSpoolStatusStore spoolStatuses,
                              PermissionService permissions, TimeService times, DemxProperties props) {
        this.ingest = ingest;
        this.agents = agents;
        this.spoolStatuses = spoolStatuses;
        this.permissions = permissions;
        this.times = times;
        this.props = props;
    }

    public Map<String, Object> stats(String agentFilter) {
        if (!permissions.has(PermissionCatalog.HOST_VIEW)
            && !permissions.has(PermissionCatalog.SYSTEM_CONFIG)
            && !permissions.has(PermissionCatalog.AUDIT_VIEW)) {
            permissions.require(PermissionCatalog.HOST_VIEW); // 403 + 拒绝审计
        }
        String filter = agentFilter == null || agentFilter.isBlank() ? null : agentFilter.trim();
        Set<String> visible = permissions.visibleAgentIds();
        if (filter != null && visible != null && !visible.contains(filter)) {
            // 走 PermissionService 的 403 + 拒绝审计路径（若可定位到主机）；否则直接 403。
            var targetHost = agents.findHostByAgentId(filter);
            if (targetHost != null) {
                permissions.require(PermissionCatalog.HOST_VIEW, "HOST", targetHost.id());
            }
            throw ApiException.forbidden("FORBIDDEN", "Agent 不在当前用户可见范围内");
        }
        Set<String> scope = visible;
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> summary = ingest.statsSummary(scope, filter);
        out.putAll(summary);
        out.put("latestAcceptedDelayMs", ingest.latestAcceptedDelayMs(scope, filter));
        out.put("generatedAt", times.isoNow());
        out.put("agentFilter", filter);

        Map<String, Object> window = new LinkedHashMap<>();
        window.put("maxClockSkewSec", props.getAgent().getMaxClockSkewSec());
        window.put("maxReplayAgeSec", props.getAgent().getMaxReplayAgeSec());
        window.put("lateAlertHorizonSec", props.getAgent().getLateAlertHorizonSec());
        out.put("window", window);

        List<Map<String, Object>> recentLate = new ArrayList<>();
        for (IngestBatch b : ingest.lateBatches(scope, filter, 20)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("batchId", b.batchId());
            m.put("agentId", b.agentId());
            m.put("collectedAt", times.iso(b.collectedAt()));
            m.put("receivedAt", times.iso(b.receivedAt()));
            m.put("ingestDelayMs", b.ingestDelayMs());
            m.put("ingestMode", b.ingestMode());
            m.put("sampleCount", b.sampleCount());
            m.put("alertSkipped", b.alertSkipped() == 1);
            recentLate.add(m);
        }
        out.put("recentLate", recentLate);

        Map<String, AgentSpoolStatus> byAgent = new LinkedHashMap<>();
        for (AgentSpoolStatus s : spoolStatuses.listAll()) {
            byAgent.put(s.agentId(), s);
        }
        List<Map<String, Object>> agentRows = new ArrayList<>();
        for (AgentNode a : agents.listAgents()) {
            if (visible != null && !visible.contains(a.agentId())) {
                continue;
            }
            if (filter != null && !filter.equals(a.agentId())) {
                continue;
            }
            AgentSpoolStatus s = byAgent.get(a.agentId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", a.agentId());
            m.put("hostname", a.hostname());
            m.put("status", a.status());
            m.put("lastHeartbeatAt", times.iso(a.lastHeartbeatAt()));
            m.put("spoolReported", s != null);
            m.put("spooled", s == null ? 0 : s.spooled());
            m.put("dropped", s == null ? 0L : s.dropped());
            m.put("quarantined", s == null ? 0L : s.quarantined());
            m.put("corrupt", s == null ? 0L : s.corrupt());
            m.put("spoolBytes", s == null ? 0L : s.spoolBytes());
            m.put("lastError", s == null ? null : s.lastError());
            m.put("spoolUpdatedAt", s == null ? null : times.iso(s.updatedAt()));
            agentRows.add(m);
        }
        out.put("agents", agentRows);
        return out;
    }
}
