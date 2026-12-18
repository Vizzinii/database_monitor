package com.southgrid.demx.service;

import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 汇总数学（纯函数，无 IO，便于逐项核对）。
 *
 * <p>口径（契约 §4 / ADR-004）：</p>
 * <ul>
 *   <li>avg/min/max/last 只使用 {@code STATUS='OK'} 且 {@code VALUE != null} 的样本；ERROR / NO_DATA
 *       不按 0 参与数值统计，只计各自的 count；文本/无值 OK 样本只贡献 LAST_TEXT（非空）与 SAMPLE_COUNT。</li>
 *   <li>SAMPLE_COUNT = 桶内样本总数（含文本 OK、ERROR、NO_DATA；未知状态也只计入总数）；
 *       OK_COUNT = 参与数值统计的 OK 数（文本 OK 不计入 OK_COUNT）。</li>
 *   <li>桶内 LAST_VALUE 取 collectedAt 最新（同时间取 sampleId 较大）的数值 OK 样本；
 *       LAST_TEXT 取 collectedAt 最新的非空 OK 文本。</li>
 *   <li>上层（1h 来自 5m，12h 来自 1h）：avg = Σ(下层 avg × 下层 OK_COUNT) / Σ下层 OK_COUNT；
 *       min = 下层非空 MIN 的最小值；max = 下层非空 MAX 的最大值；
 *       last = bucketStart 最大的且 LAST_VALUE 非空的下层桶的 LAST_VALUE；
 *       lastText = bucketStart 最大的非空 LAST_TEXT；计数直接求和；空档不产生任何行。</li>
 * </ul>
 */
public final class RollupMath {
    private RollupMath() {
    }

    private static String normStatus(String status) {
        return status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
    }

    /** 原始样本 → 一个汇总桶（5m）。调用方保证 samples 都属于 bucketStart 对应的桶且非空。 */
    public static RollupRow aggregateRaw(String resourceType, long resourceId, String metric,
                                         RollupGranularity granularity, LocalDateTime bucketStart,
                                         List<RawSampleRow> samples) {
        List<RawSampleRow> ordered = new ArrayList<>(samples);
        ordered.sort(Comparator.comparing(RawSampleRow::collectedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingLong(RawSampleRow::sampleId));

        int total = 0;
        int ok = 0;
        int error = 0;
        int noData = 0;
        double sum = 0.0d;
        Double min = null;
        Double max = null;
        Double last = null;
        String lastText = null;

        for (RawSampleRow s : ordered) {
            total++;
            String status = normStatus(s.status());
            if ("OK".equals(status)) {
                if (s.value() != null) {
                    double v = s.value();
                    sum += v;
                    ok++;
                    min = min == null ? v : Math.min(min, v);
                    max = max == null ? v : Math.max(max, v);
                    last = v;
                }
                if (s.valueText() != null && !s.valueText().isBlank()) {
                    lastText = s.valueText();
                }
            } else if ("NO_DATA".equals(status)) {
                noData++;
            } else if ("ERROR".equals(status)) {
                error++;
            }
            // 未知状态：只计入 sampleCount，不臆造为 ERROR/NO_DATA/OK。
        }

        Double avg = ok == 0 ? null : sum / (double) ok;
        return new RollupRow(resourceType, resourceId, metric, granularity.code(), bucketStart,
            avg, min, max, last, lastText, total, ok, error, noData);
    }

    /** 下层汇总桶 → 上层汇总桶（1h 来自 5m；12h 来自 1h）。调用方保证 lower 都属于 bucketStart 对应的桶且非空。 */
    public static RollupRow aggregateLower(String resourceType, long resourceId, String metric,
                                           RollupGranularity granularity, LocalDateTime bucketStart,
                                           List<RollupRow> lower) {
        List<RollupRow> ordered = new ArrayList<>(lower);
        ordered.sort(Comparator.comparing(RollupRow::bucketStart, Comparator.nullsFirst(Comparator.naturalOrder())));

        int total = 0;
        int ok = 0;
        int error = 0;
        int noData = 0;
        double weightedSum = 0.0d;
        Double min = null;
        Double max = null;
        Double last = null;
        String lastText = null;

        for (RollupRow b : ordered) {
            total += b.sampleCount();
            ok += b.okCount();
            error += b.errorCount();
            noData += b.noDataCount();
            if (b.okCount() > 0 && b.avg() != null) {
                weightedSum += b.avg() * (double) b.okCount();
            }
            // 只有参与数值统计的 OK 样本（okCount>0）的 min/max/last 才可继承；
            // 全 ERROR/NO_DATA 的桶即使有脏旧数值也不能把上层极值/最新值污染。
            if (b.okCount() > 0 && b.min() != null) {
                min = min == null ? b.min() : Math.min(min, b.min());
            }
            if (b.okCount() > 0 && b.max() != null) {
                max = max == null ? b.max() : Math.max(max, b.max());
            }
            if (b.okCount() > 0 && b.last() != null) {
                last = b.last();
            }
            if (b.lastText() != null && !b.lastText().isBlank()) {
                lastText = b.lastText();
            }
        }

        Double avg = ok == 0 ? null : weightedSum / (double) ok;
        return new RollupRow(resourceType, resourceId, metric, granularity.code(), bucketStart,
            avg, min, max, last, lastText, total, ok, error, noData);
    }
}
