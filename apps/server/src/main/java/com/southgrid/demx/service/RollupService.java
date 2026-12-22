package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import com.southgrid.demx.model.RollupDtos.RollupRunResult;
import com.southgrid.demx.model.RollupDtos.RollupWatermark;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.RollupStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 时序汇总管道（W1.3）：raw → 5m → 1h → 12h，最近窗口重算 + 水位续跑 + 脏区间重算 + 命名租约。
 *
 * <p>核心语义（另见 docs/adr/ADR-004-metrics-rollup-job-lease.md）：</p>
 * <ul>
 *   <li>只按 {@code METRIC_SAMPLE.COLLECTED_AT}（平台时区本地时间）floor 到桶；与 RECEIVED_AT 无关。</li>
 *   <li>每轮对每个粒度按顺序合并三段输入并幂等 upsert：
 *       (a) catch-up：从 {@code WATERMARK} 追到“已完整结束且下层已物化”的边界，单轮最多
 *           {@code metric_rollup_catchup_buckets}（默认 576）个桶，未追完则水位停在块尾，下轮继续（重启续跑）；
 *       (b) dirty：{@link #markDirty(LocalDateTime)} 标记的迟到区间，只有被完整覆盖后才清空；
 *       (c) recent：最近 {@code metric_rollup_recent_buckets}（默认 2）个完整桶 + 当前未结束桶，每轮重算覆盖迟到数据。
 *       空档不产生行；上层只从下层桶按 OK_COUNT 加权、min/max 取极值、last 取最新非空桶、文本取最新非空。</li>
 *   <li>水位定义：已完整物化的桶起点上界（不含当前未结束桶）；没有数据的历史区间也会推进水位，不造点。</li>
 *   <li>租约：整条管道用单一 {@code metrics_rollup} 命名租约互斥；抢不到直接跳过（executed=false）。
 *       每处理一个粒度前续租一次，续租失败即停止本轮；无论成功失败 finally 释放（仅 owner 匹配时生效）。</li>
 * </ul>
 */
@Service
public class RollupService {
    public static final String JOB_NAME = "metrics_rollup";

    private static final Logger log = LoggerFactory.getLogger(RollupService.class);

    static final int DEFAULT_RECENT_BUCKETS = 2;
    static final int DEFAULT_CATCHUP_BUCKETS = 576;
    static final int MAX_RECENT_BUCKETS = 100;
    static final int MAX_CATCHUP_BUCKETS = 20_000;
    static final int DEFAULT_LEASE_MS = 300_000;
    static final int MAX_LEASE_MS = 3_600_000;

    static final String CFG_RECENT = "metric_rollup_recent_buckets";
    static final String CFG_CATCHUP = "metric_rollup_catchup_buckets";
    static final String CFG_LEASE_MS = "metric_rollup_lease_ms";

    private final RollupStore store;
    private final JobLeaseService leases;
    private final TimeService times;
    private final ConfigStore configs;
    private final String defaultOwner;

    public RollupService(RollupStore store, JobLeaseService leases, TimeService times, ConfigStore configs) {
        this.store = store;
        this.leases = leases;
        this.times = times;
        this.configs = configs;
        this.defaultOwner = JobLeaseService.instanceOwner("rollup");
    }

    /** 本实例默认 owner（实例级唯一，重启后变化）。 */
    public String defaultOwner() {
        return defaultOwner;
    }

    /** 使用本实例默认 owner 运行一轮（抢租约）。 */
    public RollupRunResult runAll(LocalDateTime now) {
        return runAll(now, defaultOwner);
    }

    /**
     * 运行一轮汇总管道。抢不到 {@code metrics_rollup} 租约时直接返回 executed=false（不写任何数据）。
     * 某一粒度抛异常时本轮中止并向上抛出（调度器负责记日志），已写入的数据是幂等的，下一轮重算/续跑。
     */
    public RollupRunResult runAll(LocalDateTime now, String owner) {
        if (now == null) {
            throw new IllegalArgumentException("now 不能为空");
        }
        String who = owner == null || owner.isBlank() ? defaultOwner : owner;
        long leaseMs = leaseMs();
        if (!leases.tryAcquire(JOB_NAME, who, leaseMs)) {
            log.info("metrics_rollup skipped: lease is held by another owner (at {})", times.iso(now));
            return new RollupRunResult(false, false, who, now, 0, Map.of());
        }
        Map<String, Integer> byGranularity = new LinkedHashMap<>();
        java.util.Set<String> writtenKeys = new java.util.HashSet<>();
        int total = 0;
        try {
            RollupGranularity lower = null;
            LocalDateTime lowerWatermark = null;
            for (RollupGranularity g : RollupGranularity.values()) {
                if (!leases.renew(JOB_NAME, who, leaseMs)) {
                    log.warn("metrics_rollup lease lost before granularity {}; stop this round", g.code());
                    break;
                }
                LocalDateTime coverageEnd = lower == null ? null : contiguousCoverageEnd(lower, lowerWatermark, now);
                int before = writtenKeys.size();
                runGranularity(g, now, coverageEnd, writtenKeys, who);
                int written = writtenKeys.size() - before;
                byGranularity.put(g.code(), written);
                total += written;
                RollupWatermark after = store.watermark(g.code());
                lower = g;
                lowerWatermark = after == null ? null : after.watermark();
            }
            log.info("metrics_rollup run done: owner={} rowsWritten={} byGranularity={} at {}",
                who, total, byGranularity, times.iso(now));
            return new RollupRunResult(true, true, who, now, total, byGranularity);
        } finally {
            leases.release(JOB_NAME, who);
        }
    }

    /**
     * 迟到样本置脏（供 ingest 在写入 collectedAt 早于当前周期的原始样本后调用；不要求事务内）。
     * R2.2：只标 5m 的对应桶；5m 重算完成后向上传播标脏 1h，1h 完成后再标 12h。
     * 当前未结束桶与已超过保留期的桶不标记（前者由 recent 窗口每轮重算覆盖，后者重算无意义）。
     * 返回实际标记的粒度数（0..1，仅 5m）。
     */
    public int markDirty(LocalDateTime collectedAt) {
        if (collectedAt == null) {
            return 0;
        }
        LocalDateTime now = times.now();
        RollupGranularity g = RollupGranularity.FIVE_MINUTES;
        LocalDateTime bucket = g.bucketStart(collectedAt);
        LocalDateTime currentBucket = g.bucketStart(now);
        if (!bucket.isBefore(currentBucket)) {
            return 0;
        }
        LocalDateTime retentionFloor = g.bucketStart(now.minusDays(retentionDays(g)));
        if (bucket.isBefore(retentionFloor)) {
            return 0;
        }
        store.markDirty(g.code(), bucket, bucket, now);
        return 1;
    }

    // ------------------------------------------------------------ per granularity

    private void runGranularity(RollupGranularity g, LocalDateTime now, LocalDateTime coverageEnd,
                               java.util.Set<String> writtenKeys, String owner) {
        Duration size = g.size();
        LocalDateTime bucketNow = g.bucketStart(now);
        int lookback = clamp(configs.systemConfigInt(CFG_RECENT, DEFAULT_RECENT_BUCKETS), 1, MAX_RECENT_BUCKETS);
        int catchupLimit = clamp(configs.systemConfigInt(CFG_CATCHUP, DEFAULT_CATCHUP_BUCKETS), 1, MAX_CATCHUP_BUCKETS);

        RollupWatermark state = store.watermark(g.code());
        LocalDateTime watermark = state == null ? null : state.watermark();
        LocalDateTime dirtyFrom = state == null ? null : state.dirtyFrom();
        LocalDateTime dirtyTo = state == null ? null : state.dirtyTo();

        // 已经完整结束且下层已物化的桶上界（不含）；下层只保证 [.., coverageEnd) 连续可用，
        // coverageEnd 可能落在目标桶中间（如下层 5m 的当前桶），因此 catch-up 向下取整到目标桶边界。
        LocalDateTime completeEnd = bucketNow;
        if (coverageEnd != null) {
            LocalDateTime coveredFloor = g.bucketStart(coverageEnd);
            if (coveredFloor.isBefore(completeEnd)) {
                completeEnd = coveredFloor;
            }
        }

        // (a) catch-up / 首轮追平
        LocalDateTime catchupStart;
        if (watermark != null) {
            catchupStart = watermark;
        } else {
            LocalDateTime earliest = earliestSource(g);
            catchupStart = earliest == null ? completeEnd : g.bucketStart(earliest);
            LocalDateTime retentionFloor = g.bucketStart(bucketNow.minusDays(retentionDays(g)));
            if (catchupStart.isBefore(retentionFloor)) {
                catchupStart = retentionFloor;
            }
            if (catchupStart.isAfter(completeEnd)) {
                catchupStart = completeEnd;
            }
        }
        LocalDateTime newWatermark = watermark;
        if (catchupStart.isBefore(completeEnd)) {
            long buckets = g.bucketCount(catchupStart, completeEnd);
            LocalDateTime chunkEnd = buckets > catchupLimit
                ? catchupStart.plus(size.multipliedBy(catchupLimit))
                : completeEnd;
            computeAndUpsert(g, catchupStart, chunkEnd, now, writtenKeys);
            newWatermark = chunkEnd;
        } else if (watermark == null) {
            newWatermark = completeEnd;
        }

        // (b) dirty range（迟到重算）：只处理桶起点在 [dirtyFrom, dirtyTo] 的桶。
        // R2.2：按 catchupLimit 分块推进（每块前续租），清脏/推进 DIRTY_FROM 均带读取时的 DIRTY_VERSION；
        // 期间版本递增（同桶再次迟到等 ABA）则保留脏区间，下一轮按新版本重算。
        if (dirtyFrom != null && dirtyTo != null) {
            long dirtyVersion = state == null ? 0L : state.dirtyVersion();
            LocalDateTime dirtyEnd = dirtyTo.plus(size);
            LocalDateTime effectiveEnd = dirtyEnd;
            boolean fullyCovered = true;
            if (coverageEnd != null && dirtyEnd.isAfter(coverageEnd)) {
                effectiveEnd = g.bucketStart(coverageEnd);
                fullyCovered = false;
            }
            LocalDateTime expectedFrom = dirtyFrom;
            LocalDateTime expectedTo = dirtyTo;
            LocalDateTime chunkFrom = dirtyFrom;
            boolean changed = false;
            boolean leaseLost = false;
            while (chunkFrom.isBefore(effectiveEnd)) {
                if (!leases.renew(JOB_NAME, owner, leaseMs())) {
                    leaseLost = true;
                    log.warn("metrics_rollup lease lost before dirty chunk {} at {}", g.code(), times.iso(chunkFrom));
                    break;
                }
                long buckets = g.bucketCount(chunkFrom, effectiveEnd);
                LocalDateTime chunkEnd = buckets > catchupLimit
                    ? chunkFrom.plus(size.multipliedBy(catchupLimit))
                    : effectiveEnd;
                computeAndUpsert(g, chunkFrom, chunkEnd, now, writtenKeys);
                // 下层完成这一段 → 向上层粒度传播标脏（5m→1h→12h）。
                propagateDirty(g, chunkFrom, chunkEnd, now);
                if (chunkEnd.isBefore(effectiveEnd)) {
                    if (!store.advanceDirtyFromIfVersion(g.code(), expectedFrom, expectedTo, chunkEnd, now, dirtyVersion)) {
                        changed = true;
                        log.info("metrics_rollup dirty range {} ~ {} changed during chunked recompute; keep it for next round",
                            dirtyFrom, dirtyTo);
                        break;
                    }
                    // 本轮只推进一个 catchupLimit 块（与 catch-up 一致）；余下脏区间留待下一轮继续，
                    // 已推进的 DIRTY_FROM 使下一轮从块尾续跑。
                    chunkFrom = chunkEnd;
                    expectedFrom = chunkEnd;
                    break;
                } else {
                    chunkFrom = chunkEnd;
                }
            }
            if (!changed && !leaseLost && fullyCovered && !chunkFrom.isBefore(effectiveEnd)) {
                boolean cleared = store.clearDirtyIfVersion(g.code(), now, dirtyVersion);
                if (!cleared) {
                    log.info("metrics_rollup dirty range {} ~ {} changed during recompute; keep it for next round",
                        dirtyFrom, dirtyTo);
                }
            }
        }

        // (c) recent window：最近 lookback 个完整桶 + 当前桶，每轮重算。
        LocalDateTime recentFrom = bucketNow.minus(size.multipliedBy(lookback));
        LocalDateTime recentTo = bucketNow.plus(size);
        if (coverageEnd != null) {
            LocalDateTime bs = g.bucketStart(coverageEnd);
            LocalDateTime safeEnd = bs.equals(coverageEnd) ? bs : bs.plus(size);
            if (safeEnd.isBefore(recentTo)) {
                recentTo = safeEnd;
            }
        }
        if (recentFrom.isBefore(recentTo)) {
            computeAndUpsert(g, recentFrom, recentTo, now, writtenKeys);
        }

        LocalDateTime toSave = newWatermark != null ? newWatermark : watermark;
        if (toSave != null) {
            store.saveWatermark(g.code(), toSave, now);
        }
    }

    /**
     * R2.2：下层粒度完成一段脏重算后，按该段覆盖的桶范围向上层标脏（5m→1h，1h→12h）。
     * 只标 parent 的对应桶；12h 不再向上。
     */
    private void propagateDirty(RollupGranularity from, LocalDateTime fromBucket, LocalDateTime toExclusive,
                                LocalDateTime now) {
        RollupGranularity parent;
        if (from == RollupGranularity.FIVE_MINUTES) {
            parent = RollupGranularity.ONE_HOUR;
        } else if (from == RollupGranularity.ONE_HOUR) {
            parent = RollupGranularity.TWELVE_HOURS;
        } else {
            return;
        }
        if (fromBucket == null || toExclusive == null || !fromBucket.isBefore(toExclusive)) {
            return;
        }
        LocalDateTime parentFrom = parent.bucketStart(fromBucket);
        LocalDateTime parentTo = parent.bucketStart(toExclusive.minusNanos(1));
        // 当前未结束的父桶不标脏：它由父粒度的 recent 窗口每轮重算覆盖（同 markDirty 旧语义）。
        LocalDateTime parentCurrentBucket = parent.bucketStart(now);
        if (!parentTo.isBefore(parentCurrentBucket)) {
            parentTo = parentCurrentBucket.minus(parent.size());
        }
        if (!parentFrom.isAfter(parentTo)) {
            store.markDirty(parent.code(), parentFrom, parentTo, now);
        }
    }

    /**
     * 下层（已完成本轮）的“连续可用”上界：水位之前必然已物化；最近窗口每轮必重算。
     * 若水位已追到最近窗口起点之后（稳态），则连续可用到下层 recent 的结束（当前桶之后）；
     * 否则只连续可用到水位（追平中，存在间隙，上层不得越过）。
     */
    private LocalDateTime contiguousCoverageEnd(RollupGranularity lower, LocalDateTime lowerWatermark,
                                               LocalDateTime now) {
        if (lowerWatermark == null) {
            return null;
        }
        int lookback = clamp(configs.systemConfigInt(CFG_RECENT, DEFAULT_RECENT_BUCKETS), 1, MAX_RECENT_BUCKETS);
        LocalDateTime lowerBucketNow = lower.bucketStart(now);
        LocalDateTime recentFrom = lowerBucketNow.minus(lower.size().multipliedBy(lookback));
        LocalDateTime recentTo = lowerBucketNow.plus(lower.size());
        return lowerWatermark.isBefore(recentFrom) ? lowerWatermark : recentTo;
    }

    private LocalDateTime earliestSource(RollupGranularity g) {
        switch (g) {
            case FIVE_MINUTES:
                return store.earliestRawCollectedAt();
            case ONE_HOUR:
                return store.earliestBucket(RollupGranularity.FIVE_MINUTES.code());
            case TWELVE_HOURS:
                return store.earliestBucket(RollupGranularity.ONE_HOUR.code());
            default:
                return null;
        }
    }

    private int retentionDays(RollupGranularity g) {
        switch (g) {
            case FIVE_MINUTES:
                return Math.max(1, configs.systemConfigInt("metric_5m_retention_days", 30));
            case ONE_HOUR:
                return Math.max(1, configs.systemConfigInt("metric_1h_retention_days", 365));
            case TWELVE_HOURS:
                return Math.max(1, configs.systemConfigInt("metric_12h_retention_days", 1095));
            default:
                return 30;
        }
    }

    private long leaseMs() {
        return clamp(configs.systemConfigInt(CFG_LEASE_MS, DEFAULT_LEASE_MS), 1_000, MAX_LEASE_MS);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------ compute

    private record GroupKey(String resourceType, long resourceId, String metric, LocalDateTime bucketStart) {
    }

    /**
     * 计算 [from, to) 内所有有数据的目标桶并 upsert（空档不产生行），把本轮写过的桶 key 记入
     * {@code writtenKeys}（用于统计“本轮不同桶数”，重叠区间不重复计数）。
     */
    private void computeAndUpsert(RollupGranularity g, LocalDateTime from, LocalDateTime to, LocalDateTime now,
                                  java.util.Set<String> writtenKeys) {
        if (from == null || to == null || !from.isBefore(to)) {
            return;
        }
        List<RollupRow> out = new ArrayList<>();
        if (g == RollupGranularity.FIVE_MINUTES) {
            Map<GroupKey, List<RawSampleRow>> groups = new LinkedHashMap<>();
            for (RawSampleRow s : store.rawSamples(from, to)) {
                GroupKey key = new GroupKey(s.resourceType(), s.resourceId(), s.metric(), g.bucketStart(s.collectedAt()));
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
            }
            for (Map.Entry<GroupKey, List<RawSampleRow>> e : groups.entrySet()) {
                GroupKey k = e.getKey();
                out.add(RollupMath.aggregateRaw(k.resourceType(), k.resourceId(), k.metric(), g, k.bucketStart(),
                    e.getValue()));
            }
        } else {
            String source = g == RollupGranularity.ONE_HOUR ? "5m" : "1h";
            Map<GroupKey, List<RollupRow>> groups = new LinkedHashMap<>();
            for (RollupRow b : store.rollupInputs(source, from, to)) {
                GroupKey key = new GroupKey(b.resourceType(), b.resourceId(), b.metric(), g.bucketStart(b.bucketStart()));
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(b);
            }
            for (Map.Entry<GroupKey, List<RollupRow>> e : groups.entrySet()) {
                GroupKey k = e.getKey();
                out.add(RollupMath.aggregateLower(k.resourceType(), k.resourceId(), k.metric(), g, k.bucketStart(),
                    e.getValue()));
            }
        }
        if (!out.isEmpty()) {
            store.upsertAll(out, now);
            for (RollupRow r : out) {
                writtenKeys.add(r.granularity() + "|" + r.resourceType() + "|" + r.resourceId() + "|"
                    + r.metric() + "|" + r.bucketStart());
            }
        }
    }
}
