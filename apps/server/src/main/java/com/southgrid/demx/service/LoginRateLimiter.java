package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 按客户端 IP 的登录失败节流（窗口内失败次数达到阈值即拒绝，即使口令正确）。
 *
 * <p>内存实现（单实例语义；多节点各自计数）；登录成功会清除该 IP 的失败记录；
 * 窗口/阈值来自 {@code demx.auth.ip-window-minutes}（默认 5）与
 * {@code demx.auth.ip-max-failures}（默认 10）。</p>
 *
 * <p>W1 审批整改 P0-4：① 追踪的 IP 数量有硬上限（默认 20000，LRU 淘汰最久未用条目）；
 * ② 每个 IP 的失败时间戳队列最多保留 maxFailures 条（达到阈值后不再追加），因此攻击者
 * 无法通过大量伪造来源或高频重试让内存无界增长。</p>
 */
@Component
public class LoginRateLimiter {
    /** 最多追踪的 IP 数量（硬容量上限，LRU 淘汰）。 */
    static final int MAX_TRACKED_IPS = 20_000;

    private final DemxProperties props;
    private final TimeService times;
    private final Map<String, Deque<Long>> failures = new LinkedHashMap<String, Deque<Long>>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
            return size() > MAX_TRACKED_IPS;
        }
    };

    public LoginRateLimiter(DemxProperties props, TimeService times) {
        this.props = props;
        this.times = times;
    }

    private long nowMillis() {
        return times.now().atZone(times.zone()).toInstant().toEpochMilli();
    }

    private long windowMillis() {
        int minutes = Math.max(1, props.getAuth().getIpWindowMinutes());
        return minutes * 60_000L;
    }

    private int maxFailures() {
        return Math.max(1, props.getAuth().getIpMaxFailures());
    }

    private static String key(String ip) {
        return ip == null || ip.isBlank() ? "unknown" : ip;
    }

    private void prune(Deque<Long> q, long now) {
        long cutoff = now - windowMillis();
        while (!q.isEmpty() && q.peekFirst() <= cutoff) {
            q.pollFirst();
        }
    }

    /** 该 IP 当前窗口内的失败次数是否已达阈值。 */
    public boolean isThrottled(String ip) {
        long now = nowMillis();
        synchronized (failures) {
            Deque<Long> q = failures.get(key(ip));
            if (q == null) {
                return false;
            }
            prune(q, now);
            return q.size() >= maxFailures();
        }
    }

    /** 记录一次失败（窗口内只保留达到阈值所需的最多 maxFailures 条时间戳）。 */
    public void recordFailure(String ip) {
        long now = nowMillis();
        synchronized (failures) {
            Deque<Long> q = failures.get(key(ip));
            if (q == null) {
                q = new ArrayDeque<>();
                failures.put(key(ip), q);
            }
            prune(q, now);
            if (q.size() < maxFailures()) {
                q.addLast(now);
            }
        }
    }

    /** 登录成功清除该 IP 的失败历史。 */
    public void reset(String ip) {
        synchronized (failures) {
            failures.remove(key(ip));
        }
    }

    /** 仅测试/诊断：当前窗口内失败次数。 */
    public int failureCount(String ip) {
        long now = nowMillis();
        synchronized (failures) {
            Deque<Long> q = failures.get(key(ip));
            if (q == null) {
                return 0;
            }
            prune(q, now);
            return q.size();
        }
    }

    /** 仅测试/诊断：当前追踪的 IP 条目数（不超过硬上限）。 */
    int trackedIps() {
        synchronized (failures) {
            return failures.size();
        }
    }
}
