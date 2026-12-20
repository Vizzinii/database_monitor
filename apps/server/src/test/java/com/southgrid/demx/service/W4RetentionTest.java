package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.OpsStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** W4.6 保留期清理 / 受限用户批量运行扫描上限 / 保留期配置范围校验。 */
class W4RetentionTest {
    @TempDir
    Path tmp;

    private InspectStore inspectStore;
    private OpsStore ops;
    private SystemConfigProxy config;
    private AuditService audit;
    private TimeService times;
    private DemxProperties props;
    private W3RetentionService svc;
    private BatchService batchService;

    @BeforeEach
    void setUp() {
        inspectStore = mock(InspectStore.class);
        ops = mock(OpsStore.class);
        config = mock(SystemConfigProxy.class);
        audit = mock(AuditService.class);
        props = new DemxProperties();
        props.setDataDir(tmp.toString());
        times = new TimeService(props);
        when(config.getInt(eq("custom_run_retention_days"), anyInt())).thenReturn(30);
        when(config.getInt(eq("inspect_retention_days"), anyInt())).thenReturn(30);
        when(config.getInt(eq("batch_run_retention_days"), anyInt())).thenReturn(30);
        svc = new W3RetentionService(inspectStore, ops, config, audit, times, props);
    }

    @AfterEach
    void tearDown() {
        if (batchService != null) {
            batchService.shutdown();
        }
    }

    private Map<String, Object> report(String filename, String storagePath) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", 5L);
        m.put("reportType", "INSPECT_HTML");
        m.put("ownerType", "INSPECT_RUN");
        m.put("ownerId", 1L);
        m.put("filename", filename);
        m.put("storagePath", storagePath);
        return m;
    }

    @Test
    void purgeDeletesOnlyExpiredRunsTheirReportsAndFilesAndLogsAudit() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 12, 0);
        Path reportsDir = Files.createDirectories(tmp.resolve("reports"));
        Path html = reportsDir.resolve("inspection-1.html");
        Files.writeString(html, "<html>report 1</html>");
        Path foreign = reportsDir.resolve("other.txt");
        Files.writeString(foreign, "not a platform report");
        Path outside = tmp.resolve("inspection-1.html");
        Files.writeString(outside, "outside reports dir — must never be deleted");

        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("id", 1L);
        r1.put("reportFileId", 5L);
        Map<String, Object> r2 = new LinkedHashMap<>();
        r2.put("id", 2L);
        r2.put("reportFileId", 6L);
        Map<String, Object> r3 = new LinkedHashMap<>();
        r3.put("id", 3L);
        r3.put("reportFileId", 7L);
        when(inspectStore.findExpiredRuns(any(), eq(100))).thenReturn(List.of(r1, r2, r3));
        when(inspectStore.findRun(1L)).thenReturn(new LinkedHashMap<>(Map.of("id", 1L, "status", "PASS")));
        when(inspectStore.findRun(2L)).thenReturn(new LinkedHashMap<>(Map.of("id", 2L, "status", "RUNNING")));
        when(inspectStore.findRun(3L)).thenReturn(new LinkedHashMap<>(Map.of("id", 3L, "status", "FAIL")));
        when(inspectStore.reportFilesForOwner("INSPECT_RUN", 1L))
            .thenReturn(List.of(report("inspection-1.html", "reports/inspection-1.html")));
        when(inspectStore.reportFilesForOwner("INSPECT_RUN", 3L))
            .thenReturn(List.of(report("inspection-1.html", "../inspection-1.html")));
        when(inspectStore.deleteReportFilesForOwner("INSPECT_RUN", 1L)).thenReturn(1);
        when(inspectStore.deleteReportFilesForOwner("INSPECT_RUN", 3L)).thenReturn(1);
        when(inspectStore.deleteResultsForRun(1L)).thenReturn(2);
        when(inspectStore.deleteResultsForRun(3L)).thenReturn(0);
        when(inspectStore.deleteExpiredRun(1L)).thenReturn(1);
        when(inspectStore.deleteExpiredRun(3L)).thenReturn(1);
        when(ops.deleteCustomRunsBefore(eq(now.minusDays(30)), eq(500))).thenReturn(4);
        when(ops.deleteExpiredBatchRuns(eq(now.minusDays(30)), eq(200))).thenReturn(6);

        Map<String, Object> result = svc.purge(now);
        assertEquals(4, ((Number) result.get("customRunsDeleted")).intValue());
        assertEquals(2, ((Number) result.get("inspectRunsDeleted")).intValue());
        assertEquals(2, ((Number) result.get("inspectResultsDeleted")).intValue());
        assertEquals(2, ((Number) result.get("reportFilesDeleted")).intValue());
        assertEquals(1, ((Number) result.get("reportPhysicalFilesDeleted")).intValue());
        assertEquals(1, ((Number) result.get("reportPhysicalFilesSkipped")).intValue());
        assertEquals(6, ((Number) result.get("batchRunsDeleted")).intValue());
        assertFalse(Files.exists(html), "过期巡检报告物理文件应删除");
        assertTrue(Files.exists(foreign), "非平台文件不得删除");
        assertTrue(Files.exists(outside), "路径越界的同名文件不得删除");
        // RUNNING 的 run 2 不清理任何东西
        verify(inspectStore, never()).deleteResultsForRun(2L);
        verify(inspectStore, never()).deleteExpiredRun(2L);
        verify(inspectStore, never()).reportFilesForOwner("INSPECT_RUN", 2L);
        verify(audit).record(eq("system"), isNull(), eq("w3.retention.purge"), eq("SUCCESS"), eq("SYSTEM"),
            isNull(), anyMap());
    }

    @Test
    void purgeIsNoOpAndNotAuditedWhenNothingExpired() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 12, 0);
        when(inspectStore.findExpiredRuns(any(), eq(100))).thenReturn(List.of());
        when(ops.deleteCustomRunsBefore(any(), eq(500))).thenReturn(0);
        when(ops.deleteExpiredBatchRuns(any(), eq(200))).thenReturn(0);
        Map<String, Object> result = svc.purge(now);
        assertEquals(0, ((Number) result.get("inspectRunsDeleted")).intValue());
        assertEquals(0, ((Number) result.get("batchRunsDeleted")).intValue());
        verifyNoInteractions(audit);
    }

    @Test
    void purgeLoopIsBoundedToMaxBatchesPerTick() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 12, 0);
        when(inspectStore.findExpiredRuns(any(), eq(100))).thenReturn(List.of());
        when(ops.deleteCustomRunsBefore(any(), eq(500))).thenReturn(500);
        when(ops.deleteExpiredBatchRuns(any(), eq(200))).thenReturn(200);
        Map<String, Object> result = svc.purge(now);
        assertEquals(W3RetentionService.MAX_BATCHES * 500, ((Number) result.get("customRunsDeleted")).intValue());
        assertEquals(W3RetentionService.MAX_BATCHES * 200, ((Number) result.get("batchRunsDeleted")).intValue());
        verify(ops, times(W3RetentionService.MAX_BATCHES)).deleteCustomRunsBefore(any(), eq(500));
        verify(ops, times(W3RetentionService.MAX_BATCHES)).deleteExpiredBatchRuns(any(), eq(200));
    }

    @Test
    void retentionConfigKeysRejectZeroAndOutOfRangeValues() {
        ConfigStore cs = mock(ConfigStore.class);
        DemxProperties p = new DemxProperties();
        p.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        SystemConfigService svc2 = new SystemConfigService(cs, new TimeService(p), p, new CryptoService(p));
        assertEquals(400, assertThrows(ApiException.class, () -> svc2.update("inspect_retention_days",
            new SystemConfigUpdateRequest("0"))).status().value());
        assertEquals(400, assertThrows(ApiException.class, () -> svc2.update("batch_run_retention_days",
            new SystemConfigUpdateRequest("3651"))).status().value());
        assertEquals(400, assertThrows(ApiException.class, () -> svc2.update("inspect_retention_days",
            new SystemConfigUpdateRequest("abc"))).status().value());
        verify(cs, never()).updateSystemConfig(anyString(), anyString(), any());
        svc2.update("inspect_retention_days", new SystemConfigUpdateRequest("1"));
        verify(cs).insertSystemConfig(eq("inspect_retention_days"), eq("1"), eq(false), anyString(), any());
    }

    // ------------------------------------------------------------------ BatchService.listRuns scan cap

    private List<Map<String, Object>> invisibleRunPage() {
        List<Map<String, Object>> page = new ArrayList<>();
        for (int i = 0; i < BatchService.SCOPED_RUN_SCAN_PAGE_SIZE; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", (long) i);
            r.put("taskType", "SSH");
            r.put("status", "SUCCESS");
            page.add(r);
        }
        return page;
    }

    private BatchService newBatchService(OpsStore opsStore, PermissionService perms) {
        batchService = new BatchService(opsStore, mock(AgentStore.class), mock(ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class), perms,
            mock(AuditService.class), mock(SystemConfigProxy.class), new TimeService(new DemxProperties()));
        return batchService;
    }

    @Test
    void listRunsScopedScanStopsAtHardPageCapAndFlagsTruncation() {
        OpsStore opsStore = mock(OpsStore.class);
        PermissionService perms = mock(PermissionService.class);
        when(perms.visibleHostIds()).thenReturn(Set.of(1L));
        when(opsStore.listBatchRuns(isNull(), eq(BatchService.SCOPED_RUN_SCAN_PAGE_SIZE), anyInt()))
            .thenReturn(invisibleRunPage());
        when(opsStore.listBatchItems(anyLong())).thenReturn(List.of(new LinkedHashMap<>(Map.of("resourceId", 999L))));
        BatchService bs = newBatchService(opsStore, perms);
        Map<String, Object> out = bs.listRuns(null, 30);
        assertEquals(0, ((Number) out.get("total")).intValue());
        assertEquals(true, out.get("scanTruncated"));
        verify(opsStore, times(BatchService.MAX_SCOPED_RUN_SCAN_PAGES))
            .listBatchRuns(isNull(), eq(BatchService.SCOPED_RUN_SCAN_PAGE_SIZE), anyInt());
        assertEquals(50, BatchService.MAX_SCOPED_RUN_SCAN_PAGES);
    }

    @Test
    void listRunsUnscopedKeepsSingleQueryPath() {
        OpsStore opsStore = mock(OpsStore.class);
        PermissionService perms = mock(PermissionService.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 100L);
        row.put("taskType", "SSH");
        row.put("status", "SUCCESS");
        when(perms.visibleDbIds()).thenReturn(null);
        when(perms.visibleHostIds()).thenReturn(null);
        when(opsStore.listBatchRuns(isNull(), eq(30))).thenReturn(List.of(row));
        BatchService bs = newBatchService(opsStore, perms);
        Map<String, Object> out = bs.listRuns(null, 30);
        assertEquals(1, ((Number) out.get("total")).intValue());
        assertEquals(false, out.get("scanTruncated"));
        verify(opsStore).listBatchRuns(isNull(), eq(30));
    }
}
