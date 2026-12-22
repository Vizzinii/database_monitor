package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W2Models.DeepSnapshotBatch;
import com.southgrid.demx.model.W2Models.DeepSnapshotRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.AuditStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.DeepSnapshotStore;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.NotifyStore;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * R3 基线红测：只用基线 13594b2 已存在的公开 API 断言 R3 的安全/正确性要求，
 * 因此在旧代码上能编译但会失败（行为断言，不是新方法缺失的编译错误）。
 */
class R3BaselineRedTest {
    private final TimeService times = new TimeService(new DemxProperties());
    private final ObjectMapper json = new ObjectMapper();

    private static List<String> updateSql(JdbcTemplate jdbc) {
        return org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("update"))
            .map(i -> (String) i.getArgument(0)).toList();
    }

    @Test
    void notifyStoreWritesMustBeGuardedBySendingStatus() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        NotifyStore store = new NotifyStore(jdbc);
        LocalDateTime now = times.now();
        store.markSent(1L, now, 5L);
        store.markRetry(1L, "PENDING", now, "e");
        store.resetForRetry(1L, now);
        List<String> sqls = updateSql(jdbc);
        assertTrue(sqls.get(0).contains("STATUS='SENDING'"), "markSent 必须限定 SENDING");
        assertTrue(sqls.get(1).contains("STATUS='SENDING'"), "markRetry 必须限定 SENDING");
        assertTrue(sqls.get(2).contains("STATUS='FAILED'"), "resetForRetry 只允许 FAILED");
    }

    @Test
    void findDuePlanIdsMustApplyLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        InspectStore store = new InspectStore(jdbc);
        when(jdbc.queryForList(anyString(), eq(Long.class), any(), any())).thenReturn(List.of());
        store.findDuePlanIds(LocalDateTime.of(2026, 12, 22, 13, 0), 20);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture(), eq(Long.class), any(), any());
        assertTrue(sql.getValue().contains("ROWNUM"), "findDuePlanIds 必须把 limit 下推到 SQL");
    }

    @Test
    void ssrfGuardMustBlockNewlyListedReservedRanges() {
        for (String h : List.of("0.1.2.3", "198.18.0.1", "240.0.0.1", "::127.0.0.1",
            "::ffff:0:127.0.0.1", "64:ff9b::127.0.0.1")) {
            assertThrows(IllegalArgumentException.class, () -> NotificationSender.assertHostAllowed(h, false),
                "SSRF 应拒绝保留网段: " + h);
        }
    }

    @Test
    void deepSnapshotBatchOver16MbMustBeRejected() {
        DeepSnapshotStore store = mock(DeepSnapshotStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        AgentStore agents = mock(AgentStore.class);
        AgentNode agent = mock(AgentNode.class);
        Host host = mock(Host.class);
        DbInstance db = mock(DbInstance.class);
        when(agent.agentId()).thenReturn("a1");
        when(host.id()).thenReturn(10L);
        when(db.id()).thenReturn(20L);
        when(agents.findHostByAgentId("a1")).thenReturn(host);
        when(configs.listDbsByHost(10L)).thenReturn(List.of(db));
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        DeepSnapshotService svc = new DeepSnapshotService(store, configs, agents,
            mock(PermissionService.class), json, times, new DemxProperties(), txm);
        String now = OffsetDateTime.now().toString();
        java.util.ArrayList<DeepSnapshotRequest> snaps = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            snaps.add(new DeepSnapshotRequest(20L, "INI", now, "OK", null,
                List.of(Map.of("k", "x".repeat(3_900_000)))));
        }
        assertThrows(ApiException.class, () -> svc.acceptFromAgent(agent, new DeepSnapshotBatch(snaps)),
            "单批总大小 >16MB 必须被拒绝");
    }

    @Test
    void summaryMustUseMetadataOnlyQuery() {
        DeepSnapshotStore store = mock(DeepSnapshotStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        when(configs.findDb(20L)).thenReturn(mock(DbInstance.class));
        DeepSnapshotService svc = new DeepSnapshotService(store, configs, mock(AgentStore.class),
            mock(PermissionService.class), json, times, new DemxProperties(),
            mock(PlatformTransactionManager.class));
        svc.summarize(20L);
        verify(store, never()).latest(anyLong(), anyString());
        verify(store, never()).history(anyLong(), any(), anyInt());
    }

    @Test
    void maskUrlMustNotExposePathToken() throws Exception {
        Method m = NotificationService.class.getDeclaredMethod("maskUrl", String.class);
        m.setAccessible(true);
        Object masked = m.invoke(null, "https://hooks.example.com/hook/secret-token-123?token=abc");
        assertEquals("https://hooks.example.com/hook/***", String.valueOf(masked));
        assertFalse(String.valueOf(masked).contains("secret-token-123"));
    }

    @Test
    void testRecordsMustBeInvisibleToNonSuperAdmin() {
        NotifyStore store = mock(NotifyStore.class);
        PermissionService perm = mock(PermissionService.class);
        when(perm.isSuperAdmin()).thenReturn(false);
        LocalDateTime now = LocalDateTime.now();
        NotifyStore.RecordRow rec = new NotifyStore.RecordRow(1L, null, 1L, "TEST", "FAILED", 1, now, "err",
            now, null, 5L, "test:1", "{}");
        when(store.listRecords(any(), any(), any(), anyInt())).thenReturn(List.of(rec));
        NotificationService svc = new NotificationService(store, mock(CryptoService.class), json,
            mock(NotificationSender.class), times, perm, mock(AuditService.class), mock(AlertEngine.class),
            mock(AlertStore.class), mock(ConfigStore.class));
        assertTrue(svc.listRecords(null, null, null, 100).isEmpty(), "TEST 记录只能超管可见");
    }

    @Test
    void successAuditInsideTransactionMustNotWriteSynchronously() {
        AuditStore store = mock(AuditStore.class);
        AuditService svc = new AuditService(store, json, times, new DemxProperties());
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            svc.success("r3.red", "HOST", 1L, Map.of("k", "v"));
            verify(store, never()).insert(any());
            assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size(),
                "成功审计必须注册 afterCompletion，而不是同步写");
            TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
            assertTrue(TransactionSynchronizationManager.getSynchronizations().size() > 0);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}