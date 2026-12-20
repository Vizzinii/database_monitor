package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.store.AgentSpoolStatusStore;
import com.southgrid.demx.store.AgentSpoolStatusStore.AgentSpoolStatus;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.IngestStore;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W4.1 /api/ingest/stats 服务单测：权限复用现有 host.view/system.config/audit.view 模式、对象范围过滤，
 * 计数器/最近迟到/Agent spool 诊断合并正确，不返回 payload 内容。
 */
class W4IngestStatsTest {
    private IngestStore ingest;
    private AgentStore agents;
    private AgentSpoolStatusStore spoolStatuses;
    private PermissionService permissions;
    private TimeService times;
    private DemxProperties props;
    private IngestStatsService service;

    @BeforeEach
    void setUp() {
        ingest = mock(IngestStore.class);
        agents = mock(AgentStore.class);
        spoolStatuses = mock(AgentSpoolStatusStore.class);
        permissions = mock(PermissionService.class);
        props = new DemxProperties();
        times = new TimeService(props);
        service = new IngestStatsService(ingest, agents, spoolStatuses, permissions, times, props);
    }

    private void allow(String... perms) {
        for (String p : perms) {
            when(permissions.has(p)).thenReturn(true);
        }
    }

    private Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", 10L);
        m.put("accepted", 6L);
        m.put("late", 2L);
        m.put("realtime", 4L);
        m.put("rejectedFuture", 1L);
        m.put("rejectedTooOld", 2L);
        m.put("rejectedInvalid", 1L);
        m.put("quarantined", 4L);
        m.put("duplicate", 3L);
        m.put("alertSkipped", 1L);
        m.put("maxDelayMs", 5000L);
        return m;
    }

    @Test
    void withoutAnyStatPermissionRequiresHostViewAndDoesNotQueryData() {
        doThrow(ApiException.forbidden("FORBIDDEN", "denied")).when(permissions).require("host.view");
        ApiException ex = assertThrows(ApiException.class, () -> service.stats(null));
        assertEquals("FORBIDDEN", ex.code());
        verify(permissions).require("host.view");
        verify(ingest, never()).statsSummary(any(), any());
        verify(ingest, never()).lateBatches(any(), any(), anyInt());
    }

    @Test
    void statsMergeCountsRecentLateAndAgentSpoolDiagnostics() {
        allow("host.view");
        when(permissions.visibleAgentIds()).thenReturn(Set.of("agent-1"));
        when(ingest.statsSummary(Set.of("agent-1"), null)).thenReturn(summary());
        when(ingest.latestAcceptedDelayMs(Set.of("agent-1"), null)).thenReturn(4200L);
        LocalDateTime now = times.now();
        IngestBatch late = new IngestBatch(9L, "agent-1", "late-b", now.minusHours(2), now, "ACCEPTED", 7L, 1, 0, 0,
            0, null, null, 12L, 1, 7_200_000L, "LATE", 1);
        when(ingest.lateBatches(Set.of("agent-1"), null, 20)).thenReturn(List.of(late));
        AgentNode a = new AgentNode(1L, "agent-1", "hash", "enc", "mask", "host-a", "Linux", "x", "amd64",
            "127.0.0.1", 2, 1024L, 10000L, "0.4.0", "host,db", "ONLINE", now, now, now, now);
        when(agents.listAgents()).thenReturn(List.of(a));
        when(spoolStatuses.listAll()).thenReturn(List.of(new AgentSpoolStatus("agent-1", 3, 1L, 2L, 0L, 1234L,
            "HTTP 500", now)));

        Map<String, Object> resp = service.stats(null);
        assertEquals(6L, resp.get("accepted"));
        assertEquals(2L, resp.get("late"));
        assertEquals(1L, resp.get("rejectedFuture"));
        assertEquals(2L, resp.get("rejectedTooOld"));
        assertEquals(4L, resp.get("quarantined"));
        assertEquals(3L, resp.get("duplicate"));
        assertEquals(1L, resp.get("alertSkipped"));
        assertEquals(4200L, resp.get("latestAcceptedDelayMs"));
        assertNotNull(resp.get("generatedAt"));
        assertNull(resp.get("agentFilter"));
        @SuppressWarnings("unchecked")
        Map<String, Object> window = (Map<String, Object>) resp.get("window");
        assertEquals(180, window.get("maxClockSkewSec"));
        assertEquals(604800, window.get("maxReplayAgeSec"));
        assertEquals(300, window.get("lateAlertHorizonSec"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recentLate = (List<Map<String, Object>>) resp.get("recentLate");
        assertEquals(1, recentLate.size());
        assertEquals("late-b", recentLate.get(0).get("batchId"));
        assertEquals(7_200_000L, recentLate.get(0).get("ingestDelayMs"));
        assertEquals("LATE", recentLate.get(0).get("ingestMode"));
        assertEquals(true, recentLate.get(0).get("alertSkipped"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> agentRows = (List<Map<String, Object>>) resp.get("agents");
        assertEquals(1, agentRows.size());
        Map<String, Object> row = agentRows.get(0);
        assertEquals("agent-1", row.get("agentId"));
        assertEquals(true, row.get("spoolReported"));
        assertEquals(3, row.get("spooled"));
        assertEquals(1L, row.get("dropped"));
        assertEquals(2L, row.get("quarantined"));
        assertEquals(0L, row.get("corrupt"));
        assertEquals(1234L, row.get("spoolBytes"));
        assertEquals("HTTP 500", row.get("lastError"));
        // 统计响应不包含任何样本内容
        assertFalse(resp.toString().contains("host.cpu.usage_percent"));
        assertFalse(resp.toString().contains("samples"));
    }

    @Test
    void agentFilterOutsideVisibleScopeIsForbidden() {
        allow("host.view");
        when(permissions.visibleAgentIds()).thenReturn(Set.of("agent-1"));
        ApiException ex = assertThrows(ApiException.class, () -> service.stats("agent-2"));
        assertEquals("FORBIDDEN", ex.code());
        verify(ingest, never()).statsSummary(any(), any());
    }

    @Test
    void systemConfigOrAuditViewPermissionAlsoAllowedAndNullScopeIsUnrestricted() {
        when(permissions.has("host.view")).thenReturn(false);
        when(permissions.has("system.config")).thenReturn(false);
        when(permissions.has("audit.view")).thenReturn(true);
        when(permissions.visibleAgentIds()).thenReturn(null);
        when(ingest.statsSummary(isNull(), isNull())).thenReturn(summary());
        when(ingest.latestAcceptedDelayMs(isNull(), isNull())).thenReturn(null);
        when(ingest.lateBatches(isNull(), isNull(), eq(20))).thenReturn(List.of());
        when(spoolStatuses.listAll()).thenReturn(List.of());
        when(agents.listAgents()).thenReturn(List.of());
        Map<String, Object> resp = service.stats(null);
        assertEquals(10L, resp.get("total"));
        assertNull(resp.get("latestAcceptedDelayMs"));
        verify(permissions, never()).require(anyString());
    }

    @Test
    void agentWithoutReportedSpoolGetsZeroDiagnostics() {
        allow("host.view");
        when(permissions.visibleAgentIds()).thenReturn(null);
        when(ingest.statsSummary(isNull(), isNull())).thenReturn(summary());
        when(ingest.latestAcceptedDelayMs(isNull(), isNull())).thenReturn(0L);
        when(ingest.lateBatches(isNull(), isNull(), eq(20))).thenReturn(List.of());
        when(spoolStatuses.listAll()).thenReturn(List.of());
        LocalDateTime now = times.now();
        when(agents.listAgents()).thenReturn(List.of(new AgentNode(2L, "agent-2", "hash", "enc", "mask", "h",
            "Linux", "x", "amd64", null, 1, 1L, 1L, "1", "host", "OFFLINE", now, now, now, now)));
        Map<String, Object> resp = service.stats(null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) resp.get("agents");
        assertEquals(1, rows.size());
        assertEquals(false, rows.get(0).get("spoolReported"));
        assertEquals(0, rows.get(0).get("spooled"));
        assertNull(rows.get(0).get("lastError"));
    }
}
