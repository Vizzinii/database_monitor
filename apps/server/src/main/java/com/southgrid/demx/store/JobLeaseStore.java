package com.southgrid.demx.store;

import com.southgrid.demx.model.JobLeaseInfo;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JOB_LEASE 存取（W1.3）。
 *
 * <p>抢锁核心是一条带条件的 {@code UPDATE}：仅当租约已过期或当前 OWNER 就是自己时更新成功。
 * DM8 上不依赖 MERGE / SELECT FOR UPDATE：行不存在时 INSERT，遇到并发插入的主键冲突
 * （Spring 译为 DataIntegrityViolationException）再重试一次条件 UPDATE。</p>
 */
@Repository
public class JobLeaseStore {
    private static final String COLS = "JOB_NAME, OWNER, LEASE_UNTIL, UPDATED_AT";

    private final JdbcTemplate jdbc;

    public JobLeaseStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static JobLeaseInfo map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new JobLeaseInfo(rs.getString("JOB_NAME"), rs.getString("OWNER"),
            Rows.ldt(rs, "LEASE_UNTIL"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public JobLeaseInfo find(String jobName) {
        List<JobLeaseInfo> list = jdbc.query("SELECT " + COLS + " FROM JOB_LEASE WHERE JOB_NAME=?",
            JobLeaseStore::map, jobName);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 条件抢占/重入：当下租约已过期（LEASE_UNTIL &lt;= now）或属于同一 owner 时成功。
     *
     * @return true 表示抢到/续到租约；false 表示仍被其他 owner 的有效租约占用
     */
    public boolean tryAcquire(String jobName, String owner, LocalDateTime now, LocalDateTime leaseUntil) {
        if (conditionalUpdate(jobName, owner, now, leaseUntil) > 0) {
            return true;
        }
        if (find(jobName) != null) {
            return false;
        }
        try {
            jdbc.update("INSERT INTO JOB_LEASE (" + COLS + ") VALUES (?,?,?,?)",
                jobName, owner, Rows.ts(leaseUntil), Rows.ts(now));
            return true;
        } catch (DataAccessException race) {
            // 其它实例刚刚插入了同一 JOB_NAME（主键冲突或其方言等价异常）：按条件 UPDATE 再竞争一次；
            // 若确实不是主键冲突（行仍不存在），把原始异常抛回调用方，不静默吞掉。
            // W1 审批整改 P0-6：若该行已由并发实例插入，只是当前被对方有效租约占用，按正常竞争失败返回 false，
            // 不再把主键冲突异常抛给调度器。
            if (conditionalUpdate(jobName, owner, now, leaseUntil) > 0) {
                return true;
            }
            if (find(jobName) != null) {
                return false;
            }
            throw race;
        }
    }

    private int conditionalUpdate(String jobName, String owner, LocalDateTime now, LocalDateTime leaseUntil) {
        return jdbc.update("UPDATE JOB_LEASE SET OWNER=?, LEASE_UNTIL=?, UPDATED_AT=? "
                + "WHERE JOB_NAME=? AND (LEASE_UNTIL <= ? OR OWNER=?)",
            owner, Rows.ts(leaseUntil), Rows.ts(now), jobName, Rows.ts(now), owner);
    }

    /** 续期：只有当前 owner 且租约尚未过期才成功。 */
    public boolean renew(String jobName, String owner, LocalDateTime now, LocalDateTime leaseUntil) {
        return jdbc.update("UPDATE JOB_LEASE SET LEASE_UNTIL=?, UPDATED_AT=? "
                + "WHERE JOB_NAME=? AND OWNER=? AND LEASE_UNTIL > ?",
            Rows.ts(leaseUntil), Rows.ts(now), jobName, owner, Rows.ts(now)) > 0;
    }

    /** 释放：仅当前 owner 且租约仍有效（未过期）时生效；把 LEASE_UNTIL 置为 now，使下一次条件抢占（LEASE_UNTIL &lt;= now）立即成功。 */
    public boolean release(String jobName, String owner, LocalDateTime now) {
        return jdbc.update("UPDATE JOB_LEASE SET LEASE_UNTIL=?, UPDATED_AT=? "
                + "WHERE JOB_NAME=? AND OWNER=? AND LEASE_UNTIL > ?",
            Rows.ts(now), Rows.ts(now), jobName, owner, Rows.ts(now)) > 0;
    }
}
