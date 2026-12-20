package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.MetricSample;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * W4.4 回归：/api/samples 对 resourceType=PROCESS 的可读性必须按 PROCESS 对象授权判定（
 * 此前 canReadResource 只认 HOST/DB → PROCESS 样本永远被过滤，Windows/Linux 进程趋势均不可见）。
 */
class W4ProcessVisibilityTest {
    private final LocalDateTime now = LocalDateTime.now();

    private MetricSample processSample(long id, long resourceId) {
        return new MetricSample(id, "agent-1", "b-" + id, id, "PROCESS", resourceId, "process.stat",
            "process.threads", 42.0, null, "count", "OK", null, now, now);
    }

    private PlatformService service(PermissionService permissions, List<MetricSample> samples) {
        AgentStore agents = mock(AgentStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        IngestStore ingest = mock(IngestStore.class);
        when(ingest.listSamples(eq("PROCESS"), anyLong(), any(), any(), any(), any(), any(), anyInt()))
            .thenReturn(samples);
        PlatformTransactionManager tm = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition d) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus s) { }
            @Override public void rollback(TransactionStatus s) { }
        };
        return new PlatformService(agents, configs, ingest, mock(ProbeStore.class), mock(CryptoService.class),
            new TimeService(new DemxProperties()), mock(AlertEngine.class), tm, permissions, mock(AuditService.class),
            mock(ResourceGroupService.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void processSamplesVisibleWhenCallerCanAccessProcessObject() {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.canAccess(eq("host.view"), eq("PROCESS"), eq(77L))).thenReturn(true);
        PlatformService svc = service(permissions, List.of(processSample(1, 77), processSample(2, 78)));
        Map<String, Object> out = svc.listSamples("PROCESS", 77L, null, null, null, null, null, 50);
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertEquals(1, items.size(), "仅返回已授权的 PROCESS 77 的样本，PROCESS 78 必须被过滤");
        assertEquals("process.threads", items.get(0).get("metric"));
        assertTrue(items.get(0).containsKey("late"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void processSamplesHiddenWhenCallerHasNoProcessAccess() {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.canAccess(eq("host.view"), eq("PROCESS"), anyLong())).thenReturn(false);
        when(permissions.canAccess(eq("host.manage"), eq("PROCESS"), anyLong())).thenReturn(false);
        PlatformService svc = service(permissions, List.of(processSample(1, 77)));
        Map<String, Object> out = svc.listSamples("PROCESS", 77L, null, null, null, null, null, 50);
        assertEquals(0, ((List<?>) out.get("items")).size());
    }
}
