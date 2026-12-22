package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.W2Models.ProcessDef;
import com.southgrid.demx.store.AlertPlatformStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.ProcessStore;
import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

/** W2 审批整改 P0-2/P0-5 的单元测试：处置锁序与 SSE 会话复验。 */
class W2ReviewFixesTest {
    private final TimeService times = new TimeService(new com.southgrid.demx.config.DemxProperties());

    private AlertEvent event(long id, long ruleId, String status) {
        LocalDateTime t = LocalDateTime.of(2026, 12, 19, 12, 0);
        return new AlertEvent(id, ruleId, "HOST", 10L, status, t, null, 91.0, 91.0, 1, t, "msg", t, t,
            "rule", "HOST", "host.cpu.usage_percent", ">", 80.0, "WARN", 0, 1);
    }

    /** P0-2：处置必须先锁 ALERT_RULE 再锁 ALERT_EVENT，与 evaluateOne 的锁顺序一致。 */
    @Test
    void disposeLocksRuleBeforeEventToMatchEvaluateOrder() {
        AlertStore alertStore = mock(AlertStore.class);
        AlertPlatformStore store = mock(AlertPlatformStore.class);
        AlertEngine alerts = mock(AlertEngine.class);
        PermissionService permissions = mock(PermissionService.class);
        AuditService audit = mock(AuditService.class);
        AlertEvent ev = event(1L, 5L, "ACTIVE");
        when(alertStore.findEvent(1L)).thenReturn(ev);
        when(alertStore.lockRule(5L)).thenReturn(new AlertRule(5L, "r", "HOST", "host.cpu.usage_percent", ">", 80.0,
            1, 0, "WARN", true, null, LocalDateTime.now(), LocalDateTime.now()));
        when(store.lockEvent(1L)).thenReturn(ev);
        when(store.markAcknowledged(anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenReturn(1);
        when(alerts.getEvent(1L)).thenReturn(new LinkedHashMap<>(Map.of("id", 1L, "status", "ACKNOWLEDGED")));
        org.springframework.transaction.PlatformTransactionManager txm =
            mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(txm.getTransaction(org.mockito.ArgumentMatchers.any()))
            .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        AlertPlatformService svc = new AlertPlatformService(store, alertStore, alerts, mock(com.southgrid.demx.store.NotifyStore.class),
            mock(NotificationService.class), permissions, audit, times, mock(com.southgrid.demx.store.AgentStore.class),
            mock(com.southgrid.demx.store.ConfigStore.class), mock(com.southgrid.demx.store.ProcessStore.class), txm);
        svc.acknowledge(1L, null);
        InOrder order = Mockito.inOrder(alertStore, store);
        order.verify(alertStore).lockRule(5L);
        order.verify(store).lockEvent(1L);
    }

    /** P0-5：SSE tick 复验会话失效（登出/过期/禁用）后立即移除订阅者。 */
    @Test
    void sseTickDropsSubscriberWhenSessionRevoked() {
        OverviewService overview = mock(OverviewService.class);
        AuthService auth = mock(AuthService.class);
        when(auth.enabled()).thenReturn(true);
        // 订阅后会话被登出：tick 复验返回 null → 立即移除（订阅时的首帧不调用 validateSessionById）
        when(auth.validateSessionById(77L)).thenReturn(null);
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("hosts", Map.of("total", 1));
        snap.put("databases", Map.of("total", 0));
        snap.put("processes", Map.of("total", 0));
        snap.put("alerts", Map.of("activeTotal", 0));
        snap.put("activeAlertTotal", 0);
        snap.put("generatedAt", "t");
        when(overview.overview()).thenReturn(snap);
        EventStreamService svc = new EventStreamService(overview, auth);
        PermissionService.CurrentUser u = PermissionService.syntheticAdmin();
        AuthContext.set(new AuthContext.Session(u, 77L, "csrf"));
        try {
            assertNotNull(svc.subscribe());
            assertEquals(1, svc.subscriberCount());
            svc.tick(); // validateSessionById -> null → 移除
            assertEquals(0, svc.subscriberCount(), "会话失效后 SSE 订阅者必须被移除");
        } finally {
            AuthContext.clear();
        }
    }

    private static AuthService.Authenticated authed() {
        return new AuthService.Authenticated(77L, "hash", "csrf", PermissionService.syntheticAdmin());
    }

    /** P0-5：单会话并发 SSE 连接数上限。 */
    @Test
    void ssePerSessionConnectionLimitIsEnforced() {
        OverviewService overview = mock(OverviewService.class);
        AuthService auth = mock(AuthService.class);
        when(auth.enabled()).thenReturn(true);
        when(auth.validateSessionById(88L)).thenAnswer(inv -> authed88());
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("hosts", Map.of("total", 1));
        snap.put("databases", Map.of("total", 0));
        snap.put("processes", Map.of("total", 0));
        snap.put("alerts", Map.of("activeTotal", 0));
        snap.put("activeAlertTotal", 0);
        snap.put("generatedAt", "t");
        when(overview.overview()).thenReturn(snap);
        EventStreamService svc = new EventStreamService(overview, auth);
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 88L, "csrf"));
        try {
            for (int i = 0; i < EventStreamService.MAX_PER_SESSION_CONNECTIONS; i++) {
                assertNotNull(svc.subscribe());
            }
            ApiException ex = assertThrows(ApiException.class, svc::subscribe);
            assertEquals("SSE_LIMIT", ex.code());
        } finally {
            AuthContext.clear();
        }
    }

    private static AuthService.Authenticated authed88() {
        return new AuthService.Authenticated(88L, "hash", "csrf", PermissionService.syntheticAdmin());
    }

    /** W2 二审尾项：删除受管进程时清理其资源组成员关系与角色资源直授。 */
    @Test
    void deletingProcessRemovesResourceGroupMembersAndRoleGrants() {
        ProcessStore store = mock(ProcessStore.class);
        ResourceGroupService groups = mock(ResourceGroupService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        org.springframework.transaction.PlatformTransactionManager txm =
            mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(txm.getTransaction(org.mockito.ArgumentMatchers.any()))
            .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        LocalDateTime now = LocalDateTime.now();
        ProcessDef p = new ProcessDef(7L, 10L, "p", "NAME", "dmserver", null, null, true, 30, null, now, now);
        when(store.find(7L)).thenReturn(p);
        ProcessService svc = new ProcessService(store, mock(AgentStore.class), mock(PlatformService.class), alerts,
            mock(PermissionService.class), mock(AuditService.class), times, mock(ConfigStore.class), txm);
        svc.setResourceGroups(groups);
        svc.delete(7L);
        Mockito.verify(groups).removeResourceReferencesOnDelete("PROCESS", 7L);
        Mockito.verify(store).delete(7L);
        Mockito.verify(alerts).resolveActiveEventsForDeletedResource(org.mockito.ArgumentMatchers.eq("PROCESS"),
            org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.anyString());
    }

    /** R2.1：deleteByHost 必须两阶段 —— 先对全部 pid 锁规则/清理成员，再统一锁事件/删进程。 */
    @Test
    void deleteByHostLocksAllProcessRulesBeforeResolvingAnyProcessEvent() {
        ProcessStore store = mock(ProcessStore.class);
        AlertEngine alerts = mock(AlertEngine.class);
        AlertPlatformService alertPlatform = mock(AlertPlatformService.class);
        when(store.idsByHost(10L)).thenReturn(List.of(7L, 8L));
        when(store.delete(7L)).thenReturn(1);
        when(store.delete(8L)).thenReturn(1);
        ProcessService svc = new ProcessService(store, mock(AgentStore.class), mock(PlatformService.class), alerts,
            mock(PermissionService.class), mock(AuditService.class), times, mock(ConfigStore.class),
            mock(org.springframework.transaction.PlatformTransactionManager.class));
        svc.setAlertPlatform(alertPlatform);
        assertEquals(2, svc.deleteByHost(10L));
        InOrder o = Mockito.inOrder(alertPlatform, alerts);
        o.verify(alertPlatform).handleResourceDeleted("PROCESS", 7L);
        o.verify(alertPlatform).handleResourceDeleted("PROCESS", 8L);
        o.verify(alerts).resolveActiveEventsForDeletedResource(
            org.mockito.ArgumentMatchers.eq("PROCESS"), org.mockito.ArgumentMatchers.eq(7L),
            org.mockito.ArgumentMatchers.anyString());
        o.verify(alerts).resolveActiveEventsForDeletedResource(
            org.mockito.ArgumentMatchers.eq("PROCESS"), org.mockito.ArgumentMatchers.eq(8L),
            org.mockito.ArgumentMatchers.anyString());
    }

    /** W2 二审尾项：删除主机（deleteByHost 路径）时同样清理该主机下每个 PROCESS 的成员/直授。 */
    @Test
    void deletingHostProcessesRemovesTheirGroupsAndGrants() {
        ProcessStore store = mock(ProcessStore.class);
        ResourceGroupService groups = mock(ResourceGroupService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        when(store.idsByHost(10L)).thenReturn(List.of(7L, 8L));
        when(store.delete(7L)).thenReturn(1);
        when(store.delete(8L)).thenReturn(1);
        ProcessService svc = new ProcessService(store, mock(AgentStore.class), mock(PlatformService.class), alerts,
            mock(PermissionService.class), mock(AuditService.class), times, mock(ConfigStore.class),
            mock(org.springframework.transaction.PlatformTransactionManager.class));
        svc.setResourceGroups(groups);
        assertEquals(2, svc.deleteByHost(10L));
        Mockito.verify(groups).removeResourceReferencesOnDelete("PROCESS", 7L);
        Mockito.verify(groups).removeResourceReferencesOnDelete("PROCESS", 8L);
        Mockito.verify(store).delete(7L);
        Mockito.verify(store).delete(8L);
    }
}
