package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.store.IdentityStore;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * W1.1/W1.3 过期会话清理：周期（默认每 10 分钟）在 {@code session_cleanup} 命名租约保护下删除
 * EXPIRES_AT 已过的 USER_SESSION 行（已撤销会话也随过期被清理）。只删按时间过期的行，
 * 不影响未过期会话的滑动续期/退出条件撤销；多实例只有一个抢到租约执行。
 */
@Service
public class SessionCleanupService {
    private static final Logger log = LoggerFactory.getLogger(SessionCleanupService.class);
    public static final String JOB_NAME = "session_cleanup";
    private static final long LEASE_MS = 120_000L;

    private final IdentityStore store;
    private final JobLeaseService leases;
    private final TimeService times;
    private final String owner = JobLeaseService.instanceOwner("session-cleanup");

    public SessionCleanupService(IdentityStore store, JobLeaseService leases, TimeService times) {
        this.store = store;
        this.leases = leases;
        this.times = times;
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 600000)
    public void tick() {
        try {
            run(times.now());
        } catch (RuntimeException e) {
            log.error("session_cleanup tick failed: {}", e.getMessage());
        }
    }

    /** 可测试入口：返回本轮删除的行数；未抢到租约返回 -1。 */
    public int run(LocalDateTime now) {
        if (!leases.tryAcquire(JOB_NAME, owner, LEASE_MS)) {
            return -1;
        }
        try {
            int n = store.deleteExpiredSessions(now);
            if (n > 0) {
                log.info("session_cleanup removed {} expired session(s) at {}", n, times.iso(now));
            }
            return n;
        } finally {
            leases.release(JOB_NAME, owner);
        }
    }
}
