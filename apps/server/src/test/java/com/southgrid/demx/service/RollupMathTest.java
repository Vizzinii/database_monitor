package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W1.3 汇总数学单测：桶边界（5m/1h/12h、跨日/跨 12h）、加权 avg、min/max/last、空档、ERROR/NO_DATA、文本。
 * 纯函数，无 IO / 无 Spring 上下文。
 */
class RollupMathTest {
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 18, 10, 7, 31);

    private static RawSampleRow raw(long id, LocalDateTime at, Double value, String text, String status) {
        return new RawSampleRow("HOST", 1L, "host.cpu.usage_percent", id, at, value, text, status);
    }

    private static RollupRow lower(LocalDateTime bucket, Double avg, Double min, Double max, Double last,
                                   String text, int sampleCount, int okCount, int errorCount, int noDataCount) {
        return new RollupRow("HOST", 1L, "host.cpu.usage_percent", "5m", bucket, avg, min, max, last, text,
            sampleCount, okCount, errorCount, noDataCount);
    }

    // ------------------------------------------------------------ bucket boundaries

    @Test
    void bucketBoundaries_5m_roundDownToMinuteFloor() {
        assertEquals(LocalDateTime.of(2026, 12, 18, 10, 5), RollupGranularity.FIVE_MINUTES.bucketStart(BASE));
        assertEquals(LocalDateTime.of(2026, 12, 18, 10, 5, 0),
            RollupGranularity.FIVE_MINUTES.bucketStart(LocalDateTime.of(2026, 12, 18, 10, 5, 0)));
        assertEquals(LocalDateTime.of(2026, 12, 18, 10, 0),
            RollupGranularity.FIVE_MINUTES.bucketStart(LocalDateTime.of(2026, 12, 18, 10, 4, 59, 999_000_000)));
        assertEquals(LocalDateTime.of(2026, 12, 18, 0, 55),
            RollupGranularity.FIVE_MINUTES.bucketStart(LocalDateTime.of(2026, 12, 18, 0, 59, 59, 999_000_000)));
        assertEquals(LocalDateTime.of(2026, 12, 19, 0, 0),
            RollupGranularity.FIVE_MINUTES.bucketStart(LocalDateTime.of(2026, 12, 19, 0, 0, 0)));
    }

    @Test
    void bucketBoundaries_1h_crossHourAndDay() {
        assertEquals(LocalDateTime.of(2026, 12, 18, 10, 0), RollupGranularity.ONE_HOUR.bucketStart(BASE));
        assertEquals(LocalDateTime.of(2026, 12, 18, 10, 0),
            RollupGranularity.ONE_HOUR.bucketStart(LocalDateTime.of(2026, 12, 18, 10, 59, 59, 999_000_000)));
        assertEquals(LocalDateTime.of(2026, 12, 18, 11, 0),
            RollupGranularity.ONE_HOUR.bucketStart(LocalDateTime.of(2026, 12, 18, 11, 0, 0)));
        assertEquals(LocalDateTime.of(2026, 12, 19, 0, 0),
            RollupGranularity.ONE_HOUR.bucketStart(LocalDateTime.of(2026, 12, 19, 0, 30, 0)));
    }

    @Test
    void bucketBoundaries_12h_atMidnightAndNoon() {
        LocalDateTime beforeNoon = LocalDateTime.of(2026, 12, 18, 11, 59, 59, 999_000_000);
        LocalDateTime noon = LocalDateTime.of(2026, 12, 18, 12, 0, 0);
        LocalDateTime beforeMidnight = LocalDateTime.of(2026, 12, 18, 23, 59, 59, 999_000_000);
        LocalDateTime midnight = LocalDateTime.of(2026, 12, 19, 0, 0, 0);
        assertEquals(LocalDateTime.of(2026, 12, 18, 0, 0), RollupGranularity.TWELVE_HOURS.bucketStart(beforeNoon));
        assertEquals(LocalDateTime.of(2026, 12, 18, 12, 0), RollupGranularity.TWELVE_HOURS.bucketStart(noon));
        assertEquals(LocalDateTime.of(2026, 12, 18, 12, 0), RollupGranularity.TWELVE_HOURS.bucketStart(beforeMidnight));
        assertEquals(LocalDateTime.of(2026, 12, 19, 0, 0), RollupGranularity.TWELVE_HOURS.bucketStart(midnight));
        assertEquals(LocalDateTime.of(2026, 12, 18, 0, 0),
            RollupGranularity.TWELVE_HOURS.bucketStart(LocalDateTime.of(2026, 12, 18, 0, 0, 0)));
        assertEquals(LocalDateTime.of(2026, 12, 17, 12, 0),
            RollupGranularity.TWELVE_HOURS.bucketStart(LocalDateTime.of(2026, 12, 17, 23, 0, 0)));
    }

    @Test
    void granularityCodesAndBucketCount() {
        assertEquals(RollupGranularity.FIVE_MINUTES, RollupGranularity.fromCode("5m"));
        assertEquals(RollupGranularity.ONE_HOUR, RollupGranularity.fromCode("1h"));
        assertEquals(RollupGranularity.TWELVE_HOURS, RollupGranularity.fromCode("12h"));
        assertNull(RollupGranularity.fromCode("raw"));
        assertNull(RollupGranularity.fromCode("auto"));
        assertNull(RollupGranularity.fromCode("15m"));
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        assertEquals(12, RollupGranularity.FIVE_MINUTES.bucketCount(t, t.plusHours(1)));
        assertEquals(1, RollupGranularity.ONE_HOUR.bucketCount(t, t.plusHours(1)));
        assertEquals(0, RollupGranularity.ONE_HOUR.bucketCount(t, t));
    }

    // ------------------------------------------------------------ raw -> 5m

    @Test
    void aggregateRaw_onlyOkNumericCountsForAvgMinMaxLast() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RawSampleRow> samples = new ArrayList<>(List.of(
            raw(1, t.plusSeconds(1), 10.0, null, "OK"),
            raw(2, t.plusSeconds(2), 999.0, null, "ERROR"),     // ERROR 的值不参与数值统计
            raw(3, t.plusSeconds(3), null, null, "NO_DATA"),
            raw(4, t.plusSeconds(4), null, "hello", "OK"),       // 文本 OK：只贡献文本
            raw(5, t.plusSeconds(5), 20.0, null, "OK"),
            raw(6, t.plusSeconds(6), 30.0, "world", "OK")));
        RollupRow row = RollupMath.aggregateRaw("HOST", 1L, "host.cpu.usage_percent",
            RollupGranularity.FIVE_MINUTES, t, samples);

        assertEquals("5m", row.granularity());
        assertEquals(t, row.bucketStart());
        assertEquals(20.0, row.avg(), 1e-12);       // (10+20+30)/3，ERROR 的 999 与文本 OK 不计
        assertEquals(10.0, row.min(), 0.0);
        assertEquals(30.0, row.max(), 0.0);
        assertEquals(30.0, row.last(), 0.0);
        assertEquals(6, row.sampleCount());         // OK+ERROR+NO_DATA 总数
        assertEquals(3, row.okCount());             // 参与数值的 OK 数
        assertEquals(1, row.errorCount());
        assertEquals(1, row.noDataCount());
        assertEquals("world", row.lastText());      // 最新非空 OK 文本
    }

    @Test
    void aggregateRaw_lastUsesCollectedAtThenSampleId_notInputOrder() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RawSampleRow> samples = new ArrayList<>(List.of(
            raw(9, t.plusSeconds(30), 99.0, null, "OK"),
            raw(7, t.plusSeconds(30), 77.0, null, "OK"),
            raw(3, t.plusSeconds(10), 33.0, null, "OK")));
        RollupRow row = RollupMath.aggregateRaw("HOST", 1L, "m", RollupGranularity.FIVE_MINUTES, t, samples);
        assertEquals(99.0, row.last(), 0.0);   // 同 collectedAt 取 sampleId 较大者
        assertEquals(33.0, row.min(), 0.0); // 最小值是 33，与“最新值取同刻较大 sampleId”无关
        assertEquals(99.0, row.max(), 0.0);
        assertEquals(3, row.okCount());
        assertEquals((33.0 + 77.0 + 99.0) / 3.0, row.avg(), 1e-12);
    }

    @Test
    void aggregateRaw_textOnlyMetricKeepsLatestNonEmptyTextAndNullNumerics() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RawSampleRow> samples = new ArrayList<>(List.of(
            raw(1, t.plusSeconds(1), null, "v1", "OK"),
            raw(2, t.plusSeconds(2), null, "v2", "OK"),
            raw(3, t.plusSeconds(3), null, "error-text", "ERROR"),
            raw(4, t.plusSeconds(4), null, "   ", "OK")));
        RollupRow row = RollupMath.aggregateRaw("DB", 2L, "db.instance.mode", RollupGranularity.FIVE_MINUTES, t,
            samples);

        assertNull(row.avg());
        assertNull(row.min());
        assertNull(row.max());
        assertNull(row.last());
        assertEquals("v2", row.lastText());   // 空白不覆盖；ERROR 文本不进 LAST_TEXT
        assertEquals(4, row.sampleCount());
        assertEquals(0, row.okCount());        // 文本 OK 不计入“参与数值的 OK 数”
        assertEquals(1, row.errorCount());
        assertEquals(0, row.noDataCount());
        assertEquals("DB", row.resourceType());
    }

    @Test
    void aggregateRaw_errorAndNoDataOnly_keepsCountsAndNullNumerics() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RawSampleRow> samples = new ArrayList<>(List.of(
            raw(1, t.plusSeconds(1), 5.0, null, "ERROR"),
            raw(2, t.plusSeconds(2), 0.0, null, "NO_DATA"),
            raw(3, t.plusSeconds(3), null, null, "NO_DATA")));
        RollupRow row = RollupMath.aggregateRaw("HOST", 1L, "m", RollupGranularity.FIVE_MINUTES, t, samples);
        assertNull(row.avg());
        assertNull(row.min());
        assertNull(row.max());
        assertNull(row.last());
        assertNull(row.lastText());
        assertEquals(3, row.sampleCount());
        assertEquals(0, row.okCount());
        assertEquals(1, row.errorCount());
        assertEquals(2, row.noDataCount());
    }

    @Test
    void aggregateRaw_unknownStatusOnlyIncrementsSampleCount() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RawSampleRow> samples = new ArrayList<>(List.of(
            raw(1, t.plusSeconds(1), 5.0, null, "WARN"),
            raw(2, t.plusSeconds(2), 7.0, null, "ok")));
        RollupRow row = RollupMath.aggregateRaw("HOST", 1L, "m", RollupGranularity.FIVE_MINUTES, t, samples);
        assertEquals(2, row.sampleCount());
        assertEquals(1, row.okCount());   // 小写 ok 归一化为 OK
        assertEquals(7.0, row.avg(), 0.0);
        assertEquals(0, row.errorCount());
        assertEquals(0, row.noDataCount());
    }

    // ------------------------------------------------------------ 5m -> 1h / 1h -> 12h

    @Test
    void aggregateLower_avgIsWeightedByOkCount_notEqualWeighted() {
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RollupRow> lower = new ArrayList<>(List.of(
            lower(hour, 10.0, 10.0, 10.0, 10.0, null, 1, 1, 0, 0),
            lower(hour.plusMinutes(5), 30.0, 20.0, 40.0, 40.0, null, 3, 3, 0, 0),
            lower(hour.plusMinutes(10), 100.0, 100.0, 100.0, null, "x", 2, 0, 2, 0)));
        RollupRow row = RollupMath.aggregateLower("HOST", 1L, "host.cpu.usage_percent", RollupGranularity.ONE_HOUR,
            hour, lower);

        // 加权：(10*1 + 30*3) / 4 = 25；等权平均会是 (10+30)/2=20 或含空桶更错。
        assertEquals(25.0, row.avg(), 1e-12);
        assertEquals("1h", row.granularity());
        assertEquals(hour, row.bucketStart());
        assertEquals(10.0, row.min(), 0.0);
        assertEquals(40.0, row.max(), 0.0);
        assertEquals(40.0, row.last(), 0.0);     // 最新“非空”桶是 10:05（10:10 的 last 为 null）
        assertEquals(6, row.sampleCount());
        assertEquals(4, row.okCount());
        assertEquals(2, row.errorCount());
        assertEquals(0, row.noDataCount());
    }

    @Test
    void aggregateLower_lastAndTextFromLatestNonEmptyBucket_evenIfInputUnordered() {
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RollupRow> lower = new ArrayList<>(List.of(
            lower(hour.plusMinutes(15), null, null, null, null, "", 1, 0, 0, 1),
            lower(hour.plusMinutes(5), 20.0, 20.0, 20.0, 7.0, "b", 2, 2, 0, 0),
            lower(hour, 10.0, 5.0, 10.0, 5.0, "a", 2, 2, 0, 0),
            lower(hour.plusMinutes(10), 30.0, 30.0, 50.0, 9.0, null, 2, 2, 0, 0)));
        RollupRow row = RollupMath.aggregateLower("HOST", 1L, "m", RollupGranularity.ONE_HOUR, hour, lower);

        assertEquals(9.0, row.last(), 0.0);   // 10:10 的 last（bucketStart 最大且有值）
        assertEquals("b", row.lastText());    // 10:15 为空、10:10 为 null → 回退到 10:05 的 "b"
        assertEquals(5.0, row.min(), 0.0);
        assertEquals(50.0, row.max(), 0.0);
        assertEquals((10.0 * 2 + 20.0 * 2 + 30.0 * 2) / 6.0, row.avg(), 1e-12);
        assertEquals(7, row.sampleCount());
        assertEquals(6, row.okCount());
        assertEquals(0, row.errorCount());
        assertEquals(1, row.noDataCount());
    }

    @Test
    void aggregateLower_allLowerBucketsEmptyOfNumbers_keepsTextAndCountsOnly() {
        LocalDateTime bucket12 = LocalDateTime.of(2026, 12, 18, 0, 0);
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 0, 0);
        List<RollupRow> lower = new ArrayList<>(List.of(
            lower(hour, null, null, null, null, "mode-a", 1, 0, 0, 0),
            lower(hour.plusHours(1), null, null, null, null, "mode-b", 1, 0, 1, 0)));
        RollupRow row = RollupMath.aggregateLower("DB", 2L, "db.instance.mode", RollupGranularity.TWELVE_HOURS,
            bucket12, lower);
        assertNull(row.avg());
        assertNull(row.min());
        assertNull(row.max());
        assertNull(row.last());
        assertEquals("mode-b", row.lastText());
        assertEquals(2, row.sampleCount());
        assertEquals(0, row.okCount());
        assertEquals(1, row.errorCount());
    }

    @Test
    void aggregateLower_hourWithOnlyErrorBucketIsNotAGapAndDistinctFromEmptyHour() {
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RollupRow> onlyError = new ArrayList<>(List.of(
            lower(hour, null, null, null, null, null, 1, 0, 1, 0)));
        RollupRow row = RollupMath.aggregateLower("HOST", 1L, "m", RollupGranularity.ONE_HOUR, hour, onlyError);
        assertNull(row.avg());
        assertEquals(1, row.sampleCount());
        assertEquals(0, row.okCount());
        assertEquals(1, row.errorCount());
        assertTrue(row.last() == null);
    }

    @Test
    void aggregateLower_twoGoodBucketsThenOneError_producesTwelveHourWeightedAvg() {
        LocalDateTime twelve = LocalDateTime.of(2026, 12, 18, 12, 0);
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 12, 0);
        List<RollupRow> lower = new ArrayList<>(List.of(
            lower(hour, 40.0, 40.0, 40.0, 40.0, null, 1, 1, 0, 0),
            lower(hour.plusHours(1), 55.0, 50.0, 60.0, 60.0, null, 2, 2, 0, 0),
            lower(hour.plusHours(2), 100.0, 100.0, 100.0, 100.0, null, 1, 1, 0, 0)));
        RollupRow row = RollupMath.aggregateLower("HOST", 1L, "m", RollupGranularity.TWELVE_HOURS, twelve, lower);
        // 加权 (40*1 + 55*2 + 100*1)/4 = 62.5；等权小时均值 (40+55+100)/3=65 是错的。
        assertEquals(62.5, row.avg(), 1e-12);
        assertEquals(40.0, row.min(), 0.0);
        assertEquals(100.0, row.max(), 0.0);
        assertEquals(100.0, row.last(), 0.0);
        assertEquals(4, row.sampleCount());
        assertEquals(4, row.okCount());
        assertEquals("12h", row.granularity());
        assertEquals(twelve, row.bucketStart());
    }

    @Test
    void aggregateLower_rejectsNothingButIsPure_originalListNotModified() {
        LocalDateTime hour = LocalDateTime.of(2026, 12, 18, 10, 0);
        List<RollupRow> lower = new ArrayList<>(List.of(
            lower(hour.plusMinutes(5), 20.0, 20.0, 20.0, 20.0, null, 1, 1, 0, 0),
            lower(hour, 10.0, 10.0, 10.0, 10.0, null, 1, 1, 0, 0)));
        List<RollupRow> copy = new ArrayList<>(lower);
        RollupMath.aggregateLower("HOST", 1L, "m", RollupGranularity.ONE_HOUR, hour, lower);
        assertEquals(copy, lower);
    }
}
