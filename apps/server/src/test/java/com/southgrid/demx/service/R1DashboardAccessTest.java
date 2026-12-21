package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.IdentityStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * R1.4 / P0-4、P1-19：首页与大盘按域权限取数（不再 403）、无权限域不返回假 0，
 * topAlerts 走 AlertEngine 可见性判断且 permissions==null 不 NPE、不泄露 DB 维度。
 */
class R1DashboardAccessTest {
    private DemxProperties props;
    private IdentityStore identityStore;
    private AuditService audit;
    private PermissionService permissions;
    private PlatformService platform;
    private ProcessService processes;
    private AlertEngine alerts;
    private AlertStore alertStore;
    private TimeService times;
    private final LocalDateTime t0 = LocalDateTime.of(2026, 12, 21, 10, 0);

    @BeforeEach
    void setUp() {
        props = new DemxProperties();
        props.getAuth().setEnabled(true);
        identityStore = mock(IdentityStore.class);
        audit = mock(AuditService.class);
        permissions = new PermissionService(props, identityStore, audit);
        platform = mock(PlatformService.class);
        processes = mock(ProcessService.class);
        alerts = mock(AlertEngine.class);
        alertStore = mock(AlertStore.class);
        times = new TimeService(props);
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    private void login(String... perms) {
        PermissionService.CurrentUser user = new PermissionService.CurrentUser(9L, "u", "用户", "ACTIVE", false, false,
            Set.of(perms), List.of("CUSTOM"), true);
        AuthContext.set(new AuthContext.Session(user, 5L, "csrf"));
    }

    private static Map<String, Object> host(long id, String name, String status) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("id", id);
        h.put("name", name);
        h.put("status", status);
        h.put("activeAlerts", 0);
        return h;
    }

    private static Map<String, Object> db(long id, String name, String status, boolean enabled) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", id);
        d.put("name", name);
        d.put("status", status);
        d.put("enabled", enabled);
        d.put("activeAlerts", 0);
        return d;
    }

    private static AlertEvent event(long id, String type, long resourceId, String severity) {
        return new AlertEvent(id, 500L, type, resourceId, "ACTIVE", LocalDateTime.of(2026, 12, 21, 9, 0),
            null, 90.0, 90.0, 3, LocalDateTime.of(2026, 12, 21, 9, 30), "msg",
            LocalDateTime.of(2026, 12, 21, 9, 0), LocalDateTime.of(2026, 12, 21, 9, 30),
            "规则", type, "m", ">", 80.0, severity, 0, 3);
    }

    // ------------------------------------------------------------------ DashboardService

    @Test
    void dbOnlyRoleGetsDashboardWithoutHostQueryOrDomain403() {
        login("db.view");
        when(alerts.canViewAlerts()).thenReturn(false);
        List<Map<String, Object>> dbs = List.of(db(1L, "EXAMDB", "ONLINE", true), db(2L, "ARCH", "ONLINE", false),
            db(3L, "BAD", "ERROR", true));
        when(platform.listDbInstances(null)).thenReturn(dbs);
        DashboardService svc = new DashboardService(platform, alerts, times, mock(AgentStore.class), permissions);

        Map<String, Object> out = svc.dashboard();
        assertEquals(false, out.get("canViewHosts"));
        assertEquals(true, out.get("canViewDatabases"));
        assertEquals(false, out.get("canViewAlerts"));
        verify(platform, never()).listHosts();
        verify(platform).listDbInstances(isNull());
        verify(alerts, never()).activeSummary();
        verify(alerts, never()).listEvents(any(), any(), any(), any(), any());
        @SuppressWarnings("unchecked")
        Map<String, Object> hostCard = (Map<String, Object>) out.get("hosts");
        assertEquals(0, hostCard.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dbCard = (Map<String, Object>) out.get("databases");
        assertEquals(3, dbCard.get("total"));
        assertEquals(1, dbCard.get("normal"));
        assertEquals(1, dbCard.get("stopped"));
        assertEquals(1, dbCard.get("disabled"));
    }

    @Test
    void hostOnlyRoleCountsOfflineSeparatelyAndDoesNotQueryDatabases() {
        login("host.view");
        when(alerts.canViewAlerts()).thenReturn(false);
        List<Map<String, Object>> hosts = List.of(host(1L, "h1", "ONLINE"), host(2L, "h2", "OFFLINE"),
            host(3L, "h3", "ERROR"));
        when(platform.listHosts()).thenReturn(hosts);
        DashboardService svc = new DashboardService(platform, alerts, times, mock(AgentStore.class), permissions);

        Map<String, Object> out = svc.dashboard();
        assertEquals(true, out.get("canViewHosts"));
        assertEquals(false, out.get("canViewDatabases"));
        verify(platform, never()).listDbInstances(any());
        @SuppressWarnings("unchecked")
        Map<String, Object> hc = (Map<String, Object>) out.get("hosts");
        assertEquals(3, hc.get("total"));
        assertEquals(1, hc.get("normal"));
        assertEquals(1, hc.get("offline"));
        assertEquals(1, hc.get("unknown"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dc = (Map<String, Object>) out.get("databases");
        assertEquals(0, dc.get("total"));
    }

    @Test
    void auditOnlyRoleGetsEmptyFlagsInsteadOfFakeZeroCountsOr403() {
        login("audit.view");
        when(alerts.canViewAlerts()).thenReturn(false);
        DashboardService svc = new DashboardService(platform, alerts, times, mock(AgentStore.class), permissions);

        Map<String, Object> out = svc.dashboard();
        assertEquals(false, out.get("canViewHosts"));
        assertEquals(false, out.get("canViewDatabases"));
        assertEquals(false, out.get("canViewAlerts"));
        verify(platform, never()).listHosts();
        verify(platform, never()).listDbInstances(any());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) out.get("recentAlerts");
        assertTrue(recent.isEmpty());
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) out.get("alerts");
        assertEquals(0, summary.get("activeTotal"));
    }

    // ------------------------------------------------------------------ OverviewService.topAlerts

    @Test
    void topAlertsWorksWithNullPermissionsAndUsesCanViewEvent() {
        when(alerts.canViewAlerts()).thenReturn(true);
        AlertEvent visible = event(1L, "HOST", 10L, "CRITICAL");
        AlertEvent hidden = event(2L, "DB", 20L, "WARN");
        when(alerts.canViewEvent(visible)).thenReturn(true);
        when(alerts.canViewEvent(hidden)).thenReturn(false);
        when(alertStore.listActiveEvents()).thenReturn(List.of(visible, hidden));
        when(alerts.resourceLabel(eq("HOST"), eq(10L), eq(false))).thenReturn("host-a");
        OverviewService svc = new OverviewService(platform, processes, alerts, alertStore, null, times);

        List<Map<String, Object>> top = svc.topAlerts(10);
        assertEquals(1, top.size(), "permissions==null 时不得 NPE；应按 canViewEvent 过滤");
        assertEquals(10L, ((Number) top.get(0).get("resourceId")).longValue());
        assertEquals("host-a", top.get(0).get("resourceName"));
    }

    @Test
    void topAlertsSkipsEventsOutsideCanViewEventIncludingDeletedResources() {
        login("alert.view", "host.view", "db.view");
        when(alerts.canViewAlerts()).thenReturn(true);
        AlertEvent orphan = event(1L, "DB", 999L, "WARN");
        AlertEvent visible = event(2L, "DB", 20L, "WARN");
        when(alerts.canViewEvent(orphan)).thenReturn(false);
        when(alerts.canViewEvent(visible)).thenReturn(true);
        when(alertStore.listActiveEvents()).thenReturn(List.of(orphan, visible));
        when(alerts.resourceLabel(eq("DB"), eq(20L), eq(false))).thenReturn("db-20");
        OverviewService svc = new OverviewService(platform, processes, alerts, alertStore, permissions, times);

        List<Map<String, Object>> top = svc.topAlerts(10);
        assertEquals(1, top.size());
        assertEquals(20L, ((Number) top.get(0).get("resourceId")).longValue());
        verify(alerts).canViewEvent(orphan);
    }

    @Test
    void topAlertsReturnsEmptyWithoutAlertView() {
        login("host.view");
        when(alerts.canViewAlerts()).thenReturn(false);
        OverviewService svc = new OverviewService(platform, processes, alerts, alertStore, permissions, times);
        assertTrue(svc.topAlerts(10).isEmpty());
        verify(alertStore, never()).listActiveEvents();
    }

    @Test
    void overviewWithDbViewMissingStillReturnsStableFields() {
        login("host.view", "alert.view");
        when(alerts.canViewAlerts()).thenReturn(true);
        when(platform.listHosts()).thenReturn(new ArrayList<>(List.of(host(1L, "h1", "ONLINE"))));
        when(processes.list(null)).thenReturn(new ArrayList<>());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("activeTotal", 0);
        summary.put("bySeverity", new LinkedHashMap<>());
        summary.put("hostActive", 0);
        summary.put("dbActive", 0);
        summary.put("processActive", 0);
        when(alerts.activeSummary()).thenReturn(summary);
        OverviewService svc = new OverviewService(platform, processes, alerts, alertStore, permissions, times);

        Map<String, Object> out = svc.overview();
        assertEquals(false, out.get("canViewDatabases"));
        assertEquals(true, out.get("canViewHosts"));
        assertEquals(true, out.get("canViewAlerts"));
        assertTrue(out.containsKey("hosts"));
        assertTrue(out.containsKey("databases"));
        assertTrue(out.containsKey("processes"));
        assertTrue(out.containsKey("alerts"));
        assertTrue(out.containsKey("activeAlertTotal"));
        verify(platform, never()).listDbInstances(any());
    }
}
