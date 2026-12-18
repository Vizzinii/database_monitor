package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.JobLeaseInfo;
import com.southgrid.demx.store.JobLeaseStore;
import java.net.InetAddress;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * 统一命名租约服务（W1.3 建立；W1.5/W1.6/W2.3 复用）。
 *
 * <p>用法：</p>
 * <pre>{@code
 * if (leases.tryAcquire("metrics_rollup", owner, 300_000L)) {
 *     try { ...幂等任务... } finally { leases.release("metrics_rollup", owner); }
 * }
 * }</pre>
 *
 * <p>语义：</p>
 * <ul>
 *   <li>{@link #tryAcquire(String, String, long)}：租约已过期或当前 owner 就是自己时成功（同 owner 重入幂等，并延长租约）；
 *       仍被其他 owner 的有效租约占用时返回 false（调用方跳过本轮）。</li>
 *   <li>{@link #renew(String, String, long)}：只有当前 owner 且租约尚未过期时续期成功，用于长任务分段续租。</li>
 *   <li>{@link #release(String, String)}：仅当前 owner 可释放（立即到期）。</li>
 * </ul>
 *
 * <p>时间使用 {@link TimeService} 的平台本地时间，并截断到毫秒以匹配 DM8 TIMESTAMP 读写精度；
 * 所有条件比较都在数据库一条 UPDATE 中完成，两个实例同时抢占同一 JOB_NAME 时只有一个成功。</p>
 */
@Service
public class JobLeaseService {
    private final JobLeaseStore store;
    private final TimeService times;

    public JobLeaseService(JobLeaseStore store, TimeService times) {
        this.store = store;
        this.times = times;
    }

    private static void require(String jobName, String owner) {
        if (jobName == null || jobName.isBlank()) {
            throw new IllegalArgumentException("jobName 不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("owner 不能为空");
        }
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * 尝试获取/重入租约。
     *
     * @param jobName 任务名（JOB_LEASE.JOB_NAME，主键）
     * @param owner   当前实例/线程标识
     * @param leaseMs 租约时长（毫秒，&gt; 0）
     * @return true=已持有租约（可执行任务）；false=其它 owner 持有有效租约（应跳过）
     */
    public boolean tryAcquire(String jobName, String owner, long leaseMs) {
        require(jobName, owner);
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("leaseMs 必须大于 0");
        }
        LocalDateTime now = now();
        return store.tryAcquire(jobName, owner, now, now.plus(leaseMs, ChronoUnit.MILLIS));
    }

    /** 续期：仅当前 owner 且未过期时成功；失败说明租约已丢失，长任务应停止。 */
    public boolean renew(String jobName, String owner, long leaseMs) {
        require(jobName, owner);
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("leaseMs 必须大于 0");
        }
        LocalDateTime now = now();
        return store.renew(jobName, owner, now, now.plus(leaseMs, ChronoUnit.MILLIS));
    }

    /** 释放租约：仅当前 owner 且租约仍有效时生效；重复释放/释放他人或已过期租约返回 false，不会误伤。 */
    public boolean release(String jobName, String owner) {
        require(jobName, owner);
        return store.release(jobName, owner, now());
    }

    /** 当前是否由 owner 持有且未过期（只读，供测试/状态页）。 */
    public boolean holds(String jobName, String owner) {
        require(jobName, owner);
        JobLeaseInfo info = store.find(jobName);
        return info != null && owner.equals(info.owner())
            && info.leaseUntil() != null && info.leaseUntil().isAfter(now());
    }

    /** 只读查看当前租约行（可能为 null）。 */
    public JobLeaseInfo current(String jobName) {
        return store.find(jobName);
    }

    /**
     * 生成实例级 owner：prefix:hostname:pid:random8。同一进程内每个服务实例仍唯一，
     * 重启后不会与旧实例的 owner 相同（旧租约到期前不能凭同 owner 重入）。
     */
    public static String instanceOwner(String prefix) {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        String p = prefix == null || prefix.isBlank() ? "job" : prefix;
        return p + ":" + host + ":" + ProcessHandle.current().pid() + ":"
            + UUID.randomUUID().toString().substring(0, 8);
    }
}
