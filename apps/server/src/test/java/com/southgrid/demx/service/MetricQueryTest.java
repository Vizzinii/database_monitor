package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.model.MetricQueryDtos.MetricPoint;
import com.southgrid.demx.model.MetricQueryDtos.MetricQueryResponse;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * W1.3 查询单测：自动粒度阈值、显式粒度、raw 原始聚合、rollup point 字段映射、时区换算、
 * PermissionService 调用（权限过滤/404/403）、非法参数 400 与点数上限。
 */
class MetricQueryTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 10, 3, 0);

    private RollupJobTest.MutableTime time;
    private QueryStore store;
    private PermissionService permission;
    private MetricQueryPolicy policy;
    private MetricQueryService service;

    @BeforeEach
    void setUp() {
        time = new RollupJobTest.MutableTime(NOW);
        store = new QueryStore();
        permission = mock(PermissionService.class);
        policy = new MetricQueryPolicy();
        service = new MetricQueryService(store, permission, time, policy);
    }

    /** 继承内存 store；补上 HOST/DB 存在性（HOST 1、DB 2 存在），其它返回 false。 */
    static class QueryStore extends RollupJobTest.MemRollupStore {
        final Set<String> existing = new HashSet<>(Set.of("HOST:1", "DB:2"));

        @Override
        public boolean resourceExists(String resourceType, long resourceId) {
            return existing.contains(resourceType + ":" + resourceId);
        }
    }

    private static void assertIso(String expectedOffsetIso, String actual) {
        assertEquals(OffsetDateTime.parse(expectedOffsetIso).toInstant(), OffsetDateTime.parse(actual).toInstant());
        assertTrue(actual.contains("+08:00"), "输出时间应为平台时区偏移 +08:00: " + actual);
    }

    // ------------------------------------------------------------ auto step thresholds

    @Test
    void autoStep_boundaries_followCentralPolicy() {
        // span == 6h → raw
        assertEquals("raw", query("HOST", 1L, "cpu", "2026-12-19T04:00:00+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());
        // span == 6h + 1s → 5m
        assertEquals("5m", query("HOST", 1L, "cpu", "2026-12-19T03:59:59+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());
        // span == 24h → 5m
        assertEquals("5m", query("HOST", 1L, "cpu", "2026-12-18T10:00:00+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());
        // span == 24h + 1s → 1h
        assertEquals("1h", query("HOST", 1L, "cpu", "2026-12-18T09:59:59+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());
        // span == 7d → 1h
        assertEquals("1h", query("HOST", 1L, "cpu", "2026-12-12T10:00:00+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());
        // span == 7d + 1s → 12h
        assertEquals("12h", query("HOST", 1L, "cpu", "2026-12-12T09:59:59+08:00", "2026-12-19T10:00:00+08:00",
            "auto").step());

        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T04:00:00+08:00", "2026-12-19T10:00:00+08:00",
            "auto");
        assertEquals("auto", r.requestedStep());
        assertEquals("raw", r.step());
        assertEquals("HOST", r.resourceType());
        assertEquals(1L, r.resourceId());
        assertEquals("cpu", r.metric());
        assertEquals(0, r.pointCount());
        assertTrue(r.points().isEmpty());
        assertIso("2026-12-19T04:00:00+08:00", r.from());
        assertIso("2026-12-19T10:00:00+08:00", r.to());
    }

    @Test
    void autoStep_thresholdsAreConfigurable() {
        policy.setRawMaxHours(1);
        policy.setFiveMinMaxHours(2);
        policy.setOneHourMaxDays(3);
        assertEquals("raw", policy.choose(java.time.Duration.ofHours(1)));
        assertEquals("5m", policy.choose(java.time.Duration.ofHours(1).plusSeconds(1)));
        assertEquals("5m", policy.choose(java.time.Duration.ofHours(2)));
        assertEquals("1h", policy.choose(java.time.Duration.ofHours(2).plusSeconds(1)));
        assertEquals("1h", policy.choose(java.time.Duration.ofDays(3)));
        assertEquals("12h", policy.choose(java.time.Duration.ofDays(3).plusSeconds(1)));
    }

    @Test
    void stepDefaultsToAuto_whenMissing() {
        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00",
            null);
        assertEquals("auto", r.requestedStep());
        assertEquals("raw", r.step());
    }

    // ------------------------------------------------------------ explicit steps / point mapping

    @Test
    void explicitRollupStep_returnsContractPoints_inPlatformTimezone() {
        LocalDateTime b0900 = LocalDateTime.of(2026, 12, 19, 9, 0);
        LocalDateTime b0800 = LocalDateTime.of(2026, 12, 19, 8, 0);
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", b0800, 10.0, 5.0, 15.0, 12.0, null,
            3, 2, 1, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", b0900, 50.0, 40.0, 60.0, 55.0, "txt",
            4, 4, 0, 0));

        // from 用 UTC 偏移，to 也换算到平台时区：[01:00Z, 02:00Z) == 本地 [09:00, 10:00) → 只应返回 09:00 桶
        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T01:00:00Z", "2026-12-19T02:00:00Z", "1h");
        assertEquals("1h", r.requestedStep());
        assertEquals("1h", r.step());
        assertEquals(1, r.pointCount());
        assertIso("2026-12-19T09:00:00+08:00", r.from());
        assertIso("2026-12-19T10:00:00+08:00", r.to());
        MetricPoint p = r.points().get(0);
        assertIso("2026-12-19T09:00:00+08:00", p.t());
        assertEquals(50.0, p.avg(), 0.0);
        assertEquals(40.0, p.min(), 0.0);
        assertEquals(60.0, p.max(), 0.0);
        assertEquals(55.0, p.last(), 0.0);
        assertEquals(4, p.count());
        assertEquals(4, p.okCount());
        assertEquals(0, p.errorCount());
        assertEquals(0, p.noDataCount());
        assertEquals("txt", p.lastText());
        assertFalse(p.hasError());

        // 全范围 [00:00, 10:00) → 两个点按时间升序；errorCount>0 → hasError=true
        MetricQueryResponse all = query("HOST", 1L, "cpu", "2026-12-19T00:00:00+08:00",
            "2026-12-19T10:00:00+08:00", "1h");
        assertEquals(2, all.pointCount());
        assertEquals(2, all.points().size());
        assertIso("2026-12-19T08:00:00+08:00", all.points().get(0).t());
        assertIso("2026-12-19T09:00:00+08:00", all.points().get(1).t());
        assertTrue(all.points().get(0).hasError());
        assertEquals(3, all.points().get(0).count());
        assertEquals(1, all.points().get(0).errorCount());
        assertNull(all.points().get(0).lastText());
    }

    @Test
    void explicit5m_fromIsFlooredToBucketStart_toIsExclusiveOfBucketStart() {
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "5m", LocalDateTime.of(2026, 12, 19, 9, 55), 1.0, 1.0,
            1.0, 1.0, null, 1, 1, 0, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "5m", LocalDateTime.of(2026, 12, 19, 10, 0), 2.0, 2.0,
            2.0, 2.0, null, 1, 1, 0, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "5m", LocalDateTime.of(2026, 12, 19, 10, 5), 3.0, 3.0,
            3.0, 3.0, null, 1, 1, 0, 0));

        // from 09:57 向下取整到 09:55；to=10:05 不含起点为 10:05 的桶
        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T09:57:00+08:00", "2026-12-19T10:05:00+08:00",
            "5m");
        assertEquals(2, r.pointCount());
        assertIso("2026-12-19T09:55:00+08:00", r.points().get(0).t());
        assertIso("2026-12-19T10:00:00+08:00", r.points().get(1).t());
    }

    @Test
    void explicitRawStep_aggregatesEachSample_andExcludesErrorValuesFromNumerics() {
        LocalDateTime b = LocalDateTime.of(2026, 12, 19, 9, 58);
        store.addRaw("HOST", 1L, "cpu", b.plusSeconds(0), 50.0, null, "OK");
        store.addRaw("HOST", 1L, "cpu", b.plusSeconds(30), 999.0, null, "ERROR");
        store.addRaw("HOST", 1L, "cpu", b.plusSeconds(60), null, "TEXT-OK", "OK");
        store.addRaw("HOST", 1L, "cpu", b.plusSeconds(90), 0.0, null, "NO_DATA");
        store.addRaw("HOST", 1L, "cpu", b.plusSeconds(120), 70.0, null, "OK");   // 10:00:00，超出 to 不含

        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T09:58:00+08:00", "2026-12-19T10:00:00+08:00",
            "raw");
        assertEquals("raw", r.step());
        assertEquals(4, r.pointCount());
        MetricPoint ok = r.points().get(0);
        assertIso("2026-12-19T09:58:00+08:00", ok.t());
        assertEquals(50.0, ok.avg(), 0.0);
        assertEquals(50.0, ok.min(), 0.0);
        assertEquals(50.0, ok.max(), 0.0);
        assertEquals(50.0, ok.last(), 0.0);
        assertEquals(1, ok.count());
        assertEquals(1, ok.okCount());
        assertEquals(0, ok.errorCount());
        assertEquals(0, ok.noDataCount());
        assertNull(ok.lastText());
        assertFalse(ok.hasError());
        MetricPoint err = r.points().get(1);
        assertNull(err.avg());
        assertNull(err.min());
        assertNull(err.max());
        assertNull(err.last());
        assertEquals(1, err.count());
        assertEquals(0, err.okCount());
        assertEquals(1, err.errorCount());
        assertTrue(err.hasError());
        MetricPoint text = r.points().get(2);
        assertNull(text.avg());
        assertEquals(1, text.count());
        assertEquals(0, text.okCount());
        assertEquals("TEXT-OK", text.lastText());
        assertFalse(text.hasError());
        MetricPoint noData = r.points().get(3);
        assertNull(noData.avg(), "NO_DATA 即使 value=0 也不参与数值统计");
        assertEquals(1, noData.count());
        assertEquals(0, noData.okCount());
        assertEquals(1, noData.noDataCount());
        assertFalse(noData.hasError());
    }

    @Test
    void autoSelects5m_for24hSpan_readsRollups() {
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "5m", LocalDateTime.of(2026, 12, 19, 9, 55), 1.0, 1.0,
            1.0, 1.0, null, 1, 1, 0, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "5m", LocalDateTime.of(2026, 12, 19, 10, 0), 2.0, 2.0,
            2.0, 2.0, null, 1, 1, 0, 0));
        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-18T10:03:00+08:00", "2026-12-19T10:03:00+08:00",
            "auto");
        assertEquals("auto", r.requestedStep());
        assertEquals("5m", r.step());
        assertEquals(2, r.pointCount());
        assertEquals(2.0, r.points().get(1).avg(), 0.0);
    }

    @Test
    void fromAndToDefault_whenMissing() {
        MetricQueryResponse r = query("HOST", 1L, "cpu", null, null, null);
        assertEquals("auto", r.requestedStep());
        assertEquals("raw", r.step());   // 默认跨度 1h ≤ 6h
        assertIso("2026-12-19T10:03:00+08:00", r.to());
        assertIso("2026-12-19T09:03:00+08:00", r.from());
    }

    @Test
    void fromWithoutOffset_isInterpretedInPlatformTimezone() {
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", LocalDateTime.of(2026, 12, 19, 9, 0), 1.0, 1.0,
            1.0, 1.0, null, 1, 1, 0, 0));
        MetricQueryResponse r = query("HOST", 1L, "cpu", "2026-12-19T09:00:00", "2026-12-19T10:00:00", "1h");
        assertEquals(1, r.pointCount());
        assertIso("2026-12-19T09:00:00+08:00", r.points().get(0).t());
    }

    // ------------------------------------------------------------ permission / resource existence

    @Test
    void permission_hostQuery_requiresHostViewAndReturns403WhenDenied() {
        query("HOST", 1L, "cpu", "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "raw");
        verify(permission).require("host.view", "HOST", 1L);

        doThrow(ApiException.forbidden("FORBIDDEN", "无权访问该资源"))
            .when(permission).require("db.view", "DB", 2L);
        ApiException denied = assertThrows(ApiException.class, () -> query("DB", 2L, "db.qps",
            "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "raw"));
        assertEquals(HttpStatus.FORBIDDEN, denied.status());
        assertEquals("FORBIDDEN", denied.code());
        assertEquals("无权访问该资源", denied.getMessage());
        verify(permission).require("db.view", "DB", 2L);
    }

    @Test
    void permission_dbQuery_usesDbView_andNormalizesResourceType() {
        store.seedRollup(new RollupRow("DB", 2L, "db.qps", "5m", LocalDateTime.of(2026, 12, 19, 9, 55), 1.0, 1.0,
            1.0, 1.0, null, 1, 1, 0, 0));
        MetricQueryResponse r = query(" db ", 2L, "db.qps", "2026-12-19T09:00:00+08:00",
            "2026-12-19T10:00:00+08:00", "5m");
        assertEquals("DB", r.resourceType());
        assertEquals(2L, r.resourceId());
        assertEquals(1, r.pointCount());
        verify(permission).require("db.view", "DB", 2L);
        verify(permission, never()).require("host.view", "DB", 2L);
    }

    @Test
    void missingResource_returns404_withoutCallingPermissionService() {
        ApiException missingHost = assertThrows(ApiException.class, () -> query("HOST", 999L, "cpu",
            "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "raw"));
        assertEquals(HttpStatus.NOT_FOUND, missingHost.status());
        assertEquals("NOT_FOUND", missingHost.code());
        assertTrue(missingHost.getMessage().contains("HOST/999"));
        ApiException missingDb = assertThrows(ApiException.class, () -> query("DB", 888L, "db.qps",
            "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "raw"));
        assertEquals(HttpStatus.NOT_FOUND, missingDb.status());
        verifyNoInteractions(permission);
    }

    // ------------------------------------------------------------ validation

    @Test
    void invalidParameters_return400() {
        // 不支持的 step
        ApiException badStep = assertThrows(ApiException.class, () -> query("HOST", 1L, "cpu",
            "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "15m"));
        assertEquals(HttpStatus.BAD_REQUEST, badStep.status());
        assertTrue(badStep.getMessage().contains("step"));
        // from >= to
        ApiException badRange = assertThrows(ApiException.class, () -> query("HOST", 1L, "cpu",
            "2026-12-19T10:00:00+08:00", "2026-12-19T10:00:00+08:00", "auto"));
        assertEquals(HttpStatus.BAD_REQUEST, badRange.status());
        // 非法时间
        ApiException badTime = assertThrows(ApiException.class, () -> query("HOST", 1L, "cpu", "yesterday",
            "2026-12-19T10:00:00+08:00", "auto"));
        assertEquals(HttpStatus.BAD_REQUEST, badTime.status());
        // 不支持的 resourceType / 缺 metric / 非法 resourceId
        // W2 语义更新（记录于 W2 验收记录）：PROCESS 已成为正式资源类型（进程监控），
        // 不再返回 400；不存在的 PROCESS 资源按既有规则返回 404（不触发权限校验）。
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ApiException.class,
            () -> query("BOGUS", 1L, "cpu", null, null, "auto")).status());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ApiException.class,
            () -> query("PROCESS", 0L, "cpu", null, null, "auto")).status());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiException.class,
            () -> query("PROCESS", 1L, "process.exists", null, null, "auto")).status());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ApiException.class,
            () -> query("HOST", 1L, " ", null, null, "auto")).status());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ApiException.class,
            () -> query("HOST", 0L, "cpu", null, null, "auto")).status());
        verify(permission, never()).require(anyString(), anyString(), anyLong());
    }

    @Test
    void maxPoints_isEnforcedForRawAndRollup() {
        policy.setMaxPoints(2);
        LocalDateTime b = LocalDateTime.of(2026, 12, 19, 9, 0);
        store.addRaw("HOST", 1L, "cpu", b, 1.0, null, "OK");
        store.addRaw("HOST", 1L, "cpu", b.plusMinutes(1), 2.0, null, "OK");
        store.addRaw("HOST", 1L, "cpu", b.plusMinutes(2), 3.0, null, "OK");
        ApiException tooManyRaw = assertThrows(ApiException.class, () -> query("HOST", 1L, "cpu",
            "2026-12-19T09:00:00+08:00", "2026-12-19T10:00:00+08:00", "raw"));
        assertEquals(HttpStatus.BAD_REQUEST, tooManyRaw.status());
        assertEquals("RANGE_TOO_LARGE", tooManyRaw.code());

        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", b, 1.0, 1.0, 1.0, 1.0, null, 1, 1, 0, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", b.plusHours(1), 1.0, 1.0, 1.0, 1.0, null, 1, 1,
            0, 0));
        store.seedRollup(new RollupRow("HOST", 1L, "cpu", "1h", b.plusHours(2), 1.0, 1.0, 1.0, 1.0, null, 1, 1,
            0, 0));
        ApiException tooManyRollup = assertThrows(ApiException.class, () -> query("HOST", 1L, "cpu",
            "2026-12-19T09:00:00+08:00", "2026-12-19T12:00:00+08:00", "1h"));
        assertEquals("RANGE_TOO_LARGE", tooManyRollup.code());
        // 刚好达到上限（2 点）允许
        MetricQueryResponse ok = query("HOST", 1L, "cpu", "2026-12-19T09:00:00+08:00",
            "2026-12-19T11:00:00+08:00", "1h");
        assertEquals(2, ok.pointCount());
    }

    private MetricQueryResponse query(String resourceType, Long resourceId, String metric, String from, String to,
                                      String step) {
        return service.query(resourceType, resourceId, metric, from, to, step);
    }
}
