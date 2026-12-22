package com.southgrid.demx.model;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * W1.3 汇总/保留期内部 DTO（独立文件，不改 Models.java）。
 * 这些 record 只用于 store/service 内部与测试，不直接作为 HTTP 响应。
 */
public final class RollupDtos {
    private RollupDtos() {
    }

    /** 原始样本（ROLLUP 输入/raw 查询）。collectedAt 已是平台时区本地时间。 */
    public record RawSampleRow(String resourceType, long resourceId, String metric, long sampleId,
                               LocalDateTime collectedAt, Double value, String valueText, String status) {
    }

    /** 汇总桶（METRIC_ROLLUP 一行）。granularity 为 5m/1h/12h。 */
    public record RollupRow(String resourceType, long resourceId, String metric, String granularity,
                            LocalDateTime bucketStart, Double avg, Double min, Double max, Double last,
                            String lastText, int sampleCount, int okCount, int errorCount, int noDataCount) {
    }

    /**
     * 断点水位 + 迟到脏区间（METRIC_ROLLUP_WATERMARK 一行）。dirtyFrom/dirtyTo 两端均为桶起点且含端点。
     * R2.2：dirtyVersion 为 DIRTY_VERSION（每次 markDirty 递增），清脏/分块推进带版本校验（消除 ABA）。
     */
    public record RollupWatermark(String granularity, LocalDateTime watermark, LocalDateTime dirtyFrom,
                                  LocalDateTime dirtyTo, LocalDateTime lastRunAt, LocalDateTime updatedAt,
                                  long dirtyVersion) {
        public RollupWatermark(String granularity, LocalDateTime watermark, LocalDateTime dirtyFrom,
                               LocalDateTime dirtyTo, LocalDateTime lastRunAt, LocalDateTime updatedAt) {
            this(granularity, watermark, dirtyFrom, dirtyTo, lastRunAt, updatedAt, 0L);
        }
    }

    /** 一次汇总管道执行结果。executed=false 表示未抢到租约（跳过）。 */
    public record RollupRunResult(boolean executed, boolean leaseAcquired, String owner, LocalDateTime runAt,
                                  int totalRowsWritten, Map<String, Integer> rowsByGranularity) {
    }

    /** 一次保留期清理结果。 */
    public record RetentionRunResult(boolean executed, boolean leaseAcquired, String owner, LocalDateTime runAt,
                                     int deletedRollupRows, int deletedRawRows,
                                     Map<String, Integer> deletedRollupByGranularity) {
    }
}
