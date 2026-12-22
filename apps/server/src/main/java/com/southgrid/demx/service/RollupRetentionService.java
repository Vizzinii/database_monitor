package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.RollupDtos.RetentionRunResult;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.RollupStore;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * W1.3 保留期清理：只按时间、只按粒度小批量删除（先 5m/1h/12h，再 raw），并接入命名租约。
 *
 * <p>保留天数每次从 SYSTEM_CONFIG 读取（V006 写入的 W1 建议默认值）：
 * {@code metric_raw_retention_days=7}、{@code metric_5m_retention_days=30}、
 * {@code metric_1h_retention_days=365}、{@code metric_12h_retention_days=1095}。
 * 值 &lt;= 0 视为关闭该表的清理并记 WARN（不会因为误配成 0 而一次清空全部数据）。</p>
 *
 * <p>批次：每轮每个粒度最多 {@code metric_retention_max_batches}（默认 20）批，每批最多
 * {@code metric_retention_batch}（默认 1000）个桶/行，避免长事务；单轮没删完的下轮继续。
 * 删除语义：rollup 按 BUCKET_START &lt; now - days 整桶删除；raw 按 COLLECTED_AT &lt; now - days 删除。
 * 不使用 DDL/TRUNCATE/分区；不做跨表级联。</p>
 */
@Service
public class RollupRetentionService {
    public static final String JOB_NAME = "metrics_retention";
    private static final Logger log = LoggerFactory.getLogger(RollupRetentionService.class);

    static final String CFG_RAW_DAYS = "metric_raw_retention_days";
    static final String CFG_5M_DAYS = "metric_5m_retention_days";
    static final String CFG_1H_DAYS = "metric_1h_retention_days";
    static final String CFG_12H_DAYS = "metric_12h_retention_days";
    static final String CFG_BATCH = "metric_retention_batch";
    static final String CFG_MAX_BATCHES = "metric_retention_max_batches";
    static final String CFG_LEASE_MS = "metric_retention_lease_ms";

    static final int DEFAULT_RAW_DAYS = 7;
    static final int DEFAULT_5M_DAYS = 30;
    static final int DEFAULT_1H_DAYS = 365;
    static final int DEFAULT_12H_DAYS = 1095;
    static final int DEFAULT_BATCH = 1000;
    static final int DEFAULT_MAX_BATCHES = 20;
    static final int MAX_BATCH = 5000;
    static final int MAX_BATCHES = 200;
    static final int DEFAULT_LEASE_MS = 300_000;

    private final RollupStore store;
    private final JobLeaseService leases;
    private final TimeService times;
    private final ConfigStore configs;
    private final String defaultOwner;

    public RollupRetentionService(RollupStore store, JobLeaseService leases, TimeService times, ConfigStore configs) {
        this.store = store;
        this.leases = leases;
        this.times = times;
        this.configs = configs;
        this.defaultOwner = JobLeaseService.instanceOwner("retention");
    }

    public String defaultOwner() {
        return defaultOwner;
    }

    public RetentionRunResult run(LocalDateTime now) {
        return run(now, defaultOwner);
    }

    /**
     * 执行一轮保留期清理；抢不到 {@code metrics_retention} 租约时返回 executed=false。
     * 单粒度删除异常会中止本轮并向上抛出（调度器记日志，下轮重试）；已删除部分无需回滚（时间之外的数据不受影响）。
     */
    public RetentionRunResult run(LocalDateTime now, String owner) {
        if (now == null) {
            throw new IllegalArgumentException("now 不能为空");
        }
        String who = owner == null || owner.isBlank() ? defaultOwner : owner;
        long leaseMs = clamp(configs.systemConfigInt(CFG_LEASE_MS, DEFAULT_LEASE_MS), 1_000, 3_600_000);
        if (!leases.tryAcquire(JOB_NAME, who, leaseMs)) {
            log.info("metrics_retention skipped: lease is held by another owner (at {})", times.iso(now));
            return new RetentionRunResult(false, false, who, now, 0, 0, Map.of());
        }
        try {
            int batch = clamp(configs.systemConfigInt(CFG_BATCH, DEFAULT_BATCH), 1, MAX_BATCH);
            int maxBatches = clamp(configs.systemConfigInt(CFG_MAX_BATCHES, DEFAULT_MAX_BATCHES), 1, MAX_BATCHES);

            Map<String, Integer> deletedByGranularity = new LinkedHashMap<>();
            int deletedRollupRows = 0;
            // 先删 5m / 1h / 12h 汇总
            for (RollupGranularity g : RollupGranularity.values()) {
                int days = configs.systemConfigInt(daysKey(g), defaultDays(g));
                if (days <= 0) {
                    log.warn("metrics_retention: {} <= 0, skip {} cleanup (misconfiguration guard)", daysKey(g), g.code());
                    deletedByGranularity.put(g.code(), 0);
                    continue;
                }
                LocalDateTime cutoff = now.minusDays(days);
                int rows = 0;
                for (int i = 0; i < maxBatches; i++) {
                    // R2.2：deleteRollupBucketsBefore 返回删除的“行数”（≤ batch 个桶），不能用 n<batch 判断已无过期桶；
                    // 只有一行都没删（n==0）才说明该粒度过期数据已清完。每批续租。
                    if (!leases.renew(JOB_NAME, who, leaseMs)) {
                        log.warn("metrics_retention lease lost before {} batch {}; stop this round", g.code(), i);
                        break;
                    }
                    int n = store.deleteRollupBucketsBefore(g.code(), cutoff, batch);
                    rows += n;
                    if (n == 0) {
                        break;
                    }
                }
                deletedByGranularity.put(g.code(), rows);
                deletedRollupRows += rows;
            }

            // 再删原始样本
            int deletedRawRows = 0;
            int rawDays = configs.systemConfigInt(CFG_RAW_DAYS, DEFAULT_RAW_DAYS);
            if (rawDays <= 0) {
                log.warn("metrics_retention: {} <= 0, skip raw cleanup (misconfiguration guard)", CFG_RAW_DAYS);
            } else {
                LocalDateTime rawCutoff = now.minusDays(rawDays);
                for (int i = 0; i < maxBatches; i++) {
                    if (!leases.renew(JOB_NAME, who, leaseMs)) {
                        log.warn("metrics_retention lease lost before raw batch {}; stop this round", i);
                        break;
                    }
                    int n = store.deleteRawBefore(rawCutoff, batch);
                    deletedRawRows += n;
                    if (n < batch) {
                        break;
                    }
                }
            }

            log.info("metrics_retention run done: owner={} deletedRollupRows={} byGranularity={} deletedRawRows={} at {}",
                who, deletedRollupRows, deletedByGranularity, deletedRawRows, times.iso(now));
            return new RetentionRunResult(true, true, who, now, deletedRollupRows, deletedRawRows,
                deletedByGranularity);
        } finally {
            leases.release(JOB_NAME, who);
        }
    }

    static String daysKey(RollupGranularity g) {
        switch (g) {
            case FIVE_MINUTES:
                return CFG_5M_DAYS;
            case ONE_HOUR:
                return CFG_1H_DAYS;
            case TWELVE_HOURS:
                return CFG_12H_DAYS;
            default:
                throw new IllegalStateException("unexpected granularity " + g);
        }
    }

    static int defaultDays(RollupGranularity g) {
        switch (g) {
            case FIVE_MINUTES:
                return DEFAULT_5M_DAYS;
            case ONE_HOUR:
                return DEFAULT_1H_DAYS;
            case TWELVE_HOURS:
                return DEFAULT_12H_DAYS;
            default:
                throw new IllegalStateException("unexpected granularity " + g);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
