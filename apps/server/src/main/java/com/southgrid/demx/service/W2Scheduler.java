package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * W2 后台调度：通知 outbox 领取发送（每 5s，JobLease notify_dispatch）与数据库深度快照保留期清理
 * （每 5min，JobLease snapshot_retention）。租约避免多实例/重入重复发送；失败只记日志，下一轮重试。
 */
@Component
public class W2Scheduler {
    private static final Logger log = LoggerFactory.getLogger(W2Scheduler.class);
    private final NotificationService notifications;
    private final DeepSnapshotService deepSnapshots;
    private final JobLeaseService leases;
    private final SystemConfigProxy systemConfig;
    private final TimeService times;
    private final String owner = JobLeaseService.instanceOwner("w2-scheduler");

    public W2Scheduler(NotificationService notifications, DeepSnapshotService deepSnapshots, JobLeaseService leases,
                       SystemConfigProxy systemConfig, TimeService times) {
        this.notifications = notifications;
        this.deepSnapshots = deepSnapshots;
        this.leases = leases;
        this.systemConfig = systemConfig;
        this.times = times;
    }

    /** 通知发送：固定延迟 5s，与告警评估/上报线程完全解耦；先抢租约再领取到期记录。 */
    @Scheduled(initialDelayString = "${demx.w2.notify-initial-delay-ms:15000}",
        fixedDelayString = "${demx.w2.notify-fixed-delay-ms:5000}")
    public void dispatchNotifications() {
        try {
            if (!leases.tryAcquire("notify_dispatch", owner, 60000L)) {
                return;
            }
            try {
                NotificationService.DispatchResult r = notifications.dispatchDue(50);
                if (r.claimed() > 0) {
                    log.info("notify dispatch job: claimed={} sent={} failed={} retried={}", r.claimed(),
                        r.sent(), r.failed(), r.retried());
                }
            } finally {
                leases.release("notify_dispatch", owner);
            }
        } catch (RuntimeException e) {
            log.error("notify dispatch tick failed: {}", e.getMessage(), e);
        }
    }

    /** 深度快照保留期清理：每 5 分钟，小批量删除，避免长事务。 */
    @Scheduled(initialDelayString = "${demx.w2.retention-initial-delay-ms:45000}",
        fixedDelayString = "${demx.w2.retention-fixed-delay-ms:300000}")
    public void purgeDeepSnapshots() {
        try {
            if (!leases.tryAcquire("snapshot_retention", owner, 120000L)) {
                return;
            }
            try {
                int days = systemConfig.getInt("snapshot_retention_days", 30);
                int n = deepSnapshots.purge(days, 500);
                if (n > 0) {
                    log.info("deep snapshot retention: deleted={} retentionDays={}", n, days);
                }
            } finally {
                leases.release("snapshot_retention", owner);
            }
        } catch (RuntimeException e) {
            log.error("deep snapshot retention tick failed: {}", e.getMessage(), e);
        }
    }
}
