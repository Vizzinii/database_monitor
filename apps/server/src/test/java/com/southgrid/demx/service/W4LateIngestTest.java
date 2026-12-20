package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.CollectHealth;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.model.Models.MetricSample;
import com.southgrid.demx.model.Models.ReportRequest;
import com.southgrid.demx.model.Models.SampleInput;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * W4.1 服务端时间窗 / 迟到入库单测（纯内存 IngestStore 替身 + Mockito）：
 * 未来仍严格拒绝；过去在补传时限内接收为迟到并置脏汇总；超时限 TIME_TOO_OLD 并记 REJECTED_TOO_OLD；
 * 迟到超过告警时限不评估告警；幂等重复返回原批次结果；健康度/在线状态时间不回退、历史 ERROR 不成为新故障。
 */
class W4LateIngestTest {
    private DemxProperties props;
    private TimeService times;
    private AgentStore agents;
    private ConfigStore configs;
    private MemIngestStore ingest;
    private AlertEngine alerts;
    private RollupService rollup;
    private AgentService service;
    private AgentNode agent;
    private Host host;
    private static final long HOST_ID = 1L;
    private static final long DB_ID = 99L;

    @BeforeEach
    void setUp() {
        props = new DemxProperties();
        props.getAgent().setMaxClockSkewSec(180);
        props.getAgent().setMaxReplayAgeSec(604800);
        props.getAgent().setLateAlertHorizonSec(600);
        times = new TimeService(props);
        agents = mock(AgentStore.class);
        configs = mock(ConfigStore.class);
        ingest = new MemIngestStore();
        ProbeStore probes = mock(ProbeStore.class);
        CryptoService crypto = mock(CryptoService.class);
        alerts = mock(AlertEngine.class);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new AgentService(agents, configs, ingest, probes, crypto, times, props, alerts, txm);
        rollup = mock(RollupService.class);
        service.setRollupService(rollup);
        LocalDateTime now = times.now();
        agent = new AgentNode(1L, "agent-1", "hash", "enc", "mask", "host-a", "Linux", "x", "amd64",
            "127.0.0.1", 2, 1024L, 10000L, "0.4.0", "host,db", "ONLINE", now, now, now, now);
        host = new Host(HOST_ID, "agent-1", "host-a", "Linux", "x", "amd64", 2, 1024L, 10000L, "ONLINE",
            "127.0.0.1", "127.0.0.1", "127.0.0.1", now, now, now, now, now);
        when(agents.findHostByAgentId("agent-1")).thenReturn(host);
        when(configs.listDbsByHost(HOST_ID)).thenReturn(List.of());
        when(configs.configVersion()).thenReturn(7L);
    }

    // ------------------------------------------------------------------ helpers

    private static SampleInput hostSample(Double value, String status, String error) {
        return new SampleInput("host.stat", "HOST", HOST_ID, "host.cpu.usage_percent", value, null, "%", status, error);
    }

    private static SampleInput dbSample(String metric, Double value, String status, String error) {
        return new SampleInput("db.stat", "DB", DB_ID, metric, value, null, "/s", status, error);
    }

    private ReportRequest req(String batchId, OffsetDateTime collectedAt, SampleInput... samples) {
        return new ReportRequest(batchId, collectedAt.toString(), 7L, List.of(samples));
    }

    private OffsetDateTime ago(long seconds) {
        return OffsetDateTime.now(times.zone()).minusSeconds(seconds);
    }

    private static String hkey(String rt, long id, String family) {
        return "agent-1|" + rt + "|" + id + "|" + family;
    }

    // ------------------------------------------------------------------ time window

    @Test
    void futureClockSkewIsStillStrictlyRejected() {
        OffsetDateTime future = ago(-3600);
        ApiException ex = assertThrows(ApiException.class, () -> service.report(agent, req("f-1", future,
            hostSample(50.0, "OK", null))));
        assertEquals("TIME_OUT_OF_WINDOW", ex.code());
        assertEquals(400, ex.status().value());
        assertEquals(0, ingest.samples.size(), "未来批次不得入库样本");
        assertEquals(0, ingest.batches.values().stream().filter(b -> "ACCEPTED".equals(b.status())).count(),
            "未来批次不得作为已接收批次入库");
        IngestBatch rejected = ingest.findBatch("agent-1", "f-1");
        assertNotNull(rejected);
        assertEquals("REJECTED_TIME", rejected.status());
        assertEquals("REJECTED", rejected.ingestMode());
        assertEquals(0, rejected.lateFlag());
        assertEquals(0, rejected.alertSkipped());
        verify(alerts, never()).evaluate(anyList(), any());
        verify(rollup, never()).markDirty(any());
        verify(agents, never()).updateHostReport(anyString(), any());
    }

    @Test
    void slightFutureSkewWithinLimitIsRealtime() {
        Map<String, Object> resp = service.report(agent, req("r-early", ago(-30), hostSample(11.0, "OK", null)));
        assertEquals(false, resp.get("late"));
        assertEquals("REALTIME", resp.get("ingestMode"));
        assertEquals("ACCEPTED", resp.get("status"));
    }

    @Test
    void realtimeBatchIsNotLateAndDoesNotMarkDirty() {
        OffsetDateTime collected = ago(5);
        Map<String, Object> resp = service.report(agent, req("r-1", collected, hostSample(12.5, "OK", null)));
        assertEquals("ACCEPTED", resp.get("status"));
        assertEquals(false, resp.get("late"));
        assertEquals(0, resp.get("lateFlag"));
        assertEquals("REALTIME", resp.get("ingestMode"));
        assertEquals(false, resp.get("alertSkipped"));
        IngestBatch b = ingest.findBatch("agent-1", "r-1");
        assertEquals(0, b.lateFlag());
        assertEquals("REALTIME", b.ingestMode());
        assertEquals(0, b.alertSkipped());
        assertEquals(1, ingest.samples.size());
        assertEquals(0, ingest.samples.get(0).lateFlag());
        verify(alerts, times(1)).evaluate(anyList(), eq(times.toLocal(collected)));
        verify(rollup, never()).markDirty(any());
        verify(agents).updateHostReport(eq("agent-1"), any());
    }

    @Test
    void lateWithinReplayLimitIsAcceptedMarkedDirtyAndAlertSkippedBeyondHorizon() {
        OffsetDateTime collected = ago(3600);
        Map<String, Object> resp = service.report(agent, req("l-1", collected, hostSample(30.0, "OK", null)));
        assertEquals("ACCEPTED", resp.get("status"));
        assertEquals(true, resp.get("late"));
        assertEquals(1, resp.get("lateFlag"));
        assertEquals("LATE", resp.get("ingestMode"));
        assertEquals(true, resp.get("alertSkipped"));
        IngestBatch b = ingest.findBatch("agent-1", "l-1");
        assertEquals(1, b.lateFlag());
        assertEquals("LATE", b.ingestMode());
        assertEquals(1, b.alertSkipped());
        assertTrue(b.ingestDelayMs() >= 3590_000L && b.ingestDelayMs() < 3700_000L, "delay=" + b.ingestDelayMs());
        MetricSample s = ingest.samples.get(0);
        assertEquals(1, s.lateFlag());
        assertEquals(times.toLocal(collected), s.collectedAt(), "迟到样本按原 collectedAt 入库");
        assertEquals(1, ingest.samples.size());
        verify(rollup).markDirty(times.toLocal(collected));
        verify(alerts, never()).evaluate(anyList(), any());
        // 收到时间/主机最后上报时间按平台当前 receivedAt 推进（不回退）
        verify(agents).updateHostReport(eq("agent-1"), any());
    }

    @Test
    void lateWithinAlertHorizonStillEvaluatesAlerts() {
        OffsetDateTime collected = ago(400); // > maxClockSkew 180 且 < lateAlertHorizon 600
        Map<String, Object> resp = service.report(agent, req("l-2", collected, hostSample(31.0, "OK", null)));
        assertEquals(true, resp.get("late"));
        assertEquals("LATE", resp.get("ingestMode"));
        assertEquals(false, resp.get("alertSkipped"));
        assertEquals(0, ingest.findBatch("agent-1", "l-2").alertSkipped());
        verify(alerts, times(1)).evaluate(anyList(), eq(times.toLocal(collected)));
        verify(rollup).markDirty(times.toLocal(collected));
    }

    @Test
    void replayFlagMarksIngestModeReplay() {
        OffsetDateTime collected = ago(3600);
        ReportRequest r = new ReportRequest("l-replay", collected.toString(), 7L,
            List.of(hostSample(33.0, "OK", null)), true, collected.toString());
        service.report(agent, r);
        IngestBatch b = ingest.findBatch("agent-1", "l-replay");
        assertEquals(1, b.lateFlag());
        assertEquals("REPLAY", b.ingestMode());
        assertEquals(1, b.alertSkipped());
    }

    @Test
    void replayFlagOnNonLateBatchIsRecordedAsReplayWithoutLateFlag() {
        OffsetDateTime c = ago(5);
        ReportRequest r = new ReportRequest("r-replay", c.toString(), 7L,
            List.of(hostSample(34.0, "OK", null)), true, c.toString());
        Map<String, Object> resp = service.report(agent, r);
        assertEquals(false, resp.get("late"));
        IngestBatch b = ingest.findBatch("agent-1", "r-replay");
        assertEquals(0, b.lateFlag());
        assertEquals("REPLAY", b.ingestMode());
        assertEquals(false, resp.get("alertSkipped"));
        verify(alerts, times(1)).evaluate(anyList(), eq(times.toLocal(c)));
        verify(rollup, never()).markDirty(any());
    }

    @Test
    void tooOldIsRejectedTimeTooOldAndVisibleAsRejectedTooOld() {
        OffsetDateTime collected = ago(604800L + 3600L);
        ApiException ex = assertThrows(ApiException.class, () -> service.report(agent, req("old-1", collected,
            hostSample(40.0, "OK", null))));
        assertEquals("TIME_TOO_OLD", ex.code());
        assertEquals(400, ex.status().value());
        assertEquals(0, ingest.samples.size());
        IngestBatch b = ingest.findBatch("agent-1", "old-1");
        assertNotNull(b, "超时限拒绝必须可见（不是静默吞掉）");
        assertEquals("REJECTED_TOO_OLD", b.status());
        assertEquals("REJECTED", b.ingestMode());
        assertEquals(0, b.lateFlag());
        assertNotNull(b.ingestDelayMs());
        assertTrue(b.ingestDelayMs() > 604800_000L);
        assertTrue(b.errorText().contains("TIME_TOO_OLD"));
        verify(alerts, never()).evaluate(anyList(), any());
        verify(rollup, never()).markDirty(any());
        // 重复投递同一超时限批次仍返回原拒绝结果
        ApiException again = assertThrows(ApiException.class, () -> service.report(agent, req("old-1", collected,
            hostSample(40.0, "OK", null))));
        assertEquals("TIME_TOO_OLD", again.code());
    }

    @Test
    void withinReplayAgeBoundaryIsLate() {
        long nearLimit = 604800L - 120L;
        Map<String, Object> resp = service.report(agent, req("b-near", ago(nearLimit), hostSample(41.0, "OK", null)));
        assertEquals("ACCEPTED", resp.get("status"));
        assertEquals(true, resp.get("late"));
    }

    @Test
    void duplicateReplayReturnsOriginalResultWithoutRewritingOrRenotifying() {
        OffsetDateTime collected = ago(3600);
        Map<String, Object> first = service.report(agent, req("d-1", collected, hostSample(42.0, "OK", null)));
        assertEquals("ACCEPTED", first.get("status"));
        ReportRequest replayReq = new ReportRequest("d-1", collected.toString(), 7L,
            List.of(hostSample(42.0, "OK", null)), true, collected.toString());
        Map<String, Object> second = service.report(agent, replayReq);
        assertEquals(true, second.get("duplicate"));
        assertEquals("DUPLICATE", second.get("status"));
        assertEquals(1, second.get("sampleCount"));
        assertEquals(true, second.get("late"));
        assertEquals(1, second.get("lateFlag"));
        assertEquals("LATE", second.get("ingestMode"));
        assertEquals(true, second.get("alertSkipped"));
        assertEquals(1, ingest.samples.size(), "重复回执不重复写样本");
        assertEquals(1, ingest.batches.size());
        assertEquals(1, ingest.findBatch("agent-1", "d-1").duplicateCount());
        verify(rollup, times(1)).markDirty(times.toLocal(collected));
        verify(alerts, never()).evaluate(anyList(), any());
    }

    // ------------------------------------------------------------------ health / state monotonicity

    @Test
    void lateSamplesNeverRollBackHealthOrTurnHistoricalErrorIntoCurrentFault() {
        LocalDateTime now = times.now();
        String key = hkey("HOST", HOST_ID, "host.stat");
        CollectHealth old = new CollectHealth(55L, "agent-1", "HOST", HOST_ID, "host.stat",
            now.minusSeconds(60), now.minusSeconds(30), "current fault", 2, 500L, now.minusSeconds(30));
        ingest.health.put(key, old);
        // 迟到 2h 的 ERROR：不得把历史 ERROR 当成当前新故障，也不推进 lastAttempt/lastSuccess/失败计数
        service.report(agent, req("h-err", ago(7200), hostSample(null, "ERROR", "historical failure")));
        CollectHealth afterError = ingest.health.get(key);
        assertEquals("current fault", afterError.lastError());
        assertEquals(2, afterError.consecutiveFailures());
        assertEquals(now.minusSeconds(30), afterError.lastAttemptAt(), "lastAttempt 不回退");
        assertEquals(now.minusSeconds(60), afterError.lastSuccessAt(), "lastSuccess 不回退");
        // 迟到 5min 的 OK（仍早于已反映的 lastAttempt）：不得把历史 OK 当作当前恢复
        service.report(agent, req("h-ok", ago(300), hostSample(20.0, "OK", null)));
        CollectHealth afterOk = ingest.health.get(key);
        assertEquals("current fault", afterOk.lastError());
        assertEquals(2, afterOk.consecutiveFailures(), "历史 OK 不清当前失败计数");
        assertEquals(now.minusSeconds(60), afterOk.lastSuccessAt(), "lastSuccess 只在新时间更晚时推进");
        assertEquals(now.minusSeconds(30), afterOk.lastAttemptAt());
        // 新的实时 OK 才恢复并推进 lastSuccess
        service.report(agent, req("h-new", ago(5), hostSample(21.0, "OK", null)));
        CollectHealth afterNew = ingest.health.get(key);
        assertNull(afterNew.lastError());
        assertEquals(0, afterNew.consecutiveFailures());
        assertTrue(afterNew.lastSuccessAt().isAfter(now.minusSeconds(30)));
        assertTrue(afterNew.lastAttemptAt().isAfter(now.minusSeconds(30)));
    }

    @Test
    void lateOkAdvancesLastSuccessOnlyWhenNewer() {
        LocalDateTime now = times.now();
        String key = hkey("HOST", HOST_ID, "host.stat");
        ingest.health.put(key, new CollectHealth(56L, "agent-1", "HOST", HOST_ID, "host.stat",
            now.minusSeconds(7200), now.minusSeconds(7200), null, 0, 0L, now.minusSeconds(7200)));
        OffsetDateTime collected = ago(600);
        service.report(agent, req("h-late-newer", collected, hostSample(22.0, "OK", null)));
        CollectHealth h = ingest.health.get(key);
        assertEquals(times.toLocal(collected), h.lastSuccessAt());
        assertTrue(h.lastAttemptAt().isAfter(now.minusSeconds(7200)));
    }

    @Test
    void lateDbSamplesDoNotFlipStatusOrRollBackLastSuccessButRealtimeDoes() {
        LocalDateTime now = times.now();
        DbInstance db = new DbInstance(DB_ID, HOST_ID, "db-a", "DM8", "127.0.0.1", 5238, "D", "", "DB", "agent",
            true, "ERROR", "8.1", "", "", now.minusSeconds(3600), "current fault", now.minusSeconds(60),
            now.minusSeconds(86400), now.minusSeconds(60));
        when(configs.listDbsByHost(HOST_ID)).thenReturn(List.of(db));
        when(configs.findDb(DB_ID)).thenReturn(db);
        ArgumentCaptor<String> statusCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<LocalDateTime> successCap = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<String> errorCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> versionCap = ArgumentCaptor.forClass(String.class);
        // 迟到 2h 的 ERROR：不改当前 ERROR/最后错误/版本，只前进 lastSuccess（无 OK 时不动）
        service.report(agent, req("db-e", ago(7200), dbSample("db.tps", null, "ERROR", "historical err")));
        verify(configs).updateDbCollectionState(eq(DB_ID), statusCap.capture(), successCap.capture(),
            errorCap.capture(), versionCap.capture(), any());
        assertEquals("ERROR", statusCap.getValue());
        assertEquals("current fault", errorCap.getValue());
        assertEquals("8.1", versionCap.getValue());
        assertEquals(now.minusSeconds(3600), successCap.getValue(), "lastSuccess 不回退");
        // 迟到 2h 的 OK 也不得把 ERROR 当作恢复
        service.report(agent, req("db-ok-old", ago(7200), dbSample("db.tps", 10.0, "OK", null)));
        ArgumentCaptor<String> st2 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<LocalDateTime> su2 = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(configs, times(2)).updateDbCollectionState(eq(DB_ID), st2.capture(), su2.capture(), any(), any(), any());
        assertEquals("ERROR", st2.getValue(), "历史 OK 不是当前恢复");
        assertEquals(now.minusSeconds(3600), su2.getValue(), "更早的 OK 不得回退 lastSuccess");
        // 实时 OK 才把状态改回 ONLINE 并推进时间
        service.report(agent, req("db-ok-now", ago(5), dbSample("db.tps", 12.0, "OK", null)));
        ArgumentCaptor<String> st3 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<LocalDateTime> su3 = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<String> er3 = ArgumentCaptor.forClass(String.class);
        verify(configs, times(3)).updateDbCollectionState(eq(DB_ID), st3.capture(), su3.capture(), er3.capture(),
            any(), any());
        assertEquals("ONLINE", st3.getValue());
        assertNull(er3.getValue());
        assertTrue(su3.getValue().isAfter(now.minusSeconds(60)));
    }

    // ------------------------------------------------------------------ in-memory IngestStore

    static class MemIngestStore extends IngestStore {
        final Map<String, IngestBatch> batches = new LinkedHashMap<>();
        final List<MetricSample> samples = new ArrayList<>();
        final Map<String, CollectHealth> health = new LinkedHashMap<>();

        MemIngestStore() {
            super(new JdbcTemplate());
        }

        @Override
        public IngestBatch findBatch(String agentId, String batchId) {
            return batches.get(agentId + "|" + batchId);
        }

        @Override
        public void insertBatch(IngestBatch b) {
            String key = b.agentId() + "|" + b.batchId();
            if (batches.containsKey(key)) {
                throw new DuplicateKeyException("duplicate batch " + key);
            }
            batches.put(key, b);
        }

        @Override
        public void updateBatchProcessMs(long id, long processMs, String status) {
            for (Map.Entry<String, IngestBatch> e : new ArrayList<>(batches.entrySet())) {
                IngestBatch b = e.getValue();
                if (b.id() == id) {
                    batches.put(e.getKey(), new IngestBatch(b.id(), b.agentId(), b.batchId(), b.collectedAt(),
                        b.receivedAt(), status, b.configVersion(), b.sampleCount(), b.errorCount(), b.noDataCount(),
                        b.duplicateCount(), b.lastDuplicateAt(), b.errorText(), processMs, b.lateFlag(),
                        b.ingestDelayMs(), b.ingestMode(), b.alertSkipped()));
                }
            }
        }

        @Override
        public void incrementDuplicate(String agentId, String batchId, LocalDateTime now) {
            String key = agentId + "|" + batchId;
            IngestBatch b = batches.get(key);
            if (b == null) {
                return;
            }
            batches.put(key, new IngestBatch(b.id(), b.agentId(), b.batchId(), b.collectedAt(), b.receivedAt(),
                b.status(), b.configVersion(), b.sampleCount(), b.errorCount(), b.noDataCount(),
                b.duplicateCount() + 1, now, b.errorText(), b.processMs(), b.lateFlag(), b.ingestDelayMs(),
                b.ingestMode(), b.alertSkipped()));
        }

        @Override
        public void insertSample(MetricSample s) {
            samples.add(s);
        }

        @Override
        public CollectHealth findHealth(String agentId, String resourceType, long resourceId, String family) {
            return health.get(agentId + "|" + resourceType + "|" + resourceId + "|" + family);
        }

        @Override
        public void insertHealth(CollectHealth h) {
            health.put(h.agentId() + "|" + h.resourceType() + "|" + h.resourceId() + "|" + h.metricFamily(), h);
        }

        @Override
        public void updateHealth(CollectHealth h) {
            insertHealth(h);
        }
    }
}
