package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.MetricSample;
import com.southgrid.demx.model.W2Models.ProcessDef;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProbeStore;
import com.southgrid.demx.store.ProcessStore;
import com.southgrid.demx.config.CryptoService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * R2.2：离线补传排序单测。先实时后补传旧样本时 latestMetrics 仍取采集时间最新的值，
 * ProcessService 的进程状态不因回填的旧样本翻成 UNKNOWN/NOT_RUNNING。
 */
class LatestMetricsReplayTest {
    private static final long HOST_ID = 1020L;
    private static final long PROCESS_ID = 55L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 22, 10, 30, 0);

    /** 内存 IngestStore：实现 R2.2 的 listLatestSamples 排序契约（COLLECTED_AT DESC, ID DESC）。 */
    static class MemIngestStore extends IngestStore {
        final List<MetricSample> samples = new ArrayList<>();

        MemIngestStore() {
            super(new JdbcTemplate());
        }

        void add(String type, long rid, String metric, LocalDateTime collectedAt, long id, Double value,
                 String text, String status) {
            samples.add(new MetricSample(id, "agent-1", "b-" + id, 1L, type, rid,
                type.equals("PROCESS") ? "process.stat" : "host.stat", metric, value, text, "%", status,
                null, collectedAt, collectedAt.plusSeconds(1), 0));
        }

        // 旧代码没有 listLatestSamples：不写 @Override 以便在旧代码上也能编译并验证行为失败。
        public List<MetricSample> listLatestSamples(String resourceType, long resourceId, int limit) {
            return samples.stream()
                .filter(s -> s.resourceType().equals(resourceType) && s.resourceId() == resourceId)
                .sorted(Comparator.comparing(MetricSample::collectedAt).reversed()
                    .thenComparing(Comparator.comparingLong(MetricSample::id).reversed()))
                .limit(limit).toList();
        }

        /** 旧实现 listSamples 的 ID DESC 序（红测：旧 PlatformService.latestMetrics 会取到后写入的旧样本）。 */
        @Override
        public List<MetricSample> listSamples(String resourceType, Long resourceId, String metric, String family,
                                             String status, String batchId, LocalDateTime since, Integer limit) {
            int n = limit == null ? 100 : Math.max(1, Math.min(limit, 1000));
            return samples.stream()
                .filter(s -> s.resourceType().equals(resourceType) && s.resourceId() == resourceId)
                .sorted(Comparator.comparingLong(MetricSample::id).reversed())
                .limit(n).toList();
        }
    }

    private TimeService fixedTime() {
        return new TimeService(new DemxProperties()) {
            @Override public LocalDateTime now() { return NOW; }
        };
    }

    private PlatformService platform(MemIngestStore ingest) {
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(org.mockito.ArgumentMatchers.any())).thenReturn(new SimpleTransactionStatus());
        return new PlatformService(mock(AgentStore.class), mock(ConfigStore.class), ingest, mock(ProbeStore.class),
            mock(CryptoService.class), fixedTime(), mock(AlertEngine.class), txm);
    }

    @Test
    void backfilledOldSampleDoesNotBecomeLatestValue() {
        MemIngestStore ingest = new MemIngestStore();
        LocalDateTime fresh = NOW.minusSeconds(60);
        LocalDateTime old = NOW.minusSeconds(3600);
        ingest.add("HOST", HOST_ID, "host.cpu.usage_percent", fresh, 100L, 42.0, null, "OK");
        // 补传：采集时间是 1 小时前，但写入 ID 更大（后到）
        ingest.add("HOST", HOST_ID, "host.cpu.usage_percent", old, 200L, 99.0, null, "OK");

        Map<String, Object> latest = platform(ingest).latestMetrics("HOST", HOST_ID, 1000);
        @SuppressWarnings("unchecked")
        Map<String, Object> cpu = (Map<String, Object>) latest.get("host.cpu.usage_percent");
        assertNotNull(cpu);
        assertEquals(42.0, cpu.get("value"), "最新值必须是采集时间较新的实时样本");
        assertEquals(100L, ((Number) cpu.get("sampleId")).longValue(), "不能取到后写入的旧样本");
        assertTrue(String.valueOf(cpu.get("collectedAt")).startsWith("2026-12-22T10:29"),
            "collectedAt=" + cpu.get("collectedAt"));
    }

    @Test
    void processStateStaysRunningAfterOldReplaySampleIsStoredLater() {
        MemIngestStore ingest = new MemIngestStore();
        LocalDateTime fresh = NOW.minusSeconds(30);
        LocalDateTime old = NOW.minusSeconds(1800);
        ingest.add("PROCESS", PROCESS_ID, "process.exists", fresh, 300L, 1.0, null, "OK");
        ingest.add("PROCESS", PROCESS_ID, "process.cpu.usage_percent", fresh, 301L, 5.0, null, "OK");
        // 补传：旧样本说进程不存在，但采集时间更早、ID 更大
        ingest.add("PROCESS", PROCESS_ID, "process.exists", old, 400L, 0.0, null, "OK");

        PlatformService platform = platform(ingest);
        AgentStore agents = mock(AgentStore.class);
        Host host = new Host(HOST_ID, "agent-1", "host-a", "Linux", "10", "x86_64", 4, 1024L, 2048L,
            "ONLINE", "10.0.0.1", null, null, NOW.minusSeconds(5), NOW.minusSeconds(5), NOW, NOW, NOW);
        when(agents.findHostById(anyLong())).thenReturn(host);
        ProcessStore processStore = mock(ProcessStore.class);
        ProcessDef def = new ProcessDef(PROCESS_ID, HOST_ID, "dmserver", "NAME", "dmserver", null, null, true,
            30, null, NOW, NOW);
        when(processStore.find(PROCESS_ID)).thenReturn(def);
        ConfigStore configs = mock(ConfigStore.class);
        when(configs.systemConfigInt(org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyInt())).thenAnswer(inv -> inv.getArgument(1));
        PermissionService perms = mock(PermissionService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        when(alerts.countActive("PROCESS", PROCESS_ID)).thenReturn(0);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(org.mockito.ArgumentMatchers.any())).thenReturn(new SimpleTransactionStatus());
        ProcessService processes = new ProcessService(processStore, agents, platform, alerts, perms,
            mock(AuditService.class), fixedTime(), configs, txm);

        Map<String, Object> view = processes.get(PROCESS_ID);
        assertEquals("RUNNING", view.get("status"), "最新 process.exists 仍为 1，不能因补传旧样本翻 UNKNOWN/NOT_RUNNING");
        assertEquals(false, view.get("stale"));
        @SuppressWarnings("unchecked")
        Map<String, Object> latest = (Map<String, Object>) view.get("latest");
        @SuppressWarnings("unchecked")
        Map<String, Object> exists = (Map<String, Object>) latest.get("process.exists");
        assertEquals(1.0, ((Number) exists.get("value")).doubleValue());
        assertEquals(300L, ((Number) exists.get("sampleId")).longValue());
    }
}
