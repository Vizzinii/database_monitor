package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * W2 后台调度：通知 outbox 领取发送（每 5s，JobLease notify_dispatch）与数据库深度快照保留期清理
 * （每 5min，JobLease snapshot_retention）。
 *
 * <p>R3.1：调度线程只做轻量触发，通知发送/保留清理分别提交给专用的有界线程池（notifyExecutor /
 * snapshotRetentionExecutor），且同一任务以上一个任务未完成时不重叠触发；@PreDestroy 优雅关闭线程池。</p>
 */
@Component
public class W2Scheduler {
    private static final Logger log = LoggerFactory.getLogger(W2Scheduler.class);
    /** 专用池队列容量（配合 in-flight 原子守卫，最多只有 1 个在途任务，容量只是稳健性余量）。 */
    static final int EXECUTOR_QUEUE_CAPACITY = 8;
    private static final long SHUTDOWN_WAIT_SECONDS = 20;

    private final NotificationService notifications;
    private final DeepSnapshotService deepSnapshots;
    private final JobLeaseService leases;
    private final SystemConfigProxy systemConfig;
    private final TimeService times;
    private final String owner = JobLeaseService.instanceOwner("w2-scheduler");
    /** R3.1：通知发送专用有界线程池（长 I/O 不占调度线程）。 */
    private final ThreadPoolExecutor notifyExecutor = bounded("notify-worker");
    /** R3.1：深度快照保留清理专用有界线程池。 */
    private final ThreadPoolExecutor snapshotRetentionExecutor = bounded("snapshot-retention-worker");
    private final AtomicBoolean notifyInFlight = new AtomicBoolean(false);
    private final AtomicBoolean retentionInFlight = new AtomicBoolean(false);

    private static ThreadPoolExecutor bounded(String name) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(EXECUTOR_QUEUE_CAPACITY), r -> {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
        return pool;
    }

    public W2Scheduler(NotificationService notifications, DeepSnapshotService deepSnapshots, JobLeaseService leases,
                       SystemConfigProxy systemConfig, TimeService times) {
        this.notifications = notifications;
        this.deepSnapshots = deepSnapshots;
        this.leases = leases;
        this.systemConfig = systemConfig;
        this.times = times;
    }

    /** 通知发送：固定延迟 5s，只提交触发；实际发送在 notifyExecutor 中执行（防重叠）。 */
    @Scheduled(initialDelayString = "${demx.w2.notify-initial-delay-ms:15000}",
        fixedDelayString = "${demx.w2.notify-fixed-delay-ms:5000}")
    public void dispatchNotifications() {
        if (!notifyInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            notifyExecutor.execute(() -> {
                try {
                    dispatchNotificationsTask();
                } finally {
                    notifyInFlight.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            notifyInFlight.set(false);
            log.warn("notify executor saturated; trigger skipped");
        }
    }

    /** 实际通知派发（在 notifyExecutor 线程中执行）。每发送一条后续租 notify_dispatch。 */
    void dispatchNotificationsTask() {
        try {
            if (!leases.tryAcquire("notify_dispatch", owner, 60000L)) {
                return;
            }
            try {
                NotificationService.DispatchResult r = notifications.dispatchDue(50,
                    () -> leases.renew("notify_dispatch", owner, 60000L));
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

    /** 深度快照保留期清理：每 5 分钟，小批量删除，避免长事务。只提交触发，实际在专用池执行。 */
    @Scheduled(initialDelayString = "${demx.w2.retention-initial-delay-ms:45000}",
        fixedDelayString = "${demx.w2.retention-fixed-delay-ms:300000}")
    public void purgeDeepSnapshots() {
        if (!retentionInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            snapshotRetentionExecutor.execute(() -> {
                try {
                    purgeDeepSnapshotsTask();
                } finally {
                    retentionInFlight.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            retentionInFlight.set(false);
            log.warn("snapshot retention executor saturated; trigger skipped");
        }
    }

    void purgeDeepSnapshotsTask() {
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

    /** R3.1：@PreDestroy 优雅关闭专用线程池：先等当前任务结束，超时再中断。 */
    @PreDestroy
    public void shutdown() {
        shutdownPool(notifyExecutor, "notify-worker");
        shutdownPool(snapshotRetentionExecutor, "snapshot-retention-worker");
    }

    private static void shutdownPool(ExecutorService pool, String name) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                log.warn("{} executor did not terminate within {}s; interrupted", name, SHUTDOWN_WAIT_SECONDS);
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 测试访问：专用通知线程池。 */
    ThreadPoolExecutor notifyExecutor() {
        return notifyExecutor;
    }

    /** 测试访问：专用快照清理线程池。 */
    ThreadPoolExecutor snapshotRetentionExecutor() {
        return snapshotRetentionExecutor;
    }

    boolean isNotifyInFlight() {
        return notifyInFlight.get();
    }

    boolean isRetentionInFlight() {
        return retentionInFlight.get();
    }
}
