package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.RollupDtos.RetentionRunResult;
import com.southgrid.demx.model.RollupDtos.RollupRunResult;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * W1.3 后台调度入口：每分钟触发一次汇总与保留期清理，每个任务各自抢命名租约（抢不到跳过）。
 *
 * <p>汇总与清理互相独立：各自 try/catch，异常只记日志不退出调度线程，下一轮自动重试；
 * 真正的计算/删除在 {@link RollupService} / {@link RollupRetentionService}（都做了幂等/续跑）。
 * 固定延迟可用 {@code demx.rollup.fixed-delay-ms}（默认 60000）与
 * {@code demx.rollup.initial-delay-ms}（默认 20000）调整。</p>
 */
@Component
public class RollupScheduler {
    private static final Logger log = LoggerFactory.getLogger(RollupScheduler.class);

    private final RollupService rollup;
    private final RollupRetentionService retention;
    private final TimeService times;
    private final String owner = JobLeaseService.instanceOwner("rollup-scheduler");

    public RollupScheduler(RollupService rollup, RollupRetentionService retention, TimeService times) {
        this.rollup = rollup;
        this.retention = retention;
        this.times = times;
    }

    /** 调度 tick：汇总在前、清理在后；任意一个失败不影响另一个，也不让异常逃出 @Scheduled 方法。 */
    @Scheduled(initialDelayString = "${demx.rollup.initial-delay-ms:20000}",
        fixedDelayString = "${demx.rollup.fixed-delay-ms:60000}")
    public void tick() {
        LocalDateTime now = times.now();
        try {
            RollupRunResult r = rollup.runAll(now, owner);
            if (r.executed()) {
                log.info("metrics_rollup tick: rowsWritten={} byGranularity={} at {}", r.totalRowsWritten(),
                    r.rowsByGranularity(), times.iso(now));
            } else {
                log.debug("metrics_rollup tick skipped: lease not acquired or held by another owner");
            }
        } catch (RuntimeException e) {
            log.error("metrics_rollup tick failed: {}", e.getMessage(), e);
        }
        try {
            RetentionRunResult r = retention.run(now, owner);
            if (r.executed()) {
                log.info("metrics_retention tick: deletedRollupRows={} deletedRawRows={} byGranularity={} at {}",
                    r.deletedRollupRows(), r.deletedRawRows(), r.deletedRollupByGranularity(), times.iso(now));
            } else {
                log.debug("metrics_retention tick skipped: lease not acquired or held by another owner");
            }
        } catch (RuntimeException e) {
            log.error("metrics_retention tick failed: {}", e.getMessage(), e);
        }
    }
}
