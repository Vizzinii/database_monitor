package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import org.junit.jupiter.api.Test;

/**
 * W1 审批整改 P0-4 回归：IP 节流的硬容量上限、每 IP 队列有界、阈值与成功重置。
 */
class LoginRateLimiterCapacityTest {
    @Test
    void trackedIpsAreHardCappedAndOldestEvicted() {
        DemxProperties p = new DemxProperties();
        p.getAuth().setIpMaxFailures(10);
        LoginRateLimiter r = new LoginRateLimiter(p, new TimeService(p));
        // 远超上限的不同来源 IP；若实现无界，这里会无限增长（OOM 风险）
        for (int i = 0; i < LoginRateLimiter.MAX_TRACKED_IPS + 2500; i++) {
            r.recordFailure("10.0." + (i / 250) + "." + (i % 250));
        }
        assertEquals(LoginRateLimiter.MAX_TRACKED_IPS, r.trackedIps());
        // 最早的 IP 已被淘汰（LRU 硬上限）；最近记录过的 IP 仍可查询
        assertEquals(0, r.failureCount("10.0.0.0"));
        assertTrue(r.failureCount("10.0." + (LoginRateLimiter.MAX_TRACKED_IPS / 250) + ".0") > 0
            || r.failureCount("10.0." + ((LoginRateLimiter.MAX_TRACKED_IPS + 2499) / 250) + ".0") > 0);
    }

    @Test
    void perIpQueueIsBoundedAtThresholdAndThresholdStillThrottles() {
        DemxProperties p = new DemxProperties();
        p.getAuth().setIpMaxFailures(5);
        p.getAuth().setIpWindowMinutes(5);
        LoginRateLimiter r = new LoginRateLimiter(p, new TimeService(p));
        assertFalse(r.isThrottled("192.0.2.1"));
        for (int i = 0; i < 100; i++) {
            r.recordFailure("192.0.2.1");
        }
        assertEquals(5, r.failureCount("192.0.2.1"), "达到阈值后不再追加时间戳（队列有界）");
        assertTrue(r.isThrottled("192.0.2.1"));
        assertFalse(r.isThrottled("192.0.2.2"));
        r.reset("192.0.2.1");
        assertFalse(r.isThrottled("192.0.2.1"));
        assertEquals(0, r.failureCount("192.0.2.1"));
    }
}
