package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 按客户端 IP 的登录失败节流（窗口内失败次数达到阈值即拒绝，即使口令正确）。
 *
 * <p>内存实现（单实例语义；多节点各自计数）。登录成功会清除该 IP 的失败记录；
 * 窗口/阈值来自 {@code demx.auth.ip-window-minutes}（默认 5）与
 * {@code demx.auth.ip-max-failures}（默认 10）。</p>
 */
@Component
public class LoginRateLimiter {
    private static final int MAX_TRACKED_IPS = 20_000;

    private final DemxProperties props;
    private final TimeService times;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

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
        Deque<Long> q = failures.get(key(ip));
        if (q == null) {
            return false;
        }
        long now = nowMillis();
        synchronized (q) {
            prune(q, now);
            return q.size() >= maxFailures();
        }
    }

    /** 记录一次失败（任何 401/429 的登录尝试失败都应记）。 */
    public void recordFailure(String ip) {
        long now = nowMillis();
        if (failures.size() > MAX_TRACKED_IPS) {
            // 防无界增长：先移除窗口内已无失败记录的 IP
            failures.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    prune(e.getValue(), now);
                    return e.getValue().isEmpty();
                }
            });
        }
        Deque<Long> q = failures.computeIfAbsent(key(ip), k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q, now);
            q.addLast(now);
        }
    }

    /** 登录成功清除该 IP 的失败历史。 */
    public void reset(String ip) {
        failures.remove(key(ip));
    }

    /** 仅测试/诊断：当前窗口内失败次数。 */
    public int failureCount(String ip) {
        Deque<Long> q = failures.get(key(ip));
        if (q == null) {
            return 0;
        }
        long now = nowMillis();
        synchronized (q) {
            prune(q, now);
            return q.size();
        }
    }
}
